package __PACKAGE__

import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal data class ServiceToolPolicy(
    val digest: String, val revision: Long, val grantRevision: Long, val expiresAt: Long,
    val tools: List<ReviewedTool>,
)

internal class ServiceToolOffer(
    val app: VerifiedAppContext, val service: VerifiedServiceInstallation, val choices: List<ToolBinding>,
    private val valid: () -> Boolean,
    private val accept: (Set<String>) -> AgentToolSession?,
) {
    private val consumed = AtomicBoolean()
    fun pending() = !consumed.get() && valid()
    fun cancel() { consumed.set(true) }

    fun attach(selection: Set<String>): AgentToolSession? {
        val selected = selection.toSet()
        if (!consumed.compareAndSet(false, true) || !valid() || selected.isEmpty() ||
            !choices.map { it.review.method }.containsAll(selected)) return null
        return accept(selected)
    }
}

/** Native only. Run offer off the UI thread, before starting a model turn. */
internal class HostServiceToolBridge(
    private val router: SessionRouter,
    private val clock: () -> Long,
    private val account: () -> String?,
    private val current: (SessionRouter.Existing, Long) -> Boolean,
    private val authorize: (VerifiedAppContext, VerifiedServiceInstallation) -> ServiceToolPolicy,
) {
    private val generations = AtomicLong()
    private val windows = mutableMapOf<String, ArrayDeque<Long>>()

    @Synchronized private fun admit(instance: String): Boolean {
        val now = clock()
        windows.values.removeAll { times ->
            while (times.isNotEmpty() && now - times.first() >= 60000) times.removeFirst()
            times.isEmpty()
        }
        val times = windows.getOrPut(instance) { ArrayDeque() }
        if (times.size >= 6) return false
        times.addLast(now)
        return true
    }

    fun offer(scope: String, agentRun: String, methods: Set<String>? = null,
              active: () -> Boolean): ServiceToolOffer? = runCatching {
        val target = router.existing(scope) ?: return null
        val app = target.owner
        val service = target.binding.installation
        val dep = app.dependencyFor(service.serviceId) ?: return null
        if (agentRun.isBlank() || !active() || account() != app.accountId ||
            service.profileJson.isNotEmpty() || service.profile.profileId.isNotEmpty() ||
            HostServicePolicy.sha256Hex(service.apiJson) != dep.digest) return null
        val policy = authorize(app, service)
        fun visible() = runCatching {
            active() && clock() < policy.expiresAt && router.existing(scope)?.instanceId == target.instanceId
        }.getOrDefault(false)
        fun valid() = runCatching {
            visible() && account() == app.accountId && current(target, policy.grantRevision)
        }.getOrDefault(false)
        if (!valid() || policy.digest != dep.digest) return null
        val principal = ToolPrincipal(app.accountId, app.releaseId, scope, target.instanceId, agentRun)
        val api = ToolApi(service.serviceId, service.releaseId, dep.digest, "session", JSONObject(String(service.apiJson)))
        val allowed = dep.methods.intersect(target.binding.grant.methods)
        val grants = ToolGrants(principal, service.serviceId, service.releaseId, dep.digest,
            policy.revision, generations.incrementAndGet(), allowed, allowed, methods?.toSet() ?: allowed,
            readEnabled = true, writeEnabled = !app.readOnly)
        val choices = projectTools(api, policy.tools, grants).list(principal)
        if (choices.isEmpty()) return null
        ServiceToolOffer(app, service, choices, ::visible) { selected ->
            val catalog = projectTools(api, policy.tools, grants.copy(userMethods = selected))
            val approved = catalog.list(principal).map { it.review.method }.toSet()
            if (approved.isEmpty() || !valid()) null else runCatching {
                val session = AgentToolSession(principal, target.binding.scopeGeneration, clock, catalog,
                    { valid() }, { admit(target.instanceId) }, {
                        val fresh = authorize(app, service)
                        fresh.expiresAt > clock() && fresh.copy(expiresAt = policy.expiresAt) == policy
                    })
                val grant = HostServiceSessionGrant(approved, emptySet(), policy.expiresAt)
                session.bind(router, router.attachPrivate(target, grant, session::beforeDispatch), ::visible)
                session.takeIf { it.tools().isNotEmpty() } ?: run { session.revoke(); null }
            }.getOrNull()
        }
    }.getOrNull()
}

