package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VisitProgressTest {
    @Test fun progressOnlyPortAcceptsOnlyCanonicalSdkFramesWhileCurrent() {
        val visit = GameVisit()
        var current: GameVisit? = null
        val port = RecentProgressPort { current }
        fun call(frame: String) = JSONObject(port.receive(frame))
        assertEquals("closed", call("p2").getJSONObject("error").getString("code"))
        current = visit
        assertTrue(call("r0/2147483647").getBoolean("ok"))
        assertEquals(mapOf("current" to 0, "total" to Int.MAX_VALUE), visit.progress())
        for (frame in listOf("r2/1", "r1/0", "r1/2147483648", "r01/2", "p101", "p1.5",
            "p-1", "p+1", "p1\n", "p01", "p1/private", "c0", "", "r1/2/3", "1".repeat(512))) {
            assertEquals(frame, "invalid_argument", call(frame).getJSONObject("error").getString("code"))
        }
        assertEquals(Int.MAX_VALUE, visit.progress()["total"])
        assertTrue(call("p100").getBoolean("ok"))
        current = null
        assertFalse(call("c").getBoolean("ok"))
        assertEquals(mapOf("percent" to 100), visit.progress())
        current = visit
        assertTrue(call("c").getBoolean("ok"))
        assertTrue(visit.progress().isEmpty())
    }

    @Test fun onlyValidForegroundUpdatesCountEvenWithCompanionOff() {
        val page = HostAgentContext(AgentConfig(), "owner", { "owner" }, { 0L })
        val updates = mutableListOf<Map<String, Int>>()
        page.onProgress = { updates += VisitProgress.context(it) }
        page.setForeground(true)
        page.replace(JSONObject().put("关卡", 3))
        page.emit("changed", snapshot = JSONObject().put("level", 4))
        assertTrue(runCatching { page.replace(JSONObject().put("level", JSONObject())) }.isFailure)
        page.setForeground(false)
        page.replace(JSONObject().put("level", 5))
        assertEquals(listOf(mapOf("level" to 3), mapOf("level" to 4)), updates)
    }

    @Test fun explicitProgressIsIndependentOfGamePhasesAndAgentSnapshots() {
        var owner = "owner"
        val page = HostAgentContext(AgentConfig(), owner, { owner }, { 0L })
        val bridge = AgentContextBridge(page)
        val visit = GameVisit()
        page.onRecentProgress = visit::report
        page.onProgress = visit::context
        var id = 0
        fun report(data: String) = bridge.handle(JSONObject().put("id",++id).put("v",1)
            .put("op","setRecentProgress").put("data",JSONObject(data)))
        fun rejected(data: String, code: String) {
            assertEquals(code,report(data).getJSONObject("error").getString("code"))
        }
        rejected("""{"percent":2}""","closed")
        page.setForeground(true)
        visit.context(mapOf("score" to 42))
        assertEquals(mapOf("score" to 42), visit.progress())
        assertTrue(report("""{"current":0,"total":8}""").getBoolean("ok"))
        assertFalse(page.usesContextEvents)
        page.replace(JSONObject().put("level",3))
        visit.game(JSONObject("""{"phase":"end","score":55}"""))
        assertEquals(mapOf("current" to 0,"total" to 8),visit.progress())
        for (bad in listOf("""{"percent":101}""","""{"percent":-1}""","""{"percent":0.5}""",
            """{"percent":"10"}""","""{"current":2,"total":1}""","""{"total":4}""",
            """{"current":0,"total":0}""","""{"current":1,"total":2147483648}""",
            """{"percent":25,"note":"private"}""","""{"clear":false}""","{}")) rejected(bad,"invalid_argument")
        assertEquals(8,visit.progress()["total"])
        assertTrue(report("""{"percent":100}""").getBoolean("ok"))
        assertEquals(mapOf("percent" to 100),VisitProgress.decode(JSONObject(visit.progress()).toString()))
        assertTrue(report("""{"clear":true}""").getBoolean("ok"))
        page.replace(JSONObject().put("score",999))
        assertTrue(visit.progress().isEmpty())
        assertTrue(page.usesContextEvents)
        owner = "other"
        rejected("""{"percent":1}""","closed")
        assertTrue(visit.progress().isEmpty())
    }

    @Test fun onlyPublicCountersAreKept() {
        val progress = VisitProgress.context(mapOf("关卡" to 4.0, "分数" to 1250, "建议" to "private"))
        assertEquals(mapOf("level" to 4, "score" to 1250), progress)
        assertEquals(mapOf("level" to 2, "wave" to 3),
            VisitProgress.context(mapOf("关" to 2, "波次" to 3)))
        assertEquals(mapOf("level" to 9), VisitProgress.context(mapOf("level" to 9)))
        assertTrue(VisitProgress.context(mapOf("level" to "secret", "stage" to -3, "score" to 1.5,
            "wave" to Double.NaN, "turn" to 999999999999L, "day" to 0)).isEmpty())
    }

    @Test fun settlementIsNotAReplayAndDoesNotImplyVictory() {
        val state = JSONObject().put("phase", "end").put("score", 0).put("round", 2)
        assertEquals(mapOf("score" to 0, "ended" to 1), VisitProgress.game(state))
        assertEquals(mapOf("turn" to 7), VisitProgress.game(JSONObject().put("phase", "play")
            .put("turn", 7).put("summary", "private")))
        assertTrue(VisitProgress.game(JSONObject().put("phase", "menu").put("score", 0)).isEmpty())
    }

    @Test fun corruptOrUnknownStoredFieldsNeverReachFlutter() {
        assertTrue(VisitProgress.decode("{").isEmpty())
        assertTrue(VisitProgress.decode(null).isEmpty())
        assertEquals(mapOf("level" to 3), VisitProgress.decode("""{"level":3,"score":"bad","ended":4,"notes":"private"}"""))
    }
}
