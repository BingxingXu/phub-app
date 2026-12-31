package __PACKAGE__

import org.json.JSONObject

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
internal class GodotTurn(exchange: (JSONObject) -> JSONObject = RigGame.Companion::session) {
    private val session = RigGameSession(exchange)

    fun accept(state: JSONObject): Boolean = session.publish(state)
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
