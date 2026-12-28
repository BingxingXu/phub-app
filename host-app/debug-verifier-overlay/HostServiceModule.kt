// Copyright (c) 2026 TikTok Pte. Ltd.
// Licensed under the Apache License Version 2.0 that can be found in the
// LICENSE file in the root directory of this source tree.
package __PACKAGE__

import android.content.Context
import com.lynx.jsbridge.LynxMethod
import com.lynx.jsbridge.LynxModule
import com.lynx.react.bridge.Callback as LynxCallback
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Thin native port for the async MiniService bridge. The broker owns sessions, policy,
 * leases and the event sequence; this file only validates the JSON envelope boundary and
 * forwards one operation.
 *
 * Trusted context: the opaque [HostServicePageScope.id] is minted here and is never read
 * from the JS request. T6 must bind the broker `sessionId` to this scope id when it opens
 * a service session, and must use the same scope for every invoke/subscribe/cancel so a
 * page cannot address another page's session. Until the broker installs itself the bridge
 * fails closed with `unavailable` rather than fabricating a session.
 */
internal class ServiceBridgeException(
    val code: String,
    message: String,
    val retryable: Boolean = false,
    val outcome: String? = null,
) : Exception(message)

/** One asynchronous broker reply. Implementations invoke the callback at most once. */
/**
 * Async broker port. `scope` is the per-page opaque id minted by the host; the broker
 * must bind the session to it and must never accept a scope id from JS.
 */
internal interface ServiceBridgeHost {
    fun dispatch(scope: String, method: String, request: JSONObject, complete: (ServiceBridgeReply) -> Unit)

    /**
     * Registers the page event lane. Termination, control revocation, `stop_unconfirmed` and
     * subscription events must go here, never through the one-shot [dispatch] callback.
     */
    fun setEventSink(scope: String, sink: ((String) -> Unit)?) {}

    /** Cancels pending calls and unsubscribes every page subscription for `scope`. */
    fun closeScope(scope: String) {}
}

internal sealed class ServiceBridgeReply {
    /** Raw JSON result value: object, array, string, number, boolean or null. */
    class Success(val result: Any?) : ServiceBridgeReply()

    class Failure(
        val code: String,
        val message: String,
        val retryable: Boolean = false,
        val outcome: String? = null,
    ) : ServiceBridgeReply()
}

/**
 * Async broker port. `scope` is the per-page opaque id minted by the host; T6 must bind
 * the session to it and must not accept a scope id from JS.
 */
/** Implemented by the per-page capability session so both modules share one scope. */
internal interface HostServiceScopeOwner {
    val serviceScope: HostServicePageScope

    /** Page event lane (`hostServiceEvent`); default drops when no view is available. */
    fun sendServiceEvent(json: String) {}
}

/** Per-page opaque scope. Retained by every Lynx module that serves the page. */
internal class HostServicePageScope(val id: String = UUID.randomUUID().toString()) {
    private val refs = AtomicInteger(0)

    fun retain() {
        refs.incrementAndGet()
    }

    /** Returns true when the last module for this page released the scope. */
    fun release(): Boolean = refs.decrementAndGet() <= 0
}

/** Native-side request correlation for one page scope. */
internal const val MAX_CLIENT_REQUESTS = 4096

internal class ServiceScopeState(val id: String) {
    val clientRequests = ConcurrentHashMap<String, String>()

    @Volatile
    var lastUsedAt: Long = System.currentTimeMillis()

    @Volatile
    var context: Context? = null

    @Volatile
    var eventSink: ((String) -> Unit)? = null

    @Volatile
    var closed: Boolean = false
}

internal sealed class ServiceRequestBinding {
    class Bound(
        val clientRequestId: String,
        val hostRequestId: String,
        /** Host id of the request a `cancel` targets. */
        val targetHostRequestId: String? = null,
    ) : ServiceRequestBinding()

    class Rejected(val code: String, val message: String) : ServiceRequestBinding()
}

/**
 * Mints the authoritative host request id and keeps the client correlation id. Mappings
 * are evicted when the broker reply settles, so the duplicate check applies to in-flight
 * requests only; a settled client id may be reused by a later call. `cancel` translates
 * the client target id to the host id so a page cannot cancel another page's request.
 *
 * The SDK request is never mutated: [HostServiceBridge] builds a clean broker request with
 * only the fields the broker parsers accept.
 */
