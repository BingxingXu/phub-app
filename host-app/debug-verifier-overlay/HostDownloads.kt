package __PACKAGE__

import android.content.Context
import android.util.Log
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

internal data class HostCachedFile(val path: String, val bytes: Long)

/**
 * Durable, account-scoped record of one successfully verified release. The payload stays in
 * the existing verifier cache so the manifest validator remains the only downloader; this
 * record only remembers which verified bytes belong to which account and how to re-check
 * them without trusting a directory listing at render time.
 */
internal data class HostDownloadRecord(
    val appId: String,
    val name: String,
    val kind: HostAppKind,
    val artwork: String?,
    val releaseId: String,
    val buildId: String,
    val manifestSha256: String,
    val sizeBytes: Long,
    val verifiedAt: Long,
    /** Relative to cacheDir/workbench-verifier, for example app/release/build. */
    val directory: String,
    val files: List<HostCachedFile>,
    val description: String = "",
    val entrypoint: String = "main.lynx.bundle",
    val nativeCanvas: Boolean = false,
)

internal data class HostDownloadedEntry(
    val record: HostDownloadRecord,
    val present: Boolean,
)

internal data class HostDeleteOutcome(
    val record: HostDownloadRecord?,
    val payloadDeleted: Boolean,
    val sharedWithOtherAccount: Boolean,
)

internal data class HostRecordOutcome(
    val record: HostDownloadRecord,
    val previous: HostDownloadRecord?,
)

/**
 * All methods perform disk I/O and must be called off the main thread. The JSON index lives
 * under filesDir (not cacheDir) so an OS cache eviction does not erase ownership or labels;
 * the payload itself can still disappear, which [isPresent] reports honestly.
 */
internal class HostDownloadStore(private val indexRoot: File, private val cacheRoot: File) {
    constructor(context: Context) : this(
        File(context.applicationContext.filesDir, INDEX_DIR),
        File(context.applicationContext.cacheDir, CACHE_DIR),
    )

    @Synchronized
    fun load(accountId: String): List<HostDownloadRecord> =
        read(accountId).sortedByDescending { it.verifiedAt }

    @Synchronized
    fun appManifest(record: HostDownloadRecord): JSONObject? {
        val root = requireNotNull(directoryFor(record.directory))
        return HostDirectPolicy.read(root, record.files.map { it.path })
    }

    @Synchronized
    fun isPresent(record: HostDownloadRecord): Boolean {
        val directory = directoryFor(record.directory) ?: return false
        if (!directory.isDirectory) return false
        val marker = File(directory, MARKER)
        if (!marker.isFile || marker.length() > 1024L) return false
        val stamp = try {
            marker.readText(Charsets.UTF_8).trim()
        } catch (_: Exception) {
            return false
        }
        if (stamp != record.manifestSha256) return false
        if (record.files.isEmpty()) return false
        val entry = record.files.firstOrNull { it.path == record.entrypoint } ?: return false
        if (entry.bytes <= 0) return false
        for (file in record.files) {
            val cached = File(directory, file.path)
            if (!cached.isFile || cached.length() != file.bytes) return false
        }
        return true
    }

