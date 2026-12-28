package __PACKAGE__

import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch

/**
 * Pure, Android-free service-runtime policy.
 *
 * Everything in this file is deliberately free of `android.*` imports so the JVM fixture in
 * `host-app/tests/service-runtime-test/` can compile and exercise it with `kotlinc` from the
 * Gradle cache (see `host-app/tests/run-service-runtime-test.py`). Limits mirror
 * `shared/contracts/miniservice.ts` (spec §7.4/§8):
 *
 *  - instance names are identifiers (`[A-Za-z0-9_.]`), never a raw UUID with hyphens;
 *  - ordinary Binder messages are capped at 64 KiB;
 *  - service code is capped at 2 MiB and must match its declared length and SHA-256;
 *  - at most two isolated workers exist per host process;
 *  - isolated services require Android 10 (API 29) or newer.
 */
internal class HostServiceException(
    val code: String,
    message: String,
) : Exception(message)

/**
 * Broker/session limits shared by the pure decision layer and the Android broker
 * (spec §7.4, §9.2, §9.3, §10). They are duplicated in `shared/contracts/miniservice.ts`
 * for the JS side; changing one without the other is a protocol break.
 */
internal object HostServiceLimits {
    const val MAX_PENDING_RPCS_PER_SESSION = 16
    const val MAX_SUBSCRIPTIONS_PER_SESSION = 32
    const val MAX_SUBSCRIPTION_BACKLOG = 32
    const val MAX_RPC_TIMEOUT_MS = 30_000L
    const val DEFAULT_RPC_TIMEOUT_MS = 10_000L
    const val CONTROL_LEASE_MS = 15_000L
    const val STOP_BUDGET_MS = 5_000L
    const val INSTANCE_IDLE_MS = 30_000L
    const val MAX_SERVICE_IDLE_WORKERS = 2
    const val MAX_PENDING_HOST_REQUESTS_PER_INSTANCE = 32
    const val MAX_OUTBOUND_COMMANDS_PER_PUMP = 64
    const val MAX_HOST_PORT_MESSAGE_BYTES = 64 * 1024
    const val MAX_SERVICE_STORAGE_BYTES = 256 * 1024
    const val SERVICE_STORAGE_SCHEMA_VERSION = 1
}

/** Scoped MiniService storage identity and byte budget (spec §8). */
internal object HostServiceStorageScopes {
    fun scopeKey(
        accountId: String,
        serviceId: String,
        deviceId: String,
        schemaVersion: Int = HostServiceLimits.SERVICE_STORAGE_SCHEMA_VERSION,
    ): String = "service-storage\u0000$accountId\u0000$serviceId\u0000$deviceId\u0000$schemaVersion"

    fun fits(currentBytes: Int, nextBytes: Int): Boolean =
        nextBytes in 0..HostServiceLimits.MAX_SERVICE_STORAGE_BYTES &&
            currentBytes in 0..HostServiceLimits.MAX_SERVICE_STORAGE_BYTES
}

/** Stable error codes used by the broker, bridge and SDK (spec §7.6). */
internal object HostServiceErrors {
    const val UNAVAILABLE = "unavailable"
    const val HOST_INCOMPATIBLE = "host_incompatible"
    const val SERVICE_NOT_DECLARED = "service_not_declared"
    const val PERMISSION_DENIED = "permission_denied"
    const val CONSENT_REQUIRED = "consent_required"
    const val SERVICE_NOT_INSTALLED = "service_not_installed"
    const val INSTALLATION_INVALID = "installation_invalid"
    const val VERSION_MISMATCH = "version_mismatch"
    const val VERSION_CONFLICT = "version_conflict"
    const val SERVICE_UNAVAILABLE = "service_unavailable"
    const val SERVICE_REVOKED = "service_revoked"
    const val POLICY_EXPIRED = "policy_expired"
    const val DEVICE_MISMATCH = "device_mismatch"
    const val DEVICE_BUSY = "device_busy"
    const val CONTROL_REQUIRED = "control_required"
    const val CONTROL_BUSY = "control_busy"
    const val BLUETOOTH_OFF = "bluetooth_off"
    const val INVALID_PARAMS = "invalid_params"
    const val METHOD_NOT_FOUND = "method_not_found"
    const val TIMEOUT = "timeout"
    const val CANCELLED = "cancelled"
    const val SESSION_CLOSED = "session_closed"
    const val RUNTIME_FAILED = "runtime_failed"
    const val RESOURCE_EXHAUSTED = "resource_exhausted"
    const val DEVICE_REJECTED = "device_rejected"
    const val DEVICE_TIMEOUT = "device_timeout"
    const val STOP_UNCONFIRMED = "stop_unconfirmed"
}

/** Wire-mirror of `ServiceWireRequest` (spec §7.5), params stay as pre-serialized JSON. */
internal data class ServiceWireRequest(
    val requestId: String,
    val sessionId: String,
    val method: String,
    val deadlineMs: Long,
    val paramsJson: String = "null",
)

/** Wire-mirror of `ServiceWireResponse` (spec §7.5). */
internal sealed class ServiceWireResponse {
    data class Ok(
        val requestId: String,
        val sessionId: String,
        val resultJson: String,
    ) : ServiceWireResponse()

    data class Error(
        val requestId: String,
        val sessionId: String,
        val code: String,
        val message: String,
        val retryable: Boolean = false,
    ) : ServiceWireResponse()

    /** Async service method accepted; the result arrives later on the response port. */
    data class Pending(
        val requestId: String,
        val sessionId: String,
    ) : ServiceWireResponse()
}

internal object HostServicePolicy {
    const val MAX_MESSAGE_BYTES = 64 * 1024
    const val MAX_CODE_BYTES = 2 * 1024 * 1024
    const val MAX_SERVICE_FILES = 16
    const val MAX_SERVICE_PACKAGE_BYTES = 2 * 1024 * 1024
    const val MAX_SERVICE_MANIFEST_BYTES = 64 * 1024
    const val MAX_INSTANCE_NAME_LENGTH = 64
    const val MAX_WORKERS_PER_HOST = 2
    const val MIN_ANDROID_API = 29

    const val DEFAULT_HEAP_BYTES = 16 * 1024 * 1024
    const val DEFAULT_STACK_BYTES = 512 * 1024
    const val DEFAULT_EXEC_SLICE_MS = 100

    const val MAX_HEAP_BYTES = 16 * 1024 * 1024
    const val MAX_STACK_BYTES = 512 * 1024
    const val MAX_EXEC_SLICE_MS = 100

    const val SHA256_HEX_LENGTH = 64

    private val INSTANCE_NAME = Regex("[A-Za-z0-9_.]+")
    private val SHA256_HEX = Regex("[0-9a-f]{64}")
    private const val HEX_DIGITS = "0123456789abcdef"

