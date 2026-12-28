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

/**
 * A one-shot adapter for the model already selected by the native grant. No credential,
 * mutable ledger, other seat's view or transcript is exposed to the Rig model interface.
 */
internal class RigGameExchange(
    private val user: String,
    private val call: HostChatCall,
    private val generate: () -> String,
) {
    constructor(prompt: HostPromptInput, call: HostChatCall, generate: (HostPromptInput) -> String) :
        this(prompt.user, call, { generate(prompt) })

    private var consumed = false

    fun exchange(event: JSONObject): JSONObject {
        agentCheck(!consumed && event.optString("op") == "model", "inference_failed")
        consumed = true
        val messages = event.getJSONObject("body").getJSONArray("messages")
        val message = messages.getJSONObject(0)
        agentCheck(messages.length() == 1 && message.optString("role") == "user" &&
            message.opt("content") == user, "inference_failed")
        if (call.isCancelled) throw HostChatCancelledException()
        val answer = generate()
        if (call.isCancelled) throw HostChatCancelledException()
        return JSONObject().put("local", answer)
    }

    fun run(): String {
        if (call.isCancelled) throw HostChatCancelledException()
        agentCheck(BuildConfig.PHUB_RIG, "unavailable")
        val result = RigTurn(::exchange).invoke(JSONObject().put("mode", "local").put("prompt", user))
        if (call.isCancelled) throw HostChatCancelledException()
        agentCheck(consumed && !result.has("error") && result.opt("text") is String, "inference_failed")
        return result.getString("text")
    }
}

// The signed service owns its wire format. Rig may request this exact turn once,
// and cannot change the seat, arguments, grant, or server-issued tool call IDs.
internal fun rigStructuredTurn(user: String, call: HostChatCall, post: () -> JSONObject): JSONObject {
    var response: JSONObject? = null
    val answer = RigGameExchange(user, call) {
        post().also { response = it }.toString()
    }.run()
    val original = checkNotNull(response)
    agentCheck(answer == original.toString(), "inference_failed")
    return original
}

/** One index per legal action/line pair. An index cannot select another action's line. */
internal class RigSeatChoices(private val input: JSONObject) {
    private val choices = mutableListOf<JSONObject>()
    private val actions = JSONArray()

    init {
        AgentContract.validateInput(input)
        require(input.optString("expression") != "free")
        var size = 0
        val source = input.getJSONArray("actions")
        for (i in 0 until source.length()) {
            val a = source.getJSONObject(i)
            val lines = a.optJSONArray("lineIds")
            repeat(lines?.length() ?: 1) { j ->
                val line = lines?.getString(j)
                choices += JSONObject().put("actionId", a.getString("id")).put("lineId", line)
                val option = JSONObject().put("id", choices.size.toString()).put("label", a.getString("label"))
                    .put("actionId", a.getString("id")).put("lineId", line)
                // Avoid amplifying an untrusted long label across thousands of candidate lines.
                size += HostChatLimits.characterCount(option.toString())
                if (size > 4096) throw localPromptOverflow()
                actions.put(option)
            }
        }
    }

    fun compose(profile: PromptRole, config: AgentConfig?, correction: Boolean): HostPromptInput {
        val event = JSONObject().put("observation", input.get("observation")).put("actions", actions)
        val prefix = if (correction) "上次选择无效。本次只回复一个候选编号。\n" else ""
        val frame = AgentFrame(config ?: AgentConfig(), emptyMap(), emptyList(), prefix + event)
        // A complete ballot may exceed the ordinary companion's 2800-character prefilter.
        // Bound the whole seat request here. llama.cpp still checks exact tokens before decoding.
        return HostPromptComposer.compose(profile, PromptTask.DECISION, frame, 4096)
            .copy(choiceCount = choices.size)
    }

    fun decide(profile: PromptRole, config: AgentConfig?, correction: Boolean, call: HostChatCall,
               provider: LocalGameInference, active: () -> Boolean, reserve: () -> Unit): JSONObject {
        val prompt = compose(profile, config, correction)
        val answer = RigGameExchange(prompt, call) {
            if (!active()) throw HostChatCancelledException()
            reserve()
            provider.generateWithBudget(it, call)
        }.run()
        if (call.isCancelled || !active()) throw HostChatCancelledException()
        return parse(answer)
    }

    fun parse(text: String): JSONObject {
        val raw = text.trim()
        val index = raw.toIntOrNull()
        if (index == null || index !in 1..choices.size || raw != index.toString())
            throw HostAgentTurnException("invalid_action", "角色未返回有效的候选编号")
        return choices[index - 1].also { AgentContract.validateChoice(input, it) }
    }
}