internal class AgentToolSession(
    val principal: ToolPrincipal,
    val scopeGeneration: Long,
    private val clock: () -> Long,
    private val catalog: ToolCatalog,
    private val active: () -> Boolean,
    private val admit: () -> Boolean,
    private val revalidate: () -> Boolean,
) : ToolInvoker {
    private class Attempt(val ctx: ToolCallContext, val tool: ReviewedTool, val args: String, val deadline: Long) {
        val result = CompletableFuture<ToolResult>()
        private var sent = false

        // A terminal result and the transition to sent must share one linearization point.
        @Synchronized fun markSent(valid: () -> Boolean): Boolean {
            if (sent || !valid() || result.isDone) return false
            sent = true
            return true
        }

        @Synchronized fun fail(code: ToolError): Boolean =
            result.complete(ToolResult.Failure(code, if (sent) ToolOutcome.UNKNOWN else ToolOutcome.NOT_SENT))

        @Synchronized fun succeed(value: JSONObject) {
            if (sent) result.complete(ToolResult.Success(value))
            else fail(ToolError.EXECUTION_FAILED)
        }
    }

    private class Turn(val ctx: ToolCallContext, val deadline: Long, val current: () -> Boolean) {
        @Volatile var attempt: Attempt? = null
    }

    private lateinit var router: SessionRouter
    private lateinit var handle: SessionRouter.Handle
    private val closed = AtomicBoolean()
    @Volatile var lastAction: String? = null
        private set
    private lateinit var visible: () -> Boolean
    val revoked get() = closed.get() || !router.attached(handle) || !visible()
    private val used = mutableSetOf<String>()
    @Volatile private var turn: Turn? = null
    val client = ServiceMcpClient(ServiceMcpTransport(
        ServiceMcpServer(ToolCatalog { if (it == principal) tools() else emptyList() }, this), workers, timer))

    fun bind(router: SessionRouter, handle: SessionRouter.Handle, visible: () -> Boolean) {
        check(!this::handle.isInitialized && handle.guard != null)
        this.visible = visible
        this.router = router
        this.handle = handle
    }

    fun tools() = if (!closed.get() && active() && router.attached(handle)) catalog.list(principal) else emptyList()

    @Synchronized fun beginTurn(turnId: String, eventVersion: Long, remainingMs: Long,
                                toolCallId: String = UUID.randomUUID().toString(),
                                current: () -> Boolean): ToolCallContext? {
        if (turn != null || turnId.isBlank() || toolCallId.isBlank() || remainingMs <= 0 ||
            !current() || tools().isEmpty() || !used.add(turnId)) return null
        val ctx = ToolCallContext(principal, turnId, toolCallId, scopeGeneration, eventVersion)
        turn = Turn(ctx, clock() + remainingMs, current)
        return ctx
    }

    fun isCurrent(ctx: ToolCallContext): Boolean {
        val t = turn ?: return false
        return t.ctx == ctx.copy(requestId = t.ctx.requestId) && !ctx.isCancelled && !t.ctx.isCancelled &&
            clock() < t.deadline && t.current() && tools().isNotEmpty()
    }

    fun endTurn(turnId: String) {
        val previous = synchronized(this) {
            val t = turn?.takeIf { it.ctx.turnId == turnId } ?: return
            turn = null
            t
        }
        previous.attempt?.let { cancelAttempt(it) }
    }

    fun revoke() {
        if (!closed.compareAndSet(false, true)) return
        turn?.let { endTurn(it.ctx.turnId) }
        handle.close()
    }

    private fun live(a: Attempt) = !a.result.isDone && clock() < a.deadline && isCurrent(a.ctx) &&
        tools().any { it.review == a.tool }

    // Called under the engine lock after file verification. Never acquire that lock while holding an attempt.
    fun beforeDispatch(request: ServiceInvokeRequest): Boolean {
        val a = turn?.attempt ?: return false
        if (request.requestId != a.ctx.requestId || request.sessionId != handle.sessionId ||
            request.method != a.tool.method || !a.markSent { live(a) }) return false
        lastAction = a.tool.toolName
        return true
    }

    override fun call(binding: ToolBinding, args: JSONObject, callContext: ToolCallContext): ToolResult {
        val ctx = callContext
        val denied = ToolResult.Failure(ToolError.DENIED, ToolOutcome.NOT_SENT)
        val t = turn ?: return denied
        val tool = tools().singleOrNull { it.key == binding.key && it.review == binding.review } ?: return denied
        val raw = args.toString()
        if (!isCurrent(ctx) || HostServicePolicy.utf8Length(raw) > 4096 ||
            !ServiceSchemaValue.matches(tool.definition.getJSONObject("inputSchema"), args)) return denied
        val timeout = handle.binding.installation.api.methods[tool.review.method]?.timeoutMs ?: return denied
        val attempt = Attempt(ctx, tool.review, raw, minOf(t.deadline, clock() + minOf(timeout, 2000)))
        val a = synchronized(t) {
            t.attempt ?: attempt.also { t.attempt = it }
        }
        if (a.tool != tool.review || a.args != raw) return ToolResult.Failure(ToolError.CONFLICT, ToolOutcome.NOT_SENT)
        if (a === attempt) {
            if (!admit()) a.fail(ToolError.UNAVAILABLE)
            else if (a.tool.access != "read") {
                // Bound even an offline policy check by the same deadline as worker execution.
                workers.execute {
                    if (!live(a)) return@execute
                    if (runCatching(revalidate).getOrDefault(false)) dispatch(a)
                    else {
                        a.fail(ToolError.DENIED)
                        revoke()
                    }
                }
            } else dispatch(a)
        }
        val result = try {
            a.result.get((a.deadline - clock()).coerceAtLeast(0), MILLISECONDS)
        } catch (_: Exception) {
            cancelAttempt(a)
            a.result.join()
        }
        return if (result is ToolResult.Success && !isCurrent(ctx)) ToolResult.Failure(ToolError.CANCELLED, ToolOutcome.UNKNOWN) else result
    }

    private fun dispatch(a: Attempt) {
        if (!live(a)) {
            a.fail(ToolError.DENIED)
            return
        }
        try {
            val raw = request(a).put("method", a.tool.method).put("params", JSONObject(a.args))
                .put("timeoutMs", a.deadline - clock())
            handle.engine.dispatch(handle, "invoke", raw.toString()) { result ->
                when {
                    !live(a) -> a.fail(ToolError.CANCELLED)
                    result is ServiceCallResult.Ok -> a.succeed(JSONObject(result.resultJson))
                    else -> a.fail(ToolError.EXECUTION_FAILED)
                }
            }
        } catch (_: Exception) {
            a.fail(ToolError.UNAVAILABLE)
        }
    }

    private fun request(a: Attempt) = JSONObject().put("sessionId", handle.sessionId).put("requestId", a.ctx.requestId)

    override fun cancel(callContext: ToolCallContext) {
        val a = turn?.attempt ?: return
        if (a.ctx == callContext) cancelAttempt(a)
    }

    private fun cancelAttempt(a: Attempt) {
        if (!a.fail(ToolError.CANCELLED)) return
        try {
            handle.engine.dispatch(handle, "cancel", request(a).toString()) {}
        } catch (_: Exception) {
            // The owner may already have detached. The local settlement is final either way.
        }
    }

    private companion object {
        val workers = Executors.newCachedThreadPool()
        val timer = Executors.newSingleThreadScheduledExecutor()
    }
}

