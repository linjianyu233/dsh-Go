package io.github.ccch1mneyyy.dsh_app.wake

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.PluginRegistry

/**
 * The bridge between the wake service and Dart: settings, the PCM stream that
 * feeds the KWS model, and the wake that brings the app up (cold or running).
 */
class WakeWordPlugin : FlutterPlugin, ActivityAware, MethodChannel.MethodCallHandler,
    EventChannel.StreamHandler, PluginRegistry.NewIntentListener {
    private var methods: MethodChannel? = null
    private var sink: EventChannel.EventSink? = null
    private var activity: ActivityPluginBinding? = null
    private var ready = false
    private var pendingWake = false

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        instance = this
        appContext = binding.applicationContext
        val messenger = binding.binaryMessenger
        methods = MethodChannel(messenger, CHANNEL).also { it.setMethodCallHandler(this) }
        EventChannel(messenger, PCM_CHANNEL).also { it.setStreamHandler(this) }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        methods?.setMethodCallHandler(null)
        methods = null
        sink = null
        ready = false
        appContext = null
        if (instance === this) instance = null
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        val context = appContext
        when (call.method) {
            "ready" -> {
                ready = true
                result.success(null)
                if (pendingWake) {
                    pendingWake = false
                    methods?.invokeMethod("wake", null)
                }
            }
            "settings" -> result.success(settings(context))
            "setSettings" -> {
                if (context != null) {
                    @Suppress("UNCHECKED_CAST")
                    val words = call.argument<List<String>>("words")
                    val enabled = call.argument<Boolean>("enabled")
                    if (words != null) WakeWordState.setWords(context, words)
                    if (enabled != null) {
                        WakeWordState.setEnabled(context, enabled)
                        if (enabled) WakeWordService.start(context) else WakeWordService.stop(context)
                    }
                }
                result.success(settings(context))
            }
            "keywords" -> {
                @Suppress("UNCHECKED_CAST")
                val words = call.argument<List<String>>("words")
                    ?: context?.let { WakeWordState.words(it) }
                    ?: listOf(WakeWordState.DEFAULT_WORD)
                val (text, failed) = WakePinyin.keywords(words)
                result.success(mapOf("text" to text, "failed" to failed))
            }
            "modelDir" -> {
                if (context == null) {
                    result.success(null)
                } else {
                    val dir = java.io.File(context.filesDir, "wake")
                    dir.mkdirs()
                    result.success(dir.absolutePath)
                }
            }
            "requestPermission" -> {
                val binding = activity
                if (binding == null) {
                    result.success(false)
                } else {
                    androidx.core.app.ActivityCompat.requestPermissions(
                        binding.activity,
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        MIC_REQUEST,
                    )
                    result.success(true)
                }
            }
            "openAppSettings" -> {
                if (context != null) {
                    runCatching {
                        context.startActivity(
                            Intent(
                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.parse("package:${context.packageName}"),
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }
                result.success(null)
            }
            "start" -> {
                if (context != null) WakeWordService.start(context)
                result.success(settings(context))
            }
            "stop" -> {
                if (context != null) WakeWordService.stop(context)
                result.success(null)
            }
            "listening" -> {
                if (context != null) WakeWordService.listening(context, call.argument<Boolean>("on") == true)
                result.success(null)
            }
            "wake" -> {
                if (context != null) WakeWordService.wakeDetected(context)
                result.success(null)
            }
            "state" -> result.success(
                mapOf(
                    "running" to WakeWordService.running,
                    "failure" to failure,
                    "permission" to micPermission(context),
                ),
            )
            else -> result.notImplemented()
        }
    }

    private fun settings(context: Context?): Map<String, Any?> = mapOf(
        "enabled" to (context != null && WakeWordState.enabled(context)),
        "words" to (context?.let { WakeWordState.words(it) } ?: listOf(WakeWordState.DEFAULT_WORD)),
        "running" to WakeWordService.running,
        "permission" to micPermission(context),
        "failure" to failure,
    )

    private fun micPermission(context: Context?): Boolean =
        context != null && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        sink = events
    }

    override fun onCancel(arguments: Any?) {
        sink = null
    }

    // Activity: the wake arrives with the launch intent (cold) or onNewIntent (running).

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activity = binding
        binding.addOnNewIntentListener(this)
        take(binding.activity.intent)
    }

    override fun onDetachedFromActivityForConfigChanges() = onDetachedFromActivity()

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = onAttachedToActivity(binding)

    override fun onDetachedFromActivity() {
        activity?.removeOnNewIntentListener(this)
        activity = null
    }

    override fun onNewIntent(intent: Intent): Boolean = take(intent)

    private fun take(intent: Intent?): Boolean {
        if (intent == null || !intent.getBooleanExtra(WakeWordService.EXTRA_WAKE, false)) return false
        intent.removeExtra(WakeWordService.EXTRA_WAKE)
        if (ready) {
            methods?.invokeMethod("wake", null)
        } else {
            pendingWake = true
        }
        return true
    }

    companion object {
        private const val CHANNEL = "dsh/wake"
        private const val PCM_CHANNEL = "dsh/wake/pcm"
        private const val MIC_REQUEST = 77

        @Volatile
        private var appContext: Context? = null

        @Volatile
        private var instance: WakeWordPlugin? = null

        private val main = Handler(Looper.getMainLooper())

        @Volatile
        var failure: String? = null

        /** Called on the service's capture thread; the sink belongs to the main thread. */
        fun emitPcm(bytes: ByteArray, length: Int) {
            if (length <= 0) return
            val copy = bytes.copyOf(length)
            main.post { instance?.sink?.success(copy) }
        }

        /** The audio went quiet: the spotter's streaming state is no longer meaningful. */
        fun emitReset() {
            main.post { instance?.sink?.success("reset") }
        }

        fun statusChanged() {
            instance?.methods?.invokeMethod(
                "status",
                mapOf("running" to WakeWordService.running, "failure" to failure),
            )
        }
    }
}
