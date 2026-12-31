package com.mydeepdesign.phub

import android.content.Context
import androidx.activity.ComponentActivity

internal data class HostOwner(val local: String, val signedIn: String?) {
    companion object {
        fun read(context: Context): HostOwner {
            val store = HostSessionStore(context)
            val signed = store.load()?.userId
            return HostOwner(store.activeLocalAccountId(signed), signed)
        }
    }
}

/** Only opaque handles and display data cross the UI channel. Launch data stays here. */
internal class HostCatalog(private val activity: ComponentActivity, val owner: HostOwner) {
    enum class Source { PREVIEW, GODOT, DOWNLOAD }
    data class Entry(
        val source: Source, val appId: String, val preview: Boolean, val title: String,
        val runtime: String, val description: String, val build: String = "", val reason: String? = null,
        val kind: HostAppKind = HostAppKind.GAME,
        val required: List<String> = emptyList(), val optional: List<String> = emptyList(),
        val downloadId: String? = null, val bytes: Long = 0,
    ) {
        val versions get() = if (runtime == "lynx") HostDirectPolicy.capabilities else emptyMap()
        val available get() = reason == null && required.all { it in versions }
        fun handle(owner: HostOwner) = HostMediaFiles.digest(
            listOf("host-v1", owner.local, owner.signedIn, source, appId, build).joinToString("\u0000"))
        fun display(id: String): Map<String, Any?> = mapOf(
            "capabilities" to versions, "required" to required, "optional" to optional,
            "missingReasons" to HostDirectPolicy.missingReasons,
            "entryId" to id, "title" to title, "runtime" to runtime, "iconKey" to runtime,
            "downloadId" to downloadId, "bytes" to bytes,
            "description" to description, "available" to available, "reason" to reason,
        )
    }

    // Read the native download index off the UI thread. A file being present
    // does not authorize execution; the verifier rechecks the complete release.
    fun read(): List<Entry> = buildList {
        val prefs = activity.getSharedPreferences("home-shortcuts", Context.MODE_PRIVATE)
        for (sample in FlutterLocalPreview.entries(activity)) {
            add(Entry(Source.PREVIEW, sample.appId, sample.preview, sample.title, sample.runtime,
                sample.description))
        }
        for (id in godotGames(activity)) {
            if (prefs.getBoolean("hide-godot-$id", false)) continue
            val info = activity.godotListing(id)
            add(Entry(Source.GODOT, "godot-$id", false, info.name, "godot", info.about, info.build))
        }
        val downloads = HostDownloadStore(activity)
        for (record in downloads.load(owner.local).sortedByDescending { it.verifiedAt }) {
            val runtime = when (record.entrypoint) {
                "game.pck" -> "godot"
                "game.js" -> if (record.nativeCanvas) "phaser" else "webview"
                "main.lynx.bundle" -> "lynx"
                else -> "webview"
            }
            val present = downloads.isPresent(record)
            val declarations = runCatching {
                val manifest = if (present && runtime == "lynx") downloads.appManifest(record) else null
                HostDirectPolicy.features(manifest, "required") to HostDirectPolicy.features(manifest, "optional")
            }.getOrNull()
            val plan = HostCore.call("marketPlan", org.json.JSONObject().put("phase", "inventory")
                .put("exists", true).put("valid", present)
                .put("supported", declarations != null && hostClientConfig.releaseOrigin != null))
            val reason = when {
                plan.getBoolean("launch") -> null
                declarations == null -> "应用能力声明无效"
                plan.getBoolean("broken") -> "缓存已失效，请在应用管理中重新下载"
                else -> "未配置应用来源"
            }
            add(Entry(Source.DOWNLOAD, record.appId, false, record.name, runtime,
                record.description.ifBlank { "已下载" }, record.buildId, reason, record.kind,
                declarations?.first.orEmpty(), declarations?.second.orEmpty(),
                downloadHandle(owner, record.appId, record.releaseId, record.buildId), record.sizeBytes))
        }
    }
}
