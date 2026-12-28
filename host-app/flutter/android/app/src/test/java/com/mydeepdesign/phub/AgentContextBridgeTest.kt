package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentContextBridgeTest {
    private var now = 0L
    private val turns = mutableListOf<AgentContextTurn>()
    private val page = HostAgentContext(AgentConfig(description = "游戏"), "guest", { "guest" }, { now }).apply {
        setForeground(true)
        setRole("buddy")
        bind({ turns.add(it) }, {})
    }
    private val bridge = AgentContextBridge(page)
    private fun packet(id: Number, op: String, data: String) = JSONObject().put("v", 1).put("id", id)
        .put("op", op).put("data", JSONObject(data))
    private fun error(response: JSONObject) = response.getJSONObject("error").getString("code")

    @Test fun staticAndInitKeepLegacyBudgetUntilFirstValidSnapshot() {
        val notes = mutableListOf<String>()
        val sink = MiniGameFeedback({ notes.add(it) }, { page.emitLegacy(it, 16000) }).apply { enabled = true }
        fun score(n: Int) = sink.accept(JSONObject().put("score", n))
        score(1)
        assertEquals("游戏", turns.single().frame.config.description)
        page.complete(turns.single())
        now += 8000
        assertTrue(bridge.handle(packet(1, "init", """{"version":1,"rules":"得分"}""")).getBoolean("ok"))
        assertEquals("invalid_argument", error(bridge.handle(packet(2, "updateContext", """{"secret":{}}"""))))
        score(2)
        assertEquals(2, turns.size)
        page.complete(turns.last())
        assertTrue(bridge.handle(packet(3, "updateContext", """{"score":2}""")).getBoolean("ok"))
        assertEquals("rate_limited", bridge.handle(packet(4, "emit", """{"event":"得分"}""")).getString("status"))
        now += 8000
        score(3)
        assertEquals(3, notes.size)
        assertEquals(2, turns.size)
        assertEquals("accepted", bridge.handle(packet(5, "emit", """{"event":"得分"}""")).getString("status"))
        assertEquals(3, turns.size)
    }

    @Test fun newAndLegacyInEitherOrderHaveAtMostOneTurnAndNoReplay() {
        val request = packet(1, "emit", """{"event":"完成"}""")
        val response = bridge.handle(request.toString())
        assertEquals(1, response.getInt("id"))
        assertEquals("accepted", response.getString("status"))
        assertEquals(AgentEventStatus.INACTIVE, page.emitLegacy("完成", 16000))
        assertTrue(page.complete(turns.single()))
        now += 8000
        assertEquals("invalid_argument", error(bridge.handle(request)))
        assertEquals(1, turns.size)
        page.destroy()
        assertEquals("closed", error(bridge.handle(request.put("id", 2))))
    }

    @Test fun hiddenFirstEmitAndInitDoNotSwitchSourceOrEditTheResumedPage() {
        assertTrue(bridge.handle(packet(1, "init", """{"version":1,"rules":"开局"}""")).getBoolean("ok"))
        page.setForeground(false)
        for (late in listOf(
            packet(2, "emit", """{"event":"迟到","context":{"hp":0}}"""),
            packet(3, "init", """{"version":1,"rules":"已结束"}"""),
            packet(4, "updateContext", """{"hp":0}"""),
        )) {
            val reply = bridge.handle(late.toString())
            assertEquals(late.getInt("id"), reply.getInt("id"))
            assertFalse(reply.getBoolean("ok"))
            assertEquals("closed", error(reply))
        }
        page.setForeground(true)
        assertFalse(page.usesContextEvents)
        assertEquals(AgentEventStatus.ACCEPTED, page.emitLegacy("得分", 16000))
        val frame = turns.single().frame
        assertEquals("开局", frame.config.rules)
        assertTrue(frame.snapshot.isEmpty())
        assertTrue(frame.recentEvents.isEmpty())
    }

    @Test fun strictEnvelopeAndBoundPage() {
        for (bad in listOf(packet(-1,"init","{}"), packet(1.5,"emit","{}"),
            packet(1,"emit","{}").put("account","other"), packet(2,"other","{}"),
            packet(3,"updateContext","{}").put("v",2))) {
            assertEquals("invalid_argument", error(bridge.handle(bad)))
        }
        assertEquals("invalid_argument", error(bridge.handle("bad")))
        assertEquals("too_large", error(bridge.handle(packet(4,"emit", JSONObject().put("event", "a".repeat(257)).toString()))))
        assertFalse(page.usesContextEvents)
        assertEquals("stored", bridge.handle(packet(5,"emit", """{"event":"用药","silent":true}""")).getString("status"))
        assertTrue(turns.isEmpty())
        assertEquals(listOf("用药"), page.freeze().recentEvents)
    }
}
