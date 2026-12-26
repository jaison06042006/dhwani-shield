package com.deepfake.detector

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import org.json.JSONObject
import rikka.shizuku.Shizuku

/**
 * Foreground service that stays alive during phone calls so detection runs
 * automatically when a call starts (CALL_STATE_OFFHOOK), posts a live heads-up
 * notification when DEEPFAKE is detected, and stops cleanly on CALL_STATE_IDLE.
 */
class CallMonitorService : Service() {

    interface UiListener {
        fun onModelStateChanged(state: Map<String, Any?>)
        fun onServiceConnectionChanged(bound: Boolean, serviceUid: Int?, message: String)
        fun onStreamStatus(status: String, message: String)
        fun onPrediction(json: String)
        fun onAutoMonitorChanged(enabled: Boolean, callState: String)
        fun onError(message: String)
    }

    companion object {
        private const val TAG = "CallMonitorService"
        private const val STATUS_CHANNEL_ID = "call_monitor_status"
        private const val ALERT_CHANNEL_ID = "deepfake_alerts"
        private const val STATUS_NOTIFICATION_ID = 4101
        private const val ALERT_NOTIFICATION_ID = 4102
        private const val USER_SERVICE_VERSION = 3
        private const val USER_SERVICE_TAG = "VoiceCaptureUserService"
        private const val ALERT_COOLDOWN_MS = 10_000L

        const val ACTION_ENABLE_AUTO = "com.deepfake.detector.ACTION_ENABLE_AUTO"
        const val ACTION_DISABLE_AUTO = "com.deepfake.detector.ACTION_DISABLE_AUTO"
        const val ACTION_START_MANUAL = "com.deepfake.detector.ACTION_START_MANUAL"
        const val ACTION_STOP_CAPTURE = "com.deepfake.detector.ACTION_STOP_CAPTURE"

        @Volatile
        var instance: CallMonitorService? = null
            private set

        @Volatile
        var uiListener: UiListener? = null

        @Volatile
        var sharedDetector: OnDeviceDetector? = null

        @Volatile
        var isAutoMonitorEnabled: Boolean = false
            private set

        @Volatile
        var currentCallState: String = "IDLE"
            private set

        @Volatile
        var currentStreamStatus: String = "IDLE"
            private set

        @Volatile
        var serviceUid: Int? = null
            private set

        @Volatile
        var isServiceBound: Boolean = false
            private set

        fun ensureDetector(context: Context): OnDeviceDetector {
            sharedDetector?.let { return it }
            synchronized(this) {
                sharedDetector?.let { return it }
                val appContext = context.applicationContext
                val det = OnDeviceDetector(
                    context = appContext,
                    onPrediction = { json ->
                        instance?.handlePrediction(json)
                        uiListener?.onPrediction(json)
                    },
                    onModelStateChanged = { state ->
                        uiListener?.onModelStateChanged(state)
                    },
                    onError = { msg ->
                        uiListener?.onError(msg)
                    }
                )
                sharedDetector = det
                return det
            }
        }
    }

    private lateinit var notificationManager: NotificationManager
    private lateinit var telephonyManager: TelephonyManager
    private lateinit var detector: OnDeviceDetector

    private var userService: IVoiceCaptureService? = null
    private var isBinding = false
    private var pendingStartCapture = false
    private var telephonyRegistered = false
    private var lastVerdict = "IDLE"
    private var lastAlertTimeMs = 0L

    private var telephonyCallback: Any? = null

    @Suppress("DEPRECATION")
    private var legacyPhoneStateListener: PhoneStateListener? = null

