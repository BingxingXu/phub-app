package __PACKAGE__

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.UUID

/**
 * Trusted caller context for one MiniApp page run (spec §6, §7.5, §11).
 *
 * Every field is supplied by the host, never by JavaScript:
 * `accountId`/`appId` come from the authenticated release, `pageScope` is the native page
 * run id issued by the bridge, and `dependencies` is the immutable build-declared list.
 * The broker binds every session to this context, so a page cannot name another app,
 * account or session.
 */
internal data class VerifiedAppContext(
    val accountId: String,
    val appId: String,
    val releaseId: String,
    val buildId: String,
    val pageScope: String,
    val dependencies: List<ServiceDependency>,
    /** Per-app user grants that may be narrower than the build declaration. */
    val grantedMethods: Set<String>? = null,
    /** True when the user granted this app read-only device access. */
    val readOnly: Boolean = false,
    /** Verified display name; never used for authorization. */
    val appName: String? = null,
) {
    fun requireTrusted() {
        requireUuid(accountId, "accountId")
        requireUuid(appId, "appId")
        requireUuid(releaseId, "releaseId")
        requireUuid(buildId, "buildId")
        if (!PAGE_SCOPE.matches(pageScope)) {
            throw HostServiceException(
                HostServiceErrors.PERMISSION_DENIED,
                "page scope is missing or not a native page run id",
            )
        }
        HostServiceDependencies.validateAll(dependencies)
        grantedMethods?.forEach { method ->
            if (!NAME.matches(method)) {
                throw HostServiceException(
                    HostServiceErrors.INVALID_PARAMS,
                    "granted method \"$method\" is invalid",
                )
            }
        }
    }

    fun dependencyFor(serviceId: String): ServiceDependency? =
        dependencies.firstOrNull { it.serviceId == serviceId }

    private companion object {
        val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        val PAGE_SCOPE = Regex("[A-Za-z0-9._:-]{8,128}")
        val NAME = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")

        fun requireUuid(value: String, label: String) {
            if (!UUID.matches(value)) {
                throw HostServiceException(
                    HostServiceErrors.PERMISSION_DENIED,
                    "$label is missing or not a lowercase UUID",
                )
            }
        }
    }
}

/** Parsed `services.open` request. Identity fields are never part of this type. */
internal data class OpenServiceRequest(
    val serviceId: String,
    val versionRange: String,
    val apiVersion: Int,
    val deviceId: String? = null,
    val sessionId: String? = null,
) {
    companion object {
        private val KEYS = setOf("serviceId", "versionRange", "apiVersion", "deviceId", "sessionId")
        private val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        fun parse(raw: String): OpenServiceRequest {
            val json = parseObject(raw, "open")
            HostServiceWire.rejectIdentity(json, "open")
            HostServiceWire.rejectUnknown(json, KEYS, "open")
            val serviceId = json.optString("serviceId")
            if (!UUID.matches(serviceId)) {
                throw HostServiceException(HostServiceErrors.INVALID_PARAMS, "serviceId must be a UUID")
            }
            val versionRange = json.optString("versionRange")
            if (versionRange.isEmpty()) {
                throw HostServiceException(HostServiceErrors.INVALID_PARAMS, "versionRange is required")
            }
            HostServiceVersions.parseRange(versionRange)
            val apiVersion = json.optInt("apiVersion", -1)
            if (apiVersion < 1) {
                throw HostServiceException(HostServiceErrors.INVALID_PARAMS, "apiVersion must be >= 1")
            }
            val deviceId = optionalUuid(json, "deviceId")
            val sessionId = optionalUuid(json, "sessionId")
            return OpenServiceRequest(serviceId, versionRange, apiVersion, deviceId, sessionId)
        }

        private fun optionalUuid(json: JSONObject, key: String): String? {
            if (!json.has(key) || json.isNull(key)) return null
            val value = json.optString(key)
            if (!UUID.matches(value)) {
                throw HostServiceException(HostServiceErrors.INVALID_PARAMS, "$key must be a UUID")
            }
            return value
        }
    }
}

internal data class ServiceInvokeRequest(
    val requestId: String,
    val sessionId: String,
    val method: String,
    val paramsJson: String,
    val timeoutMs: Int?,
) {
    companion object {
        private val KEYS = setOf("requestId", "sessionId", "method", "params", "timeoutMs")

        fun parse(raw: String): ServiceInvokeRequest {
            val json = parseObject(raw, "invoke")
            HostServiceWire.rejectIdentity(json, "invoke")
            HostServiceWire.rejectUnknown(json, KEYS, "invoke")
            val requestId = requireUuid(json, "requestId")
            val sessionId = requireUuid(json, "sessionId")
            val method = json.optString("method")
            if (!SERVICE_NAME.matches(method)) {
                throw HostServiceException(HostServiceErrors.INVALID_PARAMS, "method is invalid")
            }
            if (!json.has("params")) {
                throw HostServiceException(HostServiceErrors.INVALID_PARAMS, "params is required")
            }
            val params = json.opt("params")
            val paramsJson = if (params == null || params == JSONObject.NULL) "null" else params.toString()
            val timeout = if (json.has("timeoutMs")) {
                json.optInt("timeoutMs", -1).also {
                    if (it !in 1..HostServiceLimits.MAX_RPC_TIMEOUT_MS.toInt()) {
                        throw HostServiceException(
                            HostServiceErrors.INVALID_PARAMS,
                            "timeoutMs is outside 1..${HostServiceLimits.MAX_RPC_TIMEOUT_MS.toInt()}",
                        )
                    }
                }
            } else {
                null
            }
            return ServiceInvokeRequest(requestId, sessionId, method, paramsJson, timeout)
        }
    }
}

internal data class ServiceSubscribeRequest(
    val subscriptionId: String,
    val sessionId: String,
    val event: String,
    val replayLatest: Boolean,
) {
    companion object {
        private val KEYS = setOf("subscriptionId", "sessionId", "event", "replayLatest")

        fun parse(raw: String): ServiceSubscribeRequest {
            val json = parseObject(raw, "subscribe")
            HostServiceWire.rejectIdentity(json, "subscribe")
            HostServiceWire.rejectUnknown(json, KEYS, "subscribe")
            val subscriptionId = if (json.has("subscriptionId") && !json.isNull("subscriptionId")) {
                requireUuid(json, "subscriptionId")
            } else {
                UUID.randomUUID().toString()
            }
            val sessionId = requireUuid(json, "sessionId")
            val event = json.optString("event")
            if (!SERVICE_NAME.matches(event)) {
                throw HostServiceException(HostServiceErrors.INVALID_PARAMS, "event is invalid")
            }
            return ServiceSubscribeRequest(
                subscriptionId,
                sessionId,
                event,
                json.optBoolean("replayLatest", false),
            )
        }
    }
}

internal data class ServiceSubscriptionRef(
    val sessionId: String,
    val subscriptionId: String,
) {
    companion object {
        private val KEYS = setOf("sessionId", "subscriptionId")

        fun parse(raw: String, label: String): ServiceSubscriptionRef {
            val json = parseObject(raw, label)
            HostServiceWire.rejectIdentity(json, label)
            HostServiceWire.rejectUnknown(json, KEYS, label)
            return ServiceSubscriptionRef(
                requireUuid(json, "sessionId"),
                requireUuid(json, "subscriptionId"),
            )
        }
    }
}

