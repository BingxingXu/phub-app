package __PACKAGE__

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import java.io.File
import java.security.MessageDigest

/**
 * Local, account-scoped installation registry (spec §4, §6, §12).
 *
 * SQLite owns the authoritative installation rows, the per-service installation
 * generation and blob reference counts. Directories are content-addressed support data:
 * a directory without an `installed` row is never usable, and deleting a row (uninstall)
 * bumps the generation before any file is removed so a concurrent open cannot keep using
 * the old package.
 *
 * File contents may be deduplicated by SHA-256 across accounts; the installation rows and
 * grants never are. Every query filters on `account_id`.
 */
internal class HostServiceRegistry(context: Context) {
    private val appContext = context.applicationContext
    private val helper = object : SQLiteOpenHelper(appContext, DATABASE, null, VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE service_generations (
                    account_id TEXT NOT NULL,
                    service_id TEXT NOT NULL,
                    release_id TEXT NOT NULL,
                    generation INTEGER NOT NULL,
                    PRIMARY KEY (account_id, service_id, release_id)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE service_installations (
                    installation_id TEXT NOT NULL,
                    account_id TEXT NOT NULL,
                    service_id TEXT NOT NULL,
                    release_id TEXT NOT NULL,
                    build_id TEXT NOT NULL,
                    version TEXT NOT NULL,
                    api_version INTEGER NOT NULL,
                    generation INTEGER NOT NULL,
                    status TEXT NOT NULL,
                    directory TEXT NOT NULL,
                    manifest_digest TEXT NOT NULL,
                    api_digest TEXT NOT NULL,
                    profile_digest TEXT NOT NULL,
                    entrypoint TEXT NOT NULL,
                    api_file TEXT NOT NULL,
                    device_profile_file TEXT NOT NULL,
                    code_sha256 TEXT NOT NULL,
                    code_bytes INTEGER NOT NULL,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY (account_id, service_id, release_id)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE service_installation_files (
                    account_id TEXT NOT NULL,
                    service_id TEXT NOT NULL,
                    release_id TEXT NOT NULL,
                    path TEXT NOT NULL,
                    sha256 TEXT NOT NULL,
                    bytes INTEGER NOT NULL,
                    PRIMARY KEY (account_id, service_id, release_id, path)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE service_blobs (
                    sha256 TEXT NOT NULL PRIMARY KEY,
                    bytes INTEGER NOT NULL,
                    refs INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE service_failures (
                    account_id TEXT NOT NULL,
                    service_id TEXT NOT NULL,
                    reason TEXT NOT NULL,
                    at INTEGER NOT NULL,
                    PRIMARY KEY (account_id, service_id)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE service_active (
                    account_id TEXT NOT NULL,
                    service_id TEXT NOT NULL,
                    release_id TEXT NOT NULL,
                    PRIMARY KEY (account_id, service_id)
                )
                """.trimIndent(),
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // Installation state is recoverable from the distribution; an unexpected schema
            // bump drops local rows instead of attempting a lossy migration.
            for (table in listOf(
                "service_generations",
                "service_installations",
                "service_installation_files",
                "service_blobs",
                "service_failures",
                "service_active",
            )) {
                db.execSQL("DROP TABLE IF EXISTS $table")
            }
            onCreate(db)
        }
    }

    private val root = File(appContext.filesDir, "miniservices")
    private val blobRoot = File(root, "blobs")
    private val installRoot = File(root, "installed")
    private val tempRoot = File(root, "tmp")

    fun blobFile(sha256: String): File {
        requireSha(sha256)
        return File(blobRoot, sha256)
    }

    fun tempDirectory(name: String): File = File(tempRoot, name)

    fun installDirectory(accountId: String, serviceId: String, releaseId: String): File =
        File(File(File(installRoot, accountSegment(accountId)), serviceId), releaseId)

    /**
     * Current generation for one installed release; `0` before the first install.
     * Generations only increase, including across an uninstall, so a stale verification
     * can never be reused for a package that a concurrent uninstall removed.
     */
    @Synchronized
    fun generation(accountId: String, serviceId: String, releaseId: String): Long {
        requireAccount(accountId)
        requireUuid(serviceId)
        requireUuid(releaseId)
        return generationLocked(helper.readableDatabase, accountId, serviceId, releaseId)
    }

    @Synchronized
    fun installed(accountId: String, serviceId: String): List<ServiceInstalledRecord> {
        requireAccount(accountId)
        requireUuid(serviceId)
        return readRecords(
            helper.readableDatabase,
            "account_id = ? AND service_id = ? AND status = ?",
            arrayOf(accountId, serviceId, STATUS_INSTALLED),
        )
    }

    @Synchronized
    fun record(accountId: String, serviceId: String, releaseId: String): ServiceInstalledRecord? {
        requireAccount(accountId)
        requireUuid(serviceId)
        requireUuid(releaseId)
        return readRecords(
            helper.readableDatabase,
            "account_id = ? AND service_id = ? AND release_id = ?",
            arrayOf(accountId, serviceId, releaseId),
        ).firstOrNull()
    }

    @Synchronized
    fun installedReleases(accountId: String): List<ServiceInstalledRecord> {
        requireAccount(accountId)
        return readRecords(
            helper.readableDatabase,
            "account_id = ? AND status = ?",
            arrayOf(accountId, STATUS_INSTALLED),
        )
    }

    @Synchronized
    fun activeRelease(accountId: String, serviceId: String): String? {
        requireAccount(accountId)
        helper.readableDatabase.rawQuery(
            "SELECT release_id FROM service_active WHERE account_id = ? AND service_id = ?",
            arrayOf(accountId, serviceId),
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    @Synchronized
    fun pinActive(accountId: String, serviceId: String, releaseId: String) {
        requireAccount(accountId)
        requireUuid(serviceId)
        requireUuid(releaseId)
        helper.writableDatabase.insertWithOnConflict(
            "service_active",
            null,
            ContentValues().apply {
                put("account_id", accountId)
                put("service_id", serviceId)
                put("release_id", releaseId)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    @Synchronized
    fun clearActive(accountId: String, serviceId: String) {
        requireAccount(accountId)
        helper.writableDatabase.delete(
            "service_active",
            "account_id = ? AND service_id = ?",
            arrayOf(accountId, serviceId),
        )
    }

    @Synchronized
    fun failure(accountId: String, serviceId: String): String? {
        requireAccount(accountId)
        helper.readableDatabase.rawQuery(
            "SELECT reason FROM service_failures WHERE account_id = ? AND service_id = ?",
            arrayOf(accountId, serviceId),
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    @Synchronized
    fun markFailed(accountId: String, serviceId: String, reason: String, at: Long = System.currentTimeMillis()) {
        requireAccount(accountId)
        helper.writableDatabase.insertWithOnConflict(
            "service_failures",
            null,
            ContentValues().apply {
                put("account_id", accountId)
                put("service_id", serviceId)
                put("reason", reason.take(240))
                put("at", at)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    /**
     * Atomically installs or replaces one account's record. The caller must pass the
     * generation it observed before downloading: an uninstall that happened in between
     * invalidates the commit instead of resurrecting the old package.
     */
    @Synchronized
    fun commitInstall(
        record: ServiceInstalledRecord,
        blobs: Map<String, Int>,
        expectedGeneration: Long,
        now: Long = System.currentTimeMillis(),
    ): ServiceInstalledRecord {
        requireAccount(record.accountId)
        requireUuid(record.serviceId)
        requireUuid(record.releaseId)
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val current = generationLocked(db, record.accountId, record.serviceId, record.releaseId)
            if (current != expectedGeneration) {
                throw HostServiceException("installation_invalid", "installation generation changed during download")
            }
            val next = current + 1
            writeGeneration(db, record.accountId, record.serviceId, record.releaseId, next)
            val committed = record.copy(generation = next, status = STATUS_INSTALLED)
            val previousShas = HashSet<String>()
            db.rawQuery(
                "SELECT DISTINCT sha256 FROM service_installation_files " +
                    "WHERE account_id = ? AND service_id = ? AND release_id = ?",
                arrayOf(committed.accountId, committed.serviceId, committed.releaseId),
            ).use { cursor ->
                while (cursor.moveToNext()) previousShas += cursor.getString(0)
            }

            db.delete(
                "service_installation_files",
                "account_id = ? AND service_id = ? AND release_id = ?",
                arrayOf(committed.accountId, committed.serviceId, committed.releaseId),
            )
            db.insertWithOnConflict(
                "service_installations",
                null,
                ContentValues().apply {
                    put("installation_id", committed.installationId)
                    put("account_id", committed.accountId)
                    put("service_id", committed.serviceId)
                    put("release_id", committed.releaseId)
                    put("build_id", committed.buildId)
                    put("version", committed.version)
                    put("api_version", committed.apiVersion)
                    put("generation", committed.generation)
                    put("status", committed.status)
                    put("directory", committed.directory)
                    put("manifest_digest", committed.manifestDigest)
                    put("api_digest", committed.apiDigest)
                    put("profile_digest", committed.profileDigest)
                    put("entrypoint", committed.entrypoint)
                    put("api_file", committed.apiFile)
                    put("device_profile_file", committed.deviceProfileFile)
                    put("code_sha256", committed.codeSha256)
                    put("code_bytes", committed.codeBytes)
                    put("created_at", now)
                    put("updated_at", now)
                },
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            for ((path, sha256) in committed.files) {
                val bytes = committed.fileBytes[path]
                    ?: throw HostServiceException("installation_invalid", "missing byte count for $path")
                db.insertWithOnConflict(
                    "service_installation_files",
                    null,
                    ContentValues().apply {
                        put("account_id", committed.accountId)
                        put("service_id", committed.serviceId)
                        put("release_id", committed.releaseId)
                        put("path", path)
                        put("sha256", sha256)
                        put("bytes", bytes)
                    },
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }
            // Reference counts are the number of distinct installations that use a blob.
            // Only additions and removals change them, so reinstalling identical content is
            // idempotent instead of leaking +1 per attempt.
            val nextShas = committed.files.values.toSet()
            for (sha256 in nextShas - previousShas) {
                val bytes = blobs[sha256]
                    ?: throw HostServiceException("installation_invalid", "missing blob size for $sha256")
                db.execSQL(
                    "INSERT INTO service_blobs (sha256, bytes, refs) VALUES (?, ?, 1) " +
                        "ON CONFLICT(sha256) DO UPDATE SET refs = refs + 1",
                    arrayOf<Any>(sha256, bytes),
                )
            }
            for (sha256 in previousShas - nextShas) {
                decrementBlobRef(db, sha256)
            }
            db.delete(
                "service_failures",
                "account_id = ? AND service_id = ?",
                arrayOf(committed.accountId, committed.serviceId),
            )
            db.setTransactionSuccessful()
            return committed
        } finally {
            db.endTransaction()
        }
    }

    /** Result of an atomic row removal: directories and blobs to delete afterwards. */
    internal data class ServiceRemoval(
        val records: List<ServiceInstalledRecord>,
        val releasedBlobs: Set<String>,
    )

    /**
     * Removes every installed release of one service for one account and bumps the
     * generation in the same transaction. Blob references are also decremented in that
     * transaction, so a crash cannot leak them. Returned records describe directories that
     * still need deleting; a crash before deletion only leaves swept orphans.
     */
    @Synchronized
    fun beginRemoval(accountId: String, serviceId: String): ServiceRemoval {
        requireAccount(accountId)
        requireUuid(serviceId)
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val records = readRecords(
                db,
                "account_id = ? AND service_id = ?",
                arrayOf(accountId, serviceId),
            )
            val released = HashSet<String>()
            for (record in records) {
                for (sha256 in record.files.values.toSet()) {
                    val remaining = db.rawQuery(
                        "SELECT refs FROM service_blobs WHERE sha256 = ?",
                        arrayOf(sha256),
                    ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
                    if (remaining <= 1) {
                        db.delete("service_blobs", "sha256 = ?", arrayOf(sha256))
                        released += sha256
                    } else {
                        db.execSQL(
                            "UPDATE service_blobs SET refs = refs - 1 WHERE sha256 = ?",
                            arrayOf(sha256),
                        )
                    }
                }
            }
            // Keep the bumped generation rows after deleting the install rows so a
            // reinstall continues to increase and an interleaved open still fails.
            for (record in records) {
                writeGeneration(
                    db,
                    accountId,
                    serviceId,
                    record.releaseId,
                    generationLocked(db, accountId, serviceId, record.releaseId) + 1,
                )
            }
            db.delete(
                "service_installations",
                "account_id = ? AND service_id = ?",
                arrayOf(accountId, serviceId),
            )
            db.delete(
                "service_installation_files",
                "account_id = ? AND service_id = ?",
                arrayOf(accountId, serviceId),
            )
            db.delete("service_active", "account_id = ? AND service_id = ?", arrayOf(accountId, serviceId))
            db.delete("service_failures", "account_id = ? AND service_id = ?", arrayOf(accountId, serviceId))
            db.setTransactionSuccessful()
            return ServiceRemoval(records, released)
        } finally {
            db.endTransaction()
        }
    }

    private fun decrementBlobRef(db: SQLiteDatabase, sha256: String) {
        val remaining = db.rawQuery(
            "SELECT refs FROM service_blobs WHERE sha256 = ?",
            arrayOf(sha256),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
        if (remaining <= 1) {
            db.delete("service_blobs", "sha256 = ?", arrayOf(sha256))
        } else {
            db.execSQL("UPDATE service_blobs SET refs = refs - 1 WHERE sha256 = ?", arrayOf(sha256))
        }
    }

    fun deleteInstallDirectories(records: List<ServiceInstalledRecord>) {
        for (record in records) {
            runCatching {
                val directory = File(record.directory)
                if (isInside(installRoot, directory) && directory.exists()) directory.deleteRecursively()
            }.onFailure { Log.w(TAG, "could not delete installation directory") }
        }
    }

    fun deleteBlobs(shas: Set<String>) {
        for (sha256 in shas) {
            runCatching {
                val file = blobFile(sha256)
                if (file.isFile) file.delete()
            }.onFailure { Log.w(TAG, "could not delete content blob") }
        }
    }

    /**
     * Best-effort startup cleanup. Only entries older than [minAgeMs] are considered, so a
     * sweep that races with an in-flight download cannot delete its temp directory or a
     * blob that will be referenced when its transaction commits. Never touches a package
     * the database still considers installed.
     */
    fun sweepOrphans(
        minAgeMs: Long = DEFAULT_SWEEP_AGE_MS,
        now: Long = System.currentTimeMillis(),
    ) {
        val cutoff = now - minAgeMs
        fun stale(file: File): Boolean {
            val modified = file.lastModified()
            return modified > 0L && modified <= cutoff
        }

        runCatching {
            tempRoot.listFiles()?.forEach { if (stale(it)) it.deleteRecursively() }

            val referenced = HashSet<String>()
            helper.readableDatabase.rawQuery("SELECT sha256, refs FROM service_blobs", null).use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getInt(1) > 0) referenced += cursor.getString(0)
                }
            }
            blobRoot.listFiles()?.forEach { file ->
                if (file.isFile && stale(file) && file.name !in referenced) file.delete()
            }

            val installedDirectories = HashSet<String>()
            val verifiedServiceDirectories = HashSet<String>()
            for (record in allInstalledRecords()) {
                installedDirectories += File(record.directory).absolutePath
                if (verifies(record)) {
                    File(record.directory).parentFile?.absolutePath?.let { verifiedServiceDirectories += it }
                }
            }
            installRoot.listFiles()?.forEach { account ->
                account.listFiles()?.forEach { service ->
                    service.listFiles()?.forEach { release ->
                        when {
                            release.name.startsWith(".staging-") -> {
                                if (stale(release)) release.deleteRecursively()
                            }

                            // A crash between swap and commit can leave the previous
                            // installation only in `.old-*`. Keep it unless the live target
                            // for this service exists and fully verifies.
                            release.name.startsWith(".old-") -> {
                                if (stale(release) &&
                                    service.absolutePath in verifiedServiceDirectories
                                ) {
                                    release.deleteRecursively()
                                }
                            }

                            release.isDirectory && stale(release) &&
                                release.absolutePath !in installedDirectories -> {
                                release.deleteRecursively()
                            }
                        }
                    }
                    if (service.listFiles()?.isEmpty() == true) service.delete()
                }
                if (account.name != LOCK_DIRECTORY && account.listFiles()?.isEmpty() == true) {
                    account.delete()
                }
            }
        }.onFailure { Log.w(TAG, "installation sweep failed") }
    }

    @Synchronized
    fun allInstalledRecords(): List<ServiceInstalledRecord> =
        readRecords(helper.readableDatabase, "status = ?", arrayOf(STATUS_INSTALLED))

    /**
     * Per-service cross-process lock file. It serializes every release of one service for
     * one account, so an uninstall cannot race a commit of a sibling release, and grant
     * cleanup/pruning can share the same serialization boundary. It is never installation
     * content.
     */
    fun lockFile(accountId: String, serviceId: String): File {
        requireAccount(accountId)
        requireUuid(serviceId)
        return File(
            File(installRoot, LOCK_DIRECTORY),
            accountSegment(accountId) + "-" + serviceId + ".lock",
        )
    }

    /** Full content check used before deleting a `.old-*` backup. */
    private fun verifies(record: ServiceInstalledRecord): Boolean {
        val directory = File(record.directory)
        if (!directory.isDirectory || record.files.size !in 1..HostServicePolicy.MAX_SERVICE_FILES) {
            return false
        }
        for ((path, sha256) in record.files) {
            val file = File(directory, path)
            val expectedBytes = record.fileBytes[path]?.toLong() ?: return false
            if (!file.isFile || file.length() != expectedBytes) return false
            val digest = try {
                MessageDigest.getInstance("SHA-256").also { digest ->
                    file.inputStream().buffered().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            digest.update(buffer, 0, read)
                        }
                    }
                }.digest()
            } catch (_: Exception) {
                return false
            }
            if (hex(digest) != sha256) return false
        }
        return true
    }

    private fun hex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val output = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            output.append(digits[value ushr 4]).append(digits[value and 0x0F])
        }
        return output.toString()
    }

    private fun generationLocked(
        db: SQLiteDatabase,
        accountId: String,
        serviceId: String,
        releaseId: String,
    ): Long = db.rawQuery(
        "SELECT generation FROM service_generations " +
            "WHERE account_id = ? AND service_id = ? AND release_id = ?",
        arrayOf(accountId, serviceId, releaseId),
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0L }

    private fun writeGeneration(
        db: SQLiteDatabase,
        accountId: String,
        serviceId: String,
        releaseId: String,
        generation: Long,
    ) {
        db.insertWithOnConflict(
            "service_generations",
            null,
            ContentValues().apply {
                put("account_id", accountId)
                put("service_id", serviceId)
                put("release_id", releaseId)
                put("generation", generation)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    private fun readRecords(db: SQLiteDatabase, selection: String, args: Array<String>): List<ServiceInstalledRecord> {
        val rows = ArrayList<PendingRow>()
        db.rawQuery(
            "SELECT installation_id, account_id, service_id, release_id, build_id, version, " +
                "api_version, generation, status, directory, manifest_digest, api_digest, " +
                "profile_digest, entrypoint, api_file, device_profile_file, code_sha256, code_bytes " +
                "FROM service_installations WHERE $selection",
            args,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                rows += PendingRow(
                    installationId = cursor.getString(0),
                    accountId = cursor.getString(1),
                    serviceId = cursor.getString(2),
                    releaseId = cursor.getString(3),
                    buildId = cursor.getString(4),
                    version = cursor.getString(5),
                    apiVersion = cursor.getInt(6),
                    generation = cursor.getLong(7),
                    status = cursor.getString(8),
                    directory = cursor.getString(9),
                    manifestDigest = cursor.getString(10),
                    apiDigest = cursor.getString(11),
                    profileDigest = cursor.getString(12),
                    entrypoint = cursor.getString(13),
                    apiFile = cursor.getString(14),
                    deviceProfileFile = cursor.getString(15),
                    codeSha256 = cursor.getString(16),
                    codeBytes = cursor.getInt(17),
                )
            }
        }
        return rows.map { row ->
            val files = LinkedHashMap<String, String>()
            val bytes = LinkedHashMap<String, Int>()
            db.rawQuery(
                "SELECT path, sha256, bytes FROM service_installation_files " +
                    "WHERE account_id = ? AND service_id = ? AND release_id = ? ORDER BY path",
                arrayOf(row.accountId, row.serviceId, row.releaseId),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val path = cursor.getString(0)
                    files[path] = cursor.getString(1)
                    bytes[path] = cursor.getInt(2)
                }
            }
            row.toRecord(files, bytes)
        }
    }

    private fun isInside(root: File, child: File): Boolean {
        val parent = root.absolutePath + File.separator
        return child.absolutePath.startsWith(parent)
    }

    private fun accountSegment(accountId: String): String =
        HostServicePolicy.sha256Hex(accountId.toByteArray(Charsets.UTF_8)).take(32)

    private fun requireAccount(accountId: String) {
        if (accountId.isEmpty() || accountId.length > 128) {
            throw HostServiceException("permission_denied", "account id is missing or invalid")
        }
    }

    private fun requireUuid(value: String) {
        if (!UUID.matches(value)) throw HostServiceException("invalid_params", "service identifiers must be UUIDs")
    }

    private fun requireSha(value: String) {
        if (!SHA256.matches(value)) throw HostServiceException("invalid_params", "blob digest must be lowercase hex")
    }

    private data class PendingRow(
        val installationId: String,
        val accountId: String,
        val serviceId: String,
        val releaseId: String,
        val buildId: String,
        val version: String,
        val apiVersion: Int,
        val generation: Long,
        val status: String,
        val directory: String,
        val manifestDigest: String,
        val apiDigest: String,
        val profileDigest: String,
        val entrypoint: String,
        val apiFile: String,
        val deviceProfileFile: String,
        val codeSha256: String,
        val codeBytes: Int,
    ) {
        fun toRecord(files: Map<String, String>, bytes: Map<String, Int>) = ServiceInstalledRecord(
            installationId = installationId,
            accountId = accountId,
            serviceId = serviceId,
            releaseId = releaseId,
            buildId = buildId,
            version = version,
            apiVersion = apiVersion,
            generation = generation,
            status = status,
            directory = directory,
            manifestDigest = manifestDigest,
            apiDigest = apiDigest,
            profileDigest = profileDigest,
            entrypoint = entrypoint,
            apiFile = apiFile,
            deviceProfileFile = deviceProfileFile,
            codeSha256 = codeSha256,
            codeBytes = codeBytes,
            files = files,
            fileBytes = bytes,
        )
    }

    companion object {
        private const val TAG = "HostServiceRegistry"
        private const val DATABASE = "host_services.db"
        private const val VERSION = 1
        private const val STATUS_INSTALLED = "installed"
        private const val DEFAULT_SWEEP_AGE_MS = 60L * 60L * 1000L
        private const val LOCK_DIRECTORY = ".locks"
        private val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val SHA256 = Regex("[0-9a-f]{64}")
    }
}
