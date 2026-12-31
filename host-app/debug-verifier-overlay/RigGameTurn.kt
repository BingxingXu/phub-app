package __PACKAGE__

import org.json.JSONArray
import org.json.JSONObject

// The model id belongs to the native catalog, never to the server or the game.
internal const val RIG_GAME_PREFIX = "phub-rig-local:"

internal fun AgentCatalog.withGameProviders(installed: String?): AgentCatalog {
    val remote = models.filterNot { it.startsWith(RIG_GAME_PREFIX) }
    val available = (remote + LIVE_MODEL).distinct()
    return copy(models = if (installed == null) available else available + (RIG_GAME_PREFIX + installed))
}

/** Only immutable page data crosses the process boundary. The host chooses the engine. */
internal fun AgentFrame.gameContext(): JSONObject? = JSONObject().apply {
    config.toJson().takeIf { it.length() > 1 }?.let { put("config", it) }
    if (snapshot.isNotEmpty()) put("snapshot", JSONObject(snapshot))
    if (recentEvents.isNotEmpty()) put("recentEvents", JSONArray(recentEvents))
}.takeIf { it.length() != 0 }

internal fun gameRequest(role: PromptRole, event: String, context: JSONObject? = null,
                         actions: JSONArray? = null, previous: String? = null, instruction: String? = null) =
    JSONObject().put("op", "turn").put("task", if (actions == null) "companion" else "decision")
        .put("name", role.name).put("persona", role.persona).put("override", role.override)
        .put("description", role.description.takeIf { it.isNotBlank() })
        .put("event", event).put("context", context).put("actions", actions)
        .put("previous", previous?.takeIf { it.isNotBlank() })
        .put("instruction", instruction?.takeIf { it.isNotBlank() })

/** One Rust game turn. Local inference never calls a JVM model or receives credentials. */
internal class RigGame(
    private val call: HostChatCall,
    private val service: (() -> JSONObject)? = null,
    private val remote: ((GameMessage) -> String)? = null,
) {
    private external fun run(input: ByteArray): ByteArray
    private var consumed = false

    @Suppress("unused") // JNI
    fun exchange(bytes: ByteArray): ByteArray {
        val event = JSONObject(bytes.decodeToString())
        val reply = when (event.getString("op")) {
            "cancelled" -> JSONObject().put("cancelled", call.isCancelled)
            "model", "service" -> {
                agentCheck(!consumed, "inference_failed")
                consumed = true
                if (call.isCancelled) throw HostChatCancelledException()
                val text = if (event.getString("op") == "service") {
                    agentCheck(event.length() == 1 && remote == null, "inference_failed")
                    checkNotNull(service).invoke().toString()
                } else {
                    val send = remote ?: throw HostAgentTurnException("unavailable", "当前模型不可用")
                    send(GameMessage(event.getString("system"), event.getString("input")))
                }
                if (call.isCancelled) throw HostChatCancelledException()
                JSONObject().put("text", text)
            }
            else -> throw HostAgentTurnException("inference_failed", "未知推理请求")
        }
        return reply.toString().toByteArray()
    }

    private fun invoke(request: JSONObject): JSONObject {
        agentCheck(BuildConfig.PHUB_RIG, "unavailable")
        if (call.isCancelled) throw HostChatCancelledException()
        if (request.optString("engine") == "local") System.loadLibrary("phub_llm")
        System.loadLibrary("phub_rig")
        val result = JSONObject(run(request.toString().toByteArray()).decodeToString())
        if (call.isCancelled) throw HostChatCancelledException()
        return result
    }

    fun turn(request: JSONObject): String {
        val local = request.getString("engine") == "local"
        val signed = request.getString("engine") == "service"
        agentCheck(request.getString("op") == "turn" && signed == (service != null) &&
            (local || signed) == (remote == null), "unavailable")
        val result = invoke(request)
        agentCheck(local || consumed || result.has("error"), "inference_failed")
        return checkedGameReply(request, result)
    }

    companion object {
        fun session(request: JSONObject): JSONObject {
            require(request.getString("op") == "session")
            if (!BuildConfig.PHUB_RIG) return JSONObject().put("status", "inactive")
            return RigGame(HostChatCall()).invoke(request)
        }
    }
}

/** One serial host queue owns this instance. Only Rust can supply the next private state. */
internal class RigGameSession(private val exchange: (JSONObject) -> JSONObject = RigGame.Companion::session) {
    private var state: JSONObject? = null
    private var failed = false

    private fun step(action: String, fields: JSONObject = JSONObject()): JSONObject? {
        if (failed) return null
        return try {
            val result = exchange(fields.put("op", "session").put("action", action).put("state", state))
            // A denied transition may still revoke a ticket or disarm a pause.
            state = result.getJSONObject("state")
            if (result.has("error")) null else result
        } catch (_: Exception) {
            // Never restart with an empty budget or replay the previous authorization.
            failed = true
            null
        } catch (_: LinkageError) {
            failed = true
            null
        }
    }

    class Admission(val status: String, val ticket: Long = 0, val deadlineMs: Long = 0)

