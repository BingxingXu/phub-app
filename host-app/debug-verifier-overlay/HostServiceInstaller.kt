package __PACKAGE__

import android.content.Context
import android.os.Build
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Downloads, verifies and registers one MiniService release (spec §6, §12).
 *
 * Order is fixed: validate the resolved build/range/admission, download into a private temp
 * directory, check every file's same-origin URL, path, byte count and SHA-256, validate the
 * API and device profile, stage content-addressed blobs and re-hash them, write the
 * account-scoped install grant, then swap the directory and commit the SQLite record in one
 * transaction. Nothing is observable as `installed` before that order completes.
 *
 * `verifyInstalled` always consults the online policy machine: a missing or unknown policy
 * fails closed (limited stop only) instead of silently skipping the gate.
 */
internal class HostServiceInstaller(
    context: Context,
    private val registry: HostServiceRegistry,
    http: OkHttpClient = OkHttpClient(),
    private val secureStore: HostSecureStore = HostSecureStore(
        context,
        "workbench_service_grants",
        "phub-service-install-grants",
    ),
    private val androidApi: Int = Build.VERSION.SDK_INT,
    private val hostProtocol: Int = HostServiceManifestPolicy.HOST_SERVICE_PROTOCOL,
    private val policy: HostServicePolicyMachine = HostServicePolicyMachine(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val switches by lazy { context.getSharedPreferences("device-service-switches", Context.MODE_PRIVATE) }
    // Keep previously bound devices usable across the upgrade. This preference
    // never replaces the signed policy and device grant checked at open.
    private val deviceContext = context.applicationContext
    fun deviceEnabled(account: String, id: String): Boolean {
        val key = "$account:$id"
        if (switches.contains(key)) return switches.getBoolean(key, false)
        return BindingStore(deviceContext).load(account).any { it.serviceId == id }
    }

    fun setDeviceEnabled(account: String, id: String, enabled: Boolean) {
        check(switches.edit().putBoolean("$account:$id", enabled).commit())
    }

    /** Local snapshot only. Never install, start or renew a service just to render a list. */
    internal fun inventory(accountId: String): List<Pair<ServiceInstalledRecord, Boolean>> =
        registry.installedReleases(accountId).groupBy { it.serviceId }.map { (id, releases) ->
            val pinned = registry.activeRelease(accountId, id)
            val record = inventoryRelease(releases, pinned)
            val allowed = policy.decision(accountId, id, clock()).allowsNewOpen
            record to inventoryEnabled(allowed, pinned, record.releaseId)
        }

    private val downloadClient = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS)
        .build()
    private val grants: HostGrantStore = SecureStoreGrants(secureStore)
    private val inFlight = ConcurrentHashMap<String, HostInstallPhase>()

    /**
     * Called after an authenticated manifest policy snapshot is applied. The host broker
     * sets this to run the immediate revoke/stop path; unset when the installer is used
     * standalone in tests.
     */
    internal var policyListener: ((accountId: String, serviceId: String) -> Unit)? = null

    init {
        // Clean leftovers from a previous process before serving new installs. The sweep
        // ignores recent files, so it cannot remove an in-flight temp directory. Grants are
        // pruned to the installations that actually committed.
        runCatching {
            registry.sweepOrphans()
            val validScopes = registry.allInstalledRecords().mapTo(HashSet()) { record ->
                HostServiceAuthorizations.scope(
                    record.accountId,
                    record.serviceId,
                    record.releaseId,
                    record.installationId,
                )
            }
            secureStore.pruneGrants(validScopes)
        }
    }

    /**
     * Local status for the host panel and the SDK's pre-open check. It never downloads and
     * never upgrades: `requestInstall` is a separate, user-initiated operation.
     */
    fun getInstallation(accountId: String, dependency: ServiceDependency): ServiceInstallationStatus {
        HostServiceDependencies.validate(dependency)
        val key = serviceKey(accountId, dependency.serviceId)
        val phase = inFlight[key]
        val records = registry.installed(accountId, dependency.serviceId)
        val installedVersions = records
            .sortedByDescending { HostServiceVersions.parse(it.version) }
            .map { it.version }
        val selection = HostServiceVersionSelection.select(
            dependency,
            records.map { installedVersion(it) },
            registry.activeRelease(accountId, dependency.serviceId),
        )
        val compatible = (selection as? ServiceVersionSelection.Selected)?.version
        val reason = when (selection) {
            is ServiceVersionSelection.None -> selection.reason
            is ServiceVersionSelection.Conflict -> selection.reason
            is ServiceVersionSelection.Selected -> null
        }
        val failure = registry.failure(accountId, dependency.serviceId)
        val status = when {
            phase == HostInstallPhase.DOWNLOADING -> "downloading"
            phase == HostInstallPhase.VERIFYING -> "verifying"
            records.isNotEmpty() -> "installed"
            failure != null -> "failed"
            else -> "absent"
        }
        return ServiceInstallationStatus(
            serviceId = dependency.serviceId,
            status = status,
            installedVersions = installedVersions,
            compatibleVersion = compatible,
            reason = reason ?: if (status == "failed") failure else null,
        )
    }

    // Use the same decision for the preview and the actual transaction. Never
    // expose the session token, raw download URL or worker capabilities to FFI.
    fun requireRelease(manifest: ServiceManifest, expectation: ServiceInstallExpectation,
                       requested: String, authenticated: Boolean, now: Long = clock()) {
        fun HostPolicyAdmission.wireName() = name.lowercase().replace('_','-')
        val expected = JSONObject().put("serviceId",expectation.serviceId)
            .put("releaseId",expectation.releaseId).put("buildId",expectation.buildId)
            .put("version",expectation.resolvedVersion).put("apiVersion",expectation.apiVersion)
            .put("admission",expectation.admission?.wireName())
        val actual = JSONObject().put("serviceId",manifest.serviceId)
            .put("releaseId",manifest.releaseId).put("buildId",manifest.buildId)
            .put("version",manifest.version).put("apiVersion",manifest.apiVersion)
            .put("admission",manifest.policy.admission.wireName())
        val code = HostCore.call("serviceRelease",JSONObject().put("expected",expected).put("actual",actual)
            .put("requested",requested).put("range",expectation.versionRange)
            .put("verified",expectation.admissionVerified).put("authenticated",authenticated)
            .put("state",manifest.policy.state.name.lowercase()).put("now",now)
            .put("until",manifest.policy.validUntilEpochMs)).getString("code")
        if (code != "ok") throw HostServiceException(code,"service release is not installable")
    }

    /**
     * Installs the exact release described by [manifest] and [expectation]. The expectation
     * is mandatory: it carries the build-declared range/API/build id, so a resolved release
     * outside the caller's dependency fails with `version_mismatch` before any download.
     */
    fun install(
        accountId: String,
        manifest: ServiceManifest,
        expectation: ServiceInstallExpectation,
        accessToken: String = "",
        cancellation: HostInstallCancellation? = null,
        current: () -> Boolean = { true },
    ): ServiceInstallation {
        fun checkRequest() {
            cancellation?.check()
            if (!current()) throw HostServiceException("cancelled", "installation scope expired")
        }
        checkRequest()
        requireAccount(accountId)
        cancellation?.check()
        HostServicePolicy.requireApiSupported(androidApi)
        val now = clock()
        requireRelease(manifest,expectation,expectation.serviceId,accessToken.isNotEmpty(),now)
        if (manifest.runtimeAbi != HostServiceManifestPolicy.RUNTIME_ABI || manifest.minAndroidApi > androidApi) {
            throw HostServiceException("host_incompatible", "service runtime is not compatible with this host")
        }
        if (manifest.minHostServiceProtocol > hostProtocol) {
            throw HostServiceException("host_incompatible", "service needs a newer host protocol")
        }
        val key = serviceKey(accountId, manifest.serviceId)
        val lock = serviceLock(accountId, manifest.serviceId)
        val commitPolicy = {
            // Apply the verified snapshot only after the installation transaction commits,
            // using the commit-time clock: a long download must not pre-age the lease.
            policy.apply(accountId, manifest.serviceId, manifest.policy, clock())
            policyListener?.invoke(accountId, manifest.serviceId)
        }
        synchronized(lock) {
            val existing = registry.record(accountId, manifest.serviceId, manifest.releaseId)
            if (existing != null &&
                existing.status == "installed" &&
                existing.manifestDigest == manifest.manifestDigest &&
                grantIsValid(existing)
            ) {
                commitPolicy()
                return ServiceInstallation(
                    existing.installationId,
                    existing.serviceId,
                    existing.releaseId,
                    existing.version,
                    existing.apiVersion,
                )
            }

            val installationId = UUID.randomUUID().toString()
            val expectedGeneration = registry.generation(
                accountId,
                manifest.serviceId,
                manifest.releaseId,
            )
            val transaction = HostInstallTransaction(
                grants = grants,
                accountId = accountId,
                serviceId = manifest.serviceId,
                releaseId = manifest.releaseId,
                installationId = installationId,
            )
            val critical = HostInstallLockScope()
            inFlight[key] = HostInstallPhase.DOWNLOADING
            transaction.state.beginDownload()
            var temp: File? = null
            var staging: File? = null
            var backup: File? = null
            var target: File? = null

            fun abort(reason: String, recordFailure: Boolean = true) {
                if (transaction.isCommitted) {
                    // The row and directory are already committed; a later failure (state
                    // bookkeeping, logging, cleanup) must not delete or unauthorize them.
                    Log.w(TAG, "post-commit failure left the installation intact: $reason")
                    return
                }
                // Compensating work must run inside the same release lock as the swap; a
                // concurrent attempt must not commit between a failure and this rollback.
                critical.requireHeld()
                if (recordFailure) {
                    runCatching { registry.markFailed(accountId, manifest.serviceId, reason) }
                        .onFailure { Log.w(TAG, "could not record the install failure") }
                }
                val swapped = transaction.rollback()
                restore(accountId, manifest, installationId, expectedGeneration, swapped, backup, target)
            }

            return withCrossProcessLock(accountId, manifest.serviceId, critical) {
                try {
                    cancellation?.check()
                    val workDir = registry.tempDirectory("install-" + UUID.randomUUID().toString())
                    temp = workDir
                    if (!workDir.mkdirs()) throw HostServiceException("installation_invalid", "cannot create temp directory")
                    val expected = manifest.files.associateBy { it.path }
                    for (file in manifest.files) {
                        cancellation?.check()
                        if (!file.url.startsWith(manifest.origin + "/")) {
                            throw HostServiceException("installation_invalid", "file URL left the manifest origin")
                        }
                        val output = File(workDir, file.path)
                        download(file, output, accessToken, cancellation)
                    }
                    cancellation?.check()
                    if (relativePaths(workDir) != expected.keys) {
                        throw HostServiceException("installation_invalid", "downloaded files do not match the manifest")
                    }

                    inFlight[key] = HostInstallPhase.VERIFYING
                    transaction.state.beginVerification()
                    cancellation?.check()
                    val entry = manifest.file(manifest.entrypoint)
                        ?: throw HostServiceException("installation_invalid", "entrypoint is missing")
                    val code = File(workDir, manifest.entrypoint).readBytes()
                    HostServicePolicy.validateCode(code, entry.bytes, entry.sha256)
                    val apiJson = File(workDir, manifest.apiFile).readBytes()
                    val profileJson = manifest.deviceProfileFile.takeIf { it.isNotEmpty() }
                        ?.let { File(workDir, it).readBytes() }
                    HostServiceApiContractParser.parse(apiJson)
                    if (profileJson != null) {
                        val profile = HostServiceDeviceProfileParser.parse(profileJson)
                        requireProfileMatchesCapabilities(manifest, profile)
                    }
                    cancellation?.check()

                    for (file in manifest.files) {
                        cancellation?.check()
                        val blob = registry.blobFile(file.sha256)
                        if (!blob.isFile || blob.length() != file.bytes.toLong()) {
                            blob.parentFile?.mkdirs()
                            val source = File(workDir, file.path)
                            if (!source.renameTo(blob)) source.copyTo(blob, overwrite = true)
                        }
                    }

                    cancellation?.check()
                    val installTarget = registry.installDirectory(accountId, manifest.serviceId, manifest.releaseId)
                    target = installTarget
                    installTarget.parentFile?.mkdirs()
                    val staged = File(installTarget.parentFile, ".staging-" + UUID.randomUUID())
                    staging = staged
                    if (!staged.mkdirs()) throw HostServiceException("installation_invalid", "cannot stage installation")
                    for (file in manifest.files) {
                        val destination = File(staged, file.path)
                        destination.parentFile?.mkdirs()
                        linkOrCopy(registry.blobFile(file.sha256), destination)
                    }
                    // A hard link only proves the length; content can still be wrong. Re-hash
                    // the staged package before it can replace anything.
                    verifyStagedFiles(staged, manifest, cancellation)
                    cancellation?.check()
                    if (relativePaths(staged) != expected.keys) {
                        throw HostServiceException("installation_invalid", "staged files do not match the manifest")
                    }
                    cancellation?.check()
                    // The grant is written before the destructive directory swap and the DB
                    // commit. It lives in an installation-id scope, so it cannot invalidate
                    // the previous installation's grant if this attempt later fails.
                    val grantStored = transaction.writeGrant(
                        grantPayload(
                            accountId,
                            manifest.serviceId,
                            manifest.releaseId,
                            installationId,
                            expectedGeneration + 1,
                        ),
                    )
                    if (!grantStored) {
                        throw HostServiceException("installation_invalid", "installation grant could not be stored")
                    }
                    cancellation?.check()

                    // Re-check under the release lock: another process must not replace a
                    // newer commit and an uninstall must not be undone.
                    val currentGeneration = registry.generation(
                        accountId,
                        manifest.serviceId,
                        manifest.releaseId,
                    )
                    if (currentGeneration != expectedGeneration) {
                        throw HostServiceException(
                            "installation_invalid",
                            "installation generation changed before commit",
                        )
                    }
                    checkRequest()
                    requireRelease(manifest,expectation,expectation.serviceId,accessToken.isNotEmpty())
                    transaction.swap {
                        if (installTarget.exists()) {
                            val previous = File(installTarget.parentFile, ".old-" + UUID.randomUUID())
                            backup = previous
                            if (!installTarget.renameTo(previous)) {
                                throw HostServiceException("installation_invalid", "cannot replace the previous directory")
                            }
                        }
                        if (!staged.renameTo(installTarget)) {
                            throw HostServiceException("installation_invalid", "cannot commit the installation directory")
                        }
                        staging = null
                    }
                    checkRequest()

                    val committedRecord = transaction.commit {
                        registry.commitInstall(
                            ServiceInstalledRecord(
                                installationId = installationId,
                                accountId = accountId,
                                serviceId = manifest.serviceId,
                                releaseId = manifest.releaseId,
                                buildId = manifest.buildId,
                                version = manifest.version,
                                apiVersion = manifest.apiVersion,
                                generation = expectedGeneration,
                                status = "installed",
                                directory = installTarget.absolutePath,
                                manifestDigest = manifest.manifestDigest,
                                apiDigest = HostServicePolicy.sha256Hex(apiJson),
                                profileDigest = HostServicePolicy.sha256Hex(profileJson ?: ByteArray(0)),
                                entrypoint = manifest.entrypoint,
                                apiFile = manifest.apiFile,
                                deviceProfileFile = manifest.deviceProfileFile,
                                codeSha256 = entry.sha256,
                                codeBytes = code.size,
                                files = manifest.files.associate { it.path to it.sha256 },
                                fileBytes = manifest.files.associate { it.path to it.bytes },
                            ),
                            blobs = manifest.files.associate { it.sha256 to it.bytes },
                            expectedGeneration = expectedGeneration,
                            now = now,
                        )
                    }
                    if (existing != null && existing.installationId != committedRecord.installationId) {
                        // The replaced installation's grant is now unreachable; remove it.
                        clearGrant(
                            HostServiceAuthorizations.scope(
                                accountId,
                                manifest.serviceId,
                                manifest.releaseId,
                                existing.installationId,
                            ),
                        )
                    }
                    backup?.deleteRecursively()
                    backup = null
                    Log.i(TAG, "installed service ${manifest.serviceId} release ${manifest.releaseId}")
                    commitPolicy()
                    ServiceInstallation(
                        committedRecord.installationId,
                        committedRecord.serviceId,
                        committedRecord.releaseId,
                        committedRecord.version,
                        committedRecord.apiVersion,
                    )
                } catch (error: HostServiceException) {
                    abort(error.message ?: error.code, recordFailure = error.code != "cancelled")
                    throw error
                } catch (error: IOException) {
                    abort("download failed", recordFailure = cancellation?.isCancelled != true)
                    throw if (cancellation?.isCancelled == true) {
                        HostServiceException("cancelled", "installation cancelled by the user")
                    } else {
                        HostServiceException("service_unavailable", "service download failed")
                    }
                } catch (error: Throwable) {
                    abort("installation failed")
                    throw HostServiceException("installation_invalid", "service installation failed")
                } finally {
                    inFlight.remove(key)
                    temp?.deleteRecursively()
                    staging?.deleteRecursively()
                    // A leftover backup is intentionally not deleted here: it may hold the
                    // previous installation's verified bytes until the aged sweep confirms
                    // the live target.
                }
            }
        }
    }



    fun requireCurrent(service: VerifiedServiceInstallation) {
        if (registry.generation(service.accountId, service.serviceId, service.releaseId) != service.generation) {
            throw HostServiceException("installation_invalid", "session installation changed")
        }
    }

    /**
     * Proof that the service is actually installed for [accountId]: every declared file is
     * re-read and re-hashed, the entrypoint bytes are returned, the online policy gate is
     * consulted (fail closed), and the generation is checked again after the read so an
     * uninstall cannot win the race.
     */
    fun verifyInstalled(
        accountId: String,
        dependency: ServiceDependency,
        pinnedReleaseId: String? = null,
        /** Existing sessions re-hash files under their policy lease, not a new-open gate. */
        requireOpenPolicy: Boolean = true,
    ): VerifiedServiceInstallation {
        requireAccount(accountId)
        HostServiceDependencies.validate(dependency)
        if (requireOpenPolicy) {
            val decision = policy.decision(accountId, dependency.serviceId, clock())
            if (!decision.allowsNewOpen) {
                throw HostServiceException(decision.reasonCode ?: "policy_expired", "service may not be opened")
            }
        }
        val records = registry.installed(accountId, dependency.serviceId)
        val active = pinnedReleaseId ?: registry.activeRelease(accountId, dependency.serviceId)
        val selection = HostServiceVersionSelection.select(
            dependency,
            records.map { installedVersion(it) },
            active,
        )
        val selected = when (selection) {
            is ServiceVersionSelection.Selected -> selection
            is ServiceVersionSelection.None -> throw HostServiceException(
                selection.reason,
                "no compatible installed service release",
            )

            is ServiceVersionSelection.Conflict -> throw HostServiceException(
                selection.reason,
                "installed service version conflicts with the request",
            )
        }
        val record = registry.record(accountId, dependency.serviceId, selected.releaseId)
            ?: throw HostServiceException("service_not_installed", "service release disappeared")
        val directory = File(record.directory)
        if (!directory.isDirectory) {
            throw HostServiceException("installation_invalid", "installation directory is missing")
        }
        val generation = registry.generation(accountId, record.serviceId, record.releaseId)
        val packageProof = HostInstalledVerification.verify(
            record = record,
            accountId = accountId,
            dependency = dependency,
            currentGeneration = generation,
            actualPaths = relativePaths(directory),
            readFile = { path -> File(directory, path).takeIf { it.isFile }?.readBytes() },
        )
        if (registry.generation(accountId, record.serviceId, record.releaseId) != packageProof.generation) {
            throw HostServiceException("installation_invalid", "installation changed while opening")
        }
        val api = HostServiceApiContractParser.parse(packageProof.apiJson)
        val profile = if (packageProof.profileJson.isEmpty()) {
            HostServiceDeviceProfileParser.NO_DEVICE_PROFILE
        } else {
            HostServiceDeviceProfileParser.parse(packageProof.profileJson)
        }
        return VerifiedServiceInstallation(
            installationId = record.installationId,
            accountId = accountId,
            serviceId = record.serviceId,
            releaseId = record.releaseId,
            buildId = record.buildId,
            version = record.version,
            apiVersion = record.apiVersion,
            generation = packageProof.generation,
            code = packageProof.code,
            codeSha256 = packageProof.codeSha256,
            api = api,
            profile = profile,
            apiJson = packageProof.apiJson,
            profileJson = packageProof.profileJson,
            manifestDigest = record.manifestDigest,
            fileDigests = record.files,
            entrypoint = record.entrypoint,
            apiFile = record.apiFile,
        )
    }

    /**
     * Removes every release of one service for this account. The SQLite rows, generation
     * bumps and blob decrements commit first; directories and unreferenced blobs are
     * deleted afterwards, so an interrupted uninstall can only leave swept orphans.
     */
    fun uninstall(accountId: String, serviceId: String) {
        requireAccount(accountId)
        synchronized(serviceLock(accountId, serviceId)) {
            withCrossProcessLock(accountId, serviceId) {
                uninstallLocked(accountId, serviceId)
            }
        }
    }

    private fun uninstallLocked(accountId: String, serviceId: String) {
        val removal = registry.beginRemoval(accountId, serviceId)
        registry.clearActive(accountId, serviceId)
        registry.deleteInstallDirectories(removal.records)
        registry.deleteBlobs(removal.releasedBlobs)
        for (record in removal.records) {
            // The destructive part is already committed; a grant cleanup failure must not
            // turn a successful uninstall into an error.
            runCatching {
                secureStore.clearScoped(
                    HostServiceAuthorizations.scope(
                        accountId,
                        record.serviceId,
                        record.releaseId,
                        record.installationId,
                    ),
                )
            }.onFailure { Log.w(TAG, "could not clear a grant after uninstall") }
        }
    }


    private fun installedVersion(record: ServiceInstalledRecord): InstalledServiceVersion = InstalledServiceVersion(
        releaseId = record.releaseId,
        version = record.version,
        apiVersion = record.apiVersion,
        authorized = grantIsValid(record),
        stable = true,
    )

    private fun grantIsValid(record: ServiceInstalledRecord): Boolean {
        val raw = runCatching {
            secureStore.readScoped(
                HostServiceAuthorizations.scope(
                    record.accountId,
                    record.serviceId,
                    record.releaseId,
                    record.installationId,
                ),
            )
        }.getOrNull() ?: return false
        val grant = runCatching {
            val json = JSONObject(raw)
            ServiceInstallationGrant(
                accountId = json.getString("accountId"),
                installationId = json.getString("installationId"),
                serviceId = json.getString("serviceId"),
                releaseId = json.getString("releaseId"),
                generation = json.getLong("generation"),
                issuedAtEpochMs = json.getLong("issuedAt"),
            )
        }.getOrNull() ?: return false
        return HostServiceAuthorizations.authorizes(
            grant,
            record.accountId,
            record.serviceId,
            record.releaseId,
            record.installationId,
            record.generation,
        )
    }

    private fun grantPayload(
        accountId: String,
        serviceId: String,
        releaseId: String,
        installationId: String,
        generation: Long,
    ): String {
        val grant = ServiceInstallationGrant(
            accountId,
            installationId,
            serviceId,
            releaseId,
            generation,
            clock(),
        )
        return JSONObject()
            .put("accountId", grant.accountId)
            .put("installationId", grant.installationId)
            .put("serviceId", grant.serviceId)
            .put("releaseId", grant.releaseId)
            .put("generation", grant.generation)
            .put("issuedAt", grant.issuedAtEpochMs)
            .toString()
    }

    private fun clearGrant(scope: String) {
        runCatching { secureStore.clearScoped(scope) }
            .onFailure { Log.w(TAG, "could not clear an installation grant") }
    }

    /**
     * Exclusive cross-process lock around generation re-check, directory swap and SQLite
     * commit. The in-process [processLocks] map is still held around the whole attempt; this
     * file lock closes the remaining race between separate host processes.
     */
    private inline fun <T> withCrossProcessLock(
        accountId: String,
        serviceId: String,
        critical: HostInstallLockScope? = null,
        block: () -> T,
    ): T {
        val lockFile = registry.lockFile(accountId, serviceId)
        lockFile.parentFile?.mkdirs()
        val channel = try {
            FileChannel.open(
                lockFile.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
            )
        } catch (error: IOException) {
            throw HostServiceException("installation_invalid", "could not acquire the installation lock")
        }
        val lock = try {
            channel.lock()
        } catch (error: IOException) {
            runCatching { channel.close() }
            throw HostServiceException("installation_invalid", "could not acquire the installation lock")
        }
        critical?.enter()
        try {
            return block()
        } finally {
            critical?.exit()
            runCatching { lock.release() }
            runCatching { channel.close() }
        }
    }

    private fun download(
        file: ServiceManifestFile,
        destination: File,
        token: String,
        cancellation: HostInstallCancellation?,
    ) {
        cancellation?.check()
        destination.parentFile?.mkdirs()
        val builder = Request.Builder().url(file.url).get().header(HostDirectStorage.HEADER, "migrate")
        if (token.isNotEmpty()) builder.header("Authorization", "Bearer $token")
        val call = downloadClient.hostCall(builder.build())
        val unregister = cancellation?.onCancel { call.cancel() }
        try {
            call.execute().use { response ->
            // 3xx is never followed: a redirect could leave the verified origin.
            if (response.code != 200) {
                throw HostServiceException(
                    "service_unavailable",
                    "download of ${file.path} failed with HTTP ${response.code}",
                )
            }
            val body = response.body
                ?: throw HostServiceException("installation_invalid", "download of ${file.path} was empty")
            if (response.header(HostDirectStorage.HEADER) == null && body.contentLength() > file.bytes.toLong()) {
                throw HostServiceException("installation_invalid", "${file.path} is larger than declared")
            }
            HostDirectStorage.body(response, file.bytes.toLong()).use { copyVerified(file, destination, it, cancellation) }
            }
        } finally {
            unregister?.invoke()
        }
    }

    private fun copyVerified(
        file: ServiceManifestFile, destination: File, input: java.io.InputStream,
        cancellation: HostInstallCancellation?,
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        destination.outputStream().buffered().use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                cancellation?.check()
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > file.bytes.toLong()) {
                    throw HostServiceException("installation_invalid", "${file.path} exceeds its declared size")
                }
                digest.update(buffer, 0, read)
                output.write(buffer, 0, read)
            }
        }
        if (total != file.bytes.toLong()) {
            throw HostServiceException(
                "installation_invalid",
                "${file.path} has $total bytes but the manifest declares ${file.bytes}",
            )
        }
        if (hex(digest.digest()) != file.sha256) {
            throw HostServiceException("installation_invalid", "${file.path} SHA-256 does not match")
        }
    }

    private fun verifyStagedFiles(
        root: File,
        manifest: ServiceManifest,
        cancellation: HostInstallCancellation? = null,
    ) {
        for (file in manifest.files) {
            cancellation?.check()
            val staged = File(root, file.path)
            if (!staged.isFile || staged.length() != file.bytes.toLong()) {
                throw HostServiceException("installation_invalid", "staged ${file.path} has the wrong length")
            }
            if (Files.isSymbolicLink(staged.toPath())) {
                throw HostServiceException("installation_invalid", "staged ${file.path} is a symlink")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            staged.inputStream().buffered().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            if (hex(digest.digest()) != file.sha256) {
                // The blob store held a right-size wrong-content file. Delete it so a retry
                // downloads a fresh copy instead of failing forever on the same bytes.
                discardBlob(file.sha256)
                throw HostServiceException("installation_invalid", "staged ${file.path} SHA-256 does not match")
            }
        }
    }

    private fun discardBlob(sha256: String) {
        runCatching {
            val blob = registry.blobFile(sha256)
            if (blob.isFile) blob.delete()
        }.onFailure { Log.w(TAG, "could not discard a corrupt blob") }
    }

    private fun requireProfileMatchesCapabilities(manifest: ServiceManifest, profile: ServiceDeviceProfile) {
        fun requireContained(declared: List<String>, actual: String?, label: String) {
            if (declared.isEmpty()) return
            if (actual == null || actual.lowercase() !in declared) {
                throw HostServiceException(
                    "installation_invalid",
                    "manifest capabilities.ble.$label does not match the device profile",
                )
            }
        }
        requireContained(manifest.capabilities.serviceUuids, profile.serviceUuid, "serviceUuids")
        requireContained(manifest.capabilities.writeUuids, profile.writeUuid, "writeUuids")
        requireContained(manifest.capabilities.notifyUuids, profile.notifyUuid, "notifyUuids")
        requireContained(manifest.capabilities.readUuids, profile.readUuid, "readUuids")
    }

    /** Relative file paths under [root]; symlinks and special files are rejected. */
    private fun relativePaths(root: File): Set<String> {
        val base = root.absoluteFile
        val result = HashSet<String>()
        base.walkTopDown().forEach { file ->
            if (file == base) return@forEach
            val path = file.toPath()
            if (Files.isSymbolicLink(path)) {
                throw HostServiceException("installation_invalid", "installation contains a symlink")
            }
            if (file.isDirectory) return@forEach
            if (!file.isFile) {
                throw HostServiceException("installation_invalid", "installation contains a special file")
            }
            result += file.relativeTo(base).invariantSeparatorsPath
        }
        return result
    }

    private fun linkOrCopy(source: File, destination: File) {
        val linked = runCatching {
            if (destination.exists()) destination.delete()
            Files.createLink(destination.toPath(), source.toPath())
        }.isSuccess
        if (!linked) source.copyTo(destination, overwrite = true)
    }

    /**
     * Applies the pure rollback decision while the release lock is still held. Before a
     * successful swap the target is never deleted or renamed. After a swap, a newer
     * committed row keeps the target; otherwise the backup is restored. The backup is kept
     * if either filesystem step fails.
     */
    private fun restore(
        accountId: String,
        manifest: ServiceManifest,
        installationId: String,
        expectedGeneration: Long,
        swapped: Boolean,
        backup: File?,
        target: File?,
    ) {
        if (target == null) return
        val committedNow = registry.record(accountId, manifest.serviceId, manifest.releaseId)
        val action = HostInstallRollback.decide(
            swapped = swapped,
            targetExists = target.exists(),
            backupExists = backup?.exists() == true,
            attemptInstallationId = installationId,
            attemptExpectedGeneration = expectedGeneration,
            committed = committedNow,
            targetPath = target.absolutePath,
        )
        when (action) {
            HostRollbackAction.KEEP_TARGET -> Unit
            HostRollbackAction.RESTORE_BACKUP -> {
                val saved = backup ?: return
                if (target.exists() && !target.deleteRecursively()) {
                    // Keep the backup; losing both copies is worse than an orphan target.
                    Log.w(TAG, "could not clear the failed target; backup kept")
                    return
                }
                if (!saved.renameTo(target)) {
                    Log.w(TAG, "could not restore the previous installation; backup kept")
                }
            }

            HostRollbackAction.DELETE_TARGET -> {
                if (target.exists()) target.deleteRecursively()
            }
        }
    }

    private fun serviceKey(accountId: String, serviceId: String): String =
        HostServicePolicy.sha256Hex("$accountId\u0000$serviceId".toByteArray(Charsets.UTF_8))

    private fun serviceLock(accountId: String, serviceId: String): Any =
        processLocks.computeIfAbsent(serviceKey(accountId, serviceId)) { Any() }

    private fun requireAccount(accountId: String) {
        if (accountId.isEmpty() || accountId.length > 128) {
            throw HostServiceException("permission_denied", "account id is missing or invalid")
        }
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

    companion object {
        private const val TAG = "HostServiceInstaller"

        /**
         * Process-wide per-service lock. It covers grant write, directory swap and the
         * SQLite commit across every installer instance, not just one object.
         */
        private val processLocks = ConcurrentHashMap<String, Any>()
    }
}

private class SecureStoreGrants(private val store: HostSecureStore) : HostGrantStore {
    override fun write(scope: String, value: String): Boolean = store.writeScoped(scope, value)

    override fun read(scope: String): String? = store.readScoped(scope)

    override fun clear(scope: String) {
        store.clearScoped(scope)
    }
}

/** Verified bytes plus the exact contracts that were parsed from those bytes. */
internal class VerifiedServiceInstallation(
    val installationId: String,
    val accountId: String,
    val serviceId: String,
    val releaseId: String,
    val buildId: String,
    val version: String,
    val apiVersion: Int,
    val generation: Long,
    val code: ByteArray,
    val codeSha256: String,
    val api: ServiceApiContract,
    val profile: ServiceDeviceProfile,
    val apiJson: ByteArray,
    val profileJson: ByteArray,
    val manifestDigest: String,
    val fileDigests: Map<String, String> = emptyMap(),
    val entrypoint: String = "",
    val apiFile: String = "",
)

/** Repeated installs keep separate grants and release files. Never mutate them to build a list. */
internal fun inventoryRelease(releases: List<ServiceInstalledRecord>, pinned: String?): ServiceInstalledRecord =
    releases.firstOrNull { it.releaseId == pinned } ?: requireNotNull(HostServiceVersions.highest(releases) { it.version })