    /**
     * Trims and validates an instance name. The result is safe to pass to
     * `bindIsolatedService` and to build an Android process name from.
     */
    fun sanitizeInstanceName(raw: String): String {
        val name = raw.trim()
        if (
            name.length !in 1..MAX_INSTANCE_NAME_LENGTH ||
            !INSTANCE_NAME.matches(name) ||
            name == "." ||
            name == ".."
        ) {
            throw HostServiceException(
                "invalid_params",
                "instance name must match [A-Za-z0-9_.] and be 1..$MAX_INSTANCE_NAME_LENGTH characters",
            )
        }
        return name
    }

    fun isApiSupported(apiLevel: Int): Boolean = apiLevel >= MIN_ANDROID_API

    /** API < 29 must surface `host_incompatible`, never a silent fallback. */
    fun requireApiSupported(apiLevel: Int) {
        if (!isApiSupported(apiLevel)) {
            throw HostServiceException(
                "host_incompatible",
                "isolated services require Android 10 (API $MIN_ANDROID_API) or newer",
            )
        }
    }

    fun requireBudgets(heapBytes: Int, stackBytes: Int, execSliceMs: Int) {
        if (heapBytes !in 1..MAX_HEAP_BYTES) {
            throw HostServiceException("invalid_params", "heapBytes must be 1..$MAX_HEAP_BYTES")
        }
        if (stackBytes !in 1..MAX_STACK_BYTES) {
            throw HostServiceException("invalid_params", "stackBytes must be 1..$MAX_STACK_BYTES")
        }
        if (execSliceMs !in 1..MAX_EXEC_SLICE_MS) {
            throw HostServiceException("invalid_params", "execSliceMs must be 1..$MAX_EXEC_SLICE_MS")
        }
    }

    /**
     * UTF-8 byte length with the same surrogate handling as the TypeScript contract
     * (`utf8ByteLength` in `shared/contracts/miniservice.ts`): unpaired surrogates count as
     * the 3-byte replacement character, matching the WHATWG encoder rather than Java's
     * default `'?'` substitution.
     */
    fun utf8Length(text: String): Int {
        var bytes = 0
        var index = 0
        while (index < text.length) {
            val code = text[index].code
            when {
                code in 0xD800..0xDBFF -> {
                    val next = if (index + 1 < text.length) text[index + 1].code else -1
                    if (next in 0xDC00..0xDFFF) {
                        bytes += 4
                        index += 2
                        continue
                    }
                    bytes += 3
                }

                code in 0xDC00..0xDFFF -> bytes += 3
                code <= 0x7F -> bytes += 1
                code <= 0x7FF -> bytes += 2
                else -> bytes += 3
            }
            index += 1
        }
        return bytes
    }

    /** Rejects any Binder message above the 64 KiB per-message budget. */
    fun requireMessage(json: String, label: String): String {
        val bytes = utf8Length(json)
        if (bytes > MAX_MESSAGE_BYTES) {
            throw HostServiceException(
                "resource_exhausted",
                "$label is $bytes bytes, exceeds $MAX_MESSAGE_BYTES",
            )
        }
        return json
    }

    /**
     * Verifies the code package before it ever reaches QuickJS: bounded size, exact declared
     * length and a matching lowercase SHA-256 digest. Returns the digest.
     */
    fun validateCode(
        code: ByteArray,
        declaredLength: Int,
        declaredDigest: String,
    ): String {
        if (code.size > MAX_CODE_BYTES) {
            throw HostServiceException(
                "resource_exhausted",
                "service code is ${code.size} bytes, exceeds $MAX_CODE_BYTES",
            )
        }
        if (declaredLength != code.size) {
            throw HostServiceException(
                "installation_invalid",
                "declared length $declaredLength does not match ${code.size} bytes",
            )
        }
        if (!SHA256_HEX.matches(declaredDigest)) {
            throw HostServiceException(
                "installation_invalid",
                "sha256 must be a 64-character lowercase hex string",
            )
        }
        val actual = sha256Hex(code)
        if (actual != declaredDigest) {
            throw HostServiceException("installation_invalid", "sha256 mismatch")
        }
        return actual
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder(HEX_DIGITS.length * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            out.append(HEX_DIGITS[value ushr 4]).append(HEX_DIGITS[value and 0x0F])
        }
        return out.toString()
    }
}

// ---------------------------------------------------------------------------
// Worker lifecycle (pure). Shared by the Android glue and the JVM fixture.
// ---------------------------------------------------------------------------

internal enum class HostWorkerPhase {
    NEW,
    STARTED,
    LOADED,
    CLOSED,
    DESTROYED,
}

/**
 * State machine for one isolated worker. `close` and `kill` are idempotent: they return
 * `true` only on the transition and never throw when repeated.
 */
internal class HostWorkerLifecycle {
    @Volatile
    private var current: HostWorkerPhase = HostWorkerPhase.NEW

    val phase: HostWorkerPhase get() = current

    @Synchronized
    fun markStarted() {
        if (current != HostWorkerPhase.NEW) {
            throw HostServiceException("runtime_failed", "worker already started")
        }
        current = HostWorkerPhase.STARTED
    }

    @Synchronized
    fun markLoaded() {
        if (current != HostWorkerPhase.STARTED) {
            throw HostServiceException("runtime_failed", "worker must be started before load")
        }
        current = HostWorkerPhase.LOADED
    }

    @Synchronized
    fun requireDispatchable() {
        when (current) {
            HostWorkerPhase.LOADED -> return
            HostWorkerPhase.CLOSED, HostWorkerPhase.DESTROYED ->
                throw HostServiceException("session_closed", "worker is no longer running")

            else -> throw HostServiceException("runtime_failed", "worker is not loaded")
        }
    }

    @Synchronized
    fun close(): Boolean {
        if (current == HostWorkerPhase.CLOSED || current == HostWorkerPhase.DESTROYED) return false
        current = HostWorkerPhase.CLOSED
        return true
    }

    @Synchronized
    fun kill(): Boolean {
        if (current == HostWorkerPhase.DESTROYED) return false
        current = HostWorkerPhase.DESTROYED
        return true
    }
}

// ---------------------------------------------------------------------------
// Start admission (pure). One place decides API compatibility, worker count,
// instance names, budgets and code verification.
// ---------------------------------------------------------------------------

internal sealed class HostServiceAdmission {
    data class Start(
        val instanceName: String,
        val sha256Hex: String,
    ) : HostServiceAdmission()

    data class Reject(
        val code: String,
        val message: String,
    ) : HostServiceAdmission()
}

