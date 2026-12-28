package com.mydeepdesign.phub

import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class HostLaunchCoordinator(private val activity: ComponentActivity, private val owner: HostOwner) {
    fun open(entry: HostCatalog.Entry, id: String, game: String? = null, resume: Boolean = false) {
        val registry = HostRuntimeRegistry.shared
        check(entry.reason == null && owner == HostOwner.read(activity))
        // Do not retain the activity or its engine for the timeout.
        Handler(Looper.getMainLooper()).postDelayed({
            if (registry.isOpening(id)) registry.fail(id, "launch_timeout")
        }, 60_000)
        when (entry.source) {
            HostCatalog.Source.PREVIEW -> FlutterLocalPreview.open(activity, entry.appId, owner.local)
            HostCatalog.Source.GODOT -> if (!GodotTasks.openBundled(
                    activity, entry.appId.removePrefix("godot-"), owner.local
                )) registry.fail(id, "launch_failed")
            HostCatalog.Source.DOWNLOAD -> openDownload(entry, game, resume)
        }
    }

    private fun openDownload(entry: HostCatalog.Entry, game: String?, resume: Boolean) {
        val url = requireNotNull(hostClientConfig.releaseOrigin).newBuilder()
            .addPathSegments("distribution/v1/apps").addPathSegment(entry.appId)
            .addPathSegment("manifest").build()
        val manifest = DebugBundleVerifier.requireManifestUrl(url.toString())
        activity.startActivity(HostMiniappActivity.launchIntent(activity, entry.title, entry.kind, recentGame = game.takeIf { resume }) { reply ->
            activity.lifecycleScope.launch {
                val verified = withContext(Dispatchers.IO) {
                    runCatching {
                        DebugBundleVerifier.cachedPublicRelease(activity.applicationContext, manifest, owner.local)
                    }.getOrNull()
                }
                val session = HostSessionStore(activity).load()
                if (verified == null || verified.development || verified.appId != entry.appId ||
                    verified.buildId != entry.build || verified.kind != entry.kind ||
                    owner != HostOwner.read(activity) || session?.userId != owner.signedIn ||
                    HostRuntimeRegistry.shared.pendingId(owner.local, owner.signedIn, entry.appId, entry.preview, game) == null) {
                    reply(HostMiniappActivity.LaunchResult.Failed(
                        tr(R.string.host_cannot_open_mini_app_try_again), retry = false))
                } else {
                    reply(HostMiniappActivity.LaunchResult.Ready(verified, owner.local, session?.accessToken.orEmpty()))
                }
            }
        }.putExtra("freshGame", game.takeUnless { resume }))
    }
}
