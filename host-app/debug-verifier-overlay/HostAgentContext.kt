package __PACKAGE__

import org.json.JSONObject
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.util.Collections

internal class AgentContextException(val code: String, message: String) : IllegalArgumentException(message)

internal enum class AgentEventStatus(val wire: String) {
    STORED("stored"), ACCEPTED("accepted"), INACTIVE("inactive"), BUSY("busy"), RATE_LIMITED("rate_limited"),
}

/** An immutable application-data snapshot. It contains no account, role or authority fields. */
internal data class AgentFrame(
    val config: AgentConfig,
    val snapshot: Map<String, Any>,
    val recentEvents: List<String>,
    val event: String? = null,
)

/** Identity of an accepted ordinary companion request, scoped to a single page. */
internal class AgentContextTurn internal constructor(
    val frame: AgentFrame,
    val deadlineMs: Long,
    val contextEvent: Boolean,
    val ticket: Long,
) {
    fun localReply(text: String): String =
        (if (contextEvent) text else groundedGameReply(text)).take(80)
}

/** Only a local inference route can use the host's guest profile as an inference owner. */
internal fun agentPageOwner(account: String?, local: Boolean): String? =
    if (local) account ?: HOST_GUEST else account?.takeUnless { it == HOST_GUEST }

/**
 * One instance per rendered page. All methods (including completion and lifecycle changes)
 * run on the same serial queue, the Activity main thread in the host. Inference work consumes
 * only the frozen frame; its completion must be returned to this queue before displaying it.
 */