internal object HostServiceAdmissions {
    fun evaluate(
        apiLevel: Int,
        activeWorkers: Int,
        instanceName: String,
        code: ByteArray,
        declaredLength: Int,
        declaredDigest: String,
        heapBytes: Int,
        stackBytes: Int,
        execSliceMs: Int,
    ): HostServiceAdmission = try {
        HostServicePolicy.requireApiSupported(apiLevel)
        if (activeWorkers >= HostServicePolicy.MAX_WORKERS_PER_HOST) {
            throw HostServiceException(
                "resource_exhausted",
                "at most ${HostServicePolicy.MAX_WORKERS_PER_HOST} workers may run per host",
            )
        }
        val name = HostServicePolicy.sanitizeInstanceName(instanceName)
        HostServicePolicy.requireBudgets(heapBytes, stackBytes, execSliceMs)
        val digest = HostServicePolicy.validateCode(code, declaredLength, declaredDigest)
        HostServiceAdmission.Start(name, digest)
    } catch (error: HostServiceException) {
        HostServiceAdmission.Reject(error.code, error.message ?: "rejected")
    }
}

// ---------------------------------------------------------------------------
// Service versions and dependency ranges (spec §7.1, §12).
//
// The host accepts exactly the same stable-only grammar as
// `shared/contracts/miniservice.ts`: `1.0.0`, `^1.0.0`, `~1.0.0`. Wildcards,
// comparators, unions, whitespace and pre-release tags are rejected. Segments
// are compared as integers, never as strings.
// ---------------------------------------------------------------------------

internal data class ServiceVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
) : Comparable<ServiceVersion> {
    override fun compareTo(other: ServiceVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        return patch.compareTo(other.patch)
    }

    override fun toString(): String = "$major.$minor.$patch"
}

internal sealed class ServiceVersionRange {
    abstract val raw: String
    abstract val minimum: ServiceVersion

    data class Exact(override val raw: String, override val minimum: ServiceVersion) : ServiceVersionRange()

    data class Caret(override val raw: String, override val minimum: ServiceVersion) : ServiceVersionRange()

    data class Tilde(override val raw: String, override val minimum: ServiceVersion) : ServiceVersionRange()
}

internal object HostServiceVersions {
    /** Nine digits keeps every segment far inside Int and rejects absurd input early. */
    const val MAX_SEGMENT_DIGITS = 9

    private val VERSION = Regex("(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})")
    private val UNSUPPORTED = Regex("[\\s,<>=*xX|]")

    fun parse(text: String): ServiceVersion {
        if (text.length !in 5..32) {
            throw HostServiceException("invalid_params", "invalid service version \"$text\"")
        }
        val match = VERSION.matchEntire(text)
            ?: throw HostServiceException("invalid_params", "invalid service version \"$text\"")
        val major = segment(match.groupValues[1], text)
        val minor = segment(match.groupValues[2], text)
        val patch = segment(match.groupValues[3], text)
        if (major < 1) {
            throw HostServiceException(
                "invalid_params",
                "service version \"$text\" is not a stable release (major must be >= 1)",
            )
        }
        return ServiceVersion(major, minor, patch)
    }

    fun parseRange(text: String): ServiceVersionRange {
        if (text.isEmpty()) throw HostServiceException("invalid_params", "version range must not be empty")
        if (UNSUPPORTED.containsMatchIn(text)) {
            throw HostServiceException("invalid_params", "unsupported version range \"$text\"")
        }
        return when {
            text.startsWith("^") -> ServiceVersionRange.Caret(text, parse(text.substring(1)))
            text.startsWith("~") -> ServiceVersionRange.Tilde(text, parse(text.substring(1)))
            else -> ServiceVersionRange.Exact(text, parse(text))
        }
    }

    fun satisfies(version: ServiceVersion, range: ServiceVersionRange): Boolean = when (range) {
        is ServiceVersionRange.Exact -> version == range.minimum
        // ^X.Y.Z := >= X.Y.Z < (X+1).0.0
        is ServiceVersionRange.Caret ->
            version.major == range.minimum.major && version >= range.minimum
        // ~X.Y.Z := >= X.Y.Z < X.(Y+1).0
        is ServiceVersionRange.Tilde ->
            version.major == range.minimum.major &&
                version.minor == range.minimum.minor &&
                version >= range.minimum
    }

    fun satisfies(versionText: String, rangeText: String): Boolean =
        satisfies(parse(versionText), parseRange(rangeText))

    /** Highest candidate inside [rangeText], or null when nothing qualifies. */
    fun highestCompatible(candidates: Iterable<String>, rangeText: String): String? {
        val range = parseRange(rangeText)
        var best: ServiceVersion? = null
        var bestText: String? = null
        for (candidate in candidates) {
            val parsed = parse(candidate)
            if (!satisfies(parsed, range)) continue
            val previous = best
            if (previous == null || parsed > previous) {
                best = parsed
                bestText = candidate
            }
        }
        return bestText
    }

    private fun segment(digits: String, text: String): Int {
        if (digits.length > MAX_SEGMENT_DIGITS) {
            throw HostServiceException("invalid_params", "version segment too large in \"$text\"")
        }
        return digits.toInt()
    }
}

// ---------------------------------------------------------------------------
// Build-declared service dependencies (spec §11, app v2 manifest).
// ---------------------------------------------------------------------------

/**
 * One immutable dependency declared by an app build. The app bundle can never add or
 * widen one at runtime: the host only reads the list from the verified v2 manifest and
 * rejects the whole manifest when the declared digest does not match.
 */
internal data class ServiceDependency(
    val serviceId: String,
    val versionRange: String,
    val apiVersion: Int,
    val methods: List<String>,
    val events: List<String>,
    val digest: String,
)

internal object HostServiceDependencies {
    const val MAX_DEPENDENCIES = 32
    const val MAX_NAMES = 64
    const val MAX_NAME_LENGTH = 64

    private val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val NAME = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")
    private val SHA256 = Regex("[0-9a-f]{64}")

    fun validate(dependency: ServiceDependency) {
        if (!UUID.matches(dependency.serviceId)) {
            throw HostServiceException("invalid_params", "dependency serviceId must be a lowercase UUID")
        }
        try {
            HostServiceVersions.parseRange(dependency.versionRange)
        } catch (error: HostServiceException) {
            throw HostServiceException("invalid_params", "dependency versionRange: ${error.message}")
        }
        if (dependency.apiVersion < 1) {
            throw HostServiceException("invalid_params", "dependency apiVersion must be >= 1")
        }
        requireNames(dependency.methods, "methods")
        requireNames(dependency.events, "events")
        if (!SHA256.matches(dependency.digest)) {
            throw HostServiceException("invalid_params", "dependency digest must be 64 lowercase hex characters")
        }
    }