    private val streamCallback = object : IStreamCallback.Stub() {
        override fun onStatusChanged(status: String?, message: String?) {
            val safeStatus = status ?: "IDLE"
            val safeMessage = message ?: ""
            currentStreamStatus = safeStatus
            updateStatusNotification(
                when (safeStatus) {
                    "STREAMING" -> "Analyzing live call audio..."
                    "CONNECTING" -> "Connecting to Shizuku capture..."
                    "ERROR" -> "Capture error: $safeMessage"
                    else -> if (isAutoMonitorEnabled) "Auto-monitor active • waiting for call" else "Ready"
                }
            )
            uiListener?.onStreamStatus(safeStatus, safeMessage)
        }

        override fun onPcmChunk(pcmBytes: ByteArray?) {
            val bytes = pcmBytes ?: return
            detector.feedPcm16(bytes)
        }

        override fun onError(error: String?) {
            val msg = error ?: "Unknown service error"
            uiListener?.onError(msg)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            isBinding = false
            if (binder == null || !binder.pingBinder()) {
                pendingStartCapture = false
                isServiceBound = false
                serviceUid = null
                uiListener?.onServiceConnectionChanged(false, null, "Invalid UserService binder")
                emitStatus("ERROR", "Failed to connect to Shizuku UserService")
                return
            }

            val service = IVoiceCaptureService.Stub.asInterface(binder)
            userService = service
            try {
                service.registerCallback(streamCallback)
                serviceUid = service.processUid
                isServiceBound = true
                Log.i(TAG, "UserService bound (UID=$serviceUid)")
                uiListener?.onServiceConnectionChanged(true, serviceUid, "Bound (UID $serviceUid)")

                if (pendingStartCapture) {
                    pendingStartCapture = false
                    detector.resetBuffer()
                    lastVerdict = "REAL"
                    service.startCapture()
                }
            } catch (e: RemoteException) {
                Log.e(TAG, "Failed initializing UserService", e)
                userService = null
                isServiceBound = false
                serviceUid = null
                pendingStartCapture = false
                uiListener?.onServiceConnectionChanged(false, null, "IPC error: ${e.message}")
                emitStatus("ERROR", "IPC error: ${e.message}")
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "UserService disconnected")
            userService = null
            isServiceBound = false
            serviceUid = null
            isBinding = false
            pendingStartCapture = false
            detector.resetBuffer()
            if (currentStreamStatus == "STREAMING" || currentStreamStatus == "CONNECTING") {
                emitStatus("STOPPED", "Shizuku UserService disconnected")
            }
            uiListener?.onServiceConnectionChanged(false, null, "Disconnected")
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        detector = ensureDetector(this)
        createNotificationChannels()
        detector.loadModelAsync()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundSafely(
            if (isAutoMonitorEnabled) "Auto-monitor active • waiting for call" else "Deepfake Call Detector running"
        )

        when (intent?.action) {
            ACTION_ENABLE_AUTO -> {
                isAutoMonitorEnabled = true
                registerTelephonyListener()
                updateStatusNotification("Auto-monitor active • waiting for call")
                uiListener?.onAutoMonitorChanged(true, currentCallState)
                // If a call is already active right now, start capturing immediately!
                if (currentCallState == "OFFHOOK") {
                    startCaptureInternal(fromAuto = true)
                }
            }

            ACTION_DISABLE_AUTO -> {
                isAutoMonitorEnabled = false
                unregisterTelephonyListener()
                uiListener?.onAutoMonitorChanged(false, currentCallState)
                stopCaptureInternal()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START_MANUAL -> {
                startCaptureInternal(fromAuto = false)
            }

            ACTION_STOP_CAPTURE -> {
                stopCaptureInternal()
                if (!isAutoMonitorEnabled) {
                    stopForegroundCompat()
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        }

        return START_STICKY
    }

    private fun startForegroundSafely(text: String) {
        val notification = buildStatusNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                STATUS_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(STATUS_NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun createNotificationChannels() {
        val statusChannel = NotificationChannel(
            STATUS_CHANNEL_ID,
            "Live Call Monitor Status",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows when automatic live call deepfake monitoring is active."
            setShowBadge(false)
        }

        val alertChannel = NotificationChannel(
            ALERT_CHANNEL_ID,
            "Deepfake Voice Alerts",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Immediate heads-up alerts when a synthetic voice is detected on a call."
            enableVibration(true)
        }

        notificationManager.createNotificationChannel(statusChannel)
        notificationManager.createNotificationChannel(alertChannel)
    }

    private fun buildStatusNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingOpen = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, CallMonitorService::class.java).apply {
            action = if (isAutoMonitorEnabled) ACTION_DISABLE_AUTO else ACTION_STOP_CAPTURE
        }
        val pendingStop = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return Notification.Builder(this, STATUS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Deepfake Call Detector")
            .setContentText(text)
            .setContentIntent(pendingOpen)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    null,
                    if (isAutoMonitorEnabled) "Disable Auto" else "Stop",
                    pendingStop
                ).build()
            )
            .build()
    }

    private fun updateStatusNotification(text: String) {
        try {
            notificationManager.notify(STATUS_NOTIFICATION_ID, buildStatusNotification(text))
        } catch (_: Throwable) {
        }
    }

    private fun handlePrediction(json: String) {
        try {
            val obj = JSONObject(json)
            val label = obj.optString("label", "")
            val score = obj.optDouble("score", 0.0)
            val pct = (score * 100.0).toInt().coerceIn(0, 100)

            if (currentStreamStatus == "STREAMING") {
                updateStatusNotification(
                    when (label) {
                        "DEEPFAKE" -> "ALERT: DEEPFAKE detected ($pct%)"
                        "REAL" -> "Live call looks REAL ($pct% fake prob)"
                        else -> "Analyzing live call (silence)..."
                    }
                )
            }

            if (label == "DEEPFAKE") {
                val now = SystemClock.elapsedRealtime()
                val transitioned = lastVerdict != "DEEPFAKE"
                if (transitioned || now - lastAlertTimeMs >= ALERT_COOLDOWN_MS) {
                    lastAlertTimeMs = now
                    postDeepfakeAlert(pct)
                }
            }
            lastVerdict = label
        } catch (_: Throwable) {
        }
    }

    private fun postDeepfakeAlert(percent: Int) {
        try {
            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingOpen = PendingIntent.getActivity(
                this,
                2,
                openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            val alert = Notification.Builder(this, ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("DEEPFAKE VOICE DETECTED")
                .setContentText("Caller voice looks synthetic ($percent% fake probability)")
                .setCategory(Notification.CATEGORY_CALL)
                .setContentIntent(pendingOpen)
                .setAutoCancel(true)
                .build()

            notificationManager.notify(ALERT_NOTIFICATION_ID, alert)
        } catch (e: Throwable) {
            Log.w(TAG, "Failed posting deepfake alert notification", e)
        }
    }

    private fun registerTelephonyListener() {
        if (telephonyRegistered) return
        if (checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            uiListener?.onError("READ_PHONE_STATE permission is required for automatic live call detection.")
            return
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        handleCallState(state)
                    }
                }
                telephonyManager.registerTelephonyCallback(mainExecutor, cb)
                telephonyCallback = cb
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        handleCallState(state)
                    }
                }
                @Suppress("DEPRECATION")
                telephonyManager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                legacyPhoneStateListener = listener
            }
            telephonyRegistered = true
            // Read current call state immediately
            @Suppress("DEPRECATION")
            val initialState = try {
                telephonyManager.callState
            } catch (_: SecurityException) {
                TelephonyManager.CALL_STATE_IDLE
            }
            handleCallState(initialState)
            Log.i(TAG, "Telephony listener registered (initial=$currentCallState)")
        } catch (e: Throwable) {
            Log.e(TAG, "Failed registering telephony listener", e)
            uiListener?.onError("Failed to watch call state: ${e.message}")
        }
    }

