package __PACKAGE__

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal fun agentCheck(ok: Boolean, code: String = "stale_turn") {
    if (!ok) throw HostAgentTurnException(code,"本次操作已失效")
}

internal fun agentId() = UUID.randomUUID().toString()

internal fun canonicalAgentJSON(value: Any): String = when (value) {
    is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") {
        JSONObject.quote(it) + ":" + canonicalAgentJSON(value.get(it))
    }
    is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonicalAgentJSON(value.get(it)) }
    is String -> JSONObject.quote(value)
    else -> value.toString()
}

/** One transaction's working copy. Only export committed records and a count to Lynx. */
internal class AgentLedger(val data: JSONObject) {
    val records = data.optJSONArray("records") ?: JSONArray().also { data.put("records",it) }
    val revision get() = records.length()
    private val pending get() = data.optJSONObject("pending")

    fun beginTurn(turnId: String, expected: Int, actors: List<String>, digest: String) {
        agentCheck(expected == revision && (0 until revision).none { records.getJSONObject(it).getString("turnId") == turnId })
        require(actors.isNotEmpty() && actors.distinct().size == actors.size)
        val current = pending
        if (current != null) {
            agentCheck(current.getString("turnId") == turnId && current.getString("digest") == digest &&
                AgentContract.strings(current.getJSONArray("actors")) == actors)
            return
        }
        data.put("pending", JSONObject().put("turnId",turnId).put("actors",JSONArray(actors))
            .put("digest",digest).put("choices",JSONObject()))
    }

    fun missing(): List<String> {
        val turn = requireNotNull(pending)
        return AgentContract.strings(turn.getJSONArray("actors")).filterNot { turn.getJSONObject("choices").has(it) }
    }

    fun stage(seat: String, choice: JSONObject) {
        agentCheck(seat in missing())
        val turn = requireNotNull(pending)
        turn.getJSONObject("choices").put(seat,choice)
        if (missing().isEmpty()) turn.put("proposalId",agentId())
    }

    fun progress() = pending?.let { JSONObject().put("received",it.getJSONObject("choices").length())
        .put("total",it.getJSONArray("actors").length()) }

    fun proposal() = pending?.takeIf { it.has("proposalId") }?.let {
        JSONObject().put("proposalId",it.getString("proposalId")).put("choices",it.getJSONObject("choices"))
    }

    fun commit(id: String, expected: Int, events: JSONArray): JSONObject {
        if (expected in 0 until revision) {
            val prior = records.getJSONObject(expected)
            agentCheck(prior.getString("proposalId") == id &&
                canonicalAgentJSON(prior.getJSONArray("publicEvents")) == canonicalAgentJSON(events))
        } else {
            val sealed = proposal()
            agentCheck(expected == revision && sealed?.getString("proposalId") == id)
            records.put(requireNotNull(sealed).put("turnId",requireNotNull(pending).getString("turnId"))
                .put("revision",expected+1).put("publicEvents",events))
            data.remove("pending")
        }
        return JSONObject().put("revision",expected+1).put("publicEvents",events)
    }

    private fun sealedHumanChoice(): JSONObject? {
        val turn = pending ?: return null
        val actor = AgentContract.strings(turn.getJSONArray("actors")).singleOrNull() ?: return null
        val choice = turn.getJSONObject("choices").optJSONObject(actor) ?: return null
        return choice.takeIf { agentSeats(data.getJSONObject("spec"))[actor] == "human" }
    }

    fun view() = JSONObject().put("handle",data.getString("handle")).put("spec",data.getJSONObject("spec"))
        .put("revision",revision).put("records",records).put("pending",progress()).put("sealedHumanChoice",sealedHumanChoice())

    fun publicSteps() = JSONArray().apply {
        for (i in 0 until revision) put(records.getJSONObject(i).getJSONArray("publicEvents"))
    }
}
