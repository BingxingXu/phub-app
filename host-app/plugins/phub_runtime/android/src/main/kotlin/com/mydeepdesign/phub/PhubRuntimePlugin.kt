package com.mydeepdesign.phub

import io.flutter.embedding.engine.plugins.FlutterPlugin

internal class PhubRuntimePlugin(
    private val activity: HostFlutterActivity,
    private val owner: HostOwner,
) : FlutterPlugin {
    private var channel: HostChannel? = null
    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel = HostChannel(activity, binding.binaryMessenger, owner, activity::accountChanged)
    }
    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel?.dispose()
        channel = null
    }
}