internal class HostAgentContext(
    staticConfig: AgentConfig,
    private val account: String?,
    private val currentAccount: () -> String?,
    private val now: () -> Long,
    admission: (JSONObject) -> JSONObject = RigGame.Companion::session,
) {
    internal var gameEventTimeoutMs = 20_000L
        private set
    fun useGodotDeadline() { gameEventTimeoutMs = 60_000L }
    private var base = staticConfig.withoutEmptyFields()
    private var config = base
    private var snapshot: Map<String, Any> = emptyMap()
    private data class SilentEvent(val value: String, val at: Long)
    private val recent = ArrayDeque<SilentEvent>()
    private val session = RigGameSession(admission)
    private var foreground = false
    private var destroyed = false
    private var role: String? = null
    var boundCharacter: HostCharacter? = null
        private set
    private var pending: AgentContextTurn? = null
    private var infer: ((AgentContextTurn) -> Unit)? = null
    private var cancelInference: (() -> Unit)? = null
    private var allowed: () -> Boolean = { true }
    var onRecentProgress: ((Map<String, Int>) -> Unit)? = null
    var onProgress: ((Map<String, Any>) -> Unit)? = null
    var onGameEvent: ((String) -> Unit)? = null
    private var cancelPage: (() -> Unit)? = null
    var usesContextEvents = false
        private set

    fun bind(inference: (AgentContextTurn) -> Unit, cancel: () -> Unit, onDestroy: () -> Unit = {},
             allowed: () -> Boolean = { true }) {
        if (!isOwned()) return
        this.allowed = allowed
        infer = inference
        cancelInference = cancel
        cancelPage = onDestroy
    }

    /** Temporarily route v1 events to a specialized companion on this page. */
    fun bindScoped(inference: (AgentContextTurn) -> Unit, cancel: () -> Unit): () -> Unit {
        if (!isOwned()) return {}
        val previous = infer
        val previousCancel = cancelInference
        val previousAllowed = allowed
        val previousGameEvent = onGameEvent
        if (role == null) clearDynamic() else setRole(null)
        onGameEvent = null
        allowed = { true }
        infer = inference
        cancelInference = cancel
        return {
            if (isOwned() && infer === inference) {
                if (role == null) clearDynamic() else setRole(null)
                infer = previous
                cancelInference = previousCancel
                allowed = previousAllowed
                onGameEvent = previousGameEvent
            }
        }
    }

    fun setForeground(visible: Boolean) {
        if (!isOwned()) return
        if (foreground && !visible) clearDynamic()
        foreground = visible
    }

    fun setRole(id: String?, character: HostCharacter? = null) {
        if (!isOwned()) return
        if (role != null && role != id) clearDynamic()
        role = id
        boundCharacter = character?.takeIf { it.id == id }
    }

    fun init(raw: JSONObject) {
        val fields = listOf("description", "rules", "instructions")
        if (raw.keys().asSequence().any { it != "version" && it !in fields } ||
            (raw.opt("version") as? Number)?.toDouble() != 1.0 ||
            fields.any { raw.has(it) && raw.opt(it) !is String }) invalid("应用配置无效")
        if (fields.sumOf { (raw.opt(it) as? String)?.agentCodePoints() ?: 0 } > 1000) tooLarge("配置文本合计最多 1000 个码点")
        val supplied = try { AgentConfig.parse(raw) } catch (_: IllegalArgumentException) {
            invalid("应用配置无效")
        }
        val merged = AgentConfig(
            description = supplied.description ?: base.description,
            rules = supplied.rules ?: base.rules,
            instructions = supplied.instructions ?: base.instructions,
        ).withoutEmptyFields()
        if (listOfNotNull(merged.description, merged.rules, merged.instructions).sumOf { it.agentCodePoints() } > 1000) {
            tooLarge("有效配置文本合计最多 1000 个码点")
        }
        if (isOwned()) config = merged
    }

    fun replace(raw: JSONObject) {
        val parsed = validateAgentSnapshot(raw)
        if (!isOwned() || !foreground) return
        usesContextEvents = true
        replaceValidated(parsed)
    }

    fun emit(raw: JSONObject): AgentEventStatus {
        if (raw.keys().asSequence().any { it !in setOf("event", "silent", "context") }) invalid("事件包含未知字段")
        val event = raw.opt("event") as? String ?: invalid("event 必须为非空字符串")
        val silent = if (raw.has("silent")) raw.opt("silent") as? Boolean ?: invalid("silent 必须为布尔值") else false
        val snapshot = if (raw.has("context")) raw.opt("context") as? JSONObject ?: invalid("context 必须为对象") else null
        return emit(event, silent, snapshot)
    }

    fun emit(event: String, silent: Boolean = false, snapshot: JSONObject? = null): AgentEventStatus {
        // Unicode White_Space, matching Go strings.TrimSpace and the JS contract.
        if (event.all { Character.isSpaceChar(it) || it in '\t'..'\r' || it == '\u0085' }) {
            invalid("event 必须为非空字符串")
        }
        if (event.agentCodePoints() > 256) tooLarge("事件最多 256 个码点")
        // Validate the whole batch before replacing or cancelling anything.
        val parsed = snapshot?.let(::validateAgentSnapshot)
        if (!isOwned() || !foreground) return AgentEventStatus.INACTIVE
        usesContextEvents = true
        parsed?.let(::replaceValidated)
        if (!active()) return AgentEventStatus.INACTIVE
        if (event == "game.start" || event == "game.victory" || event == "game.defeat")
            onGameEvent?.invoke(event)
        if (silent) {
            val timestamp = now()
            expireRecent(timestamp)
            if (recent.lastOrNull()?.value == event) recent.removeLast()
            recent.addLast(SilentEvent(event, timestamp))
            while (recent.size > 2) recent.removeFirst()
            return AgentEventStatus.STORED
        }
        return admit(event, gameEventTimeoutMs, pull = parsed == null)
    }

    /** Existing game.feedback.v1 events have their own validated size and deadline. */
    fun emitLegacy(event: String, ttlMs: Long): AgentEventStatus {
        if (!isOwned() || !active() || usesContextEvents) return AgentEventStatus.INACTIVE
        return admit(event, ttlMs, pull = true)
    }

    private fun active() = foreground && account != null && role != null && infer != null && allowed()

    private fun admit(event: String, ttlMs: Long, pull: Boolean): AgentEventStatus {
        val policy = session.begin("companion", now(), ttlMs, active())
        when (policy.status) {
            "accepted" -> Unit
            "busy" -> return AgentEventStatus.BUSY
            "rate_limited" -> return AgentEventStatus.RATE_LIMITED
            else -> return AgentEventStatus.INACTIVE
        }
        if (pending != null) cancelInference?.invoke()
        val turn = AgentContextTurn(frame(event), policy.deadlineMs, usesContextEvents, policy.ticket)
        pending = turn
        if (!pull || !registered) infer?.invoke(turn)
        else pullFrame { result ->
            if (result != null && pending === turn && active()) {
                if (now() >= turn.deadlineMs) {
                    complete(turn)
                    return@pullFrame
                }
                val ready = AgentContextTurn(result.copy(event = event), turn.deadlineMs, turn.contextEvent, turn.ticket)
                pending = ready
                infer?.invoke(ready)
            }
        }
        return AgentEventStatus.ACCEPTED
    }

    // The bridge captures this exact page. Never look up a replacement by Activity.
    private data class Pull(val deadline: Long, val finish: (AgentFrame?) -> Unit)
    private var registered = false
    private var dispatch: ((Long) -> Unit)? = null
    private var schedule: ((Long, () -> Unit) -> Unit)? = null
    private var sequence = 0L
    private val pulls = mutableMapOf<Long, Pull>()

    fun attachPull(send: (Long) -> Unit, delay: (Long, () -> Unit) -> Unit) {
        dispatch = send
        schedule = delay
    }

    fun registerPull(enabled: Boolean): Boolean {
        if (dispatch == null || !isOwned()) return false
        registered = enabled
        // A replacement must not inherit a request addressed to its predecessor.
        pulls.keys.toList().forEach { resolvePull(it, null) }
        return true
    }

    /** Called after admission. A null frame cancels work on a page that was invalidated. */
    fun pullFrame(finish: (AgentFrame?) -> Unit) {
        if (!isForeground()) return finish(null)
        if (!registered) return finish(frame(null))
        val id = ++sequence
        pulls[id] = Pull(now() + 150L, finish)
        try {
            schedule!!(150L) { resolvePull(id, null) }
            dispatch!!(id)
        } catch (_: Exception) {
            resolvePull(id, null)
        }
    }

    fun resolvePull(id: Long, raw: JSONObject?) {
        val request = pulls.remove(id) ?: return
        if (!isForeground()) return request.finish(null)
        val fresh = if (raw == null || now() >= request.deadline) null
            else runCatching { validateAgentSnapshot(raw) }.getOrNull()
        val cached = frame(null)
        request.finish(if (fresh == null) cached else cached.copy(snapshot = fresh))
    }

    fun freeze(event: String? = null): AgentFrame {
        isOwned()
        return frame(event)
    }

    private fun frame(event: String?): AgentFrame {
        expireRecent(now())
        return AgentFrame(config, snapshot, Collections.unmodifiableList(recent.map { it.value }), event)
    }

    /** Only the exact pending turn may finish. Cancellation does not restore its budget. */
    fun complete(turn: AgentContextTurn, authorized: Boolean = true): Boolean {
        if (!isOwned() || pending !== turn) return false
        pending = null
        return session.finish(turn.ticket, now(), authorized && active())
    }

    // Godot pauses the game while the Activity stays foregrounded for a move.
    // The host supplies the current UI authorization, never the game packet.
    fun beginDecision(ttlMs: Long, authorized: Boolean): RigGameSession.Admission {
        val grant = session.begin("decision", now(), ttlMs, authorized && isOwned() && allowed())
        if (grant.status == "accepted" && pending != null) {
            pending = null
            cancelInference?.invoke()
        }
        return grant
    }

    fun finishDecision(ticket: Long, authorized: Boolean) =
        session.finish(ticket, now(), authorized && isOwned() && allowed())

    fun cancelDecision() {
        // An expired action may still have an OS callback after a newer companion turn began.
        if (pending == null) session.cancel()
    }

    private fun replaceValidated(parsed: Map<String, Any>) {
        if (parsed.isEmpty()) clearDynamic()
        snapshot = parsed
        onProgress?.invoke(parsed)
    }

    private fun expireRecent(timestamp: Long) {
        while (recent.firstOrNull()?.let { timestamp - it.at >= 30_000 } == true) recent.removeFirst()
    }

    fun clearDynamic() {
        snapshot = emptyMap()
        recent.clear()
        session.cancel()
        pending = null
        val abandoned = pulls.values.toList()
        pulls.clear()
        abandoned.forEach { it.finish(null) }
        cancelInference?.invoke()
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        registered = false
        dispatch = null
        schedule = null
        foreground = false
        role = null
        boundCharacter = null
        base = AgentConfig()
        config = base
        usesContextEvents = false
        clearDynamic()
        infer = null
        cancelInference = null
        allowed = { false }
        val cancel = cancelPage
        onGameEvent = null
        onRecentProgress = null
        onProgress = null
        cancelPage = null
        cancel?.invoke()
    }

    fun isForeground(): Boolean = isOwned() && foreground
    fun isCurrentPage(): Boolean = isOwned()

    private fun isOwned(): Boolean {
        if (!destroyed && currentAccount() != account) destroy()
        return !destroyed
    }
}

