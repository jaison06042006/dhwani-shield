package com.deepfake.detector

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.os.RemoteException
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Lightweight Shizuku UserService running in shell UID 2000 (or root UID 0).
 * Captures MediaRecorder.AudioSource.VOICE_DOWNLINK at 16 kHz mono 16-bit PCM
 * and forwards raw 100 ms PCM chunks to the app process via AIDL for local
 * ONNX Runtime inference.
 */
class VoiceCaptureUserService : IVoiceCaptureService.Stub {

    companion object {
        private const val TAG = "VoiceCaptureUserService"
        private const val SAMPLE_RATE = 16000
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        // 100 ms per chunk: 16000 samples/sec * 0.1s * 2 bytes/sample = 3200 bytes
        private const val CHUNK_SIZE_BYTES = 3200
    }

    private var context: Context? = null

    @Volatile
    private var callback: IStreamCallback? = null

    private val isCapturingFlag = AtomicBoolean(false)
    private val stateLock = Any()

    @Volatile
    private var activeAudioRecord: AudioRecord? = null

    @Volatile
    private var captureThread: Thread? = null

    constructor() : super()

    constructor(context: Context) : super() {
        this.context = context
    }

    override fun registerCallback(callback: IStreamCallback?) {
        this.callback = callback
    }

    override fun unregisterCallback() {
        this.callback = null
    }

    override fun isCapturing(): Boolean = isCapturingFlag.get()

    override fun getProcessUid(): Int = Process.myUid()

    override fun startCapture() {
        synchronized(stateLock) {
            if (isCapturingFlag.get()) {
                Log.w(TAG, "Capture already active; restarting.")
                stopInternalLocked(notifyStopped = false)
            }

            isCapturingFlag.set(true)
            notifyStatus("CONNECTING", "Opening VOICE_DOWNLINK capture...")
            startAudioCapture()
        }
    }