    fun validateAll(dependencies: List<ServiceDependency>) {
        if (dependencies.size > MAX_DEPENDENCIES) {
            throw HostServiceException("invalid_params", "app declares more than $MAX_DEPENDENCIES service dependencies")
        }
        val seen = HashSet<String>()
        for (dependency in dependencies) {
            validate(dependency)
            if (!seen.add(dependency.serviceId)) {
                throw HostServiceException("invalid_params", "duplicate service dependency ${dependency.serviceId}")
            }
        }
    }

    /**
     * Canonical digest of a dependency list. It is the SHA-256 of the sorted, NUL-separated
     * projection documented below. Build outputs must compute the same value over the
     * exact `service-dependencies.json` content, so a manifest cannot swap in a wider range
     * or extra method after review.
     */
    fun digest(dependencies: List<ServiceDependency>): String {
        val canonical = dependencies
            .sortedBy { it.serviceId }
            .joinToString(separator = "\n") { dependency ->
                listOf(
                    dependency.serviceId,
                    dependency.versionRange,
                    dependency.apiVersion.toString(),
                    dependency.methods.sorted().joinToString(","),
                    dependency.events.sorted().joinToString(","),
                    dependency.digest,
                ).joinToString(separator = "\u0000")
            }
        return HostServicePolicy.sha256Hex(canonical.toByteArray(Charsets.UTF_8))
    }

    val EMPTY_DIGEST: String = digest(emptyList())