    /**
     * Records a release after [DebugBundleVerifier] verified it. Returns the previous record
     * so the caller can purge superseded bytes only after the new release is safely stored.
     */
    @Synchronized
    fun recordSuccess(
        accountId: String,
        release: DebugBundleVerifier.VerifiedRelease,
        artwork: String?,
        description: String = "",
    ): HostRecordOutcome? {
        val entrypoint = release.miniGame?.spec?.entrypoint ?: ENTRYPOINT
        val snapshot = snapshot(release.directory, entrypoint) ?: run {
            Log.w(TAG, "verified release not recordable app=${release.appId} build=${release.buildId}")
            return null
        }
        val directory = relativeToCacheRoot(release.directory) ?: run {
            Log.w(TAG, "verified release outside cache app=${release.appId}")
            return null
        }
        val records = read(accountId)
        val previous = records.firstOrNull { it.appId == release.appId }
        val record = HostDownloadRecord(
            appId = release.appId,
            name = release.name.take(MAX_NAME),
            kind = release.kind,
            artwork = validArtwork(artwork) ?: previous?.artwork,
            description = description.trim().take(1024).ifBlank { previous?.description.orEmpty() },
            releaseId = release.releaseId,
            buildId = release.buildId,
            manifestSha256 = snapshot.stamp,
            sizeBytes = snapshot.bytes,
            verifiedAt = System.currentTimeMillis(),
            directory = directory,
            files = snapshot.files,
            entrypoint = entrypoint,
            nativeCanvas = release.miniGame?.spec?.isNativePhaser == true,
        )
        write(accountId, records.filterNot { it.appId == release.appId } + record)
        Log.i(
            TAG,
            "download recorded app=${release.appId} build=${release.buildId} bytes=${record.sizeBytes} files=${record.files.size}",
        )
        return HostRecordOutcome(record, previous)
    }

    /**
     * Adopts a legacy global cache build only when the current account can see that exact
     * app/release/build in its live catalog. A private build cached by another account is
     * never claimed because it does not appear in this account's catalog.
     */
    @Synchronized
    fun adoptLegacy(accountId: String, catalog: List<HostMarketApp>): Int {
        if (catalog.isEmpty()) return 0
        val records = read(accountId).toMutableList()
        val known = records.mapTo(HashSet()) { it.appId }
        var adopted = 0
        for (app in catalog) {
            if (app.id in known) continue
            val appId = app.id.takeIf(::safeSegment) ?: continue
            val releaseId = app.releaseId.takeIf(::safeSegment) ?: continue
            val buildId = app.buildId.takeIf(::safeSegment) ?: continue
            val directory = File(cacheRoot, "$appId/$releaseId/$buildId")
            if (!directory.isDirectory) continue
            val relative = relativeToCacheRoot(directory) ?: continue
            // Indexed bytes aren't legacy. A different account may own the last reference
            // after this user removed the download; browsing must not reinstall it.
            if (referenced(relative, excludeAccount = accountId, excludeApp = appId)) continue
            val snapshot = snapshot(directory) ?: continue
            records += HostDownloadRecord(
                appId = appId,
                name = app.name.take(MAX_NAME),
                kind = app.kind,
                artwork = validArtwork(app.artwork),
                description = app.description.trim().take(1024),
                releaseId = app.releaseId,
                buildId = app.buildId,
                manifestSha256 = snapshot.stamp,
                sizeBytes = snapshot.bytes,
                verifiedAt = directory.lastModified().takeIf { it > 0 } ?: System.currentTimeMillis(),
                directory = relative,
                files = snapshot.files,
            )
            known += app.id
            adopted++
            Log.i(TAG, "legacy verified cache adopted app=${app.id} build=${app.buildId} bytes=${snapshot.bytes}")
        }
        if (adopted > 0) write(accountId, records)
        return adopted
    }

    /**
     * Removes only this account's record and this app's payload. Chats, key-value storage,
     * capability grants and the login session live elsewhere and are never touched. If any
     * other account still points at the same directory, the shared bytes are retained.
     */
    @Synchronized
    fun delete(accountId: String, appId: String): HostDeleteOutcome {
        val records = read(accountId)
        val target = records.firstOrNull { it.appId == appId }
            ?: return HostDeleteOutcome(null, false, false)
        write(accountId, records.filterNot { it.appId == appId })
        val shared = referenced(target.directory, excludeAccount = accountId, excludeApp = appId)
        val payloadDeleted = if (shared) false else deleteDirectory(target.directory)
        Log.i(
            TAG,
            "download removed app=$appId build=${target.buildId} payloadDeleted=$payloadDeleted shared=$shared",
        )
        return HostDeleteOutcome(target, payloadDeleted, shared)
    }