    private fun unregisterTelephonyListener() {
        if (!telephonyRegistered) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = telephonyCallback as? TelephonyCallback
                if (cb != null) telephonyManager.unregisterTelephonyCallback(cb)
                telephonyCallback = null
            } else {
                @Suppress("DEPRECATION")
                val listener = legacyPhoneStateListener
                if (listener != null) telephonyManager.listen(listener, PhoneStateListener.LISTEN_NONE)
                legacyPhoneStateListener = null
            }
        } catch (_: Throwable) {
        }
        telephonyRegistered = false
    }

    private fun handleCallState(state: Int) {
        val label = when (state) {
            TelephonyManager.CALL_STATE_RINGING -> "RINGING"
            TelephonyManager.CALL_STATE_OFFHOOK -> "OFFHOOK"
            else -> "IDLE"
        }
        val prev = currentCallState
        currentCallState = label
        Log.i(TAG, "Call state changed: $prev -> $label (auto=$isAutoMonitorEnabled)")
        uiListener?.onAutoMonitorChanged(isAutoMonitorEnabled, currentCallState)

        if (!isAutoMonitorEnabled) return

        when (state) {
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                if (currentStreamStatus != "STREAMING" && currentStreamStatus != "CONNECTING") {
                    Log.i(TAG, "Call active -> auto-starting on-device detection")
                    startCaptureInternal(fromAuto = true)
                }
            }

            TelephonyManager.CALL_STATE_IDLE -> {
                if (currentStreamStatus == "STREAMING" || currentStreamStatus == "CONNECTING") {
                    Log.i(TAG, "Call ended -> auto-stopping detection")
                    stopCaptureInternal()
                    updateStatusNotification("Auto-monitor active • waiting for call")
                }
            }

            TelephonyManager.CALL_STATE_RINGING -> {
                updateStatusNotification("Incoming call • ready to analyze...")
            }
        }
    }

    private fun isShizukuReady(): Boolean {
        return try {
            Shizuku.pingBinder() &&
                !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    private fun startCaptureInternal(fromAuto: Boolean) {
        if (!isShizukuReady()) {
            val msg = "Shizuku is not running or permission not granted."
            if (!fromAuto) uiListener?.onError(msg)
            updateStatusNotification(msg)
            emitStatus("ERROR", msg)
            return
        }

        if (!detector.isModelLoaded()) {
            detector.loadModelAsync()
            val msg = "On-device Dhwani model is still loading..."
            if (!fromAuto) uiListener?.onError(msg)
            updateStatusNotification(msg)
            emitStatus("ERROR", msg)
            return
        }

        detector.resetBuffer()
        lastVerdict = "REAL"

        val service = userService
        if (service != null && service.asBinder().pingBinder()) {
            try {
                service.registerCallback(streamCallback)
                service.startCapture()
                return
            } catch (e: RemoteException) {
                Log.w(TAG, "Existing UserService dead; rebinding", e)
                userService = null
                isServiceBound = false
                serviceUid = null
            }
        }

        pendingStartCapture = true
        emitStatus("CONNECTING", "Binding Shizuku UserService...")
        bindUserService()
    }

    private fun stopCaptureInternal() {
        pendingStartCapture = false
        detector.resetBuffer()
        lastVerdict = "IDLE"
        notificationManager.cancel(ALERT_NOTIFICATION_ID)

        val service = userService
        if (service != null && service.asBinder().pingBinder()) {
            try {
                service.stopCapture()
            } catch (_: RemoteException) {
                emitStatus("STOPPED", "Stopped")
            }
        } else {
            emitStatus("STOPPED", if (isAutoMonitorEnabled) "Waiting for next call" else "Stopped")
        }
    }

    private fun buildUserServiceArgs(): Shizuku.UserServiceArgs {
        val isDebuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return Shizuku.UserServiceArgs(
            ComponentName(packageName, VoiceCaptureUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("voice_capture")
            .debuggable(isDebuggable)
            .version(USER_SERVICE_VERSION)
            .tag(USER_SERVICE_TAG)
    }

    private fun bindUserService() {
        if (isBinding) return
        val existing = userService
        if (existing != null && existing.asBinder().pingBinder()) return

        isBinding = true
        try {
            Shizuku.bindUserService(buildUserServiceArgs(), serviceConnection)
        } catch (e: Throwable) {
            isBinding = false
            pendingStartCapture = false
            Log.e(TAG, "Failed to bind UserService", e)
            uiListener?.onError("Failed to bind Shizuku UserService: ${e.message}")
            emitStatus("ERROR", "Failed to bind UserService")
        }
    }

    private fun unbindUserService(destroy: Boolean) {
        val service = userService
        if (service != null) {
            try {
                service.stopCapture()
                service.unregisterCallback()
            } catch (_: RemoteException) {
            }
        }
        userService = null
        isServiceBound = false
        serviceUid = null
        isBinding = false
        try {
            Shizuku.unbindUserService(buildUserServiceArgs(), serviceConnection, destroy)
        } catch (_: Throwable) {
        }
        uiListener?.onServiceConnectionChanged(false, null, "Unbound")
    }

    private fun emitStatus(status: String, message: String) {
        currentStreamStatus = status
        uiListener?.onStreamStatus(status, message)
    }

    override fun onDestroy() {
        unregisterTelephonyListener()
        if (userService != null || isBinding) {
            unbindUserService(destroy = true)
        }
        isAutoMonitorEnabled = false
        currentCallState = "IDLE"
        instance = null
        super.onDestroy()
    }
}
