package com.mydeepdesign.phub

import android.util.Log
import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.engine.FlutterEngine

/** A disposable view of the native app catalog. No cached or pre-warmed engine. */
class HostFlutterActivity : FlutterFragmentActivity() {
    private val attached = mutableListOf<Class<out io.flutter.embedding.engine.plugins.FlutterPlugin>>()
    private var business: BusinessChannel? = null
    private var restarting = false

    internal fun accountChanged() {
        if (restarting || isDestroyed || isFinishing) return
        restarting = true
        business?.dispose()
        window.decorView.post {
            if (!isDestroyed && !isFinishing) recreate()
        }
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        check(SlotProcess.index == null)
        super.configureFlutterEngine(flutterEngine)
        registerHostTheme(flutterEngine)
        val id = flutterEngine.engineId
        if (BuildConfig.DEBUG) {
            observed.add(id)
            Log.i(TAG, "created engine=$id count=${liveEngines()}")
        }
        val messenger = flutterEngine.dartExecutor.binaryMessenger
        val owner = HostOwner.read(this)
        val bridge = BusinessChannel(this, messenger, owner)
        business = bridge
        bridge.registerPreviews(flutterEngine)
        val plugins = listOf(PhubRuntimePlugin(this, owner), PhubAgentPlugin(bridge),
            PhubMediaPlugin(bridge), PhubNetworkPlugin(bridge), PhubDevicePlugin(bridge))
        for (plugin in plugins) {
            flutterEngine.plugins.add(plugin)
            attached.add(plugin.javaClass)
        }
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        business?.dispose()
        business = null
        attached.asReversed().forEach { flutterEngine.plugins.remove(it) }
        attached.clear()
        super.cleanUpFlutterEngine(flutterEngine)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (BuildConfig.DEBUG) Log.i(TAG, "destroyed activity engines=${liveEngines()}")
    }

    companion object {
        private const val TAG = "PHubFlutter"
        private val observed = mutableSetOf<Long>()

        /** Query Flutter's engine table after destruction, not Activity visibility. */
        @JvmStatic fun liveEngines(): Int {
            observed.removeAll { FlutterEngine.engineForId(it) == null }
            return observed.size
        }
    }
}
