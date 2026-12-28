package __PACKAGE__

import org.json.JSONObject
import java.security.MessageDigest

/** One attempt. Never retain a store transaction across a dialog or a network call. */
internal class AgentScheduler(
    private val edit: ((AgentLedger) -> Unit) -> Unit,
    private val active: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val attempt = agentId()
    private lateinit var inputs: JSONObject

    private fun update(block: (AgentLedger) -> Unit) = edit {
        agentCheck(active() && it.data.optString("attempt") == attempt,"cancelled")
        block(it)
    }

    fun prepare(turn: JSONObject): List<String> {
        val actors = AgentContract.strings(turn.getJSONArray("actors"))
        inputs = turn.getJSONObject("inputs")
        require(inputs.keys().asSequence().toSet() == actors.toSet())
        require(turn.length() == (if (turn.has("humanChoice")) 5 else 4))
        val digest = MessageDigest.getInstance("SHA-256").digest(canonicalAgentJSON(turn).toByteArray())
            .joinToString("") { "%02x".format(it) }
        var remaining = emptyList<String>()
        edit { ledger ->
            agentCheck(active(),"cancelled")
            val spec = ledger.data.getJSONObject("spec")
            val seats = agentSeats(spec)
            val expressions = AgentContract.strings(spec.getJSONArray("expressions"))
            actors.forEach {
                val input = inputs.getJSONObject(it)
                require(it in seats && !input.has("scene") && input.optString("expression","action") in expressions)
                AgentContract.validateInput(input)
            }
            val human = actors.singleOrNull()?.takeIf { seats[it] == "human" }
            agentCheck((human != null) == turn.has("humanChoice"),"invalid_action")
            if (human != null) AgentContract.validateChoice(inputs.getJSONObject(human),turn.getJSONObject("humanChoice"))
            ledger.beginTurn(AgentContract.text(turn,"turnId"),turn.agentInt("expectedRevision"),actors,digest)
            if (human != null && human in ledger.missing()) ledger.stage(human,turn.getJSONObject("humanChoice"))
            ledger.data.put("attempt",attempt)
            remaining = ledger.missing().sortedBy { if (seats[it] == "human") 0 else 1 }
        }
        return remaining
    }

    fun seat(id: String, catalog: AgentCatalog): AgentSeat {
        lateinit var seat: AgentSeat
        update { ledger ->
            agentCheck(id in ledger.missing())
            val grant = ledger.data.getJSONObject("grant")
            val model = grant.getString("model")
            val role = if (agentSeats(ledger.data.getJSONObject("spec"))[id] == "agent") {
                val bound = grant.getJSONObject("roles").getJSONObject(id)
                val role = catalog.roles.find { it.id == bound.getString("id") && it.version == bound.getString("version") }
                agentCheck(role != null && model in catalog.models,"version_mismatch")
                requireNotNull(role)
            } else null
            seat = AgentSeat(id,inputs.getJSONObject(id),role,model,grant.getBoolean("auto"))
        }
        return seat
    }

    fun reserve(seat: AgentSeat): String {
        val request = agentId()
        update {
            agentCheck(seat.role != null && seat.id in it.missing())
            AgentBudget.reserve(it.data,now())
            it.data.getJSONObject("pending").put("request",request).put("seat",seat.id)
        }
        return request
    }

    private fun consume(pending: JSONObject, id: String, request: String) {
        agentCheck(pending.optString("request") == request && pending.optString("seat") == id)
        pending.remove("request")
        pending.remove("seat")
    }

    fun invalid(id: String, request: String) = update {
        val pending = it.data.getJSONObject("pending")
        consume(pending,id,request)
        val corrected = pending.optJSONObject("corrected") ?: JSONObject().also { c -> pending.put("corrected",c) }
        agentCheck(!corrected.has(id),"invalid_action")
        corrected.put(id,true)
    }

    fun accept(seat: AgentSeat, choice: JSONObject, request: String? = null) = update {
        if (seat.role != null) consume(it.data.getJSONObject("pending"),seat.id,requireNotNull(request))
        AgentContract.validateChoice(seat.input,choice)
        it.stage(seat.id,choice)
    }
}
