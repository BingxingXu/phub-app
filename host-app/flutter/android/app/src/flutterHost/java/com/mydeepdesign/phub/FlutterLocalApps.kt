package com.mydeepdesign.phub

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.coroutines.coroutineContext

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

/** The picker grants read access for this import only. The URI never reaches a guest. */
internal class FlutterLocalApps(
    private val activity: HostFlutterActivity,
    private val owner: HostOwner,
    private val current: () -> Boolean,
) {
    val ownerKey = HostMediaFiles.digest(owner.local)
    private var pending: CompletableDeferred<Uri?>? = null
    private val picker = activity.activityResultRegistry.register(
        "phub-import-" + UUID.randomUUID(), ActivityResultContracts.OpenDocument()
    ) { uri -> pending?.complete(uri) }

    private fun active() = current() && !activity.isFinishing && !activity.isDestroyed &&
        HostOwner.read(activity) == owner

    private fun checkForeground() {
        if (!active()) throw BusinessFailure("account_changed")
        if (activity.lifecycle.currentState != Lifecycle.State.RESUMED)
            throw BusinessFailure("foreground_required")
    }

    private suspend fun copy(uri: Uri, parent: File, json: Boolean, audio: Boolean): File {
        require(uri.scheme == "content")
        val resolver = activity.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: throw BusinessFailure("invalid")
        val extension = name.substringAfterLast('.', "").lowercase()
        require(when {
            json -> extension == "json"
            audio -> extension in setOf("mp3", "wav", "m4a", "mp4", "webm", "ogg", "flac", "mpeg", "mpga")
            else -> extension == "zip" || extension == "bundle"
        })
        val stem = name.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N}_. -]"), "_")
            .trim(' ', '.').take(56).ifBlank { "app" }
        val file = File(parent, "$stem.$extension")
        check(parent.mkdir())
        requireNotNull(resolver.openInputStream(uri)).use { input ->
            file.outputStream().use { output ->
                val buffer = ByteArray(65536)
                var bytes = 0L
                while (true) {
                    coroutineContext.ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    bytes += read
                    require(bytes <= (if (json) 262144L else if (audio) 25L * 1024 * 1024 else MAX_BYTES))
                    output.write(buffer, 0, read)
                }
                require(bytes > 0L)
            }
        }
        return file
    }

    suspend fun pick(json: Boolean = false, audio: Boolean = false): String {
        checkForeground()
        if (pending != null) throw BusinessFailure("busy")
        val selection = CompletableDeferred<Uri?>()
        pending = selection
        val parent = File(activity.cacheDir, "phub-import-" + UUID.randomUUID())
        var delivered = false
        try {
            // Document providers often label a raw Lynx bundle as an unknown type.
            picker.launch(arrayOf("*/*"))
            val uri = selection.await() ?: return ""
            if (!active()) throw BusinessFailure("account_changed")
            val file = withContext(Dispatchers.IO) { copy(uri, parent, json, audio) }
            if (!active()) throw BusinessFailure("account_changed")
            delivered = true
            return file.absolutePath
        } finally {
            if (!delivered) parent.deleteRecursively()
            pending = null
        }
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

    fun dispose() {
        pending?.cancel()
        picker.unregister()
    }

    private companion object { const val MAX_BYTES = 128L * 1024 * 1024 }
}