    /** Deletes bytes superseded by a successful update unless another account needs them. */
    @Synchronized
    fun purgeSuperseded(accountId: String, previous: HostDownloadRecord?, currentDirectory: String) {
        if (previous == null || previous.directory == currentDirectory) return
        if (referenced(previous.directory, excludeAccount = accountId, excludeApp = previous.appId)) {
            Log.i(TAG, "superseded cache retained app=${previous.appId} build=${previous.buildId} (shared)")
            return
        }
        val deleted = deleteDirectory(previous.directory)
        Log.i(TAG, "superseded cache purge app=${previous.appId} build=${previous.buildId} deleted=$deleted")
    }

    private data class Snapshot(
        val stamp: String,
        val files: List<HostCachedFile>,
        val bytes: Long,
    )

    /** Rebuilds a verifiable file list from a complete marker plus real files. */
    private fun snapshot(directory: File, entrypoint: String = ENTRYPOINT): Snapshot? {
        val canonical = try {
            directory.canonicalFile
        } catch (_: IOException) {
            return null
        }
        val root = try {
            cacheRoot.canonicalFile
        } catch (_: IOException) {
            return null
        }
        val rootPrefix = root.path + File.separator
        if (!canonical.path.startsWith(rootPrefix) || !canonical.isDirectory) return null
        val marker = File(canonical, MARKER)
        if (!marker.isFile || marker.length() > 1024L) return null
        val stamp = try {
            marker.readText(Charsets.UTF_8).trim().lowercase(Locale.ROOT)
        } catch (_: Exception) {
            return null
        }
        if (!SHA256.matches(stamp)) return null
        val entry = File(canonical, entrypoint)
        if (!entry.isFile || entry.length() <= 0) return null
        val prefix = canonical.path + File.separator
        val files = ArrayList<HostCachedFile>()
        var total = 0L
        for (file in canonical.walkTopDown()) {
            if (file == canonical || file == marker) continue
            val path = try {
                file.canonicalFile
            } catch (_: IOException) {
                return null
            }
            if (!path.path.startsWith(prefix)) return null
            if (file.isDirectory) continue
            if (!path.isFile) return null
            val relative = path.path.substring(prefix.length).replace(File.separatorChar, '/')
            if (relative == MARKER || relative == DebugBundleVerifier.OFFLINE_MANIFEST) continue
            if (!safePath(relative)) return null
            val bytes = path.length()
            if (bytes < 0) return null
            total += bytes
            if (total > MAX_TOTAL_BYTES) return null
            files += HostCachedFile(relative, bytes)
            if (files.size > MAX_FILES) return null
        }
        if (files.isEmpty()) return null
        files.sortBy { it.path }
        return Snapshot(stamp, files, total)
    }

    private fun read(accountId: String): List<HostDownloadRecord> {
        val file = accountFile(accountId)
        if (!file.isFile) return emptyList()
        return try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val array = root.optJSONArray("downloads") ?: return emptyList()
            buildList {
                for (index in 0 until array.length()) {
                    parse(array.optJSONObject(index))?.let { record -> add(record) }
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "download index unreadable: ${error.javaClass.simpleName}")
            emptyList()
        }
    }