    fun begin(task: String, nowMs: Long, ttlMs: Long, active: Boolean, busy: Boolean = false): Admission {
        val result = step("begin", JSONObject().put("task", task).put("nowMs", nowMs)
            .put("ttlMs", ttlMs).put("active", active).put("busy", busy)) ?: return Admission("inactive")
        val status = result.optString("status", "inactive")
        if (status != "accepted") return Admission(status)
        val ticket = result.optLong("ticket", 0)
        val deadline = result.optLong("deadlineMs", 0)
        if (ticket <= 0 || deadline <= nowMs) return Admission("inactive")
        return Admission(status, ticket, deadline)
    }

    fun finish(ticket: Long, nowMs: Long, active: Boolean): Boolean =
        step("finish", JSONObject().put("ticket", ticket).put("nowMs", nowMs)
            .put("active", active))?.optString("status") == "accepted"

    fun cancel() { step("cancel") }

    fun publish(snapshot: JSONObject): Boolean =
        step("publish", JSONObject().put("snapshot", snapshot))?.optString("status") == "accepted"

    fun consume(seq: Long, id: String, active: Boolean): Boolean =
        step("consume", JSONObject().put("seq", seq).put("id", id)
            .put("active", active))?.optString("status") == "accepted"

    fun resume() { step("resume") }
}

internal fun checkedGameReply(request: JSONObject, result: JSONObject): String {
    if (result.has("error")) {
        when (val code = result.getString("error")) {
            "cancelled" -> throw HostChatCancelledException()
            "budget_exceeded" -> throw localPromptOverflow()
            "local_model_unavailable" -> throw unavailableGameModel()
            else -> throw HostAgentTurnException(code, "未获得有效回复")
        }
    }
    val text = result.opt("text") as? String
    agentCheck(!text.isNullOrBlank(), "inference_failed")
    if (request.getString("task") == "decision") {
        val actions = request.getJSONArray("actions")
        agentCheck(text == result.opt("actionId") &&
            (0 until actions.length()).any { actions.getJSONObject(it).opt("id") == text }, "invalid_action")
    }
    return requireNotNull(text)
}

// The signed service owns its wire format. Rig may request this exact turn once,
// and cannot change the seat, arguments, grant, or server-issued tool call IDs.
internal fun rigStructuredTurn(user: String, call: HostChatCall, post: () -> JSONObject): JSONObject {
    var response: JSONObject? = null
    val rig = RigGame(call, service = { post().also { response = it } })
    val receipt = rig.turn(JSONObject().put("op", "turn").put("engine", "service")
        .put("task", "service").put("event", user))
    val original = checkNotNull(response)
    agentCheck(receipt == original.toString(), "inference_failed")
    return original
}

/** Only this seat can resolve a composite action/line pair. Rig owns all ballot numbering. */
internal class RigSeatChoices(private val input: JSONObject) {
    private val choices = mutableMapOf<String, JSONObject>()
    private val actions = JSONArray()

    init {
        AgentContract.validateInput(input)
        require(input.optString("expression") != "free")
        var size = 0
        val source = input.getJSONArray("actions")
        // Seat IDs may contain arbitrary app text. Use opaque keys for the entire ballot when
        // it contains composite choices or IDs outside the common protocol alphabet.
        val wireId = Regex("[A-Za-z0-9_:-]{1,64}")
        val direct = (0 until source.length()).all { i ->
            val action = source.getJSONObject(i)
            !action.has("lineIds") && action.getString("id").matches(wireId)
        }
        for (i in 0 until source.length()) {
            val a = source.getJSONObject(i)
            val lines = a.optJSONArray("lineIds")
            repeat(lines?.length() ?: 1) { j ->
                val line = lines?.getString(j)
                if (choices.size >= 128) throw localPromptOverflow()
                val id = if (direct) a.getString("id") else "option_" + choices.size
                val label = a.getString("label") + if (line == null) "" else " ($line)"
                if (HostChatLimits.characterCount(label) > 256) throw localPromptOverflow()
                choices[id] = JSONObject().put("actionId", a.getString("id")).put("lineId", line)
                val option = JSONObject().put("id", id).put("label", label)
                // Avoid amplifying an untrusted long label across thousands of candidate lines.
                size += HostChatLimits.characterCount(option.toString())
                if (size > 4096) throw localPromptOverflow()
                actions.put(option)
            }
        }
    }

    fun request(profile: PromptRole, config: AgentConfig?, correction: Boolean): JSONObject {
        val context = AgentFrame(config ?: AgentConfig(), emptyMap(), emptyList()).gameContext()
        return gameRequest(profile, input.get("observation").toString(), context, actions,
            instruction = if (correction) "上次选择无效，请重新选择。" else null)
    }

    fun decide(profile: PromptRole, config: AgentConfig?, correction: Boolean, call: HostChatCall,
               provider: LocalGameInference, active: () -> Boolean, reserve: () -> Unit): JSONObject {
        val request = request(profile, config, correction)
        if (call.isCancelled || !active()) throw HostChatCancelledException()
        reserve()
        val answer = try {
            provider.generate(request, call)
        } catch (e: HostAgentTurnException) {
            if (e.code != "invalid_choice") throw e
            throw HostAgentTurnException("invalid_action", "角色未返回有效的候选编号")
        }
        if (call.isCancelled || !active()) throw HostChatCancelledException()
        return resolve(answer)
    }

    fun resolve(id: String): JSONObject {
        val choice = choices[id] ?: throw HostAgentTurnException("invalid_action", "角色未返回有效的候选动作")
        AgentContract.validateChoice(input, choice)
        return choice
    }
}
