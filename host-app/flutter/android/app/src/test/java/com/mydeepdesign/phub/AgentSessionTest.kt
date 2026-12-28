package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentSessionTest {
    private val ids = listOf("A","B","C","D")
    private val roles = ids.map { AgentRole(it,it,"1") }
    private val catalog = AgentCatalog(roles,listOf("m"))
    private val spec = JSONObject("""{"protocolVersion":1,"seed":1,"expressions":["action"],"budget":{"ttlMs":50,"maxRequests":14},"rulesVersion":"v"}""")
        .put("seats",org.json.JSONArray(ids.map { JSONObject().put("seatId",it).put("controller","agent") }))
    private val grant = agentGrant("test",roles.associateBy { it.id },"m",true,50)
    private val ledger = AgentLedger(JSONObject().put("spec",spec).put("grant",grant))
    private val turn = JSONObject("""{"turnId":"1","expectedRevision":0}""").put("actors",org.json.JSONArray(ids))
        .put("inputs",JSONObject().also { map ->
            for (id in ids) map.put(id,JSONObject("""{"observation":"only-$id","actions":[{"id":"x","label":"move"}]}"""))
        })
    private val valid = JSONObject().put("actionId","x")
    private var active = true
    private val runner = AgentScheduler({ it(ledger) },{active},{1L})
    @Test fun isolatedInputsAndLateCallback() {
        val plan = runner.prepare(turn)
        assertEquals(ids,plan)
        for (id in ids) {
            val seat = runner.seat(id,catalog)
            assertEquals("only-"+seat.role!!.id,seat.input.getString("observation"))
            assertFalse(ids.filterNot { it == id }.any { seat.input.toString().contains("only-"+it) })
            val request = runner.reserve(seat)
            if (id=="D") {
                active=false
                assertThrows(HostAgentTurnException::class.java) {runner.accept(seat,valid,request)}
            } else runner.accept(seat,valid,request)
        }
        assertNull(ledger.proposal())
        assertEquals(3,ledger.progress()!!.getInt("received"))
        assertEquals(0,ledger.revision)
    }
    @Test fun refusesRoleAndModelChangesAndHumanForgery() {
        runner.prepare(turn)
        for (changed in listOf(catalog.copy(roles=roles.drop(1)), catalog.copy(models=listOf("other")),
            catalog.copy(roles=roles.map { it.copy(version="2") }))) {
            assertThrows(HostAgentTurnException::class.java) {runner.seat("A",changed)}
        }
        assertThrows(HostAgentTurnException::class.java) {runner.prepare(turn.put("humanChoice",valid))}
        assertEquals(0,ledger.data.optInt("used"))
    }
    @Test fun correctionOnlyOnce() {
        runner.prepare(turn)
        val seat = runner.seat("A",catalog)
        val first = runner.reserve(seat)
        runner.invalid("A",first)
        val second = runner.reserve(seat)
        assertThrows(HostAgentTurnException::class.java) {runner.accept(seat,valid,first)}
        assertThrows(HostAgentTurnException::class.java) {runner.invalid("A",second)}
        assertEquals(0,ledger.revision)
    }
}