    private fun write(accountId: String, records: List<HostDownloadRecord>) {
        val file = accountFile(accountId)
        val parent = file.parentFile ?: throw IOException("no download index directory")
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("cannot create download index")
        val array = JSONArray()
        for (record in records) {
            array.put(JSONObject().apply {
                put("appId", record.appId)
                put("name", record.name)
                put("kind", record.kind.wire)
                put("description", record.description)
                put("artwork", record.artwork ?: JSONObject.NULL)
                put("releaseId", record.releaseId)
                put("buildId", record.buildId)
                put("entrypoint", record.entrypoint)
                if (record.nativeCanvas) put("nativeCanvas", true)
                put("manifestSha256", record.manifestSha256)
                put("sizeBytes", record.sizeBytes)
                put("verifiedAt", record.verifiedAt)
                put("directory", record.directory)
                put("files", JSONArray().apply {
                    record.files.forEach { cached ->
                        put(JSONObject().put("path", cached.path).put("bytes", cached.bytes))
                    }
                })
            })
        }
        val text = JSONObject().put("version", 1).put("downloads", array).toString()
        val tmp = File(parent, "downloads.json.tmp")
        FileOutputStream(tmp).use { output ->
            output.write(text.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        if (tmp.renameTo(file)) return
        if (file.exists() && !file.delete()) throw IOException("cannot replace download index")
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw IOException("cannot write download index")
        }
    }

    private fun parse(item: JSONObject?): HostDownloadRecord? {
        if (item == null) return null
        val appId = item.optString("appId")
        val releaseId = item.optString("releaseId")
        val buildId = item.optString("buildId")
        val directory = item.optString("directory")
        val name = item.optString("name").trim().take(MAX_NAME)
        val stamp = item.optString("manifestSha256").lowercase(Locale.ROOT)
        if (!safeSegment(appId) || !safeSegment(releaseId) || !safeSegment(buildId)) return null
        if (!safeRelativeDirectory(directory) || name.isEmpty() || !SHA256.matches(stamp)) return null
        val array = item.optJSONArray("files") ?: return null
        if (array.length() == 0 || array.length() > MAX_FILES) return null
        val files = ArrayList<HostCachedFile>(array.length())
        var total = 0L
        for (index in 0 until array.length()) {
            val file = array.optJSONObject(index) ?: return null
            val path = file.optString("path")
            val bytes = file.optLong("bytes", -1L)
            if (!safePath(path) || bytes < 0) return null
            total += bytes
            if (total > MAX_TOTAL_BYTES) return null
            files += HostCachedFile(path, bytes)
        }
        // An old index is always Lynx, even if it contains an HTML asset.
        val entrypoint = if (item.has("entrypoint")) item.optString("entrypoint") else ENTRYPOINT
        if (entrypoint !in setOf(ENTRYPOINT, "index.html", "game.js", "game.pck") ||
            files.none { it.path == entrypoint && it.bytes > 0 }) return null
        return HostDownloadRecord(
            appId = appId,
            name = name,
            kind = hostAppKind(item.optString("kind")),
            artwork = validArtwork(item.optString("artwork")),
            description = item.optString("description").take(1024),
            releaseId = releaseId,
            buildId = buildId,
            manifestSha256 = stamp,
            sizeBytes = total,
            verifiedAt = item.optLong("verifiedAt", 0L).coerceAtLeast(0L),
            directory = directory,
            files = files,
            entrypoint = entrypoint,
            nativeCanvas = entrypoint == "game.js" && item.opt("nativeCanvas") == true,
        )
    }

    private fun accountFile(accountId: String): File =
        File(File(indexRoot, "accounts"), "${sha256(accountId).take(32)}/downloads.json")

    private fun referenced(directory: String, excludeAccount: String, excludeApp: String): Boolean {
        val accounts = File(indexRoot, "accounts")
        val own = sha256(excludeAccount).take(32)
        val children = accounts.listFiles() ?: return false
        for (child in children) {
            if (!child.isDirectory) continue
            val accountKey = child.name
            val file = File(child, "downloads.json")
            if (!file.isFile) continue
            val records = try {
                JSONObject(file.readText(Charsets.UTF_8)).optJSONArray("downloads")
            } catch (_: Exception) {
                null
            } ?: continue
            for (index in 0 until records.length()) {
                val item = records.optJSONObject(index) ?: continue
                if (item.optString("directory") != directory) continue
                if (accountKey == own && item.optString("appId") == excludeApp) continue
                return true
            }
        }
        return false
    }

    private fun directoryFor(relative: String): File? {
        if (!safeRelativeDirectory(relative)) return null
        val root = try {
            cacheRoot.canonicalFile
        } catch (_: IOException) {
            return null
        }
        val directory = try {
            File(root, relative).canonicalFile
        } catch (_: IOException) {
            return null
        }
        return if (directory.path.startsWith(root.path + File.separator)) directory else null
    }

    private fun relativeToCacheRoot(directory: File): String? {
        val root = try {
            cacheRoot.canonicalFile
        } catch (_: IOException) {
            return null
        }
        val canonical = try {
            directory.canonicalFile
        } catch (_: IOException) {
            return null
        }
        val prefix = root.path + File.separator
        if (!canonical.path.startsWith(prefix)) return null
        return canonical.path.substring(prefix.length).replace(File.separatorChar, '/')
    }

    private fun deleteDirectory(relative: String): Boolean {
        val directory = directoryFor(relative) ?: return false
        if (!directory.isDirectory) return false
        if (!directory.deleteRecursively()) return false
        val root = try { cacheRoot.canonicalFile } catch (_: IOException) { return true }
        var parent = directory.parentFile
        while (parent != null && parent.path.startsWith(root.path + File.separator)) {
            val children = parent.list()
            if (children == null || children.isNotEmpty()) break
            if (!parent.delete()) break
            parent = parent.parentFile
        }
        return true
    }

    private fun validArtwork(value: String?): String? {
        val preset = value?.substringBefore('|')?.trim()?.lowercase(Locale.ROOT)?.takeIf { it in ARTWORK }
        val cover = value?.substringAfter('|',"")?.toHttpUrlOrNull() ?: return preset
        val release = hostClientConfig.releaseOrigin ?: return preset
        if (cover.scheme != release.scheme || cover.host != release.host || cover.port != release.port ||
            cover.username.isNotEmpty() || cover.password.isNotEmpty() || cover.query != null || cover.fragment != null ||
            !Regex("/market-covers/[0-9a-f-]{36}/[0-9]+[.]jpg").matches(cover.encodedPath)) return preset
        return "${preset.orEmpty()}|$cover"
    }

    private fun safeSegment(value: String): Boolean =
        value.isNotEmpty() && value.length <= 256 && value != "." && value != ".." &&
            SEGMENT.matches(value)

    private fun safeRelativeDirectory(value: String): Boolean {
        if (value.isEmpty() || value.length > 768 || value.startsWith('/') || value.endsWith('/')) {
            return false
        }
        return value.split('/').all(::safeSegment)
    }

    private fun safePath(value: String): Boolean {
        if (value.isEmpty() || value.length > 512 || value.startsWith('/') || value.endsWith('/') ||
            value.contains('\\') || value.contains('\u0000')
        ) {
            return false
        }
        return value.split('/').all { it.isNotEmpty() && it != "." && it != ".." && it.length <= 256 }
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).hex()

    private fun ByteArray.hex(): String {
        val digits = "0123456789abcdef"
        val output = StringBuilder(size * 2)
        for (byte in this) {
            val number = byte.toInt() and 0xFF
            output.append(digits[number ushr 4]).append(digits[number and 0x0F])
        }
        return output.toString()
    }

    private companion object {
        const val TAG = "WorkBenchDownloads"
        const val INDEX_DIR = "host-downloads"
        const val CACHE_DIR = "workbench-verifier"
        const val MARKER = ".complete"
        const val ENTRYPOINT = "main.lynx.bundle"
        const val MAX_FILES = 256
        const val MAX_NAME = 80
        const val MAX_TOTAL_BYTES = 512L * 1024L * 1024L
        val SHA256 = Regex("[0-9a-f]{64}")
        val SEGMENT = Regex("[A-Za-z0-9._-]+")
        val ARTWORK = setOf("orbit", "grove", "folio")
    }
}