internal fun bindServiceRequest(
    state: ServiceScopeState,
    method: String,
    request: JSONObject,
): ServiceRequestBinding {
    if (method == "openSession") {
        val allowed = setOf("protocolVersion", "operation", "requestId", "serviceId", "versionRange", "apiVersion")
        if (request.keys().asSequence().any { it !in allowed } ||
            request.opt("protocolVersion") != 1 || request.opt("operation") != method ||
            request.opt("requestId") !is String || request.opt("serviceId") !is String ||
            request.opt("versionRange") !is String || request.opt("apiVersion") !is Int
        ) return ServiceRequestBinding.Rejected("invalid_params", "invalid openSession request")
    }
    val clientRequestId = request.optString("requestId")
    if (clientRequestId.isEmpty()) {
        return ServiceRequestBinding.Rejected("invalid_params", "requestId is required")
    }
    if (state.clientRequests.size >= MAX_CLIENT_REQUESTS) {
        return ServiceRequestBinding.Rejected("resource_exhausted", "too many pending requests")
    }
    val hostRequestId = UUID.randomUUID().toString()
    if (state.clientRequests.putIfAbsent(clientRequestId, hostRequestId) != null) {
        return ServiceRequestBinding.Rejected("invalid_params", "duplicate requestId")
    }
    var targetHostId: String? = null
    if (method == "cancel") {
        val targetClientId = request.optString("targetRequestId")
        targetHostId = state.clientRequests[targetClientId]
        if (targetClientId.isEmpty() || targetHostId == null) {
            // Do not leave a rejected cancel request occupying a correlation slot.
            state.clientRequests.remove(clientRequestId, hostRequestId)
            return ServiceRequestBinding.Rejected("invalid_params", "unknown cancel target")
        }
    }
    return ServiceRequestBinding.Bound(clientRequestId, hostRequestId, targetHostId)
}

internal object HostServiceBridge {
    const val MAX_MESSAGE_BYTES = 64 * 1024
    const val SCOPE_TTL_MS = 30 * 60 * 1000L

    private const val SWEEP_INTERVAL_MS = 60_000L
    private val OPERATIONS = setOf(
        "getInstallation",
        "requestInstall",
        "open",
        "openSession",
        "invoke",
        "subscribe",
        "unsubscribe",
        "cancel",
        "acquireControl",
        "releaseControl",
        "close",
    )

    private val scopes = ConcurrentHashMap<String, ServiceScopeState>()

    @Volatile
    private var provider: ((Context) -> ServiceBridgeHost?)? = null

    @Volatile
    internal var defaultBridge: ServiceBridgeHost? = null

    /** Process-wide provider installed by the host composition root. */
    internal val DEFAULT_PROVIDER: (Context) -> ServiceBridgeHost? = { defaultBridge }

