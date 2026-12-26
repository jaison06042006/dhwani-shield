package com.deepfake.detector

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import rikka.shizuku.Shizuku

class MainActivity : FlutterActivity() {

    companion object {
        private const val TAG = "DeepfakeMainActivity"
        private const val CHANNEL_NAME = "deepfake/shizuku"
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val SHIZUKU_LEGACY_PACKAGE = "moe.shizuku.manager"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 10042
        private const val RUNTIME_PERMISSIONS_REQUEST_CODE = 10043
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var methodChannel: MethodChannel? = null
    private lateinit var detector: OnDeviceDetector
    private var pendingEnableAuto = false

    private val serviceUiListener = object : CallMonitorService.UiListener {
        override fun onModelStateChanged(state: Map<String, Any?>) {
            mainHandler.post {
                methodChannel?.invokeMethod("onModelStateChanged", state)
            }
        }

        override fun onServiceConnectionChanged(bound: Boolean, serviceUid: Int?, message: String) {
            mainHandler.post {
                methodChannel?.invokeMethod(
                    "onServiceConnectionChanged",
                    mapOf("bound" to bound, "message" to message, "serviceUid" to serviceUid)
                )
            }
        }

        override fun onStreamStatus(status: String, message: String) {
            mainHandler.post {
                methodChannel?.invokeMethod(
                    "onStreamStatus",
                    mapOf("status" to status, "message" to message)
                )
            }
        }

        override fun onPrediction(json: String) {
            mainHandler.post {
                methodChannel?.invokeMethod("onPrediction", json)
            }
        }

        override fun onAutoMonitorChanged(enabled: Boolean, callState: String) {
            mainHandler.post {
                methodChannel?.invokeMethod("onAutoMonitorChanged", buildAutoMonitorMap())
            }
        }

        override fun onError(message: String) {
            mainHandler.post {
                methodChannel?.invokeMethod("onError", mapOf("message" to message))
            }
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Shizuku binder received")
        notifyShizukuState()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.w(TAG, "Shizuku binder died")
        notifyShizukuState()
        serviceUiListener.onServiceConnectionChanged(false, null, "Shizuku service stopped")
        serviceUiListener.onStreamStatus("IDLE", "Shizuku binder died")
    }

    private val requestPermissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                Log.i(TAG, "Shizuku permission result: $grantResult")
                notifyShizukuState()
            }
        }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        detector = CallMonitorService.ensureDetector(applicationContext)
        CallMonitorService.uiListener = serviceUiListener

        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(requestPermissionResultListener)

