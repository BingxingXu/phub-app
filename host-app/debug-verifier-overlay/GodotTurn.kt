package __PACKAGE__

import org.json.JSONObject

/** Keep game IDs out of the model grammar. The native sampler only sees 1..count. */
internal class GodotBallot(packet: JSONObject) {
    private val ids = mutableListOf<String>()
    val count get() = ids.size
    val input: String
    init {
        val actions = packet.getJSONArray("actions")
        require(actions.length() in 1..12)
        val options = org.json.JSONArray()
        for (i in 0 until actions.length()) {
            val item = actions.getJSONObject(i)
            ids.add(item.getString("id"))
            options.put(JSONObject().put("id", i + 1).put("label", item.getString("label")))
        }
        require(ids.distinct().size == count)
        input = JSONObject().put("observation", packet.getString("observation"))
            .put("actions", options).toString()
    }
    fun resolve(text: String): String? {
        val index = text.toIntOrNull() ?: return null
        if (index !in 1..count || index.toString() != text) return null
        return ids[index - 1]
    }
}

/** One foreground opt-in. A fresh pause is required for every action. */
internal class CompanionMoves {
    private enum class Phase { IDLE, PAUSING, DECIDING }
    private var phase = Phase.IDLE
    private var revision = 0L
    val busy get() = phase != Phase.IDLE
    var enabled = false
        private set

    fun interrupt(keepEnabled: Boolean = enabled): Boolean {
        val cancel = phase == Phase.DECIDING
        enabled = keepEnabled
        revision++
        phase = Phase.IDLE
        return cancel
    }

    fun requestPause(): Boolean {
        if (!enabled || busy) return false
        phase = Phase.PAUSING
        return true
    }

    fun paused(state: JSONObject): Long? {
        if (phase != Phase.PAUSING || state.opt("paused") != true) return null
        phase = Phase.DECIDING
        return ++revision
    }

    fun complete(ticket: Long): Boolean {
        if (phase != Phase.DECIDING || revision != ticket) return false
        phase = Phase.IDLE
        return true
    }
}

/** One decision per acknowledged pause. Both peers check the revision before applying it. */
internal class GodotTurn {
    private val envelope = setOf("publicStateVersion", "paused", "seq", "actions")
    private var revision = 0L
    private var allowed = emptySet<String>()

    fun accept(state: JSONObject): Boolean {
        val next = state.opt("seq") as? Number ?: return false
        if (next.toLong() <= revision || next.toDouble() != next.toLong().toDouble()) return false
        val generic = state.has("publicStateVersion")
        if (generic) {
            if (state.opt("publicStateVersion") != 2 || state.opt("paused") !is Boolean ||
                next.toLong() > 9007199254740991L) return false
            val fields = JSONObject()
            for (key in state.keys()) {
                if (key !in envelope) fields.put(key, state.get(key))
            }
            if (fields.length() == 0 || runCatching { validateAgentSnapshot(fields) }.isFailure) return false
        } else if (state.opt("phase") !in setOf("menu", "playing", "end") || state.opt("score") !is Int) return false
        val actions = state.optJSONArray("actions") ?: return false
        if (actions.length() > 12) return false
        if (generic && actions.length() > 0 && (state.opt("observation") as? String).isNullOrBlank()) return false
        val ids = mutableSetOf<String>()
        for (i in 0 until actions.length()) {
            val item = actions.optJSONObject(i) ?: return false
            if (generic) {
                val label = item.opt("label") as? String ?: return false
                if (item.length() != 2 || label.isBlank() || label.codePointCount(0, label.length) > 50) return false
            }
            val id = item.opt("id") as? String ?: return false
            if (!id.matches(Regex("[A-Za-z0-9_-]{1,40}")) || !ids.add(id)) return false
        }
        revision = next.toLong()
        allowed = if (state.opt("paused") == true) ids else emptySet()
        return true
    }

    fun resume() { allowed = emptySet() }

    fun consume(version: Long, id: String): Boolean {
        if (version != revision || id !in allowed) return false
        allowed = emptySet()
        return true
    }
}

/** Only the page which received a business packet can send its receipt back to Godot. */
internal class GodotAgentBridge(page: HostAgentContext) {
    private var agent: AgentContextBridge? = AgentContextBridge(page)

    fun handle(raw: String): JSONObject? {
        val result = agent?.handle(raw) ?: return null
        val status = if (result.getBoolean("ok")) result.optString("status", "ok")
            else result.getJSONObject("error").getString("code")
        return JSONObject().put("type", "agent_result").put("id", result.getLong("id")).put("status", status)
    }

    fun close() { agent = null }
}

// Scores alone do not establish a win, a loss, or a personal best.
internal fun godotComment(state: JSONObject): String? {
    if (state.has("publicStateVersion")) return null
    val score = state.getInt("score")
    val end = state.getString("phase") == "end"
    if (!end && score == 0) return null
    val fact = state.optString("observation").take(180)
    val instruction = if (end && score == 0) "请温柔安慰我一句，陪我再试一次。"
        else "请给我一句简短鼓励。"
    return "玩家得分 $score。$fact。$instruction"
}

internal fun groundedGameReply(text: String): String {
    // No victory/result field in the score protocol. Drop unsupported claims before TTS.
    val unsupported = Regex("通关|过关|赢了|胜利|获胜|夺冠|输了|打败|破纪录|新纪录|刷新纪录")
    return text.split(Regex("(?<=[。！？!?])")).filterNot(unsupported::containsMatchIn)
        .joinToString("").trim().takeIf { line -> line.any(Char::isLetter) }.orEmpty()
}
