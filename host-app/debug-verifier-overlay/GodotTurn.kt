package __PACKAGE__

import org.json.JSONObject

/** One decision per acknowledged pause. Both peers check the revision before applying it. */
internal class GodotTurn(exchange: (JSONObject) -> JSONObject = RigGame.Companion::session) {
    private val session = RigGameSession(exchange)

    var decision = false
        private set
    var delayMs = 0L
        private set
    var timeoutMs = 0L
        private set

    fun accept(state: JSONObject): Boolean {
        val result = session.step("publish", JSONObject().put("snapshot", state))
        decision = result?.optBoolean("decision") == true
        if (result == null || result.optString("status") != "accepted") return false
        delayMs = result.optLong("delayMs")
        timeoutMs = result.optLong("timeoutMs")
        return true
    }

    fun arm(active: Boolean): Long? {
        val result = session.step("arm", JSONObject().put("active", active)) ?: return null
        if (result.optString("status") != "accepted") return null
        timeoutMs = result.getLong("timeoutMs")
        return result.getLong("expected")
    }

    fun remaining(active: Boolean) = session.step("pilotPoll", JSONObject().put("active", active))
        ?.optLong("remainingMs") ?: 0L

    fun commit(seq: Long, id: String, active: Boolean): JSONObject? =
        session.step("commit", JSONObject().put("seq", seq).put("id", id).put("active", active))
            ?.takeIf { it.optString("status") == "accepted" && it.has("command") }

    fun resume() = session.resume()
    fun consume(version: Long, id: String, active: Boolean): Boolean = session.consume(version, id, active)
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

internal fun groundedGameReply(text: String): String {
    // No victory/result field in the score protocol. Drop unsupported claims before TTS.
    val unsupported = Regex("通关|过关|赢了|胜利|获胜|夺冠|输了|打败|破纪录|新纪录|刷新纪录")
    return text.split(Regex("(?<=[。！？!?])")).filterNot(unsupported::containsMatchIn)
        .joinToString("").trim().takeIf { line -> line.any(Char::isLetter) }.orEmpty()
}
