package __PACKAGE__

import org.json.JSONObject

internal fun agentGrant(title: String, bindings: Map<String,AgentRole>, model: String, auto: Boolean, until: Long) =
    JSONObject().put("title",title).put("model",model).put("auto",auto).put("until",until)
        .put("roles",JSONObject().apply {
            bindings.forEach { (id,role) -> put(id,JSONObject().put("id",role.id)
                .put("name",role.name).put("version",role.version)) }
        })

internal object AgentBudget {
    fun reserve(data: JSONObject, now: Long) {
        val budget = data.getJSONObject("spec").getJSONObject("budget")
        agentCheck(now < data.getJSONObject("grant").getLong("until"),"session_expired")
        val used = data.optInt("used")
        agentCheck(used < data.getJSONObject("grant").optInt("limit",budget.getInt("maxRequests")),"budget_exhausted")
        data.put("used",used+1)
    }
}

internal fun JSONObject.agentInt(key: String): Int {
    val number = requireNotNull(opt(key) as? Number)
    return number.toInt().also { require(it >= 0 && it.toDouble() == number.toDouble()) }
}

internal fun agentSeats(spec: JSONObject): Map<String,String> {
    require(spec.keys().asSequence().toSet() == setOf("protocolVersion","rulesVersion","seed","seats","expressions","budget"))
    require(spec.agentInt("protocolVersion") == 1)
    AgentContract.text(spec,"rulesVersion")
    val seed = requireNotNull(spec.opt("seed") as? Number)
    require(seed.toDouble() == seed.toLong().toDouble() && seed.toLong() in -9007199254740991L..9007199254740991L)
    val budget = spec.getJSONObject("budget")
    require(budget.length() == 2 && budget.agentInt("ttlMs") > 0 && budget.agentInt("maxRequests") > 0)
    require(AgentContract.strings(spec.getJSONArray("expressions")).all { it in setOf("action","lines","free") })
    val seats = spec.getJSONArray("seats")
    val result = linkedMapOf<String,String>()
    for (i in 0 until seats.length()) {
        val seat = seats.getJSONObject(i)
        val controller = AgentContract.text(seat,"controller")
        require(seat.length() == 2 && controller in setOf("human","agent"))
        require(result.put(AgentContract.text(seat,"seatId"),controller) == null)
    }
    require(result.values.count { it == "human" } <= 1 && result.values.count { it == "agent" } in 1..4)
    return result
}

internal data class AgentSeat(val id: String, val input: JSONObject, val role: AgentRole?, val model: String,
                              val automatic: Boolean)