internal fun parseServiceTools(json: JSONObject, wall: Long, elapsed: Long): ServiceToolPolicy {
    fun JSONObject.revision(key: String): Long {
        val value = get(key)
        require(value is Int || value is Long)
        return (value as Number).toLong().also { require(it > 0) }
    }
    require(json.opt("binding") == "session" && !json.has("deviceId"))
    val expires = java.time.Instant.parse(json.getString("expiresAt")).toEpochMilli()
    require(expires > wall)
    val entries = json.getJSONArray("tools")
    require(entries.length() <= 8)
    val tools = List(entries.length()) { i ->
        val item = entries.getJSONObject(i)
        val fields = item.getJSONArray("resultFields")
        val names = List(fields.length()) { fields.get(it) as String }.toSet()
        require(names.size == fields.length())
        ReviewedTool(item.get("serviceId") as String, item.get("releaseId") as String,
            item.get("schemaDigest") as String, item.get("method") as String, item.get("access") as String,
            item.get("toolName") as String, item.get("description") as String, names,
            item.get("appReleaseId") as String, item.revision("policyRevision"))
    }
    return ServiceToolPolicy(json.get("schemaDigest") as String, json.revision("revision"),
        json.revision("grantRevision"), elapsed + minOf(60000L, expires - wall), tools)
}
