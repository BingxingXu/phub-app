package com.mydeepdesign.phub

import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

// Android can alias the system data path (e.g. /data/user/0 and /data/data).
// Resolve that prefix only. Reject links in files/ and in the entire package path.
internal fun localAppRoot(filesDir: File, ownerKey: String, digest: String, requestedPath: String? = null): File {
    val relative = "phub-local-v1/$ownerKey/$digest"
    if (requestedPath != null) require(File(filesDir, relative).absolutePath == requestedPath)
    val base = File(requireNotNull(filesDir.parentFile).canonicalFile, filesDir.name)
    val root = File(base, relative)
    require(root.canonicalFile == root && root.isDirectory)
    return root
}

internal class FlutterLocalApps(
    private val activity: HostFlutterActivity,
    private val owner: HostOwner,
    private val current: () -> Boolean,
) {
    val ownerKey = HostMediaFiles.digest(owner.local)
    private fun active() = current() && !activity.isFinishing && !activity.isDestroyed &&
        HostOwner.read(activity) == owner

    private fun checkForeground() {
        if (!active()) throw BusinessFailure("account_changed")
        if (activity.lifecycle.currentState != Lifecycle.State.RESUMED)
            throw BusinessFailure("foreground_required")
    }

    suspend fun open(args: Map<*, *>): Boolean {
        checkForeground()
        val id = args["id"] as? String ?: throw BusinessFailure("invalid")
        require(Regex("local-[a-f0-9]{64}").matches(id))
        val digest = id.removePrefix("local-")
        val title = (args["title"] as? String)?.trim()?.take(120).orEmpty()
        require(title.isNotEmpty())
        val requestedPath = requireNotNull(args["path"] as? String)
        val paths = withContext(Dispatchers.IO) {
            val root = localAppRoot(activity.filesDir, ownerKey, digest, requestedPath)
            val files = arrayListOf<String>()
            var total = 0L
            root.walkTopDown().onEnter {
                require(it.canonicalFile == it)
                true
            }.onFail { _, error -> throw error }.forEach { file ->
                require(file.canonicalFile == file)
                if (file.isDirectory) return@forEach
                require(file.isFile && files.size < 4096)
                total += file.length()
                require(total <= MAX_BYTES)
                files.add(file.relativeTo(root).invariantSeparatorsPath)
            }
            require("main.lynx.bundle" in files)
            val entry = File(root, "main.lynx.bundle")
            require(entry.length() > 0 && HostMediaFiles.checksum(entry) == digest)
            files
        }
        checkForeground()
        activity.startActivity(HostMiniappActivity.launchIntent(activity, title, HostAppKind.APP) { reply ->
            if (active()) reply(HostMiniappActivity.LaunchResult.Local(owner.local, digest, paths))
            else reply(HostMiniappActivity.LaunchResult.Failed(tr(R.string.host_cannot_open_mini_app_try_again), false))
        })
        return true
    }

    private companion object { const val MAX_BYTES = 128L * 1024 * 1024 }
}
