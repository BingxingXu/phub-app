package com.mydeepdesign.phub

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GodotTurnTest {
    @Test fun localChoiceMustBeOneNumberFromTheCurrentList() {
        val ballot = GodotBallot(JSONObject("""{"observation":"局面","actions":[{"id":"aim_5","label":"左"},{"id":"aim_0","label":"右"}]}"""))
        assertEquals(2, ballot.count)
        assertEquals("aim_0", ballot.resolve("2"))
        assertEquals("aim_5", ballot.resolve("1"))
        for (bad in listOf("","0","3","02","1,2","aim_0","选择1"))
            assertNull(ballot.resolve(bad))
        assertFalse(ballot.input.contains("aim_"))
    }

    private val turn = GodotTurn()
    private fun state(seq: Long, vararg ids: String) = JSONObject().put("phase","playing")
        .put("seq",seq).put("score",1).put("paused",true)
        .put("actions",JSONArray().apply { ids.forEach { put(JSONObject().put("id",it)) } })

    @Test fun settingsHandsPausedGuideToConfirmationWithoutResumeOrSecondPause() {
        val paused = state(7, "guide")
        assertTrue(turn.accept(paused))
        val settings = JSONObject().put("ok", true).put("chooseStep", true)
        val events = mutableListOf<String>()
        fun resume() { events.add("resume"); turn.resume() }
        finishCompanionPanel(settings, paused, true, { events.add("confirm") }, ::resume)
        assertEquals(listOf("confirm"), events)
        // A separate user confirmation and inference result arrive later.
        assertTrue(turn.consume(7, "guide"))
        assertFalse(turn.consume(7, "guide"))
        finishCompanionPanel(null, paused, true, { fail() }, ::resume)
        assertEquals(listOf("confirm", "resume"), events)
    }

    @Test fun cancelBackgroundAndStaleGuideCannotAct() {
        val paused = state(7, "guide")
        val settings = JSONObject().put("ok", true).put("chooseStep", true)
        assertTrue(turn.accept(paused))
        finishCompanionPanel(settings, paused, true, { }, { fail() })
        assertTrue(turn.accept(state(8, "guide")))
        assertFalse(turn.consume(7, "guide"))
        var resumes = 0
        fun resume() { resumes++; turn.resume() }
        finishCompanionPanel(null, paused, true, { fail() }, ::resume)
        finishCompanionPanel(JSONObject().put("ok", true), paused, true, { fail() }, ::resume)
        finishCompanionPanel(settings, paused, false, { fail() }, ::resume)
        finishCompanionPanel(settings, paused.put("paused", false), true, { fail() }, ::resume)
        assertEquals(4, resumes)
        assertFalse(turn.consume(8, "guide"))
    }

    @Test fun onlyOneCurrentLegalActionDuringPause() {
        assertTrue(turn.accept(state(1,"flap","wait")))
        assertTrue(turn.accept(state(2,"flap","wait")))
        assertFalse(turn.accept(state(1,"retry")))
        assertFalse(turn.consume(1,"flap"))
        assertFalse(turn.consume(2,"retry"))
        assertTrue(turn.consume(2,"flap"))
        assertFalse(turn.consume(2,"wait"))
        assertFalse(turn.accept(state(2,"flap")))
    }

    @Test fun rejectMalformedChoicesAndInvalidateOnResume() {
        assertFalse(turn.accept(state(1,"flap","flap")))
        assertFalse(turn.accept(state(1,"/exit")))
        assertFalse(turn.accept(state(1,"wait").put("score","NaN")))
        assertTrue(turn.accept(state(1,"wait").put("paused",false)))
        assertFalse(turn.consume(1,"wait"))
        assertTrue(turn.accept(state(2,"wait")))
        turn.resume()
        assertFalse(turn.consume(2,"wait"))
    }

    @Test fun publicStateDoesNotRequireLegacyScoreOrTriggerLegacyFeedback() {
        val state = JSONObject("""{"publicStateVersion":2,"seq":1,"paused":false,"weather":"rain","actions":[]}""")
        assertTrue(turn.accept(state))
        assertNull(godotComment(state))
        MiniGameFeedback({ fail("unexpected score") }, { fail("unexpected prompt") }).apply {
            enabled = true
            accept(state)
        }
        state.put("seq", 2).put("paused", true)
        val choice = JSONObject().put("id","wait").put("label","等候")
        state.put("actions",JSONArray().put(choice))
        assertFalse(turn.accept(state))
        state.put("observation","雨还没有停")
        assertFalse(turn.accept(state.put("publicStateVersion",3)))
        state.put("publicStateVersion",2)
        assertFalse(turn.accept(state.put("nested",JSONObject())))
        state.remove("nested")
        assertFalse(turn.accept(state.put("paused","true")))
        state.put("paused",true)
        assertFalse(turn.accept(state.put("seq",9007199254740992L)))
        assertTrue(turn.accept(state.put("seq",2)))
        assertEquals("wait", GodotBallot(state).resolve("1"))
        assertTrue(turn.consume(2,"wait"))
        assertFalse(turn.consume(2,"wait"))
    }

    private fun packet(id: Int, op: String, data: String) = JSONObject().put("v", 1).put("id", id)
        .put("op", op).put("data", JSONObject(data)).toString()

    @Test fun publishAndExplicitEventShareOneAdmissionAndKeepLocalScore() {
        var now = 0L
        val requests = mutableListOf<AgentContextTurn>()
        val page = HostAgentContext(AgentConfig(), "guest", { "guest" }, { now }).apply {
            setForeground(true)
            setRole("buddy")
            bind({ requests.add(it) }, {})
        }
        val agent = GodotAgentBridge(page)
        val notes = mutableListOf<String>()
        var latest: JSONObject? = null
        val feedback = MiniGameFeedback({ notes.add(it) }, {
            latest?.let(::godotComment)?.let { page.emitLegacy(it, 20_000) }
        }).apply { enabled = true }
        fun publish(seq: Long, score: Int) {
            latest = state(seq, "retry").put("score", score).put("paused", false).put("phase", "end")
            assertTrue(turn.accept(latest!!))
            feedback.accept(latest!!)
        }

        assertEquals("ok", agent.handle(packet(1, "init", """{"version":1}"""))?.getString("status"))
        publish(1, 1)
        assertEquals("busy", agent.handle(packet(2, "emit", """{"event":"本局结束"}"""))?.getString("status"))
        assertTrue(page.complete(requests.single()))
        now += 8000
        val response = agent.handle(packet(3, "emit", """{"event":"下局结束","context":{"score":2}}"""))!!
        assertEquals("agent_result", response.getString("type"))
        assertEquals(3, response.getInt("id"))
        assertEquals("accepted", response.getString("status"))
        publish(2, 2)
        assertEquals(listOf("本局得分 1", "本局得分 2"), notes)
        assertEquals(2, requests.size)
        assertEquals(2.0, requests.last().frame.snapshot["score"])
        assertEquals("invalid_argument", agent.handle(packet(3, "emit", """{"event":"重复"}"""))?.getString("status"))
    }

    @Test fun replacedProcessIgnoresOldBridgeAndLateInference() {
        val requests = mutableListOf<AgentContextTurn>()
        fun page() = HostAgentContext(AgentConfig(), "guest", { "guest" }, { 0L }).apply {
            setForeground(true)
            setRole("buddy")
            bind({ requests.add(it) }, {})
        }
        val previous = page()
        val oldBridge = GodotAgentBridge(previous)
        assertEquals("accepted", oldBridge.handle(packet(1, "emit", """{"event":"旧局"}"""))?.getString("status"))
        val stale = requests.single()
        previous.destroy()
        oldBridge.close()
        val fresh = page()
        val newBridge = GodotAgentBridge(fresh)
        assertEquals("accepted", newBridge.handle(packet(1, "emit", """{"event":"新局"}"""))?.getString("status"))
        assertNull(oldBridge.handle(packet(2, "emit", """{"event":"迟到"}""")))
        assertFalse(previous.complete(stale))
        assertFalse(fresh.complete(stale))
        assertTrue(fresh.complete(requests.last()))
        assertEquals(2, requests.size)
    }

    @Test fun pausedAgentPacketsCannotActivateTheNewChannelOrModifyConfig() {
        val page = HostAgentContext(AgentConfig(rules = "原规则"), "guest", { "guest" }, { 0L })
        val agent = GodotAgentBridge(page)
        for (raw in listOf(packet(1, "init", """{"version":1,"rules":"迟到"}"""),
            packet(2, "updateContext", """{"score":9}"""), packet(3, "emit", """{"event":"迟到"}"""))) {
            assertEquals("closed", agent.handle(raw)?.getString("status"))
        }
        page.setForeground(true)
        assertFalse(page.usesContextEvents)
        assertEquals("原规则", page.freeze().config.rules)
        assertTrue(page.freeze().snapshot.isEmpty())
        assertEquals("invalid_argument", agent.handle(packet(0, "updateContext", "{}"))?.getString("status"))
        assertFalse(page.usesContextEvents)
    }

    @Test fun zeroScoreIsNotVictory() {
        val event = state(1,"retry").put("score",0).put("observation","本局已结束")
        assertNull(godotComment(event))
        val prompt = godotComment(event.put("phase","end"))!!
        assertTrue(prompt.contains("得分 0") && prompt.contains("本局已结束"))
        assertEquals("", groundedGameReply("今天终于通关啦！ 🎮"))
        assertEquals("我陪你再试一次。", groundedGameReply("我陪你再试一次。"))
    }
}
