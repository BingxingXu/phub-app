package com.mydeepdesign.phub

import android.app.Activity
import android.content.Context
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Bundled, offline examples for the opt-in Flutter sandbox only. No paths or credentials from Dart. */
internal object FlutterLocalPreview {
    data class Entry(val appId: String, val preview: Boolean, val runtime: String, val title: String, val description: String, val layout: Int = 1)

    fun entries(activity: Activity): List<Entry> {
        if (!BuildConfig.DEBUG || activity.packageName !in setOf(
            "com.mydeepdesign.phub.community.minigametest",
            "com.mydeepdesign.phub.community.parity.minigametest",
            "com.mydeepdesign.phub.community.rigchat.minigametest",
        )) return emptyList()
        return runCatching {
            val samples = activity.assets.open("apps/catalog.json").bufferedReader().use { JSONArray(it.readText()) }
            require(samples.length() <= 16)
            List(samples.length()) { i ->
                val row = samples.getJSONObject(i)
                val runtime = row.getString("runtime")
                require(runtime in setOf("lynx","webview"))
                Entry(UUID.fromString(row.getString("id")).toString(), true, runtime,
                    row.getString("title").take(80),row.getString("description").take(160), row.optInt("layout",1).also { require(it in 1..2) })
            }
        }.getOrDefault(emptyList())
    }

    fun open(activity: Activity, appId: String, owner: String) {
        val entry = requireNotNull(entries(activity).singleOrNull { it.appId == appId })
        val app = activity.applicationContext
        activity.startActivity(HostMiniappActivity.launchIntent(activity, entry.title, HostAppKind.GAME,
            isolated = true) { reply ->
            Thread({
                val result = runCatching { prepare(app, entry) }
                activity.runOnUiThread {
                    val store = HostSessionStore(app)
                    val active = store.activeLocalAccountId(store.load()?.userId)
                    reply(when {
                        activity.isFinishing || activity.isDestroyed || active != owner ->
                            HostMiniappActivity.LaunchResult.Failed(
                                tr(R.string.host_account_changed_open_again), retry = false)
                        result.isFailure -> HostMiniappActivity.LaunchResult.Failed(
                            result.exceptionOrNull()?.message ?: tr(R.string.host_cannot_open_mini_app_try_again))
                        else -> HostMiniappActivity.LaunchResult.Ready(result.getOrThrow(), owner, "")
                    })
                }
            }, "flutter-preview-verify").start()
        })
    }

    /** Derive the cached version from the APK index. Revalidate old files even on a retry. */
    @Synchronized
    private fun prepare(context: Context, entry: Entry): DebugBundleVerifier.VerifiedRelease {
        val assets = if (entry.layout == 2) "apps/${entry.runtime}/${entry.appId}" else "apps/${entry.runtime}"
        val bytes = context.assets.open("$assets/index.json").use { it.readBytes() }
        val version = UUID.nameUUIDFromBytes(bytes).toString()
        val index = JSONArray(bytes.decodeToString())
        val files = List(index.length()) { i ->
            val row = index.getJSONArray(i)
            MiniGameFile(row.getString(0), row.getLong(1), row.getString(2))
        }
        val paths = files.map { it.path }
        val web = entry.runtime == "webview"
        val expected = if (web) listOf("game.json", "index.html", "phub-game.json")
            else listOf("app.json", "main.lynx.bundle")
        check(paths == expected) { "本地样例文件清单不匹配" }

        val root = File(context.cacheDir.canonicalFile, DebugBundleVerifier.cacheDirectory(true))
        val directory = File(root, "${entry.appId}/$version/$version")
        check(directory.canonicalFile == directory && (directory.isDirectory || directory.mkdirs()))
        for (file in files) {
            fun valid(candidate: File) = candidate.isFile && candidate.length() == file.bytes &&
                HostMediaFiles.checksum(candidate) == file.sha256
            val target = File(directory, file.path)
            check(target.canonicalFile == target)
            if (valid(target)) continue
            val temp = File.createTempFile("sample-", ".part", directory)
            try {
                context.assets.open("$assets/files/${file.path}").use { input ->
                    temp.outputStream().use { output -> input.copyTo(output) }
                }
                check(valid(temp) && temp.renameTo(target)) { "本地样例校验失败：${file.path}" }
            } finally { temp.delete() }
        }
        val game = if (web) {
            val spec = parseGameSpec(JSONObject(File(directory, "phub-game.json").readText()))
            check(spec.mode == "html" && spec.webOnly && spec.matchesMetadata(directory))
            MiniGamePackage(entry.appId, version, version, spec, files)
        } else null
        return DebugBundleVerifier.VerifiedRelease(
            entry.appId, version, version, entry.title, HostAppKind.GAME, directory, paths,
            networkHosts = emptyList(), storage = false, bluetooth = false, development = true, miniGame = game,
        ).apply {
            if (!web) navigation = DebugBundleVerifier.Navigation.read(File(directory, "app.json"))
        }
    }
}