    private fun startAudioCapture() {
        val thread = Thread({
            var recorder: AudioRecord? = null
            try {
                val minBufSize = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    CHANNEL_CONFIG,
                    AUDIO_FORMAT
                )
                if (minBufSize <= 0) {
                    throw IllegalStateException(
                        "AudioRecord.getMinBufferSize failed (code=$minBufSize) for 16kHz mono PCM16."
                    )
                }

                val bufferSize = maxOf(minBufSize * 2, CHUNK_SIZE_BYTES * 2)
                recorder = createAudioRecord(bufferSize)

                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException(
                        "AudioRecord failed to initialize for VOICE_DOWNLINK (UID=${Process.myUid()}). " +
                            "Ensure an active call is running and this device allows VOICE_DOWNLINK capture via Shizuku."
                    )
                }

                synchronized(stateLock) {
                    if (!isCapturingFlag.get()) {
                        recorder.release()
                        return@Thread
                    }
                    activeAudioRecord = recorder
                }

                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException(
                        "AudioRecord did not enter RECORDSTATE_RECORDING for VOICE_DOWNLINK."
                    )
                }

                notifyStatus("STREAMING", "Capturing VOICE_DOWNLINK on-device (16 kHz PCM)")

                val pcmBuffer = ByteArray(CHUNK_SIZE_BYTES)
                while (isCapturingFlag.get()) {
                    val bytesRead = recorder.read(pcmBuffer, 0, pcmBuffer.size)
                    if (bytesRead > 0) {
                        val cb = callback ?: break
                        val chunk = if (bytesRead == pcmBuffer.size) {
                            pcmBuffer.copyOf()
                        } else {
                            pcmBuffer.copyOf(bytesRead)
                        }
                        try {
                            cb.onPcmChunk(chunk)
                        } catch (e: RemoteException) {
                            Log.w(TAG, "Callback dead during onPcmChunk", e)
                            callback = null
                            break
                        }
                    } else if (bytesRead < 0) {
                        throw IllegalStateException("AudioRecord.read returned error code $bytesRead")
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Audio capture error", e)
                synchronized(stateLock) {
                    val msg = e.message ?: e.javaClass.simpleName
                    stopInternalLocked(notifyStopped = false)
                    notifyError(msg)
                    notifyStatus("ERROR", msg)
                }
            } finally {
                try {
                    if (recorder != null) {
                        if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            recorder.stop()
                        }
                        recorder.release()
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "Error releasing AudioRecord", e)
                }
                synchronized(stateLock) {
                    if (activeAudioRecord === recorder) {
                        activeAudioRecord = null
                    }
                }
            }
        }, "DeepfakeVoiceCapture")

        synchronized(stateLock) {
            captureThread = thread
        }
        thread.start()
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(bufferSize: Int): AudioRecord {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val baseContext = resolveBaseContext()
            val shellContext = buildPrivilegedContext(baseContext)
            Log.i(
                TAG,
                "Creating AudioRecord (API ${Build.VERSION.SDK_INT}, uid=${Process.myUid()}, " +
                    "pkg=${shellContext?.packageName}, attrPkg=${shellContext?.attributionSource?.packageName})"
            )
            val builder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(CHANNEL_CONFIG)
                        .setEncoding(AUDIO_FORMAT)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)

            if (shellContext != null) {
                builder.setContext(shellContext)
            }
            return builder.build()
        }

        return AudioRecord(
            MediaRecorder.AudioSource.VOICE_DOWNLINK,
            SAMPLE_RATE,
            CHANNEL_CONFIG,
            AUDIO_FORMAT,
            bufferSize
        )
    }

    private fun resolveBaseContext(): Context? {
        context?.let { return it }
        return try {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val currentThread = activityThreadClass.getMethod("currentActivityThread").invoke(null)
                ?: activityThreadClass.getMethod("systemMain").invoke(null)
            activityThreadClass.getMethod("getSystemContext").invoke(currentThread) as? Context
        } catch (e: Throwable) {
            Log.w(TAG, "Unable to resolve fallback base context", e)
            null
        }
    }

    private fun buildPrivilegedContext(base: Context?): Context? {
        val uid = Process.myUid()
        val targetPackage = when (uid) {
            Process.SHELL_UID -> "com.android.shell"
            Process.ROOT_UID -> "android"
            else -> return base
        }
        if (base == null) return null

        val pkgContext = try {
            base.createPackageContext(targetPackage, Context.CONTEXT_IGNORE_SECURITY)
        } catch (e: Throwable) {
            Log.w(TAG, "createPackageContext($targetPackage) failed: ${e.message}")
            base
        }

        return object : ContextWrapper(pkgContext) {
            override fun getPackageName(): String = targetPackage

            override fun getOpPackageName(): String = targetPackage

            override fun getAttributionSource(): AttributionSource {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val existing = super.getAttributionSource()
                    if (existing.uid == uid && existing.packageName == targetPackage) {
                        return existing
                    }
                    return AttributionSource.Builder(uid)
                        .setPackageName(targetPackage)
                        .build()
                }
                return super.getAttributionSource()
            }
        }
    }

    override fun stopCapture() {
        synchronized(stateLock) {
            stopInternalLocked(notifyStopped = true, stopMessage = "Detection stopped")
        }
    }

    private fun stopInternalLocked(notifyStopped: Boolean, stopMessage: String = "Stopped") {
        val wasActive = isCapturingFlag.getAndSet(false)

        val recorder = activeAudioRecord
        activeAudioRecord = null
        if (recorder != null) {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Failed stopping AudioRecord", e)
            }
        }

        captureThread = null

        if (notifyStopped && wasActive) {
            notifyStatus("STOPPED", stopMessage)
        }
    }

    override fun destroy() {
        Log.i(TAG, "Destroying VoiceCaptureUserService")
        synchronized(stateLock) {
            stopInternalLocked(notifyStopped = false)
        }
        callback = null
        exitProcess(0)
    }

    private fun notifyStatus(status: String, message: String) {
        try {
            callback?.onStatusChanged(status, message)
        } catch (e: RemoteException) {
            Log.w(TAG, "Callback dead during onStatusChanged", e)
            callback = null
        }
    }

    private fun notifyError(error: String) {
        try {
            callback?.onError(error)
        } catch (e: RemoteException) {
            Log.w(TAG, "Callback dead during onError", e)
            callback = null
        }
    }
}