internal data class ServiceSessionRef(val sessionId: String) {
    companion object {
        private val KEYS = setOf("sessionId")

        fun parse(raw: String, label: String): ServiceSessionRef {
            val json = parseObject(raw, label)
            HostServiceWire.rejectIdentity(json, label)
            HostServiceWire.rejectUnknown(json, KEYS, label)
            return ServiceSessionRef(requireUuid(json, "sessionId"))
        }
    }
}

internal data class ServiceRequestRef(
    val sessionId: String,
    val requestId: String,
    val cancelRequestId: String? = null,
) {
    companion object {
        private val UUID_RE = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val KEYS = setOf(
            "sessionId",
            "requestId",
            "hostRequestId",
            "cancelRequestId",
            "clientRequestId",
            "clientTargetRequestId",
            "targetRequestId",
            "targetHostRequestId",
        )

        /**
         * Parses the module-bound cancel envelope. `requestId` is the translated host id
         * of the call being cancelled; the cancel call's own id is `cancelRequestId`
         * (or `hostRequestId` on older envelopes). Transport fields were already stripped
         * by [bindServiceRequest].
         */
        fun parse(raw: String): ServiceRequestRef {
            val json = parseObject(raw, "cancel")
            HostServiceWire.rejectIdentity(json, "cancel")
            HostServiceWire.rejectUnknown(json, KEYS, "cancel")
            return ServiceRequestRef(
                requireUuid(json, "sessionId"),
                requireUuid(json, "requestId"),
                optionalUuid(json, "cancelRequestId") ?: optionalUuid(json, "hostRequestId"),
            )
        }

        private fun optionalUuid(json: JSONObject, key: String): String? {
            if (!json.has(key) || json.isNull(key)) return null
            val value = json.optString(key)
            if (!UUID_RE.matches(value)) {
                throw HostServiceException(HostServiceErrors.INVALID_PARAMS, "$key must be a UUID")
            }
            return value
        }
    }
}

/** Trusted session identity used by the pure access checks. */
internal data class ServiceSessionFacts(
    val accountId: String,
    val appId: String,
    val serviceId: String,
    val pageScope: String,
    val readOnly: Boolean,
    val closed: Boolean = false,
)

/** Immutable facts about the verified installation selected for one open. */
internal data class ServiceInstallationFacts(
    val accountId: String,
    val serviceId: String,
    val releaseId: String,
    val buildId: String,
    val version: String,
    val apiVersion: Int,
    val installationId: String,
    val generation: Long,
    val codeSha256: String,
    val profileId: String,
)

/**
 * Pure authorization layer. Every rejection is a stable service error code and happens
 * before the broker queues a BLE write or starts a worker.
 */
internal object HostServiceAccess {
    fun requireOpen(
        context: VerifiedAppContext,
        request: OpenServiceRequest,
        dependency: ServiceDependency?,
        facts: ServiceInstallationFacts?,
        decision: HostServicePolicyDecision,
    ) {
        context.requireTrusted()
        if (dependency == null) {
            throw HostServiceException(
                HostServiceErrors.SERVICE_NOT_DECLARED,
                "the app build does not declare this service",
            )
        }
        if (dependency.serviceId != request.serviceId) {
            throw HostServiceException(HostServiceErrors.PERMISSION_DENIED, "service id does not match the dependency")
        }
        if (request.apiVersion != dependency.apiVersion) {
            throw HostServiceException(HostServiceErrors.VERSION_MISMATCH, "apiVersion does not match the build")
        }
        if (request.versionRange != dependency.versionRange) {
            throw HostServiceException(HostServiceErrors.VERSION_MISMATCH, "versionRange does not match the build")
        }
        if (facts == null) {
            throw HostServiceException(HostServiceErrors.SERVICE_NOT_INSTALLED, "service is not installed")
        }
        if (facts.accountId != context.accountId) {
            throw HostServiceException(HostServiceErrors.PERMISSION_DENIED, "installation belongs to another account")
        }
        if (facts.serviceId != request.serviceId) {
            throw HostServiceException(HostServiceErrors.PERMISSION_DENIED, "installation service id does not match")
        }
        if (facts.profileId != HostDeviceSafety.PROFILE_ID) {
            throw HostServiceException(
                HostServiceErrors.HOST_INCOMPATIBLE,
                "device profile \"${facts.profileId}\" needs a host upgrade",
            )
        }
        if (!HostServiceVersions.satisfies(facts.version, dependency.versionRange)) {
            throw HostServiceException(
                HostServiceErrors.VERSION_CONFLICT,
                "installed version ${facts.version} is outside ${dependency.versionRange}",
            )
        }
        if (facts.apiVersion != dependency.apiVersion) {
            throw HostServiceException(HostServiceErrors.VERSION_MISMATCH, "installed apiVersion does not match")
        }
        if (!decision.allowsNewOpen) {
            throw HostServiceException(
                decision.reasonCode ?: HostServiceErrors.POLICY_EXPIRED,
                "service may not be opened",
            )
        }
    }

    fun requireSession(context: VerifiedAppContext, session: ServiceSessionFacts) {
        if (session.closed) {
            throw HostServiceException(HostServiceErrors.SESSION_CLOSED, "session is closed")
        }
        if (session.accountId != context.accountId ||
            session.appId != context.appId ||
            session.pageScope != context.pageScope
        ) {
            throw HostServiceException(
                HostServiceErrors.PERMISSION_DENIED,
                "session does not belong to this page run",
            )
        }
    }

    /**
     * Returns the contract access class (`read`/`control`/`stop`) or throws. A read-only
     * caller and a caller without the device lease both get `control_required`.
     */
    fun requireMethod(
        context: VerifiedAppContext,
        session: ServiceSessionFacts,
        method: String,
        access: String?,
        declaredMethods: List<String>,
        decision: HostServicePolicyDecision,
        holdsControl: Boolean,
    ): String {
        requireSession(context, session)
        if (method !in declaredMethods) {
            throw HostServiceException(
                HostServiceErrors.PERMISSION_DENIED,
                "method is not declared by the app build",
            )
        }
        if (context.grantedMethods != null && method !in context.grantedMethods) {
            throw HostServiceException(
                HostServiceErrors.PERMISSION_DENIED,
                "the user has not granted this method to the app",
            )
        }
        val resolved = access
            ?: throw HostServiceException(HostServiceErrors.METHOD_NOT_FOUND, "unknown method")
        when (resolved) {
            "control" -> {
                if (context.readOnly || session.readOnly || !holdsControl) {
                    throw HostServiceException(
                        HostServiceErrors.CONTROL_REQUIRED,
                        "an exclusive control lease is required",
                    )
                }
                if (!decision.allowsInvoke) {
                    throw HostServiceException(decision.reasonCode ?: HostServiceErrors.POLICY_EXPIRED, "control denied")
                }
            }

            "stop" -> if (!decision.allowsStop) {
                throw HostServiceException(decision.reasonCode ?: HostServiceErrors.POLICY_EXPIRED, "stop denied")
            }

            "read" -> if (!decision.allowsInvoke) {
                throw HostServiceException(decision.reasonCode ?: HostServiceErrors.POLICY_EXPIRED, "read denied")
            }

            else -> throw HostServiceException(HostServiceErrors.METHOD_NOT_FOUND, "unknown method access")
        }
        return resolved
    }