    // Lifecycle cleanup normally runs from LynxModule.destroy. If a host misses that
    // callback, idle page scopes are still closed after SCOPE_TTL_MS.
    private val sweeper = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "phub-service-scope-ttl").apply { isDaemon = true }
    }

    init {
        sweeper.scheduleWithFixedDelay(
            { sweepIdleScopes() },
            SWEEP_INTERVAL_MS,
            SWEEP_INTERVAL_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    fun installProvider(factory: ((Context) -> ServiceBridgeHost?)?) {
        provider = factory
    }

    fun installDefaultBridge(bridge: ServiceBridgeHost?) {
        defaultBridge = bridge
    }

    fun register(scope: HostServicePageScope, context: Context?): ServiceScopeState {
        val state = scopes.computeIfAbsent(scope.id) { ServiceScopeState(it) }
        state.context = context
        synchronized(state) {
            state.lastUsedAt = System.currentTimeMillis()
        }
        state.eventSink?.let { sink ->
            runCatching { (context?.let { bridge(it) } ?: defaultBridge)?.setEventSink(scope.id, sink) }
        }
        return state
    }

    /**
     * Installs the page event lane. It is remembered even before the broker/module exists and
     * re-applied by [register]; a null sink detaches it.
     */
    fun attachEventSink(scope: HostServicePageScope, sink: ((String) -> Unit)?) {
        val state = scopes.computeIfAbsent(scope.id) { ServiceScopeState(it) }
        state.eventSink = sink
        val host = state.context?.let { bridge(it) } ?: defaultBridge
        runCatching { host?.setEventSink(scope.id, sink) }
    }

    fun closeScope(scope: HostServicePageScope) {
        val state = scopes[scope.id] ?: return
        synchronized(state) { state.closed = true }
        state.eventSink = null
        scopes.remove(scope.id, state)
        val host = state.context?.let { bridge(it) } ?: defaultBridge
        runCatching { host?.closeScope(scope.id) }
    }

    private fun sweepIdleScopes() {
        val now = System.currentTimeMillis()
        for ((id, state) in scopes) {
            var expired = false
            synchronized(state) {
                // Re-check under the same lock used by dispatch so an active request
                // cannot be closed between the idle test and removal.
                if (!state.closed && now - state.lastUsedAt > SCOPE_TTL_MS) {
                    state.closed = true
                    expired = true
                }
            }
            if (!expired || !scopes.remove(id, state)) continue
            val host = state.context?.let { bridge(it) } ?: defaultBridge
            runCatching { host?.closeScope(id) }
        }
    }

    fun dispatch(
        scope: HostServicePageScope,
        method: String,
        requestJson: String?,
        callback: LynxCallback,
    ) {
        val settled = AtomicBoolean(false)
        fun respondEnvelope(json: String) {
            if (!settled.compareAndSet(false, true)) return
            val output = if (json.toByteArray(Charsets.UTF_8).size > MAX_MESSAGE_BYTES) {
                // The request was already dispatched, so its physical outcome is unknown.
                errorEnvelope("resource_exhausted", tr(R.string.device_service_response_exceeds_64_kib), outcome = "unknown")
            } else {
                json
            }
            runCatching { callback.invoke(output) }
        }

        val state = scopes[scope.id]
        if (state == null) {
            respondEnvelope(
                errorEnvelope("unavailable", tr(R.string.device_service_bridge_closed), outcome = "not_sent"),
            )
            return
        }
        synchronized(state) {
            if (state.closed) {
                respondEnvelope(
                    errorEnvelope("unavailable", tr(R.string.device_service_bridge_closed), outcome = "not_sent"),
                )
                return
            }
            state.lastUsedAt = System.currentTimeMillis()
        }

        if (method !in OPERATIONS) {
            respondEnvelope(errorEnvelope("invalid_params", tr(R.string.device_unknown_service_bridge_action)))
            return
        }

        val request = try {
            if (requestJson == null) throw IllegalArgumentException("request is required")
            if (requestJson.toByteArray(Charsets.UTF_8).size > MAX_MESSAGE_BYTES) {
                throw IllegalArgumentException("request exceeds $MAX_MESSAGE_BYTES bytes")
            }
            JSONObject(requestJson)
        } catch (_: Throwable) {
            respondEnvelope(errorEnvelope("invalid_params", tr(R.string.device_invalid_json_service_request)))
            return
        }

        val binding = bindServiceRequest(state, method, request)
        if (binding is ServiceRequestBinding.Rejected) {
            respondEnvelope(errorEnvelope(binding.code, binding.message))
            return
        }
        binding as ServiceRequestBinding.Bound
        val clientRequestId = binding.clientRequestId
        val hostRequestId = binding.hostRequestId
        fun releaseBinding() {
            state.clientRequests.remove(clientRequestId, hostRequestId)
        }

        val active = state.context?.let { bridge(it) } ?: defaultBridge
        if (active == null) {
            releaseBinding()
            respondEnvelope(
                errorEnvelope(
                    "unavailable",
                    tr(R.string.device_service_bridge_not_initialized),
                    clientRequestId,
                    request.optString("sessionId"),
                    outcome = "not_sent",
                ),
            )
            return
        }

        val brokerRequest = try {
            brokerRequest(method, request, binding)
        } catch (error: ServiceBridgeException) {
            releaseBinding()
            respondEnvelope(errorEnvelope(error.code, error.message ?: tr(R.string.device_invalid_service_request), clientRequestId))
            return
        }

        try {
            active.dispatch(scope.id, method, brokerRequest) { reply ->
                when (reply) {
                    is ServiceBridgeReply.Success -> {
                        releaseBinding()
                        val result = reply.result
                        val sessionId = when (method) {
                            "open", "openSession" -> (result as? JSONObject)?.optString("sessionId").orEmpty()
                            else -> request.optString("sessionId")
                        }
                        respondEnvelope(
                            successEnvelope(clientRequestId, sessionId, result),
                        )
                    }

                    is ServiceBridgeReply.Failure -> {
                        releaseBinding()
                        respondEnvelope(
                            errorEnvelope(
                                reply.code,
                                reply.message,
                                clientRequestId,
                                request.optString("sessionId"),
                                reply.retryable,
                                reply.outcome,
                            ),
                        )
                    }
                }
            }
        } catch (error: ServiceBridgeException) {
            releaseBinding()
            respondEnvelope(
                errorEnvelope(
                    error.code,
                    error.message ?: tr(R.string.device_service_bridge_denied_the_request),
                    clientRequestId,
                    request.optString("sessionId"),
                    error.retryable,
                    error.outcome,
                ),
            )
        } catch (_: Throwable) {
            releaseBinding()
            respondEnvelope(
                errorEnvelope(
                    "runtime_failed",
                    tr(R.string.device_service_bridge_call_failed),
                    clientRequestId,
                    request.optString("sessionId"),
                ),
            )
        }
    }

    /**
     * Builds the clean broker request: only the fields the broker's parsers accept. The SDK's
     * `protocolVersion/operation/deadlineMs` and client correlation ids never cross this
     * boundary, so the broker can keep rejecting unknown fields.
     */
    private fun brokerRequest(
        method: String,
        source: JSONObject,
        binding: ServiceRequestBinding.Bound,
    ): JSONObject {
        val clean = JSONObject()
        when (method) {
            "open", "openSession", "getInstallation", "requestInstall" -> {
                if (method == "openSession") clean.put("requestId", binding.hostRequestId)
                clean.put("serviceId", source.optString("serviceId"))
                clean.put("versionRange", source.optString("versionRange"))
                clean.put("apiVersion", source.optInt("apiVersion", -1))
                if (method == "open" && source.has("deviceId") && !source.isNull("deviceId")) {
                    clean.put("deviceId", source.optString("deviceId"))
                }
            }

            "invoke" -> {
                clean.put("requestId", binding.hostRequestId)
                clean.put("sessionId", source.optString("sessionId"))
                clean.put("method", source.optString("method"))
                clean.put("params", if (source.has("params")) source.opt("params") else JSONObject.NULL)
                // The SDK sends a relative deadline budget; the broker calls it timeoutMs.
                val timeout = when {
                    source.has("timeoutMs") -> source.optInt("timeoutMs", -1)
                    source.has("deadlineMs") -> source.optInt("deadlineMs", -1)
                    else -> -1
                }
                if (timeout > 0) clean.put("timeoutMs", timeout)
            }

            "subscribe" -> {
                val subscriptionId = source.optString("subscriptionId")
                if (subscriptionId.isNotEmpty()) clean.put("subscriptionId", subscriptionId)
                clean.put("sessionId", source.optString("sessionId"))
                clean.put("event", source.optString("event"))
                clean.put("replayLatest", source.optBoolean("replayLatest", false))
            }

            "unsubscribe" -> {
                clean.put("sessionId", source.optString("sessionId"))
                clean.put("subscriptionId", source.optString("subscriptionId"))
            }

            "cancel" -> {
                clean.put("sessionId", source.optString("sessionId"))
                clean.put("requestId", binding.targetHostRequestId.orEmpty())
            }

            else -> clean.put("sessionId", source.optString("sessionId"))
        }
        return clean
    }

    private fun bridge(context: Context): ServiceBridgeHost? = provider?.invoke(context)

    /** One canonical success envelope: `{requestId, sessionId, ok, result}`. */
    private fun successEnvelope(
        requestId: String?,
        sessionId: String?,
        result: Any?,
    ): String {
        val envelope = JSONObject().put("ok", true)
        if (!requestId.isNullOrEmpty()) envelope.put("requestId", requestId)
        if (!sessionId.isNullOrEmpty()) envelope.put("sessionId", sessionId)
        envelope.put("result", result ?: JSONObject.NULL)
        return envelope.toString()
    }

    private fun errorEnvelope(
        code: String,
        message: String,
        requestId: String? = null,
        sessionId: String? = null,
        retryable: Boolean = false,
        outcome: String? = null,
    ): String {
        val error = JSONObject()
            .put("code", code)
            .put("message", message)
            .put("retryable", retryable)
        if (!requestId.isNullOrEmpty()) error.put("requestId", requestId)
        if (outcome != null) error.put("outcome", outcome)
        val envelope = JSONObject().put("ok", false).put("error", error)
        if (!requestId.isNullOrEmpty()) envelope.put("requestId", requestId)
        if (!sessionId.isNullOrEmpty()) envelope.put("sessionId", sessionId)
        return envelope.toString()
    }
}

/**
 * `NativeModules.MiniAppService` bridge. Every method takes a JSON request string and
 * returns one JSON envelope through its callback, matching `MiniAppHost`.
 *
 * The instance owns an opaque page scope; JS cannot supply or override it. Events are not
 * delivered here: the broker sends `hostServiceEvent` through `LynxView.sendGlobalEvent`,
 * which the JS SDK consumes via `GlobalEventEmitter`.
 */
class HostServiceModule(context: Context, param: Any?) : LynxModule(context, param) {
    private val hostContext = context
    private val owner = param as? HostServiceScopeOwner

    private val serviceScope: HostServicePageScope = when (param) {
        is HostServicePageScope -> param
        is HostServiceScopeOwner -> param.serviceScope
        else -> HostServicePageScope()
    }

    init {
        serviceScope.retain()
        HostServiceBridge.register(serviceScope, hostContext)
        HostServiceBridge.attachEventSink(serviceScope) { json -> sendServiceEvent(json) }
    }

    /** Sends one `hostServiceEvent` JSON string to the page's GlobalEventEmitter. */
    private fun sendServiceEvent(json: String) {
        if (owner != null) {
            owner.sendServiceEvent(json)
            return
        }
        runCatching {
            (hostContext as? com.lynx.tasm.behavior.LynxContext)
                ?.lynxView
                ?.sendGlobalEvent(EVENT_NAME, com.lynx.react.bridge.JavaOnlyArray.of(json))
        }
    }

    @LynxMethod
    fun servicesGetInstallation(requestJson: String?, callback: LynxCallback) =
        HostServiceBridge.dispatch(serviceScope, "getInstallation", requestJson, callback)

    @LynxMethod
    fun servicesRequestInstall(requestJson: String?, callback: LynxCallback) =
        HostServiceBridge.dispatch(serviceScope, "requestInstall", requestJson, callback)

    @LynxMethod
    fun servicesOpen(requestJson: String?, callback: LynxCallback) =
        HostServiceBridge.dispatch(serviceScope, "open", requestJson, callback)

    @LynxMethod
    fun servicesOpenSession(requestJson: String?, callback: LynxCallback) =
        HostServiceBridge.dispatch(serviceScope, "openSession", requestJson, callback)

    @LynxMethod
    fun servicesInvoke(requestJson: String?, callback: LynxCallback) =
        HostServiceBridge.dispatch(serviceScope, "invoke", requestJson, callback)

    @LynxMethod
    fun servicesSubscribe(requestJson: String?, callback: LynxCallback) =
        HostServiceBridge.dispatch(serviceScope, "subscribe", requestJson, callback)

    @LynxMethod
    fun servicesUnsubscribe(requestJson: String?, callback: LynxCallback) =
        HostServiceBridge.dispatch(serviceScope, "unsubscribe", requestJson, callback)

    @LynxMethod
    fun servicesCancel(requestJson: String?, callback: LynxCallback) =
        HostServiceBridge.dispatch(serviceScope, "cancel", requestJson, callback)

    @LynxMethod
    fun servicesAcquireControl(requestJson: String?, callback: LynxCallback) =
        HostServiceBridge.dispatch(serviceScope, "acquireControl", requestJson, callback)

    @LynxMethod
    fun servicesReleaseControl(requestJson: String?, callback: LynxCallback) =
        HostServiceBridge.dispatch(serviceScope, "releaseControl", requestJson, callback)

    @LynxMethod
    fun servicesClose(requestJson: String?, callback: LynxCallback) =
        HostServiceBridge.dispatch(serviceScope, "close", requestJson, callback)

    override fun destroy() {
        HostServiceBridge.attachEventSink(serviceScope, null)
        if (serviceScope.release()) HostServiceBridge.closeScope(serviceScope)
        super.destroy()
    }

    companion object {
        const val NAME = "MiniAppService"
        const val EVENT_NAME = "hostServiceEvent"
    }
}
