package com.mydeepdesign.phub

import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodChannel

/** Keep one account guard and cancellation boundary for every feature channel. */
internal abstract class HostFeaturePlugin(
    private val feature: String,
    private val business: BusinessChannel,
) : FlutterPlugin {
    private var channel: MethodChannel? = null
    abstract fun accepts(method: String, page: String?): Boolean

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel = MethodChannel(binding.binaryMessenger, "phub/$feature/v1").apply {
            setMethodCallHandler { call, result ->
                val page = (call.arguments as? Map<*, *>)?.get("page") as? String
                if (accepts(call.method, page)) business.onMethodCall(call, result)
                else result.notImplemented()
            }
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
    }
}