    private fun requireNames(values: List<String>, label: String) {
        if (values.size > MAX_NAMES) {
            throw HostServiceException("invalid_params", "dependency $label exceeds $MAX_NAMES entries")
        }
        val seen = HashSet<String>()
        for (value in values) {
            if (!NAME.matches(value)) {
                throw HostServiceException("invalid_params", "dependency $label has an invalid name \"$value\"")
            }
            if (!seen.add(value)) {
                throw HostServiceException("invalid_params", "dependency $label repeats \"$value\"")
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Local installation state machine (spec §6).
//
// `installed` is only reachable through `verifying`, and an interruption can only land
// in `failed`/`absent`. There is no transition that turns a half-finished download into
// an installed package.
// ---------------------------------------------------------------------------

internal enum class HostInstallPhase {
    ABSENT,
    DOWNLOADING,
    VERIFYING,
    INSTALLED,
    FAILED,
    REMOVING,
}

internal class HostInstallStateMachine {
    @Volatile
    private var phase: HostInstallPhase = HostInstallPhase.ABSENT

    val current: HostInstallPhase get() = phase

    @Synchronized
    fun beginDownload() {
        if (phase != HostInstallPhase.ABSENT && phase != HostInstallPhase.FAILED) {
            throw HostServiceException("installation_invalid", "cannot start a download from $phase")
        }
        phase = HostInstallPhase.DOWNLOADING
    }

    @Synchronized
    fun beginVerification() {
        require(HostInstallPhase.DOWNLOADING)
        phase = HostInstallPhase.VERIFYING
    }

    @Synchronized
    fun markInstalled() {
        require(HostInstallPhase.VERIFYING)
        phase = HostInstallPhase.INSTALLED
    }

    @Synchronized
    fun fail() {
        if (phase == HostInstallPhase.DOWNLOADING || phase == HostInstallPhase.VERIFYING) {
            phase = HostInstallPhase.FAILED
        }
    }

    /**
     * Process death, cancellation or a dropped connection. Only an in-flight download or
     * verification is affected; a previously committed installation stays installed because
     * the registry transaction is the source of truth.
     */
    @Synchronized
    fun interrupt() {
        if (phase == HostInstallPhase.DOWNLOADING || phase == HostInstallPhase.VERIFYING) {
            phase = HostInstallPhase.FAILED
        }
    }

    @Synchronized
    fun beginRemoval() {
        if (phase != HostInstallPhase.INSTALLED && phase != HostInstallPhase.FAILED) {
            throw HostServiceException("installation_invalid", "cannot remove from $phase")
        }
        phase = HostInstallPhase.REMOVING
    }

    @Synchronized
    fun completeRemoval() {
        if (phase == HostInstallPhase.REMOVING) phase = HostInstallPhase.ABSENT
    }

    private fun require(expected: HostInstallPhase) {
        if (phase != expected) {
            throw HostServiceException("installation_invalid", "expected $expected, found $phase")
        }
    }
}

// ---------------------------------------------------------------------------
// Online policy, lease and revocation state machine (spec §11, §12).
// ---------------------------------------------------------------------------

internal enum class HostServicePolicyState {
    ACTIVE,
    WITHDRAWN,
    REVOKED,
}

internal enum class HostPolicyAdmission {
    PUBLIC,
    ALLOWLIST,
    OWNER_ONLY,
}

internal data class HostServicePolicySnapshot(
    val revision: Long,
    val state: HostServicePolicyState,
    val admission: HostPolicyAdmission,
    val validUntilEpochMs: Long? = null,
) {
    companion object {
        fun parse(state: String, admission: String, revision: Long, validUntilEpochMs: Long?): HostServicePolicySnapshot {
            val parsedState = when (state) {
                "active" -> HostServicePolicyState.ACTIVE
                "withdrawn" -> HostServicePolicyState.WITHDRAWN
                "revoked" -> HostServicePolicyState.REVOKED
                else -> throw HostServiceException("installation_invalid", "unknown policy state \"$state\"")
            }
            val parsedAdmission = when (admission) {
                "public" -> HostPolicyAdmission.PUBLIC
                "allowlist" -> HostPolicyAdmission.ALLOWLIST
                "owner-only" -> HostPolicyAdmission.OWNER_ONLY
                else -> throw HostServiceException("installation_invalid", "unknown admission \"$admission\"")
            }
            if (revision < 1) throw HostServiceException("installation_invalid", "policy revision must be >= 1")
            return HostServicePolicySnapshot(revision, parsedState, parsedAdmission, validUntilEpochMs)
        }
    }
}

internal enum class HostPolicyAccess {
    /** New open and every declared method are allowed. */
    FULL,

    /** The session already exists and may finish inside its lease; no new open. */
    EXISTING_SESSION,

    /** Only `stop` review/cleanup is allowed. */
    LIMITED_STOP,

    DENIED,
}

internal data class HostServicePolicyDecision(
    val access: HostPolicyAccess,
    val reasonCode: String?,
    val allowsNewOpen: Boolean,
    val allowsInvoke: Boolean,
    val allowsStop: Boolean,
    val revision: Long,
    val leaseEndsAtEpochMs: Long?,
) {
    fun allows(methodAccess: String): Boolean = when (methodAccess) {
        "stop" -> allowsStop
        else -> allowsInvoke
    }
}

internal class HostServicePolicyMachine(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * One policy slot per `(accountId, serviceId)`. A snapshot for service A never
     * authorizes service B, and an account switch starts from fail-closed rather than
     * inheriting the previous account's lease.
     */
    private class Slot {
        var snapshot: HostServicePolicySnapshot? = null
        var lastRefreshAt = -1L
        var leaseEndsAt = 0L
    }

    private val slots = HashMap<String, Slot>()

    @Synchronized
    fun snapshot(accountId: String, serviceId: String): HostServicePolicySnapshot? =
        slot(accountId, serviceId).snapshot

    @Synchronized
    fun revision(accountId: String, serviceId: String): Long =
        slot(accountId, serviceId).snapshot?.revision ?: 0L

    /**
     * Applies one authenticated online response for one service. Stale revisions, equal
     * revisions that change state, and equal revisions replayed after expiry or after a
     * revocation are ignored, so a replay cannot re-enable a stopped service.
     */
    @Synchronized
    fun apply(
        accountId: String,
        serviceId: String,
        policy: HostServicePolicySnapshot,
        nowMs: Long = clock(),
    ): Boolean {
        val slot = slot(accountId, serviceId)
        val current = slot.snapshot
        if (current != null) {
            if (policy.revision < current.revision) return false
            if (policy.revision == current.revision) {
                if (current.state == HostServicePolicyState.REVOKED) return false
                if (policy.state != current.state) return false
                if (nowMs > slot.leaseEndsAt) return false
            }
        }
        slot.snapshot = policy
        slot.lastRefreshAt = nowMs
        slot.leaseEndsAt = leaseFor(policy, nowMs)
        return true
    }

    /**
     * Only the independent device-free policy machine uses this transition. Repeated installer
     * notifications carry their original deadline. Reopening an expired revision requires a
     * new authenticated manifest plus authorization, never a renewal or a cached notification.
     */
    @Synchronized
    fun applySessionSnapshot(
        accountId: String, serviceId: String, next: HostServicePolicySnapshot, nowMs: Long,
        authenticatedOpen: Boolean = false, observedDeadline: Long? = null,
    ): Boolean {
        val target = slot(accountId, serviceId)
        val old = target.snapshot
        if (old != null) {
            if (next.revision < old.revision) return false
            if (next.revision == old.revision) {
                if (old.state != next.state || old.admission != next.admission) return false
                if (nowMs >= target.leaseEndsAt && !authenticatedOpen) return false
            }
        }
        target.snapshot = next
        target.lastRefreshAt = nowMs
        target.leaseEndsAt = minOf(leaseFor(next, nowMs), observedDeadline ?: Long.MAX_VALUE)
        return true
    }

    /**
     * A successful online refresh renews the lease, capped at 60 s and at the server's
     * `validUntil`. It never revives an already expired or revoked slot.
     */
    @Synchronized
    fun markRefreshed(accountId: String, serviceId: String, nowMs: Long = clock()) {
        val slot = slot(accountId, serviceId)
        val current = slot.snapshot ?: return
        slot.lastRefreshAt = nowMs
        if (current.state == HostServicePolicyState.REVOKED) return
        if (nowMs > slot.leaseEndsAt) return
        slot.leaseEndsAt = leaseFor(current, nowMs)
    }

    @Synchronized
    fun refreshDue(accountId: String, serviceId: String, nowMs: Long = clock()): Boolean {
        val last = slot(accountId, serviceId).lastRefreshAt
        return last < 0L || nowMs - last >= REFRESH_INTERVAL_MS
    }

    /**
     * Fail closed: before any policy response, business calls are denied and only a
     * limited stop is allowed. `revoked` denies immediately (even inside a lease);
     * `withdrawn` blocks new opens but lets an existing session finish inside its lease;
     * expiry downgrades to a limited stop.
     */
    @Synchronized
    fun decision(accountId: String, serviceId: String, nowMs: Long = clock()): HostServicePolicyDecision {
        val slot = slot(accountId, serviceId)
        val policy = slot.snapshot
            ?: return HostServicePolicyDecision(
                HostPolicyAccess.LIMITED_STOP,
                "service_unavailable",
                allowsNewOpen = false,
                allowsInvoke = false,
                allowsStop = true,
                revision = 0L,
                leaseEndsAtEpochMs = null,
            )
        val leaseEndsAt = slot.leaseEndsAt
        val live = nowMs <= leaseEndsAt
        return when (policy.state) {
            HostServicePolicyState.REVOKED -> HostServicePolicyDecision(
                HostPolicyAccess.DENIED,
                "service_revoked",
                allowsNewOpen = false,
                allowsInvoke = false,
                allowsStop = true,
                revision = policy.revision,
                leaseEndsAtEpochMs = leaseEndsAt,
            )

            HostServicePolicyState.WITHDRAWN -> if (live) {
                HostServicePolicyDecision(
                    HostPolicyAccess.EXISTING_SESSION,
                    null,
                    allowsNewOpen = false,
                    allowsInvoke = true,
                    allowsStop = true,
                    revision = policy.revision,
                    leaseEndsAtEpochMs = leaseEndsAt,
                )
            } else {
                HostServicePolicyDecision(
                    HostPolicyAccess.LIMITED_STOP,
                    "policy_expired",
                    allowsNewOpen = false,
                    allowsInvoke = false,
                    allowsStop = true,
                    revision = policy.revision,
                    leaseEndsAtEpochMs = leaseEndsAt,
                )
            }

            HostServicePolicyState.ACTIVE -> if (live) {
                HostServicePolicyDecision(
                    HostPolicyAccess.FULL,
                    null,
                    allowsNewOpen = true,
                    allowsInvoke = true,
                    allowsStop = true,
                    revision = policy.revision,
                    leaseEndsAtEpochMs = leaseEndsAt,
                )
            } else {
                HostServicePolicyDecision(
                    HostPolicyAccess.LIMITED_STOP,
                    "policy_expired",
                    allowsNewOpen = false,
                    allowsInvoke = false,
                    allowsStop = true,
                    revision = policy.revision,
                    leaseEndsAtEpochMs = leaseEndsAt,
                )
            }
        }
    }

    @Synchronized
    fun requireOpenAllowed(accountId: String, serviceId: String, nowMs: Long = clock()) {
        val decision = decision(accountId, serviceId, nowMs)
        if (!decision.allowsNewOpen) {
            throw HostServiceException(decision.reasonCode ?: "policy_expired", "service may not be opened")
        }
    }

    private fun slot(accountId: String, serviceId: String): Slot {
        if (accountId.isEmpty()) {
            throw HostServiceException("permission_denied", "account id is missing")
        }
        if (serviceId.isEmpty()) {
            throw HostServiceException("invalid_params", "service id is missing")
        }
        val key = "$accountId\u0000$serviceId"
        return slots.getOrPut(key) { Slot() }
    }

    private fun leaseFor(policy: HostServicePolicySnapshot, nowMs: Long): Long = when (policy.state) {
        HostServicePolicyState.REVOKED -> nowMs
        else -> {
            val cap = nowMs + MAX_LEASE_MS
            policy.validUntilEpochMs?.let { minOf(cap, it) } ?: cap
        }
    }

    companion object {
        const val REFRESH_INTERVAL_MS = 30_000L
        const val MAX_LEASE_MS = 60_000L
    }
}


// Version selection for an installed service (spec §12).
// ---------------------------------------------------------------------------

internal data class InstalledServiceVersion(
    val releaseId: String,
    val version: String,
    val apiVersion: Int,
    val authorized: Boolean,
    val stable: Boolean = true,
)

internal sealed class ServiceVersionSelection {
    data class Selected(
        val releaseId: String,
        val version: String,
        val apiVersion: Int,
        val pinned: Boolean,
    ) : ServiceVersionSelection()

    data class None(val reason: String) : ServiceVersionSelection()

    data class Conflict(val reason: String) : ServiceVersionSelection()
}

internal object HostServiceVersionSelection {
    /**
     * Highest compatible stable installed release, or the release pinned by an active
     * instance. A pinned release that no longer satisfies the caller is a hard conflict:
     * the host never silently switches versions underneath a live device session.
     */
    fun select(
        dependency: ServiceDependency,
        installed: List<InstalledServiceVersion>,
        activeReleaseId: String?,
    ): ServiceVersionSelection {
        HostServiceDependencies.validate(dependency)
        if (activeReleaseId != null) {
            val pinned = installed.firstOrNull { it.releaseId == activeReleaseId }
                ?: return ServiceVersionSelection.Conflict("version_conflict")
            if (pinned.apiVersion != dependency.apiVersion) {
                return ServiceVersionSelection.Conflict("version_mismatch")
            }
            if (!HostServiceVersions.satisfies(pinned.version, dependency.versionRange)) {
                return ServiceVersionSelection.Conflict("version_conflict")
            }
            if (!pinned.authorized) return ServiceVersionSelection.None("permission_denied")
            return ServiceVersionSelection.Selected(
                pinned.releaseId,
                pinned.version,
                pinned.apiVersion,
                pinned = true,
            )
        }
        val eligible = installed.filter {
            it.authorized && it.stable && it.apiVersion == dependency.apiVersion
        }
        val highest = HostServiceVersions.highestCompatible(
            eligible.map { it.version },
            dependency.versionRange,
        ) ?: return ServiceVersionSelection.None("service_not_installed")
        val match = eligible.first { it.version == highest }
        return ServiceVersionSelection.Selected(
            match.releaseId,
            match.version,
            match.apiVersion,
            pinned = false,
        )
    }
}

// ---------------------------------------------------------------------------
// Account-scoped installation authorization (spec §4, §12).
// ---------------------------------------------------------------------------

internal data class ServiceInstallationGrant(
    val accountId: String,
    val installationId: String,
    val serviceId: String,
    val releaseId: String,
    val generation: Long,
    val issuedAtEpochMs: Long,
)

internal object HostServiceAuthorizations {
    /**
     * Installation files may be shared by content hash across accounts, but the grant that
     * makes an installation usable never is. A missing, copied or stale grant is denied.
     */
    fun authorizes(
        grant: ServiceInstallationGrant?,
        accountId: String,
        serviceId: String,
        releaseId: String,
        installationId: String,
        generation: Long,
    ): Boolean = grant != null &&
        grant.accountId == accountId &&
        grant.serviceId == serviceId &&
        grant.releaseId == releaseId &&
        grant.installationId == installationId &&
        grant.generation == generation

    fun requireAuthorized(
        grant: ServiceInstallationGrant?,
        accountId: String,
        serviceId: String,
        releaseId: String,
        installationId: String,
        generation: Long,
    ) {
        if (!authorizes(grant, accountId, serviceId, releaseId, installationId, generation)) {
            throw HostServiceException("permission_denied", "installation is not authorized for this account")
        }
    }

    /**
     * Grant scope keyed by the installation id. A replacement attempt therefore writes to a
     * different scope and can never invalidate the grant of the installation it is trying
     * to replace, even if that attempt later fails or the process dies.
     */
    fun scope(
        accountId: String,
        serviceId: String,
        releaseId: String,
        installationId: String,
    ): String = "service-grant\u0000$accountId\u0000$serviceId\u0000$releaseId\u0000$installationId"
}

// ---------------------------------------------------------------------------
// Lock-scope and grant-prune seams (pure).
// ---------------------------------------------------------------------------

/**
 * Marker for the critical section that must hold the cross-process release lock. Rollback
 * calls [requireHeld]; a future refactor that moves restore/markFailed outside the lock
 * fails immediately instead of racing a concurrent commit.
 */
internal class HostInstallLockScope {
    private var held = false

    @Synchronized
    fun enter() {
        if (held) throw HostServiceException("installation_invalid", "release lock already held")
        held = true
    }

    @Synchronized
    fun exit() {
        held = false
    }

    @Synchronized
    fun requireHeld() {
        if (!held) {
            throw HostServiceException("installation_invalid", "rollback must run inside the release lock")
        }
    }
}

internal object HostGrantPruning {
    /** A pre-commit grant can legitimately be younger than this. */
    const val MIN_AGE_MS = 10L * 60L * 1000L

    /**
     * Startup pruning may remove a scoped grant only when it is not referenced by a
     * committed installation, it carries a timestamp, and it is older than [minAgeMs].
     * A fresh grant written by an in-flight install (row not committed yet) therefore
     * survives another installer instance's init.
     */
    fun shouldRemove(
        scopeValid: Boolean,
        issuedAtEpochMs: Long,
        nowMs: Long,
        minAgeMs: Long = MIN_AGE_MS,
    ): Boolean {
        if (scopeValid) return false
        if (issuedAtEpochMs <= 0L) return false
        return nowMs - issuedAtEpochMs >= minAgeMs
    }
}

// ---------------------------------------------------------------------------
// Rollback decision for a replacement attempt (pure).
// ---------------------------------------------------------------------------

internal enum class HostRollbackAction {
    KEEP_TARGET,
    RESTORE_BACKUP,
    DELETE_TARGET,
}

internal object HostInstallRollback {
    /**
     * Decides how a failed install attempt may touch the filesystem.
     *
     * - Before the staging directory was renamed over the target, the target is never
     *   deleted or renamed. If the target was moved aside but the swap did not complete,
     *   the backup is restored.
     * - If a newer committed row owns the target path, keep it. Its bytes are authoritative
     *   even when a stale backup exists; the backup is left for the aged sweep.
     * - Otherwise, after a swap, a pre-existing backup holds the previous installation's
     *   bytes and is restored instead of being discarded.
     * - Only a swapped attempt with no backup may delete the target.
     */
    fun decide(
        swapped: Boolean,
        targetExists: Boolean,
        backupExists: Boolean,
        attemptInstallationId: String,
        attemptExpectedGeneration: Long,
        committed: ServiceInstalledRecord?,
        targetPath: String,
    ): HostRollbackAction {
        if (!swapped) {
            return if (!targetExists && backupExists) HostRollbackAction.RESTORE_BACKUP
            else HostRollbackAction.KEEP_TARGET
        }
        val newerCommitOwnsTarget = committed != null &&
            committed.installationId != attemptInstallationId &&
            committed.generation > attemptExpectedGeneration &&
            committed.directory == targetPath
        if (newerCommitOwnsTarget) return HostRollbackAction.KEEP_TARGET
        if (backupExists) return HostRollbackAction.RESTORE_BACKUP
        return HostRollbackAction.DELETE_TARGET
    }
}

// ---------------------------------------------------------------------------
// Install commit ordering and grant storage seam (pure, injectable).
// ---------------------------------------------------------------------------

internal interface HostGrantStore {
    fun write(scope: String, value: String): Boolean
    fun read(scope: String): String?
    fun clear(scope: String)
}

/**
 * Small ordering state machine used by the installer. It encodes the invariants that must
 * survive future refactors:
 *
 * - the grant is written before the staging directory is swapped over the target;
 * - `swapped` can only become true after the rename;
 * - once committed, rollback is a no-op (the row and directory stay).
 */
internal class HostInstallTransaction(
    private val grants: HostGrantStore,
    accountId: String,
    serviceId: String,
    releaseId: String,
    val installationId: String,
) {
    private var grantWritten = false
    private var swapped = false
    private var committed = false

    val scope: String = HostServiceAuthorizations.scope(accountId, serviceId, releaseId, installationId)
    val hasSwapped: Boolean get() = swapped
    val isCommitted: Boolean get() = committed

    @Synchronized
    fun writeGrant(payload: String): Boolean {
        if (committed || swapped) {
            throw HostServiceException("installation_invalid", "grant must be written before the swap")
        }
        val written = grants.write(scope, payload)
        grantWritten = written
        return written
    }

    @Synchronized
    fun markSwapped() {
        if (!grantWritten) {
            throw HostServiceException("installation_invalid", "swap attempted before the grant was written")
        }
        if (committed) {
            throw HostServiceException("installation_invalid", "swap attempted after commit")
        }
        swapped = true
    }

    @Synchronized
    fun markCommitted() {
        if (!swapped) {
            throw HostServiceException("installation_invalid", "commit before swap")
        }
        committed = true
    }

    /**
     * Clears only this attempt's grant. Returns false once the commit succeeded, in which
     * case the caller must not roll back the directory either. A previous installation's
     * grant lives in a different installation-id scope and is untouched.
     */
    @Synchronized
    fun rollback(): Boolean {
        if (committed) return false
        if (grantWritten) {
            grants.clear(scope)
            grantWritten = false
        }
        return true
    }
}

// ---------------------------------------------------------------------------
// Open-time re-verification of an installed package (spec §6).
// ---------------------------------------------------------------------------

/**
 * Registry snapshot of one installation. `files`/`bytes` are the exact manifest set that
 * was verified at install time; nothing else may exist under the installation directory.
 */
internal data class ServiceInstalledRecord(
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
    val files: Map<String, String>,
    val fileBytes: Map<String, Int>,
)

internal data class VerifiedServicePackage(
    val record: ServiceInstalledRecord,
    val code: ByteArray,
    val apiJson: ByteArray,
    val profileJson: ByteArray,
    val generation: Long,
) {
    val codeSha256: String get() = record.codeSha256
}

internal object HostInstalledVerification {
    /**
     * Re-reads every declared file and checks its recorded length and SHA-256, then checks
     * that the installation generation is still current. A directory path alone is never
     * accepted as proof of installation.
     */
    fun verify(
        record: ServiceInstalledRecord?,
        accountId: String,
        dependency: ServiceDependency,
        currentGeneration: Long,
        actualPaths: Set<String>,
        readFile: (String) -> ByteArray?,
    ): VerifiedServicePackage {
        if (record == null || record.status != "installed") {
            throw HostServiceException("service_not_installed", "service is not installed for this account")
        }
        if (record.accountId != accountId) {
            throw HostServiceException("permission_denied", "installation belongs to another account")
        }
        if (record.serviceId != dependency.serviceId) {
            throw HostServiceException("service_not_installed", "installed service does not match the request")
        }
        if (record.apiVersion != dependency.apiVersion) {
            throw HostServiceException("version_mismatch", "installed apiVersion does not match the dependency")
        }
        if (!HostServiceVersions.satisfies(record.version, dependency.versionRange)) {
            throw HostServiceException("version_mismatch", "installed version is outside the dependency range")
        }
        if (record.generation != currentGeneration) {
            throw HostServiceException("installation_invalid", "installation was replaced or removed")
        }
        if (record.files.size !in 1..HostServicePolicy.MAX_SERVICE_FILES) {
            throw HostServiceException("installation_invalid", "installation file count is invalid")
        }
        var declaredTotal = 0L
        for ((path, _) in record.files) {
            val bytes = record.fileBytes[path]
                ?: throw HostServiceException("installation_invalid", "missing byte count for $path")
            if (bytes < 0) throw HostServiceException("installation_invalid", "negative byte count for $path")
            declaredTotal += bytes
        }
        if (declaredTotal > HostServicePolicy.MAX_SERVICE_PACKAGE_BYTES) {
            throw HostServiceException("installation_invalid", "installation exceeds the package size limit")
        }
        if (actualPaths != record.files.keys) {
            throw HostServiceException("installation_invalid", "installation directory does not match the manifest")
        }
        if (!record.files.containsKey(record.entrypoint) ||
            !record.files.containsKey(record.apiFile) ||
            (record.deviceProfileFile.isNotEmpty() && !record.files.containsKey(record.deviceProfileFile))
        ) {
            throw HostServiceException("installation_invalid", "installation is missing a declared entry file")
        }

        val contents = HashMap<String, ByteArray>(record.files.size)
        for ((path, expectedDigest) in record.files) {
            val bytes = readFile(path)
                ?: throw HostServiceException("installation_invalid", "missing installed file: $path")
            val expectedBytes = record.fileBytes.getValue(path)
            if (bytes.size != expectedBytes) {
                throw HostServiceException("installation_invalid", "installed file length changed: $path")
            }
            val actualDigest = HostServicePolicy.sha256Hex(bytes)
            if (actualDigest != expectedDigest) {
                throw HostServiceException("installation_invalid", "installed file digest changed: $path")
            }
            contents[path] = bytes
        }

        val code = contents.getValue(record.entrypoint)
        if (code.isEmpty()) throw HostServiceException("installation_invalid", "entrypoint is empty")
        if (code.size != record.codeBytes) {
            throw HostServiceException("installation_invalid", "entrypoint length changed")
        }
        if (HostServicePolicy.sha256Hex(code) != record.codeSha256) {
            throw HostServiceException("installation_invalid", "entrypoint digest changed")
        }
        val apiJson = contents.getValue(record.apiFile)
        val profileJson = if (record.deviceProfileFile.isEmpty()) {
            ByteArray(0)
        } else {
            contents.getValue(record.deviceProfileFile)
        }
        if (HostServicePolicy.sha256Hex(apiJson) != record.apiDigest) {
            throw HostServiceException("installation_invalid", "api contract digest changed")
        }
        if (HostServicePolicy.sha256Hex(profileJson) != record.profileDigest) {
            throw HostServiceException("installation_invalid", "device profile digest changed")
        }
        if (currentGeneration != record.generation) {
            throw HostServiceException("installation_invalid", "installation was replaced while opening")
        }
        return VerifiedServicePackage(record, code, apiJson, profileJson, record.generation)
    }
}

// ---------------------------------------------------------------------------
// SDK-facing installation results (spec §7.1).
// ---------------------------------------------------------------------------

internal data class ServiceInstallationStatus(
    val serviceId: String,
    val status: String,
    val installedVersions: List<String>,
    val compatibleVersion: String?,
    val reason: String? = null,
)

internal data class ServiceInstallation(
    val installationId: String,
    val serviceId: String,
    val releaseId: String,
    val version: String,
    val apiVersion: Int,
)

// ---------------------------------------------------------------------------
// Install admission and build/range binding (spec §5, §11, §12).
// ---------------------------------------------------------------------------

/**
 * What the caller asked the host to install: the app's build-declared dependency (or the
 * host panel's own resolve request). The release must match it exactly; the host never
 * installs a newer or different build than the one that was requested.
 */
internal data class ServiceInstallExpectation(
    val serviceId: String,
    val versionRange: String,
    val apiVersion: Int,
    val buildId: String,
    val releaseId: String? = null,
    /** Admission reported by the authenticated resolve; must match the manifest. */
    val admission: HostPolicyAdmission? = null,
    /**
     * True only when an authenticated resolve/manifest fetch already confirmed that this
     * account may see the service's `owner-only`/`allowlist` admission.
     */
    val admissionVerified: Boolean = false,
)

internal object HostServiceInstallAdmission {
    fun requireCompatible(
        expectation: ServiceInstallExpectation,
        serviceId: String,
        releaseId: String,
        buildId: String,
        version: String,
        apiVersion: Int,
    ) {
        HostServiceVersions.parseRange(expectation.versionRange)
        if (expectation.apiVersion < 1) {
            throw HostServiceException("invalid_params", "dependency apiVersion must be >= 1")
        }
        if (expectation.serviceId != serviceId) {
            throw HostServiceException("version_mismatch", "service changed while resolving")
        }
        if (expectation.releaseId != null && expectation.releaseId != releaseId) {
            throw HostServiceException("version_mismatch", "resolved release changed")
        }
        if (expectation.buildId != buildId) {
            throw HostServiceException("version_mismatch", "resolved build changed")
        }
        if (expectation.apiVersion != apiVersion) {
            throw HostServiceException("version_mismatch", "service API version does not match the dependency")
        }
        if (!HostServiceVersions.satisfies(version, expectation.versionRange)) {
            throw HostServiceException("version_mismatch", "resolved version is outside the declared range")
        }
    }

    fun requireInstallable(policy: HostServicePolicySnapshot, expectation: ServiceInstallExpectation) {
        if (expectation.admission != null && expectation.admission != policy.admission) {
            throw HostServiceException(
                "permission_denied",
                "resolved admission does not match the service manifest",
            )
        }
        when (policy.admission) {
            HostPolicyAdmission.PUBLIC -> Unit
            HostPolicyAdmission.ALLOWLIST, HostPolicyAdmission.OWNER_ONLY -> {
                if (!expectation.admissionVerified || expectation.admission != policy.admission) {
                    throw HostServiceException(
                        "permission_denied",
                        "service admission was not verified for this account",
                    )
                }
            }
        }
    }
}

internal enum class WorkerKind { DEVICE, SESSION }

/** Reservations count from before bind through confirmed destruction. No callbacks under this monitor. */
internal class ServiceCapacity(private val timeoutMs: Long = 3_000) {
    private val occupied = mutableMapOf<String, Permit>()
    private var reclaiming = false

    inner class Permit internal constructor(
        val kind: WorkerKind,
        private val key: String,
        internal val reclaim: (() -> Unit)?,
    ) {
        internal val released = CountDownLatch(1)
        internal val requested = java.util.concurrent.atomic.AtomicBoolean()

        fun release() = synchronized(this@ServiceCapacity) {
            if (occupied[key] === this) {
                occupied.remove(key)
                released.countDown()
            }
        }
    }

    @Synchronized fun size() = occupied.size

    fun reserveWorker(kind: WorkerKind, instanceKey: String, reclaim: (() -> Unit)? = null): Permit {
        fun exhausted(): Nothing = throw HostServiceException("resource_exhausted", "worker capacity exhausted")
        fun allocate() = Permit(kind, instanceKey, reclaim).also { occupied[instanceKey] = it }
        val victim = synchronized(this) {
            if (instanceKey in occupied || reclaiming) exhausted()
            val session = occupied.values.firstOrNull { it.kind == WorkerKind.SESSION }
            if (kind == WorkerKind.SESSION && session != null) exhausted()
            if (occupied.size < HostServicePolicy.MAX_WORKERS_PER_HOST) return allocate()
            if (kind != WorkerKind.DEVICE || session?.reclaim == null) exhausted()
            reclaiming = true
            session
        }
        try {
            // Even a blocked shutdown callback must not extend the admission deadline.
            if (victim.requested.compareAndSet(false, true)) {
                Thread({ runCatching { victim.reclaim?.invoke() } }, "session-reclaim").start()
            }
            if (!victim.released.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                throw HostServiceException("resource_exhausted", "session reclaim timed out")
            }
            return synchronized(this) { allocate() }
        } finally {
            synchronized(this) { reclaiming = false }
        }
    }
}

internal class DeviceOpenQueue {
    private val openingDevices = ConcurrentHashMap<String, CountDownLatch>()

    // Same-address followers recheck the published instance and authorize independently.
    // Neither a monitor nor the broker lock is held during GATT, reclaim or Binder calls.
    fun <T> run(key: String, block: () -> T): T {
        val ready = CountDownLatch(1)
        while (true) {
            val pending = openingDevices.putIfAbsent(key, ready) ?: break
            pending.await()
        }
        try {
            return block()
        } finally {
            openingDevices.remove(key, ready)
            ready.countDown()
        }
    }
}
