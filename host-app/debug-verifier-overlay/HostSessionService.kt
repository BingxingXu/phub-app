package __PACKAGE__

import org.json.JSONObject
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit.MILLISECONDS

/** One foreground generation. No references to GATT, device leases or service storage. */
internal class HostSessionService(
    private val id: String,
    private val service: VerifiedServiceInstallation,
    private val clock: () -> Long,
    private val current: () -> Boolean,
    private val refresh: () -> HostServiceSessionGrant,
    private val confirm: (VerifiedSessionBinding, String, () -> Boolean, (Boolean) -> Unit) -> Unit,
    private val emit: (String) -> Unit,
    private val end: () -> Unit,
    private val verifyFiles: () -> Unit = {},
    private val mayRenew: () -> Boolean = { true },
) : SessionEngine, ServiceHostPort {
    private val schema = HostServiceValueValidator(service.apiJson)
    private val bus = HostServiceEventBus(id)
    private val serial = Executors.newSingleThreadExecutor()
    private val timer = java.util.concurrent.ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val delivering = ThreadLocal<Boolean>()
    private val clients = mutableMapOf<String, Client>()
    private val queue = ArrayDeque<Call>()
    private val approved = mutableSetOf<String>()
    private var worker: ServiceWorkerHandle? = null
    private var stopped = false

    private class Client(val handle: SessionRouter.Handle, var grant: HostServiceSessionGrant) {
        var expiry: ScheduledFuture<*>? = null
        var renewal: ScheduledFuture<*>? = null
    }

    private class Call(val client: Client, val request: ServiceInvokeRequest,
                       val deadline: Long, val reply: (ServiceCallResult) -> Unit) {
        // Never recycle the wire id, even if a caller reuses its cancelled request id.
        val wireId = UUID.randomUUID().toString()
        var timeout: ScheduledFuture<*>? = null
        var sent = false
        var replied = false
    }

    @Synchronized fun bind(handle: ServiceWorkerHandle): HostSessionService {
        if (stopped || !handle.isAlive) {
            handle.kill()
            throw HostServiceException("runtime_failed", "session startup failed")
        }
        worker = handle
        return this
    }

    @Synchronized override fun attach(handle: SessionRouter.Handle) {
        if (stopped || !current() || clock() >= handle.binding.grant.expiresAtMs) denied()
        val client = Client(handle, handle.binding.grant)
        clients[handle.sessionId] = client
        watch(client)
    }

    private fun watch(client: Client) {
        val grant = client.grant
        val ttl = grant.expiresAtMs - clock()
        client.expiry?.cancel(false)
        client.renewal?.cancel(false)
        client.expiry = timer.schedule({
            synchronized(this) { if (client.grant === grant) revoke(client) }
        }, ttl, MILLISECONDS)
        if (client.handle.guard != null || ttl <= 1000) return
        client.renewal = timer.schedule({
            renewals.execute {
                if (!mayRenew()) return@execute
                val result = runCatching(refresh)
                synchronized(this) {
                    // A withdrawal observed during refresh preserves the original expiry timer.
                    if (client.grant !== grant || !live(client) || !mayRenew()) return@synchronized
                    val failure = result.exceptionOrNull() as? HostServiceException
                    if (failure?.code == "unavailable") return@synchronized // Existing expiry still applies offline.
                    val renewed = result.getOrNull()?.let { grant.renew(it, clock()) }
                    if (renewed == null) revoke(client)
                    else {
                        client.grant = renewed
                        watch(client)
                    }
                }
            }
        }, ttl - minOf(10000L, ttl / 2), MILLISECONDS)
    }

    private fun revoke(client: Client) {
        if (clients[client.handle.sessionId] !== client) return
        client.handle.close()
        if (client.handle.guard == null) emit(HostServiceWire.terminated(client.handle.sessionId, id, "policy_expired", "authorization ended"))
    }

    private fun live(client: Client) = !stopped && clients[client.handle.sessionId] === client &&
        clock() < client.grant.expiresAtMs && current()

    private fun denied(): Nothing = throw HostServiceException("permission_denied", "session operation denied")

    @Synchronized override fun dispatch(handle: SessionRouter.Handle, operation: String, raw: String,
                               reply: (ServiceCallResult) -> Unit) {
        if (delivering.get() == true) throw HostServiceException("resource_exhausted", "reentrant session request")
        val sid = handle.sessionId
        val client = clients[sid] ?: denied()
        if (client.handle !== handle || (handle.guard != null && operation !in setOf("invoke", "cancel"))) denied()
        if (operation != "close" && !live(client)) denied()
        HostServicePolicy.requireMessage(raw, "session request")
        when (operation) {
            "invoke" -> {
                val req = ServiceInvokeRequest.parse(raw).copy(paramsJson = sessionJson(JSONObject(raw).get("params")))
                val method = service.api.methods[req.method] ?: denied()
                if (req.sessionId != sid || req.method !in client.grant.methods) denied()
                if (!schema.input(req.method, req.paramsJson) ||
                    queue.any { it.client === client && it.request.requestId == req.requestId })
                    throw HostServiceException("invalid_params", "invalid request or duplicate id")
                if (queue.size >= HostServiceLimits.MAX_PENDING_RPCS_PER_SESSION)
                    throw HostServiceException("resource_exhausted", "session queue full")
                val timeout = minOf(req.timeoutMs ?: method.timeoutMs, method.timeoutMs, 30000).toLong()
                val call = Call(client, req, clock() + timeout, reply)
                queue.addLast(call)
                call.timeout = timer.schedule({ timeout(call) }, timeout, MILLISECONDS)
                if (queue.size == 1) advance()
                return
            }
            "subscribe" -> {
                try { verifyFiles() } catch (e: Throwable) {
                    end()
                    throw HostServiceException("installation_invalid", "session installation changed")
                }
                val req = ServiceSubscribeRequest.parse(raw)
                if (req.sessionId != sid || req.event !in client.grant.events) denied()
                val sub = bus.subscribe(sid, req.subscriptionId, req.event, req.replayLatest) { event ->
                    if (live(client) && event.name in client.grant.events) {
                        delivering.set(true)
                        try { emit(HostServiceWire.event(event)) } finally { delivering.remove() }
                    }
                }
                if (sub is ServiceSubscribeOutcome.Rejected) throw HostServiceException(sub.code, sub.message)
                reply(ServiceCallResult.Ok(JSONObject().put("subscriptionId", req.subscriptionId).toString()))
                bus.drain(sid)
                return
            }
            "unsubscribe" -> {
                val req = ServiceSubscriptionRef.parse(raw, operation)
                if (req.sessionId != sid) denied()
                bus.unsubscribe(sid, req.subscriptionId)
            }
            "cancel" -> {
                val req = ServiceRequestRef.parse(raw)
                if (req.sessionId != sid) denied()
                queue.find { it.client === client && it.request.requestId == req.requestId }?.let { cancel(it) }
            }
            "close" -> {
                if (ServiceSessionRef.parse(raw, operation).sessionId != sid) denied()
                handle.close()
            }
            else -> denied()
        }
        reply(ServiceCallResult.Ok("{}"))
    }

    // Only the head is submitted. A pending Promise holds its position until settlement or destruction.
    private fun advance() {
        if (stopped) return
        val call = queue.firstOrNull() ?: return
        serial.execute {
            try {
                if (synchronized(this) { stopped || queue.firstOrNull() !== call }) return@execute
                verifyFiles()
                val request = call.request
                val access = service.api.accessFor(request.method)
                val wire = synchronized(this) {
                    if (queue.firstOrNull() !== call || stopped || call.sent) return@execute
                    if (!live(call.client)) return@execute finish(call, failed(call, "permission_denied"))
                    if (clock() >= call.deadline) return@execute timeout(call)
                    val guard = call.client.handle.guard
                    if (guard != null) {
                        if (request.method == "stop" || !runCatching { guard(request) }.getOrDefault(false))
                            return@execute finish(call, failed(call, "permission_denied"))
                    } else if (access != "read" && request.method !in approved) {
                        val binding = call.client.handle.binding.copy(grant = call.client.grant)
                        confirm(binding, request.method, { synchronized(this) {
                            queue.firstOrNull() === call && live(call.client)
                        } }) { allowed ->
                            synchronized(this) {
                                if (queue.firstOrNull() === call && !call.sent) {
                                    if (!allowed || !live(call.client)) finish(call, failed(call, "permission_denied"))
                                    else {
                                        approved.add(request.method)
                                        advance()
                                    }
                                }
                            }
                        }
                        return@execute
                    }
                    call.sent = true
                    ServiceWireRequest(call.wireId, request.sessionId, request.method, call.deadline, request.paramsJson)
                }
                when (val result = worker!!.dispatch(wire)) {
                    is ServiceWireResponse.Ok -> response(result.sessionId, result.requestId, result.resultJson)
                    is ServiceWireResponse.Error -> response(result.sessionId, result.requestId, null, result.code)
                    is ServiceWireResponse.Pending -> if (result.requestId != wire.requestId ||
                        result.sessionId != wire.sessionId) end()
                }
            } catch (_: Throwable) { end() }
        }
    }

    @Synchronized private fun response(sid: String, requestId: String, output: String?, errorCode: String? = null) {
        val call = queue.firstOrNull() ?: return
        if (!call.sent || call.wireId != requestId || call.request.sessionId != sid) return
        if (clock() >= call.deadline) return timeout(call)
        val result = when {
            !live(call.client) -> failed(call, "session_closed")
            // A business rule may reject otherwise valid input. Never forward worker error text
            // or let a package impersonate host authorization, device or lifecycle errors.
            output == null && errorCode == "invalid_params" -> failed(call, "invalid_params")
            output == null || !schema.output(call.request.method, output) -> failed(call, "runtime_failed")
            else -> ServiceCallResult.Ok(output)
        }
        finish(call, result)
    }

    private fun failed(call: Call, code: String) =
        ServiceCallResult.Failed(code, "session call failed", outcome = if (call.sent) "unknown" else "not_sent")

    private fun settle(call: Call, result: ServiceCallResult) {
        if (call.replied) return
        call.replied = true
        delivering.set(true)
        try { runCatching { call.reply(result) } } finally { delivering.remove() }
    }

    private fun finish(call: Call, result: ServiceCallResult) {
        val head = queue.firstOrNull() === call
        if (!queue.remove(call)) return
        call.timeout?.cancel(false)
        if (head) advance()
        settle(call, result)
    }

    private fun cancel(call: Call) {
        if (call.sent) settle(call, failed(call, "cancelled"))
        else finish(call, failed(call, "cancelled"))
    }

    @Synchronized private fun timeout(call: Call) {
        if (call !in queue) return
        if (call.sent) {
            settle(call, failed(call, "timeout"))
            end()
        } else finish(call, failed(call, "timeout"))
    }

    @Synchronized override fun onEvent(eventJson: String) {
        if (stopped) return
        try {
            val command = HostPortProtocol.parse(eventJson)
            when (command.port) {
                HostWorkerPort.EVENT -> {
                    val data = sessionJson(JSONObject(eventJson).get("data"))
                    if (!schema.event(command.name, data)) return end()
                    bus.publish(command.name, data, Instant.now().toString())
                    bus.drainAll()
                }
                HostWorkerPort.RESPONSE -> {
                    val res = JSONObject(eventJson).getJSONObject("response")
                    response(res.getString("sessionId"), res.getString("requestId"),
                        if (res.get("ok") == true) sessionJson(res.get("result")) else null,
                        res.optJSONObject("error")?.optString("code"))
                }
                HostWorkerPort.LOG, HostWorkerPort.TIMER -> Unit
                else -> end() // In particular, never forward forged BLE/storage commands.
            }
        } catch (_: Throwable) { end() }
    }

    override fun onFailure(code: String, message: String) = end()
    override fun onTerminated(code: String, message: String) = end()

    @Synchronized override fun detach(handle: SessionRouter.Handle) {
        val client = clients.remove(handle.sessionId) ?: return
        client.expiry?.cancel(false)
        client.renewal?.cancel(false)
        bus.removeSession(handle.sessionId)
        queue.filter { it.client === client }.forEach(::cancel)
    }

    @Synchronized override fun shutdown() {
        if (stopped) return
        stopped = true
        timer.shutdownNow()
        serial.shutdownNow()
        worker?.let { handle -> cleanup.execute { handle.kill() } }
        queue.toList().forEach { finish(it, failed(it, "session_closed")) }
        clients.keys.toList().forEach {
            bus.removeSession(it)
            if (clients[it]?.handle?.guard == null) emit(HostServiceWire.terminated(it, id, "session_closed", "session ended"))
        }
        clients.clear()
        approved.clear()
    }

    private companion object {
        val renewals = Executors.newFixedThreadPool(2)
        val cleanup = Executors.newSingleThreadExecutor()
    }
}
