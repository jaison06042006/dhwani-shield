package com.deepfake.detector

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileWriter
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Fully offline on-device dual-model deepfake audio detection engine:
 *   1. Dhwani INT8 (Wav2Vec2 XLS-R 300M + AASIST) — Indic/Malayalam/English, output [real, fake]
 *   2. MelodyMachine V2 INT8 (Wav2Vec2-Base)      — modern TTS/voice-clone specialist, output [fake, real]
 *
 * Combining both eliminates Dhwani's blind spot on newer neural TTS / voice-cloned shorts
 * while keeping low false positives on real Malayalam and Manglish speech.
 */
class OnDeviceDetector(
    private val context: Context,
    private val onPrediction: (String) -> Unit,
    private val onModelStateChanged: (Map<String, Any?>) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "OnDeviceDetector"
        const val DHWANI_MODEL_FILE = "dhwani_int8.onnx"
        const val MELODY_MODEL_FILE = "melodymachine_int8.onnx"

        private const val SAMPLE_RATE = 16000
        private const val WINDOW_SAMPLES = 48000 // 3.0s @ 16 kHz
        private const val HOP_SAMPLES = 16000    // 1.0s @ 16 kHz
        private const val FRAME_SAMPLES = 320    // 20ms @ 16 kHz

        private const val RMS_SILENCE_THRESHOLD = 0.008
        private const val MIN_SPEECH_RATIO = 0.20
        private const val NOISE_FLOOR_MULTIPLIER = 2.2

        private const val PREFS_NAME = "dhwani_prefs"
        private const val KEY_THRESHOLD = "fake_threshold_v2"
        private const val DHWANI_WEIGHT = 0.80
        private const val MELODY_WEIGHT = 0.20
        private const val EMA_ALPHA = 0.55
        private const val DEFAULT_FAKE_THRESHOLD = 0.60
        private const val INSTANT_FAKE_THRESHOLD = 0.95
        private const val HYSTERESIS_MARGIN = 0.15
        private const val REQUIRED_FAKE_STREAK = 2
        private const val REQUIRED_REAL_STREAK = 2
    }

    private val inferenceExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "DhwaniEnsembleOrt").apply { priority = Thread.NORM_PRIORITY }
    }

    private var ortEnv: OrtEnvironment? = null
    private var dhwaniSession: OrtSession? = null
    private var dhwaniInputName: String = "input"
    private var melodySession: OrtSession? = null
    private var melodyInputName: String = "input_values"

    @Volatile
    private var isLoading = false

    @Volatile
    private var isLoaded = false

    @Volatile
    private var lastError: String? = null

    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    @Volatile
    private var fakeThreshold: Double = DEFAULT_FAKE_THRESHOLD

    private val isInferencing = AtomicBoolean(false)
    private val bufferLock = Any()

    // Circular buffer holding the latest 48000 float32 samples in [-1.0, 1.0]
    private val ringBuffer = FloatArray(WINDOW_SAMPLES)
    private var writePos = 0
    private var filledCount = 0
    private var samplesSinceLast = 0

    // Precomputed biquad bandpass coefficients for 300-3400 Hz speech band at 16 kHz
    private val bandB0: Double
    private val bandB1: Double
    private val bandB2: Double
    private val bandA1: Double
    private val bandA2: Double

    // EMA & hysteresis state (accessed only on inferenceExecutor)
    private var emaScore = 0.0
    private var firstPass = true
    private var currentVerdict = "REAL"
    private var fakeStreak = 0
    private var realStreak = 0

    private val logFile: File? by lazy {
        try {
            val dir = context.getExternalFilesDir("logs") ?: File(context.filesDir, "logs")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "predictions_v2.csv")
            if (!file.exists()) {
                file.writeText("timestamp_ms,label,smoothed,combined,dhwani,melody,rms,speech_ratio,streak,threshold,latency_ms\n")
            }
            file
        } catch (e: Throwable) {
            Log.w(TAG, "Unable to create calibration log file", e)
            null
        }
    }

    init {
        val fLow = 300.0
        val fHigh = 3400.0
        val f0 = sqrt(fLow * fHigh)
        val q = f0 / (fHigh - fLow)
        val w0 = 2.0 * PI * f0 / SAMPLE_RATE
        val alpha = sin(w0) / (2.0 * q)
        val a0 = 1.0 + alpha
        bandB0 = alpha / a0
        bandB1 = 0.0
        bandB2 = -alpha / a0
        bandA1 = (-2.0 * cos(w0)) / a0
        bandA2 = (1.0 - alpha) / a0
        fakeThreshold = prefs.getFloat(KEY_THRESHOLD, DEFAULT_FAKE_THRESHOLD.toFloat())
            .toDouble()
            .coerceIn(0.30, 0.90)
    }

    private fun getBundledAssetLength(filename: String): Long? {
        return try {
            context.assets.openFd(filename).use { it.length }
        } catch (_: Throwable) {
            null
        }
    }

    fun findModelFile(filename: String): File? {
        val expectedAssetLen = getBundledAssetLength(filename)
        val candidates = listOfNotNull(
            File(context.filesDir, "models/$filename"),
            context.getExternalFilesDir("models")?.let { File(it, filename) }
        )
        return candidates.firstOrNull { file ->
            file.exists() && file.isFile &&
                (if (expectedAssetLen != null) file.length() == expectedAssetLen else file.length() > 1_000_000L)
        }
    }

    private fun ensureExtractedModel(filename: String): File? {
        findModelFile(filename)?.let { return it }
        val expectedLen = getBundledAssetLength(filename) ?: return null

        val dir = File(context.filesDir, "models")
        if (!dir.exists()) dir.mkdirs()
        val target = File(dir, filename)
        val tmp = File(dir, "$filename.tmp")
        if (tmp.exists()) tmp.delete()

        val t0 = SystemClock.elapsedRealtime()
        Log.i(TAG, "Extracting bundled $filename (${expectedLen / (1024 * 1024)} MB)")
        context.assets.open(filename).use { input ->
            tmp.outputStream().use { output ->
                val buffer = ByteArray(1024 * 1024)
                var copied = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    copied += read
                }
                output.flush()
                if (copied != expectedLen) {
                    tmp.delete()
                    throw IllegalStateException("Incomplete extraction for $filename: $copied / $expectedLen")
                }
            }
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            throw IllegalStateException("Failed moving extracted model into ${target.absolutePath}")
        }
        Log.i(TAG, "Extracted $filename in ${SystemClock.elapsedRealtime() - t0}ms")
        return target
    }

    fun getPreferredExternalModelPath(): String {
        val dir = context.getExternalFilesDir("models") ?: File(context.filesDir, "models")
        return File(dir, DHWANI_MODEL_FILE).absolutePath
    }

    fun setThreshold(threshold: Double) {
        val clamped = threshold.coerceIn(0.30, 0.90)
        fakeThreshold = clamped
        prefs.edit().putFloat(KEY_THRESHOLD, clamped.toFloat()).apply()
        Log.i(TAG, "Updated FAKE_THRESHOLD=${"%.2f".format(fakeThreshold)}")
    }

    fun getThreshold(): Double = fakeThreshold

    fun isModelLoaded(): Boolean = isLoaded

    fun getStatusMap(): Map<String, Any?> {
        val dhwaniFile = findModelFile(DHWANI_MODEL_FILE)
        val melodyFile = findModelFile(MELODY_MODEL_FILE)
        val dhwaniLen = dhwaniFile?.length() ?: getBundledAssetLength(DHWANI_MODEL_FILE) ?: 0L
        val melodyLen = melodyFile?.length() ?: getBundledAssetLength(MELODY_MODEL_FILE) ?: 0L
        val totalMb = (dhwaniLen + melodyLen) / (1024.0 * 1024.0)
        val ensembleReady = (melodySession != null)

        return mapOf(
            "loaded" to isLoaded,
            "loading" to isLoading,
            "exists" to (dhwaniLen > 0L),
            "path" to (dhwaniFile?.absolutePath ?: getPreferredExternalModelPath()),
            "sizeMb" to totalMb,
            "ensemble" to ensembleReady,
            "error" to lastError,
            "threshold" to fakeThreshold,
            "logPath" to (logFile?.absolutePath ?: "")
        )
    }

    fun loadModelAsync() {
        if (isLoading || isLoaded) {
            onModelStateChanged(getStatusMap())
            return
        }

        val dhwaniAvailable = findModelFile(DHWANI_MODEL_FILE) != null ||
            getBundledAssetLength(DHWANI_MODEL_FILE) != null
        if (!dhwaniAvailable) {
            lastError = "Model not found at ${getPreferredExternalModelPath()}"
            onModelStateChanged(getStatusMap())
            return
        }

        isLoading = true
        lastError = null
        onModelStateChanged(getStatusMap())

        inferenceExecutor.execute {
            try {
                val t0 = SystemClock.elapsedRealtime()
                val env = OrtEnvironment.getEnvironment()
                val cores = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
                val options = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(cores)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                }

                // 1) Dhwani INT8 (Malayalam/Indic/English, output [real, fake])
                val dhwaniFile = ensureExtractedModel(DHWANI_MODEL_FILE)
                    ?: throw IllegalStateException("Missing $DHWANI_MODEL_FILE")
                val dSession = env.createSession(dhwaniFile.absolutePath, options)
                dhwaniInputName = dSession.inputNames.firstOrNull() ?: "input"
                dhwaniSession = dSession

                // 2) MelodyMachine V2 INT8 (modern AI TTS specialist, output [fake, real])
                val melodyFile = try {
                    ensureExtractedModel(MELODY_MODEL_FILE)
                } catch (e: Throwable) {
                    Log.w(TAG, "Optional MelodyMachine model extraction failed", e)
                    null
                }
                if (melodyFile != null) {
                    try {
                        val mSession = env.createSession(melodyFile.absolutePath, options)
                        melodyInputName = mSession.inputNames.firstOrNull() ?: "input_values"
                        melodySession = mSession
                    } catch (e: Throwable) {
                        Log.w(TAG, "Optional MelodyMachine session failed; continuing with Dhwani only", e)
                    }
                }

                options.close()
                ortEnv = env
                isLoaded = true
                lastError = null

                val elapsed = SystemClock.elapsedRealtime() - t0
                Log.i(
                    TAG,
                    "Models loaded in ${elapsed}ms | dhwani=true ($dhwaniInputName) | " +
                        "melody=${melodySession != null} ($melodyInputName)"
                )
            } catch (e: Throwable) {
                Log.e(TAG, "Failed loading ONNX models", e)
                isLoaded = false
                lastError = e.message ?: e.javaClass.simpleName
                onError("Failed to load ONNX models: $lastError")
            } finally {
                isLoading = false
                onModelStateChanged(getStatusMap())
            }
        }
    }

    fun resetBuffer() {
        synchronized(bufferLock) {
            ringBuffer.fill(0f)
            writePos = 0
            filledCount = 0
            samplesSinceLast = 0
        }
        inferenceExecutor.execute {
            emaScore = 0.0
            firstPass = true
            currentVerdict = "REAL"
            fakeStreak = 0
            realStreak = 0
        }
    }

    fun feedPcm16(pcmBytes: ByteArray) {
        if (!isLoaded || pcmBytes.size < 2) return

        var snapshot: FloatArray? = null

        synchronized(bufferLock) {
            var i = 0
            while (i + 1 < pcmBytes.size) {
                val lo = pcmBytes[i].toInt() and 0xFF
                val hi = pcmBytes[i + 1].toInt()
                val sampleI16 = ((hi shl 8) or lo).toShort()
                ringBuffer[writePos] = sampleI16 / 32768.0f
                writePos = (writePos + 1) % WINDOW_SAMPLES
                if (filledCount < WINDOW_SAMPLES) filledCount++
                samplesSinceLast++
                i += 2
            }

            if (filledCount >= WINDOW_SAMPLES && samplesSinceLast >= HOP_SAMPLES) {
                samplesSinceLast = 0
                if (!isInferencing.get()) {
                    snapshot = FloatArray(WINDOW_SAMPLES)
                    val firstLen = WINDOW_SAMPLES - writePos
                    System.arraycopy(ringBuffer, writePos, snapshot, 0, firstLen)
                    if (writePos > 0) {
                        System.arraycopy(ringBuffer, 0, snapshot, firstLen, writePos)
                    }
                }
            }
        }

        val window = snapshot ?: return
        if (!isInferencing.compareAndSet(false, true)) return

        inferenceExecutor.execute {
            try {
                runWindowInference(window)
            } catch (e: Throwable) {
                Log.e(TAG, "Inference failed", e)
                onError("Inference error: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                isInferencing.set(false)
            }
        }
    }

    private fun computeSpeechMetrics(window: FloatArray): Pair<Double, Double> {
        val frameCount = window.size / FRAME_SAMPLES
        val frameRms = DoubleArray(frameCount)

        var totalSq = 0.0
        var x1 = 0.0
        var x2 = 0.0
        var y1 = 0.0
        var y2 = 0.0

        for (f in 0 until frameCount) {
            val base = f * FRAME_SAMPLES
            var bandSq = 0.0
            for (j in 0 until FRAME_SAMPLES) {
                val x = window[base + j].toDouble()
                totalSq += x * x
                val y = bandB0 * x + bandB1 * x1 + bandB2 * x2 - bandA1 * y1 - bandA2 * y2
                x2 = x1
                x1 = x
                y2 = y1
                y1 = y
                bandSq += y * y
            }
            frameRms[f] = sqrt(bandSq / FRAME_SAMPLES)
        }

        val overallRms = sqrt(totalSq / window.size)

        val sorted = frameRms.copyOf()
        sorted.sort()
        val noiseFloor = sorted[(frameCount * 0.20).toInt().coerceIn(0, frameCount - 1)]
        val activeThreshold = maxOf(RMS_SILENCE_THRESHOLD, noiseFloor * NOISE_FLOOR_MULTIPLIER)

        var activeFrames = 0
        for (e in frameRms) {
            if (e >= activeThreshold) activeFrames++
        }
        return Pair(overallRms, activeFrames.toDouble() / frameCount)
    }

    private fun runWindowInference(window: FloatArray) {
        val (rms, speechRatio) = computeSpeechMetrics(window)

        if (rms < RMS_SILENCE_THRESHOLD || speechRatio < MIN_SPEECH_RATIO) {
            appendCalibrationLog("SILENCE", 0.0, 0.0, 0.0, null, rms, speechRatio, 0, 0L)
            val json = JSONObject()
                .put("label", "SILENCE")
                .put("score", 0.0)
                .put("raw", 0.0)
                .put("dhwani", 0.0)
                .put("melody", JSONObject.NULL)
                .put("rms", roundTo(rms, 4))
                .put("speechRatio", roundTo(speechRatio, 2))
                .put("streak", 0)
                .put("latencyMs", 0)
                .toString()
            onPrediction(json)
            return
        }

        // Zero-mean / unit-variance normalization (identical for both Dhwani & MelodyMachine V2)
        var sum = 0.0
        for (s in window) sum += s
        val mean = sum / window.size
        var varSum = 0.0
        for (s in window) {
            val d = s - mean
            varSum += d * d
        }
        val invStd = (1.0 / sqrt(varSum / window.size + 1e-5)).toFloat()
        val meanF = mean.toFloat()

        val normalized = FloatArray(window.size) { idx ->
            (window[idx] - meanF) * invStd
        }

        val env = ortEnv ?: return
        val dSession = dhwaniSession ?: return
        val mSession = melodySession

        val t0 = SystemClock.elapsedRealtime()
        var dhwaniProb = 0.0
        var melodyProb: Double? = null

        OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(normalized),
            longArrayOf(1L, WINDOW_SAMPLES.toLong())
        ).use { inputTensor ->
            // Dhwani outputs [real_logit, fake_logit] -> fakeIndex = 1
            dSession.run(mapOf(dhwaniInputName to inputTensor)).use { results ->
                dhwaniProb = extractFakeProb(results[0].value, fakeIndex = 1)
            }
            // MelodyMachine V2 outputs [fake_logit, real_logit] -> fakeIndex = 0
            if (mSession != null) {
                mSession.run(mapOf(melodyInputName to inputTensor)).use { results ->
                    melodyProb = extractFakeProb(results[0].value, fakeIndex = 0)
                }
            }
        }
        val latencyMs = SystemClock.elapsedRealtime() - t0

        // Weighted ensemble (Dhwani primary for Malayalam/Manglish, MelodyMachine corroborator)
        // Prevents English-only MelodyMachine false positives from overriding Dhwani on real speech.
        val combinedProb = if (melodyProb != null) {
            (DHWANI_WEIGHT * dhwaniProb + MELODY_WEIGHT * melodyProb!!).coerceIn(0.0, 1.0)
        } else {
            dhwaniProb
        }

        emaScore = if (firstPass) {
            combinedProb
        } else {
            EMA_ALPHA * combinedProb + (1.0 - EMA_ALPHA) * emaScore
        }
        firstPass = false

        val triggerThreshold = fakeThreshold
        val releaseThreshold = (fakeThreshold - HYSTERESIS_MARGIN).coerceAtLeast(0.20)

        if (combinedProb >= INSTANT_FAKE_THRESHOLD) {
            fakeStreak = maxOf(fakeStreak + 1, REQUIRED_FAKE_STREAK)
            realStreak = 0
            currentVerdict = "DEEPFAKE"
        } else if (emaScore >= triggerThreshold) {
            fakeStreak++
            realStreak = 0
            if (fakeStreak >= REQUIRED_FAKE_STREAK) {
                currentVerdict = "DEEPFAKE"
            }
        } else if (emaScore <= releaseThreshold) {
            realStreak++
            fakeStreak = 0
            if (realStreak >= REQUIRED_REAL_STREAK) {
                currentVerdict = "REAL"
            }
        } else {
            fakeStreak = 0
            realStreak = 0
        }

        val melodyStr = melodyProb?.let { "%.3f".format(it) } ?: "n/a"
        Log.i(
            TAG,
            "[$currentVerdict] smoothed=${"%.3f".format(emaScore)} " +
                "(combined=${"%.3f".format(combinedProb)}, dhw=${"%.3f".format(dhwaniProb)}, " +
                "mm=$melodyStr, rms=${"%.4f".format(rms)}, speech=${"%.0f".format(speechRatio * 100)}%, " +
                "thr=${"%.2f".format(triggerThreshold)}, latency=${latencyMs}ms)"
        )

        appendCalibrationLog(
            currentVerdict,
            emaScore,
            combinedProb,
            dhwaniProb,
            melodyProb,
            rms,
            speechRatio,
            fakeStreak,
            latencyMs
        )

        val json = JSONObject()
            .put("label", currentVerdict)
            .put("score", roundTo(emaScore, 3))
            .put("raw", roundTo(combinedProb, 3))
            .put("dhwani", roundTo(dhwaniProb, 3))
            .put("melody", melodyProb?.let { roundTo(it, 3) } ?: JSONObject.NULL)
            .put("rms", roundTo(rms, 4))
            .put("speechRatio", roundTo(speechRatio, 2))
            .put("streak", fakeStreak)
            .put("latencyMs", latencyMs)
            .toString()
        onPrediction(json)
    }

    private fun appendCalibrationLog(
        label: String,
        smoothed: Double,
        combined: Double,
        dhwani: Double,
        melody: Double?,
        rms: Double,
        speechRatio: Double,
        streak: Int,
        latencyMs: Long
    ) {
        val file = logFile ?: return
        try {
            FileWriter(file, true).use { fw ->
                val mmCol = melody?.let { "%.4f".format(it) } ?: ""
                fw.append(
                    "${System.currentTimeMillis()},$label," +
                        "${"%.4f".format(smoothed)},${"%.4f".format(combined)}," +
                        "${"%.4f".format(dhwani)},$mmCol," +
                        "${"%.5f".format(rms)},${"%.3f".format(speechRatio)}," +
                        "$streak,${"%.2f".format(fakeThreshold)},$latencyMs\n"
                )
            }
        } catch (_: Throwable) {
        }
    }

    private fun extractFakeProb(value: Any?, fakeIndex: Int): Double {
        val logits: FloatArray = when (value) {
            is Array<*> -> (value.firstOrNull() as? FloatArray)
                ?: throw IllegalStateException("Unexpected ONNX output inner type: ${value.firstOrNull()?.javaClass}")
            is FloatArray -> value
            else -> throw IllegalStateException("Unexpected ONNX output type: ${value?.javaClass}")
        }

        if (logits.size == 1) {
            val v = logits[0].toDouble()
            return if (v in 0.0..1.0) v else sigmoid(v)
        }

        val maxLogit = maxOf(logits[0].toDouble(), logits[1].toDouble())
        val e0 = exp(logits[0].toDouble() - maxLogit)
        val e1 = exp(logits[1].toDouble() - maxLogit)
        val fakeExp = if (fakeIndex == 0) e0 else e1
        return (fakeExp / (e0 + e1)).coerceIn(0.0, 1.0)
    }

    private fun sigmoid(x: Double): Double = 1.0 / (1.0 + exp(-x.coerceIn(-88.0, 88.0)))

    private fun roundTo(value: Double, decimals: Int): Double {
        var factor = 1.0
        repeat(decimals) { factor *= 10.0 }
        return kotlin.math.round(value * factor) / factor
    }

    fun close() {
        isLoaded = false
        try {
            dhwaniSession?.close()
        } catch (_: Throwable) {
        }
        try {
            melodySession?.close()
        } catch (_: Throwable) {
        }
        dhwaniSession = null
        melodySession = null
        inferenceExecutor.shutdownNow()
    }
}