private fun AgentConfig.withoutEmptyFields() = copy(
    description = description?.ifEmpty { null },
    rules = rules?.ifEmpty { null },
    instructions = instructions?.ifEmpty { null },
)

private fun invalid(message: String): Nothing = throw AgentContextException("invalid_argument", message)
private fun tooLarge(message: String): Nothing = throw AgentContextException("too_large", message)
private fun String.agentCodePoints() = codePointCount(0, length)

/** Validates the shared agentContextV1 snapshot, using JS compact JSON lengths. */
internal fun validateAgentSnapshot(raw: JSONObject): Map<String, Any> {
    if (raw.length() > 20) tooLarge("快照最多包含 20 个键")
    val snapshot = linkedMapOf<String, Any>()
    var length = 2 // braces
    for (key in raw.keys()) {
        if (key.isEmpty() || key in setOf("__proto__", "constructor", "prototype")) invalid("快照包含空键或保留键")
        if (key.agentCodePoints() > 32) tooLarge("快照键最多 32 个码点")
        val value = raw.opt(key)
        val valueLength = when (value) {
            is String -> {
                if (value.agentCodePoints() > 128) tooLarge("快照字符串值最多 128 个码点")
                value.quotedJsonLength()
            }
            is Boolean -> if (value) 4 else 5
            is Number -> {
                val number = value.toDouble()
                if (!number.isFinite()) invalid("快照数字必须为有限数")
                numberJsonLength(number)
            }
            else -> invalid("快照字段必须为字符串、布尔值或有限数")
        }
        length += (if (snapshot.isEmpty()) 0 else 1) + key.quotedJsonLength() + 1 + valueLength
        if (length > 1024) tooLarge("快照紧凑 JSON 最多 1024 个码点")
        snapshot[key] = if (value is Number) value.toDouble() else requireNotNull(value)
    }
    return Collections.unmodifiableMap(snapshot)
}