        val channel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL_NAME)
        methodChannel = channel
        channel.setMethodCallHandler { call, result -> handleMethodCall(call, result) }

        detector.loadModelAsync()
    }

    private fun handleMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "checkShizuku" -> result.success(buildShizukuStateMap())

            "getModelStatus" -> result.success(detector.getStatusMap())

            "loadModel" -> {
                detector.loadModelAsync()
                result.success(detector.getStatusMap())
            }

            "setThreshold" -> {
                val threshold = call.argument<Double>("threshold")
                if (threshold == null) {
                    result.error("INVALID_THRESHOLD", "Missing threshold double.", null)
                    return
                }
                detector.setThreshold(threshold)
                result.success(detector.getThreshold())
            }

            "getAutoMonitorStatus" -> result.success(buildAutoMonitorMap())

            "setAutoMonitor" -> {
                val enabled = call.argument<Boolean>("enabled") ?: false
                if (!enabled) {
                    pendingEnableAuto = false
                    sendServiceAction(CallMonitorService.ACTION_DISABLE_AUTO, foreground = false)
                    result.success(buildAutoMonitorMap())
                    return
                }

                if (!ensureShizukuReady(result)) return
                val missing = getMissingRuntimePermissions()
                if (missing.isNotEmpty()) {
                    pendingEnableAuto = true
                    requestPermissions(missing.toTypedArray(), RUNTIME_PERMISSIONS_REQUEST_CODE)
                    result.success(buildAutoMonitorMap())
                    return
                }

                sendServiceAction(CallMonitorService.ACTION_ENABLE_AUTO, foreground = true)
                result.success(buildAutoMonitorMap())
            }

            "requestShizukuPermission" -> {
                if (!isShizukuBinderAlive()) {
                    result.error(
                        "SHIZUKU_NOT_RUNNING",
                        "Shizuku service is not running. Start Shizuku first.",
                        null
                    )
                    return
                }
                if (Shizuku.isPreV11()) {
                    result.error(
                        "SHIZUKU_OUTDATED",
                        "Shizuku v11 or higher is required.",
                        null
                    )
                    return
                }
                if (hasShizukuPermission()) {
                    result.success(true)
                    return
                }
                try {
                    Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
                    result.success(false)
                } catch (e: Throwable) {
                    result.error("PERMISSION_ERROR", e.message, null)
                }
            }

            "startStreaming" -> {
                if (!ensureShizukuReady(result)) return
                if (!detector.isModelLoaded()) {
                    detector.loadModelAsync()
                    result.error(
                        "MODEL_NOT_READY",
                        "On-device Dhwani ONNX model is not loaded yet.",
                        null
                    )
                    return
                }
                sendServiceAction(CallMonitorService.ACTION_START_MANUAL, foreground = true)
                result.success(true)
            }

            "stopStreaming" -> {
                sendServiceAction(CallMonitorService.ACTION_STOP_CAPTURE, foreground = false)
                result.success(true)
            }

            "getStatus" -> result.success(
                mapOf(
                    "serviceBound" to CallMonitorService.isServiceBound,
                    "serviceUid" to CallMonitorService.serviceUid,
                    "isStreaming" to (CallMonitorService.currentStreamStatus == "STREAMING"),
                    "status" to CallMonitorService.currentStreamStatus,
                    "modelLoaded" to detector.isModelLoaded()
                )
            )

            else -> result.notImplemented()
        }
    }

    private fun sendServiceAction(action: String, foreground: Boolean) {
        val intent = Intent(this, CallMonitorService::class.java).apply {
            this.action = action
        }
        try {
            if (foreground) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Failed sending service action=$action", e)
            serviceUiListener.onError("Failed to start call monitor: ${e.message}")
        }
    }

    private fun getMissingRuntimePermissions(): List<String> {
        val missing = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.READ_PHONE_STATE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return missing
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == RUNTIME_PERMISSIONS_REQUEST_CODE) {
            val phoneGranted =
                checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
            if (pendingEnableAuto) {
                pendingEnableAuto = false
                if (phoneGranted && isShizukuBinderAlive() && hasShizukuPermission()) {
                    sendServiceAction(CallMonitorService.ACTION_ENABLE_AUTO, foreground = true)
                } else if (!phoneGranted) {
                    serviceUiListener.onError("Phone state permission denied; auto-detect needs it to watch live calls.")
                }
            }
            mainHandler.post {
                methodChannel?.invokeMethod("onAutoMonitorChanged", buildAutoMonitorMap())
            }
        }
    }

    private fun ensureShizukuReady(result: MethodChannel.Result): Boolean {
        if (!isShizukuBinderAlive()) {
            result.error(
                "SHIZUKU_NOT_RUNNING",
                "Shizuku is not running. Open the Shizuku app and start the service.",
                null
            )
            return false
        }
        if (Shizuku.isPreV11()) {
            result.error(
                "SHIZUKU_OUTDATED",
                "Shizuku v11 or higher is required.",
                null
            )
            return false
        }
        if (!hasShizukuPermission()) {
            result.error(
                "PERMISSION_DENIED",
                "Shizuku permission has not been granted yet.",
                null
            )
            return false
        }
        return true
    }

    private fun isShizukuInstalled(): Boolean {
        return try {
            packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            try {
                packageManager.getPackageInfo(SHIZUKU_LEGACY_PACKAGE, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
        }
    }

    private fun isShizukuBinderAlive(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    private fun hasShizukuPermission(): Boolean {
        return try {
            if (!isShizukuBinderAlive() || Shizuku.isPreV11()) {
                false
            } else {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun buildAutoMonitorMap(): Map<String, Any?> {
        val phoneGranted =
            checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return mapOf(
            "enabled" to CallMonitorService.isAutoMonitorEnabled,
            "callState" to CallMonitorService.currentCallState,
            "phonePermission" to phoneGranted,
            "notificationPermission" to notifGranted
        )
    }

    private fun buildShizukuStateMap(): Map<String, Any?> {
        val installed = isShizukuInstalled()
        val binderAlive = isShizukuBinderAlive()
        val preV11 = binderAlive && try {
            Shizuku.isPreV11()
        } catch (_: Throwable) {
            false
        }
        val granted = binderAlive && !preV11 && hasShizukuPermission()
        val version = if (binderAlive) {
            try {
                Shizuku.getVersion()
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        val uid = if (binderAlive && granted) {
            try {
                Shizuku.getUid()
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }

        return mapOf(
            "installed" to installed,
            "binderAlive" to binderAlive,
            "hasPermission" to granted,
            "isPreV11" to preV11,
            "version" to version,
            "shizukuUid" to uid,
            "serviceBound" to CallMonitorService.isServiceBound,
            "serviceUid" to CallMonitorService.serviceUid
        )
    }

    private fun notifyShizukuState() {
        mainHandler.post {
            methodChannel?.invokeMethod("onShizukuStateChanged", buildShizukuStateMap())
        }
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(requestPermissionResultListener)

        if (CallMonitorService.uiListener === serviceUiListener) {
            CallMonitorService.uiListener = null
        }
        // Do NOT kill CallMonitorService or sharedDetector if auto-monitor is running!
        methodChannel?.setMethodCallHandler(null)
        methodChannel = null
        super.onDestroy()
    }
}