    fun requireControl(
        context: VerifiedAppContext,
        session: ServiceSessionFacts,
        decision: HostServicePolicyDecision,
        holderAppId: String?,
        userConfirmed: Boolean,
    ) {
        requireSession(context, session)
        if (context.readOnly || session.readOnly) {
            throw HostServiceException(
                HostServiceErrors.CONTROL_REQUIRED,
                "the app only has read access",
            )
        }
        if (!decision.allowsInvoke) {
            throw HostServiceException(decision.reasonCode ?: HostServiceErrors.POLICY_EXPIRED, "control denied")
        }
        if (holderAppId != null && holderAppId != context.appId) {
            throw HostServiceException(
                HostServiceErrors.CONTROL_BUSY,
                "another app is controlling this device",
            )
        }
        if (!userConfirmed) {
            throw HostServiceException(
                HostServiceErrors.CONSENT_REQUIRED,
                "the user must confirm control in the native panel",
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Per-session request registry (spec §8: 16 pending RPCs).
// ---------------------------------------------------------------------------

internal class HostServiceRequestRegistry(
    private val maxPendingPerSession: Int = HostServiceLimits.MAX_PENDING_RPCS_PER_SESSION,
) {
    private val lock = Any()
    private val pending = HashMap<String, MutableSet<String>>()
    private val cancelled = HashSet<String>()

    fun begin(sessionId: String, requestId: String): Boolean = synchronized(lock) {
        val ids = pending.getOrPut(sessionId) { LinkedHashSet() }
        if (requestId in ids) return false
        if (ids.size >= maxPendingPerSession) return false
        ids.add(requestId)
        cancelled.remove(key(sessionId, requestId))
        true
    }

    fun finish(sessionId: String, requestId: String): Boolean = synchronized(lock) {
        val ids = pending[sessionId] ?: return false
        val removed = ids.remove(requestId)
        if (ids.isEmpty()) pending.remove(sessionId)
        removed
    }

    /** Marks a pending request cancelled but leaves it in the registry for a late result. */
    fun cancel(sessionId: String, requestId: String): Boolean = synchronized(lock) {
        val ids = pending[sessionId] ?: return false
        if (!ids.contains(requestId)) return false
        cancelled.add(key(sessionId, requestId))
        true
    }

    /**
     * Removes a request that will never be dispatched (cancelled before the executor ran).
     * The cancelled marker stays so a racing completion is still discarded.
     */
    fun abandon(sessionId: String, requestId: String): Boolean = synchronized(lock) {
        cancelled.add(key(sessionId, requestId))
        val ids = pending[sessionId] ?: return false
        val removed = ids.remove(requestId)
        if (ids.isEmpty()) pending.remove(sessionId)
        removed
    }

    fun isCancelled(sessionId: String, requestId: String): Boolean =
        synchronized(lock) { key(sessionId, requestId) in cancelled }

    /** Clears the marker after a late result was observed and dropped. */
    fun clearCancelled(sessionId: String, requestId: String): Boolean =
        synchronized(lock) { cancelled.remove(key(sessionId, requestId)) }

    fun pendingCount(sessionId: String): Int = synchronized(lock) { pending[sessionId]?.size ?: 0 }

    /** Fails every in-flight request for a closing session; late results must be dropped. */
    fun takeSession(sessionId: String): List<String> = synchronized(lock) {
        val ids = pending.remove(sessionId) ?: return emptyList()
        ids.forEach { cancelled.add(key(sessionId, it)) }
        ids.toList()
    }

    private fun key(sessionId: String, requestId: String) = "$sessionId\u0000$requestId"
}

// ---------------------------------------------------------------------------
// Per-instance event sequencing, atomic snapshot subscribe, bounded backlog.
// ---------------------------------------------------------------------------

internal data class ServiceEventEnvelope(
    val sessionId: String,
    val subscriptionId: String,
    val instanceId: String,
    val seq: Long,
    val name: String,
    val emittedAt: String,
    val dataJson: String,
)

internal fun interface ServiceEventSink {
    fun deliver(envelope: ServiceEventEnvelope)
}

internal sealed class ServiceSubscribeOutcome {
    data class Subscribed(val subscriptionId: String) : ServiceSubscribeOutcome()
    data class Rejected(val code: String, val message: String) : ServiceSubscribeOutcome()
}

/**
 * One event sequencer per service instance. `seq` is instance-wide and monotonic, so two
 * app sessions never observe different numbers for the same emitted event.
 *
 * `subscribe(replayLatest = true)` registers the subscription and enqueues the cached
 * latest snapshot under the same lock, which is the atomic snapshot+cursor required by
 * spec §7.2: the snapshot is delivered first and every later event has a larger `seq`.
 *
 * When a subscriber falls more than [maxBacklog] events behind, the pending backlog is
 * replaced by a single `resync` control event carrying the latest snapshot. No event is
 * silently replayed out of order.
 */
internal class HostServiceEventBus(
    private val instanceId: String,
    private val maxSubscriptionsPerSession: Int = HostServiceLimits.MAX_SUBSCRIPTIONS_PER_SESSION,
    private val maxBacklog: Int = HostServiceLimits.MAX_SUBSCRIPTION_BACKLOG,
) {
    private class Sub(
        val sessionId: String,
        val subscriptionId: String,
        val event: String,
        var sink: ServiceEventSink,
    ) {
        val pending = ArrayDeque<ServiceEventEnvelope>()
    }

    private val lock = Any()
    private val subscriptions = LinkedHashMap<String, Sub>()
    private val latest = HashMap<String, ServiceEventEnvelope>()
    private var seq = 0L

    fun subscribe(
        sessionId: String,
        subscriptionId: String,
        event: String,
        replayLatest: Boolean,
        sink: ServiceEventSink,
    ): ServiceSubscribeOutcome = synchronized(lock) {
        val key = key(sessionId, subscriptionId)
        val existing = subscriptions[key]
        if (existing != null) {
            if (existing.event != event) {
                return ServiceSubscribeOutcome.Rejected(
                    HostServiceErrors.INVALID_PARAMS,
                    "subscription id is already bound to another event",
                )
            }
            // Replace the sink atomically under the same lock that serializes delivery, so
            // a re-subscribe never leaves a stale callback receiving events.
            existing.sink = sink
            return ServiceSubscribeOutcome.Subscribed(subscriptionId)
        }
        if (subscriptions.values.count { it.sessionId == sessionId } >= maxSubscriptionsPerSession) {
            return ServiceSubscribeOutcome.Rejected(
                HostServiceErrors.RESOURCE_EXHAUSTED,
                "session has reached $maxSubscriptionsPerSession subscriptions",
            )
        }
        val sub = Sub(sessionId, subscriptionId, event, sink)
        subscriptions[key] = sub
        if (replayLatest) {
            latest[event]?.let { snapshot ->
                sub.pending.addLast(snapshot.copy(sessionId = sessionId, subscriptionId = subscriptionId))
            }
        }
        ServiceSubscribeOutcome.Subscribed(subscriptionId)
    }

    fun unsubscribe(sessionId: String, subscriptionId: String): Boolean = synchronized(lock) {
        subscriptions.remove(key(sessionId, subscriptionId)) != null
    }

    fun removeSession(sessionId: String): Int = synchronized(lock) {
        val keys = subscriptions.values.filter { it.sessionId == sessionId }.map { key(it.sessionId, it.subscriptionId) }
        keys.forEach { subscriptions.remove(it) }
        keys.size
    }

    /** Active `(subscriptionId, event)` pairs for one session, used to emit termination. */
    fun subscriptionsForSession(sessionId: String): List<Pair<String, String>> = synchronized(lock) {
        subscriptions.values
            .filter { it.sessionId == sessionId }
            .map { it.subscriptionId to it.event }
    }

    fun subscriptionCount(sessionId: String): Int =
        synchronized(lock) { subscriptions.values.count { it.sessionId == sessionId } }

    fun currentSeq(): Long = synchronized(lock) { seq }

    fun latestSnapshot(event: String): ServiceEventEnvelope? = synchronized(lock) { latest[event] }

    /**
     * Fans one emitted service event out to every matching subscription in this instance.
     * Returns the assigned instance sequence number.
     */
    fun publish(name: String, dataJson: String, emittedAt: String): Long = synchronized(lock) {
        val assigned = ++seq
        val base = ServiceEventEnvelope(
            sessionId = "",
            subscriptionId = "",
            instanceId = instanceId,
            seq = assigned,
            name = name,
            emittedAt = emittedAt,
            dataJson = dataJson,
        )
        latest[name] = base
        for (sub in subscriptions.values) {
            if (sub.event != name) continue
            if (sub.pending.size >= maxBacklog) {
                sub.pending.clear()
                sub.pending.addLast(
                    ServiceEventEnvelope(
                        sessionId = sub.sessionId,
                        subscriptionId = sub.subscriptionId,
                        instanceId = instanceId,
                        seq = assigned,
                        name = "resync",
                        emittedAt = emittedAt,
                        dataJson = resyncData(name, dataJson),
                    ),
                )
                continue
            }
            sub.pending.addLast(base.copy(sessionId = sub.sessionId, subscriptionId = sub.subscriptionId))
        }
        assigned
    }

    /** Delivers queued events for one session in order. Called by the broker's main loop. */
    fun drain(sessionId: String) {
        val batch = ArrayList<Pair<ServiceEventSink, ServiceEventEnvelope>>()
        synchronized(lock) {
            for (sub in subscriptions.values) {
                if (sub.sessionId != sessionId) continue
                while (sub.pending.isNotEmpty()) {
                    batch.add(sub.sink to sub.pending.removeFirst())
                }
            }
        }
        batch.forEach { (sink, envelope) -> sink.deliver(envelope) }
    }

    fun drainAll() {
        val sessions = synchronized(lock) { subscriptions.values.map { it.sessionId }.toSet() }
        sessions.forEach(::drain)
    }

    private fun resyncData(name: String, dataJson: String): String = try {
        JSONObject()
            .put("event", name)
            .put("snapshot", JSONTokener(dataJson).nextValue())
            .toString()
    } catch (_: Exception) {
        JSONObject().put("event", name).put("snapshot", dataJson).toString()
    }

    private fun key(sessionId: String, subscriptionId: String) = "$sessionId\u0000$subscriptionId"
}

// ---------------------------------------------------------------------------
// Exclusive control lease (spec §9.2).
// ---------------------------------------------------------------------------

internal data class ControlLease(
    val leaseId: String,
    val address: String,
    val accountId: String,
    val appId: String,
    val sessionId: String,
    val pageScope: String,
    val acquiredAtMs: Long,
    val expiresAtMs: Long,
)

internal sealed class ControlLeaseOutcome {
    data class Granted(val lease: ControlLease) : ControlLeaseOutcome()
    data class Busy(val holderAppId: String) : ControlLeaseOutcome()
    data class Denied(val code: String, val message: String) : ControlLeaseOutcome()
}

internal data class ControlConfirmationRequest(
    val accountId: String,
    val appId: String,
    val serviceId: String,
    val deviceId: String,
    val address: String,
    val existingControllerAppId: String?,
    /** Verified display name of the requesting app; null when the host has none. */
    val appName: String? = null,
)

/**
 * Native confirmation hook. The composition root injects the host sheet adapter; the default
 * stub denies with `consent_required` instead of granting control from a JS call alone.
 */
internal fun interface HostControlConfirmation {
    fun requestConfirmation(request: ControlConfirmationRequest, callback: (Boolean) -> Unit)
}

internal class HostControlPanelStub(
    private val decide: (ControlConfirmationRequest) -> Boolean = { false },
) : HostControlConfirmation {
    override fun requestConfirmation(request: ControlConfirmationRequest, callback: (Boolean) -> Unit) {
        callback(decide(request))
    }
}

/**
 * One user-initiated install request coming from a verified page. The host panel resolves the
 * release, shows the native install sheet and only then calls the installer.
 */
internal data class HostServiceInstallRequest(
    val accountId: String,
    val appId: String,
    val appName: String?,
    val serviceId: String,
    val dependency: ServiceDependency,
)

/**
 * Native install-panel hook. It never installs from a JS call alone; the default stub fails
 * closed with `unavailable` until the composition root wires the real panel.
 */
internal fun interface HostServiceInstallCoordinator {
    fun requestInstall(
        request: HostServiceInstallRequest,
        callback: (Result<ServiceInstallation>) -> Unit,
    )
}

internal class HostServiceInstallUnavailable : HostServiceInstallCoordinator {
    override fun requestInstall(
        request: HostServiceInstallRequest,
        callback: (Result<ServiceInstallation>) -> Unit,
    ) {
        callback(
            Result.failure(
                HostServiceException(
                    "unavailable",
                    tr(R.string.device_installer_unavailable_install_the_service_manually_outside),
                ),
            ),
        )
    }
}

/**
 * One lease per physical address. Renewal is driven by native page visibility and IPC
 * liveness; JS cannot extend it. Hiding the page revokes immediately, and the second app
 * gets `control_busy` without preemption.
 */
internal class HostControlLeaseMachine(
    private val leaseMs: Long = HostServiceLimits.CONTROL_LEASE_MS,
) {
    private val lock = Any()
    private val leases = HashMap<String, ControlLease>()

    fun active(address: String, nowMs: Long): ControlLease? = synchronized(lock) {
        prune(address, nowMs)
        leases[address.lowercase()]
    }

    /** Non-pruning lookup: callers decide whether an expired lease is a cleanup event. */
    fun peek(address: String): ControlLease? = synchronized(lock) {
        leases[address.lowercase()]
    }

    /** Non-pruning session check used for connection revocation decisions. */
    fun isSessionHolder(address: String, sessionId: String): Boolean = synchronized(lock) {
        leases[address.lowercase()]?.sessionId == sessionId
    }

    fun holderAppId(address: String, nowMs: Long): String? = synchronized(lock) {
        val current = leases[address.lowercase()] ?: return null
        if (nowMs > current.expiresAtMs) null else current.appId
    }

    fun acquire(
        address: String,
        accountId: String,
        appId: String,
        sessionId: String,
        pageScope: String,
        userConfirmed: Boolean,
        nowMs: Long,
    ): ControlLeaseOutcome = synchronized(lock) {
        val key = address.lowercase()
        val current = leases[key]
        if (current != null) {
            if (nowMs > current.expiresAtMs) {
                return ControlLeaseOutcome.Denied(
                    HostServiceErrors.CONTROL_REQUIRED,
                    "the previous control lease expired and is being stopped",
                )
            }
            if (current.appId == appId && current.sessionId == sessionId) {
                val renewed = current.copy(expiresAtMs = nowMs + leaseMs)
                leases[key] = renewed
                return ControlLeaseOutcome.Granted(renewed)
            }
            return ControlLeaseOutcome.Busy(current.appId)
        }
        if (!userConfirmed) {
            return ControlLeaseOutcome.Denied(
                HostServiceErrors.CONSENT_REQUIRED,
                "the user must confirm control in the native panel",
            )
        }
        val lease = ControlLease(
            leaseId = UUID.randomUUID().toString(),
            address = key,
            accountId = accountId,
            appId = appId,
            sessionId = sessionId,
            pageScope = pageScope,
            acquiredAtMs = nowMs,
            expiresAtMs = nowMs + leaseMs,
        )
        leases[key] = lease
        ControlLeaseOutcome.Granted(lease)
    }

    /**
     * Renews only when the native page is visible and the session is still the holder.
     * A hidden page revokes immediately instead of waiting for the 15 s expiry.
     */
    fun renew(
        address: String,
        appId: String,
        sessionId: String,
        pageScope: String,
        pageVisible: Boolean,
        nowMs: Long,
    ): Boolean = synchronized(lock) {
        val key = address.lowercase()
        val current = leases[key] ?: return false
        if (nowMs > current.expiresAtMs) return false
        if (current.appId != appId ||
            current.sessionId != sessionId ||
            current.pageScope != pageScope
        ) {
            return false
        }
        if (!pageVisible) {
            leases.remove(key)
            return false
        }
        leases[key] = current.copy(expiresAtMs = nowMs + leaseMs)
        true
    }

    fun holds(address: String, appId: String, sessionId: String, nowMs: Long): Boolean {
        val current = active(address, nowMs) ?: return false
        return current.appId == appId && current.sessionId == sessionId
    }

    /** Non-pruning check used by the broker's lease watchdog. */
    fun isCurrent(address: String, leaseId: String): Boolean = synchronized(lock) {
        leases[address.lowercase()]?.leaseId == leaseId
    }

    fun hasExpired(address: String, leaseId: String, nowMs: Long): Boolean = synchronized(lock) {
        val current = leases[address.lowercase()] ?: return false
        current.leaseId == leaseId && nowMs > current.expiresAtMs
    }

    fun release(address: String, sessionId: String): ControlLease? = synchronized(lock) {
        val key = address.lowercase()
        val current = leases[key] ?: return null
        if (current.sessionId != sessionId) return null
        leases.remove(key)
    }

    fun revoke(address: String): ControlLease? = synchronized(lock) { leases.remove(address.lowercase()) }

    fun revokeSession(sessionId: String): List<ControlLease> = synchronized(lock) {
        val removed = leases.values.filter { it.sessionId == sessionId }
        removed.forEach { leases.remove(it.address) }
        removed
    }

    fun onPageHidden(pageScope: String, nowMs: Long): List<ControlLease> = synchronized(lock) {
        val removed = leases.values.filter { it.pageScope == pageScope }
        removed.forEach { leases.remove(it.address) }
        removed
    }

    /** Removes and returns every expired lease. Called from the broker's lease watchdog. */
    fun expire(nowMs: Long): List<ControlLease> = synchronized(lock) {
        val expired = leases.values.filter { nowMs > it.expiresAtMs }
        expired.forEach { leases.remove(it.address) }
        expired
    }

    fun clear() {
        synchronized(lock) { leases.clear() }
    }

    private fun prune(address: String, nowMs: Long) {
        val key = address.lowercase()
        val current = leases[key] ?: return
        if (nowMs > current.expiresAtMs) leases.remove(key)
    }
}

// ---------------------------------------------------------------------------
// Native stop sequence and budget (spec §9.3).
// ---------------------------------------------------------------------------

internal enum class HostStopOutcome {
    CONFIRMED,
    UNCONFIRMED,
}

internal data class HostStopResult(
    val outcome: HostStopOutcome,
    val code: String?,
    val message: String,
    val framesSent: Int,
    val framesAcked: Int,
    val readback: Map<String, Int>,
    val startedAtMs: Long,
    val finishedAtMs: Long,
) {
    val confirmed: Boolean get() = outcome == HostStopOutcome.CONFIRMED

    val uiMessage: String
        get() = if (confirmed) {
            tr(R.string.host_stop_confirmed)
        } else {
            tr(R.string.device_stop_not_confirmed_use_the_physical_stop)
        }

    companion object {
        fun notSent(startedAtMs: Long, nowMs: Long, reason: String): HostStopResult = HostStopResult(
            outcome = HostStopOutcome.UNCONFIRMED,
            code = HostServiceErrors.STOP_UNCONFIRMED,
            message = reason,
            framesSent = 0,
            framesAcked = 0,
            readback = emptyMap(),
            startedAtMs = startedAtMs,
            finishedAtMs = nowMs,
        )
    }
}

internal sealed class HostStopAction {
    data class Write(
        val index: Int,
        val frame: HostStopFrameBytes,
        val timeoutMs: Long,
    ) : HostStopAction()

    data class AwaitVerification(val timeoutMs: Long) : HostStopAction()

    object Idle : HostStopAction()

    data class Finished(val result: HostStopResult) : HostStopAction()
}

/**
 * Deterministic stop state machine: send the declared frames in order, then verify readback.
 *
 * Confirmation requires every declared stop frame to be acknowledged **and** a valid
 * heartbeat matching the full expectation inside the single total budget (max 5 s). A missing ACK,
 * a disconnect or a budget expiry yields `stop_unconfirmed`, never "stopped".
 */
internal class HostStopSession(
    private val frames: List<HostStopFrameBytes>,
    private val startedAtMs: Long,
    expected: Map<String, Int>,
    maxDurationMs: Long = HostServiceLimits.STOP_BUDGET_MS,
    private val verifyRequired: Boolean = true,
    private val stepTimeoutMs: Long = 2_000L,
) {
    private enum class Phase { WRITING, VERIFYING, FINISHED }

    private val deadlineMs: Long
    private var phase = Phase.WRITING
    private var index = 0
    private var acked = 0
    private var failed: String? = null
    private val expected = expected.toMap()
    private var readback = emptyMap<String, Int>()
    private var stepDeadlineMs = Long.MAX_VALUE
    private var finished: HostStopResult? = null
    private var sent = 0

    init {
        if (verifyRequired && expected.isEmpty()) {
            throw HostServiceException(HostServiceErrors.INSTALLATION_INVALID, "missing stop expectations")
        }
        if (frames.isEmpty()) {
            throw HostServiceException(HostServiceErrors.INSTALLATION_INVALID, "stop plan has no frames")
        }
        val budget = maxDurationMs.coerceIn(1L, HostServiceLimits.STOP_BUDGET_MS)
        deadlineMs = startedAtMs + budget
    }

    val totalBudgetMs: Long get() = deadlineMs - startedAtMs

    fun remainingMs(nowMs: Long): Long = (deadlineMs - nowMs).coerceAtLeast(0L)

    fun result(): HostStopResult? = finished

    fun next(nowMs: Long): HostStopAction {
        finished?.let { return HostStopAction.Finished(it) }
        if (nowMs >= deadlineMs) return finishUnconfirmed(nowMs, "stop budget expired")
        return when (phase) {
            Phase.FINISHED -> HostStopAction.Finished(finished!!)
            Phase.WRITING -> {
                if (index >= frames.size) {
                    phase = Phase.VERIFYING
                    return next(nowMs)
                }
                val timeout = minOf(stepTimeoutMs, deadlineMs - nowMs).coerceAtLeast(1L)
                stepDeadlineMs = nowMs + timeout
                HostStopAction.Write(index, frames[index], timeout)
            }

            Phase.VERIFYING -> {
                if (canConfirm()) {
                    finishConfirmed(nowMs)
                } else {
                    HostStopAction.AwaitVerification((deadlineMs - nowMs).coerceAtLeast(1L))
                }
            }
        }
    }

    /**
     * A profile that does not require a valid heartbeat still needs a terminal success path:
     * every stop frame must be acknowledged and none may have failed. When the profile does
     * require readback, all expected values must match in the same frame.
     */
    private fun canConfirm(): Boolean =
        acked == frames.size && failed == null && (!verifyRequired || readback == expected)

    /** The device acknowledged the current stop frame (valid ACK, not just OS write success). */
    fun onWriteAcknowledged(nowMs: Long): HostStopAction {
        if (finished != null) return HostStopAction.Finished(finished!!)
        if (phase != Phase.WRITING) return next(nowMs)
        acked += 1
        index += 1
        sent = index
        stepDeadlineMs = Long.MAX_VALUE
        return next(nowMs)
    }

    /** The frame was rejected, timed out or never left the queue. Continue with the next. */
    fun onWriteFailed(code: String, nowMs: Long): HostStopAction {
        if (finished != null) return HostStopAction.Finished(finished!!)
        if (phase != Phase.WRITING) return next(nowMs)
        if (failed == null) failed = code
        index += 1
        sent = index
        stepDeadlineMs = Long.MAX_VALUE
        return next(nowMs)
    }

    /** Feed one BCC-valid, complete heartbeat readback. */
    fun onHeartbeat(values: Map<String, Int>, nowMs: Long): HostStopAction {
        finished?.let { return HostStopAction.Finished(it) }
        if (nowMs >= deadlineMs) return finishUnconfirmed(nowMs, "stop budget expired")
        // Heartbeats can arrive while a stop frame is still waiting for its ACK. They must
        // not re-send the frame or be mistaken for verification.
        if (phase != Phase.VERIFYING) return HostStopAction.Idle
        readback = values.toMap()
        if (canConfirm()) {
            return finishConfirmed(nowMs)
        }
        return next(nowMs)
    }

    fun onTick(nowMs: Long): HostStopAction {
        finished?.let { return HostStopAction.Finished(it) }
        if (nowMs >= deadlineMs) return finishUnconfirmed(nowMs, "stop budget expired")
        if (phase == Phase.WRITING && nowMs >= stepDeadlineMs) {
            return onWriteFailed(HostServiceErrors.DEVICE_TIMEOUT, nowMs)
        }
        return next(nowMs)
    }

    private fun finishConfirmed(nowMs: Long): HostStopAction {
        val result = HostStopResult(
            outcome = HostStopOutcome.CONFIRMED,
            code = null,
            message = "declared stop sequence confirmed",
            framesSent = sent,
            framesAcked = acked,
            readback = readback,
            startedAtMs = startedAtMs,
            finishedAtMs = nowMs,
        )
        finished = result
        phase = Phase.FINISHED
        return HostStopAction.Finished(result)
    }

    private fun finishUnconfirmed(nowMs: Long, reason: String): HostStopAction {
        val detail = if (failed != null) "$reason (${failed})" else reason
        val result = HostStopResult(
            outcome = HostStopOutcome.UNCONFIRMED,
            code = HostServiceErrors.STOP_UNCONFIRMED,
            message = detail,
            framesSent = sent,
            framesAcked = acked,
            readback = readback,
            startedAtMs = startedAtMs,
            finishedAtMs = nowMs,
        )
        finished = result
        phase = Phase.FINISHED
        return HostStopAction.Finished(result)
    }
}

// ---------------------------------------------------------------------------
// Cleanup policy for close/worker death/policy loss/unbind/account switch.
// ---------------------------------------------------------------------------

internal enum class HostCleanupTrigger {
    READ_SESSION_CLOSED,
    CONTROL_SESSION_CLOSED,
    WORKER_LOST,
    POLICY_REVOKED,
    POLICY_EXPIRED,
    DEVICE_UNBOUND,
    ACCOUNT_CHANGED,
    HOST_BACKGROUND,
    BLUETOOTH_OFF,
    SERVICE_UNINSTALLED,
}

internal data class HostCleanupDecision(
    val stopOutput: Boolean,
    val revokeControl: Boolean,
    val terminateWorker: Boolean,
    val terminateAllSessions: Boolean,
)

internal object HostLifecyclePolicy {
    fun decide(
        trigger: HostCleanupTrigger,
        closingSessionHeldControl: Boolean,
        otherSessions: Int,
    ): HostCleanupDecision = when (trigger) {
        // A read-only page closing never stops the device out from under its controller.
        HostCleanupTrigger.READ_SESSION_CLOSED -> HostCleanupDecision(
            stopOutput = false,
            revokeControl = false,
            terminateWorker = false,
            terminateAllSessions = false,
        )

        HostCleanupTrigger.CONTROL_SESSION_CLOSED -> HostCleanupDecision(
            stopOutput = closingSessionHeldControl,
            revokeControl = closingSessionHeldControl,
            terminateWorker = false,
            terminateAllSessions = false,
        )

        HostCleanupTrigger.WORKER_LOST -> HostCleanupDecision(true, true, true, true)
        HostCleanupTrigger.POLICY_REVOKED -> HostCleanupDecision(true, true, true, true)
        HostCleanupTrigger.POLICY_EXPIRED -> HostCleanupDecision(true, true, true, true)
        HostCleanupTrigger.DEVICE_UNBOUND -> HostCleanupDecision(true, true, true, true)
        HostCleanupTrigger.ACCOUNT_CHANGED -> HostCleanupDecision(true, true, true, true)
        HostCleanupTrigger.HOST_BACKGROUND -> HostCleanupDecision(true, true, true, true)
        HostCleanupTrigger.BLUETOOTH_OFF -> HostCleanupDecision(true, true, true, true)
        HostCleanupTrigger.SERVICE_UNINSTALLED -> HostCleanupDecision(true, true, true, true)
    }

    fun shouldScheduleIdleShutdown(trigger: HostCleanupTrigger, otherSessions: Int): Boolean =
        trigger == HostCleanupTrigger.READ_SESSION_CLOSED && otherSessions == 0
}

/** Simple per-instance log rate limit plus MAC/token redaction. */
internal class HostServiceLogLimiter(
    private val maxPerWindow: Int = 20,
    private val windowMs: Long = 1_000L,
) {
    private var windowStart = Long.MIN_VALUE
    private var count = 0

    @Synchronized
    fun allow(nowMs: Long): Boolean {
        if (windowStart == Long.MIN_VALUE || nowMs - windowStart >= windowMs) {
            windowStart = nowMs
            count = 0
        }
        if (count >= maxPerWindow) return false
        count += 1
        return true
    }
}

internal object HostServiceLogRedaction {
    private val MAC = Regex("(?i)\\b([0-9a-f]{2}:){5}[0-9a-f]{2}\\b")
    private val BEARER = Regex("(?i)bearer\\s+[A-Za-z0-9._~+/=-]+")
    private val TOKEN = Regex("(?i)(access_token|token|secret|password)=([^&\\s]+)")

    fun redact(text: String): String = text
        .replace(MAC, "**:**:**:**:**:**")
        .replace(BEARER, "Bearer <redacted>")
        .replace(TOKEN, "$1=<redacted>")
        .take(4_096)
}

// ---------------------------------------------------------------------------
// Worker -> host port protocol (ble/storage/log/timer/event/response).
// ---------------------------------------------------------------------------

internal enum class HostWorkerPort {
    BLE,
    STORAGE,
    LOG,
    TIMER,
    EVENT,
    RESPONSE,
    OVERFLOW,
    UNKNOWN,
}

internal data class HostPortCommand(
    val port: HostWorkerPort,
    val op: String,
    val requestId: String?,
    val sessionId: String,
    val callRequestId: String,
    val payloadJson: String,
    val level: String,
    val message: String,
    val name: String,
    val emittedAt: String,
    val dataJson: String,
)

internal object HostPortProtocol {
    const val MAX_BYTES = HostServiceLimits.MAX_HOST_PORT_MESSAGE_BYTES

    fun parse(raw: String): HostPortCommand {
        if (raw.isEmpty() || HostServicePolicy.utf8Length(raw) > MAX_BYTES) {
            throw HostServiceException(
                HostServiceErrors.RESOURCE_EXHAUSTED,
                "host-port command exceeds the 64 KiB limit",
            )
        }
        val json = try {
            JSONObject(raw)
        } catch (_: Exception) {
            throw HostServiceException(HostServiceErrors.RUNTIME_FAILED, "host-port command is not JSON")
        }
        val port = when (json.optString("port")) {
            "ble" -> HostWorkerPort.BLE
            "storage" -> HostWorkerPort.STORAGE
            "log" -> HostWorkerPort.LOG
            "timer" -> HostWorkerPort.TIMER
            "event" -> HostWorkerPort.EVENT
            "response" -> HostWorkerPort.RESPONSE
            "overflow" -> HostWorkerPort.OVERFLOW
            else -> HostWorkerPort.UNKNOWN
        }
        if (port == HostWorkerPort.UNKNOWN) {
            throw HostServiceException(HostServiceErrors.RUNTIME_FAILED, "unknown host-port command")
        }
        val payload = json.opt("payload")
        val data = json.opt("data")
        return HostPortCommand(
            port = port,
            op = json.optString("op"),
            requestId = json.optString("requestId").takeIf { it.isNotBlank() },
            sessionId = json.optString("sessionId"),
            callRequestId = json.optString("callRequestId"),
            payloadJson = if (payload == null || payload == JSONObject.NULL) "null" else payload.toString(),
            level = json.optString("level", "info"),
            message = json.optString("message"),
            name = json.optString("name"),
            emittedAt = json.optString("emittedAt"),
            dataJson = if (data == null || data == JSONObject.NULL) "null" else data.toString(),
        )
    }

    fun replyOk(requestId: String, resultJson: String = "null"): String = JSONObject()
        .put("requestId", requestId)
        .put("ok", true)
        .put("result", HostServiceWire.parseJson(resultJson))
        .toString()

    fun replyError(requestId: String, code: String, message: String): String = JSONObject()
        .put("requestId", requestId)
        .put("ok", false)
        .put(
            "error",
            JSONObject()
                .put("code", code)
                .put("message", message)
                .put("retryable", false),
        )
        .toString()

    fun event(subscriptionId: String, bytes: ByteArray): String {
        val data = JSONArray()
        bytes.forEach { data.put(it.toInt() and 0xFF) }
        return JSONObject()
            .put("subscriptionId", subscriptionId)
            .put("data", data)
            .toString()
    }
}

/** Trusted caller resolution for worker host-port commands. */
internal enum class HostPortCaller {
    BOOTSTRAP,
    SESSION,
    MISSING,
    UNKNOWN,
}

internal object HostPortSessionPolicy {
    fun resolve(
        sessionId: String,
        bootstrapSessionId: String,
        knownSessions: Set<String>,
    ): HostPortCaller = when {
        sessionId.isBlank() -> HostPortCaller.MISSING
        sessionId == bootstrapSessionId -> HostPortCaller.BOOTSTRAP
        sessionId in knownSessions -> HostPortCaller.SESSION
        else -> HostPortCaller.UNKNOWN
    }
}

/** Trusted class derivation for worker BLE port operations. */
internal object HostPortPolicy {
    /**
     * A read-only session can only write read-class frames; the controller may write
     * control frames. The frame gate still validates header/command/payload/BCC.
     */
    fun bleWritePurpose(holdsControl: Boolean): HostFramePurpose =
        if (holdsControl) HostFramePurpose.CONTROL else HostFramePurpose.READ

    fun allowBleWrite(holdsControl: Boolean, readOnly: Boolean): Boolean =
        holdsControl && !readOnly
}

// ---------------------------------------------------------------------------
// Broker concurrency guards (pure, JVM-testable).
// ---------------------------------------------------------------------------

/**
 * Physical-address monitor registry. Locks are intentionally retained for the process
 * lifetime: an address set is bounded and removing a monitor after use lets a waiter and a
 * third caller create two instances for the same address.
 */
internal class HostServiceInstanceLocks {
    private val registryLock = Any()
    private val locks = HashMap<String, Any>()

    fun monitor(key: String): Any = synchronized(registryLock) {
        locks.getOrPut(key.lowercase()) { Any() }
    }

    fun <T> withLock(key: String, block: () -> T): T = synchronized(monitor(key), block)

    fun size(): Int = synchronized(registryLock) { locks.size }
}

/**
 * Closing gate for one instance's session map. `add` and `beginClosing` share one monitor,
 * so a session can never be inserted after the termination snapshot and miss
 * `sessionTerminated`.
 */
internal class HostSessionGate<T> {
    private val lock = Any()
    private val sessions = LinkedHashMap<String, T>()
    private var closing = false

    val isClosing: Boolean get() = synchronized(lock) { closing }

    fun beginClosing(): Boolean = synchronized(lock) {
        if (closing) false else {
            closing = true
            true
        }
    }

    fun add(key: String, value: T): Boolean = synchronized(lock) {
        if (closing) return false
        sessions[key] = value
        true
    }

    fun remove(key: String): T? = synchronized(lock) { sessions.remove(key) }

    fun snapshot(): List<T> = synchronized(lock) { sessions.values.toList() }

    fun count(): Int = synchronized(lock) { sessions.size }

    fun isEmpty(): Boolean = synchronized(lock) { sessions.isEmpty() }

    /** Atomically drains the map; caller must already hold the closing transition. */
    fun clear(): List<T> = synchronized(lock) {
        val snapshot = sessions.values.toList()
        sessions.clear()
        snapshot
    }
}

/** Duration is tracked on the monotonic device clock after validating the server response. */
internal data class HostServiceSessionGrant(
    val methods: Set<String>,
    val events: Set<String>,
    val expiresAtMs: Long,
    val canonicalPolicy: HostServicePolicySnapshot? = null,
) {
    fun decision(nowMs: Long): HostServicePolicyDecision {
        val live = nowMs < expiresAtMs
        return HostServicePolicyDecision(
            if (live) HostPolicyAccess.FULL else HostPolicyAccess.LIMITED_STOP,
            if (live) null else HostServiceErrors.POLICY_EXPIRED,
            live, live, true, 0L, null,
        )
    }

    fun renew(next: HostServiceSessionGrant, nowMs: Long): HostServiceSessionGrant? {
        if (nowMs >= expiresAtMs || nowMs >= next.expiresAtMs ||
            !next.methods.containsAll(methods) || !next.events.containsAll(events)
        ) return null
        return copy(expiresAtMs = next.expiresAtMs, canonicalPolicy = next.canonicalPolicy)
    }
}

/** Stop result surfaced to the affected session and the host device page. */
internal data class HostStopAlert(
    val code: String,
    val message: String,
    val retryable: Boolean,
    val outcome: String,
)

internal object HostStopNotifications {
    /**
     * Confirmed stops are silent here (the caller already has the result); failures produce
     * the exact user-facing text that must never claim the device stopped.
     */
    fun alert(result: HostStopResult): HostStopAlert? {
        if (result.confirmed) return null
        return HostStopAlert(
            code = HostServiceErrors.STOP_UNCONFIRMED,
            message = result.uiMessage,
            retryable = true,
            outcome = "unknown",
        )
    }
}

// ---------------------------------------------------------------------------
// One instance per physical device (pure admission decision).
// ---------------------------------------------------------------------------

internal data class ServiceInstanceDescriptor(
    val accountId: String,
    val address: String,
    val serviceId: String,
    val releaseId: String,
)

/**
 * `releaseControl` is idempotent and only the actual holder may trigger the stop policy.
 * A read-only or non-holder session can call it without ever stopping the device or
 * stealing a lease from another app.
 */
internal object HostServiceReleasePolicy {
    fun shouldStop(heldControl: Boolean, readOnly: Boolean): Boolean = heldControl && !readOnly
}

internal sealed class ServiceInstanceAdmission {
    object Reuse : ServiceInstanceAdmission()
    object Create : ServiceInstanceAdmission()
    data class Rejected(val code: String, val message: String) : ServiceInstanceAdmission()
}

internal object HostServiceInstances {
    /**
     * The same physical address can only run one driver version. A different service or a
     * different release for an existing address is refused; it must not silently attach
     * to another driver's GATT session.
     */
    fun admit(
        existing: ServiceInstanceDescriptor?,
        requested: ServiceInstanceDescriptor,
    ): ServiceInstanceAdmission {
        if (existing == null) return ServiceInstanceAdmission.Create
        if (!existing.address.equals(requested.address, ignoreCase = true)) {
            return ServiceInstanceAdmission.Create
        }
        if (existing.accountId != requested.accountId) {
            return ServiceInstanceAdmission.Rejected(
                HostServiceErrors.PERMISSION_DENIED,
                "the physical device belongs to another account",
            )
        }
        if (existing.serviceId != requested.serviceId) {
            return ServiceInstanceAdmission.Rejected(
                HostServiceErrors.DEVICE_BUSY,
                "the physical device is already bound to another service",
            )
        }
        if (existing.releaseId != requested.releaseId) {
            return ServiceInstanceAdmission.Rejected(
                HostServiceErrors.VERSION_CONFLICT,
                "the physical device is pinned to another release",
            )
        }
        return ServiceInstanceAdmission.Reuse
    }
}

// ---------------------------------------------------------------------------
// Bridge envelopes (JSON strings handed to HostServiceModule, task 7).
// ---------------------------------------------------------------------------

internal object HostServiceWire {
    private val IDENTITY_FIELDS = setOf("appId", "accountId", "leaseId", "userId", "scope", "pageScope")

    fun rejectIdentity(json: JSONObject, label: String) {
        for (field in IDENTITY_FIELDS) {
            if (json.has(field)) {
                throw HostServiceException(
                    HostServiceErrors.PERMISSION_DENIED,
                    "$label must not supply identity field \"$field\"",
                )
            }
        }
    }

    fun rejectUnknown(json: JSONObject, allowed: Set<String>, label: String) {
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key !in allowed) {
                throw HostServiceException(
                    HostServiceErrors.INVALID_PARAMS,
                    "$label has an unknown field \"$key\"",
                )
            }
        }
    }

    fun replyOk(requestId: String?, resultJson: String, kind: String = "reply"): String {
        val json = JSONObject()
            .put("kind", kind)
            .put("ok", true)
        if (requestId != null) json.put("requestId", requestId)
        json.put("result", parseJson(resultJson))
        return json.toString()
    }

    fun replyError(
        code: String,
        message: String,
        requestId: String? = null,
        retryable: Boolean = false,
        outcome: String? = null,
    ): String {
        val error = JSONObject()
            .put("code", code)
            .put("message", message)
            .put("retryable", retryable)
        if (requestId != null) error.put("requestId", requestId)
        if (outcome != null) error.put("outcome", outcome)
        val json = JSONObject()
            .put("kind", "reply")
            .put("ok", false)
            .put("error", error)
        if (requestId != null) json.put("requestId", requestId)
        return json.toString()
    }

    fun event(envelope: ServiceEventEnvelope): String {
        val resync = envelope.name == "resync"
        val data = parseJson(envelope.dataJson)
        return JSONObject()
            .put("kind", if (resync) "resync" else "event")
            .put("sessionId", envelope.sessionId)
            .put("subscriptionId", envelope.subscriptionId)
            .put("instanceId", envelope.instanceId)
            .put("seq", envelope.seq)
            .put("name", envelope.name)
            .put("emittedAt", envelope.emittedAt)
            .put("data", data)
            .apply {
                if (resync) {
                    put("reason", "overflow")
                    (data as? JSONObject)?.opt("snapshot")?.let { put("snapshot", it) }
                }
            }
            .toString()
    }

    fun terminated(sessionId: String, instanceId: String, code: String, message: String): String =
        JSONObject()
            .put("kind", "terminated")
            .put("event", "sessionTerminated")
            .put("sessionId", sessionId)
            .put("instanceId", instanceId)
            .put("code", code)
            .put("message", message)
            .put("retryable", false)
            .toString()

    fun parseJson(raw: String): Any {
        if (raw.isBlank()) return JSONObject.NULL
        return try {
            JSONTokener(raw).nextValue()
        } catch (_: Exception) {
            raw
        }
    }

    fun parseObject(raw: String, label: String): JSONObject {
        val value = try {
            JSONTokener(raw).nextValue()
        } catch (_: Exception) {
            throw HostServiceException(HostServiceErrors.INVALID_PARAMS, "$label must be JSON")
        }
        return value as? JSONObject
            ?: throw HostServiceException(HostServiceErrors.INVALID_PARAMS, "$label must be a JSON object")
    }

    fun requireUuid(json: JSONObject, key: String): String {
        val value = json.optString(key)
        if (!UUID_RE.matches(value)) {
            throw HostServiceException(HostServiceErrors.INVALID_PARAMS, "$key must be a UUID")
        }
        return value
    }

    fun stringList(array: JSONArray): List<String> =
        List(array.length()) { index -> array.optString(index) }

    private val UUID_RE = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val NAME = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")
}

internal fun parseObject(raw: String, label: String): JSONObject = HostServiceWire.parseObject(raw, label)

internal fun requireUuid(json: JSONObject, key: String): String = HostServiceWire.requireUuid(json, key)

private val SERVICE_NAME = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")