private fun String.quotedJsonLength(): Int {
    var result = 2 // quotes
    var index = 0
    while (index < length) {
        val char = this[index++]
        result += when {
            char == '"' || char == '\\' || char in setOf('\b', '\u000c', '\n', '\r', '\t') -> 2
            char < ' ' -> 6
            char.isHighSurrogate() && index < length && this[index].isLowSurrogate() -> { index++; 1 }
            char.isSurrogate() -> 6 // JSON.stringify escapes lone UTF-16 surrogates.
            else -> 1
        }
    }
    return result
}

// JSON.stringify uses the shortest round-tripping decimal and switches to exponent notation
// below 1e-6 and from 1e21. Android's JSONObject.numberToString differs at these boundaries.
private fun numberJsonLength(number: Double): Int {
    if (number == 0.0) return 1
    // Game counters normally fit exactly in this integral range.
    if (kotlin.math.abs(number) <= 9_007_199_254_740_991.0 && number == number.toLong().toDouble()) {
        return number.toLong().toString().length
    }
    val exact = BigDecimal(kotlin.math.abs(number))
    val decimal = (1..17).firstNotNullOf { precision ->
        val nearest = exact.round(MathContext(precision, RoundingMode.HALF_EVEN))
        val best = listOf(nearest, exact.round(MathContext(precision, RoundingMode.DOWN)),
            exact.round(MathContext(precision, RoundingMode.UP)))
            .firstOrNull { it.toDouble() == kotlin.math.abs(number) }
        best?.stripTrailingZeros()
    }
    val exponent = decimal.precision() - decimal.scale() - 1
    val length = if (exponent in -6..20) decimal.toPlainString().length else {
        val digits = decimal.precision()
        digits + (if (digits > 1) 1 else 0) + 2 + kotlin.math.abs(exponent).toString().length
    }
    return length + if (number < 0) 1 else 0
}
