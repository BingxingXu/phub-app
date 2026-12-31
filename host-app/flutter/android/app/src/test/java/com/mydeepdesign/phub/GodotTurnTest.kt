package com.mydeepdesign.phub

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GodotTurnTest {
    @Test fun extensionIsPinnedToTheApkAndNeverLoadedFromTheGame() {
        val descriptor = File("src/main/assets/phub-rig.gdextension").readText()
        assertTrue(descriptor.contains("entry_symbol = \"phub_godot_init\""))
        assertEquals("android.arm64 = \"libphub_rig_runtime.so\"", descriptor.substringAfter("[libraries]").trim())
        assertTrue(descriptor.contains("android_aar_plugin = true"))
        assertFalse(descriptor.contains("res://"))
    }

    @Test fun serviceOutageIsNotAnInvalidGameAction() {
        val result = JSONObject().put("error", JSONObject().put("code", "provider_unavailable"))
        assertEquals("模型服务暂时不可用，已停止帮玩", godotDecisionFailure(result))
    }

    @Test fun pagePacketsNeverContainModelSelectionOrCredentials() {
        val role = PromptRole("小雨", "一起玩", null)
        val actions = JSONArray("""[{"id":"aim_5","label":"左"},{"id":"aim_0","label":"右"}]""")
        val input = gameRequest(role, "局面", actions = actions)
        assertEquals("局面", input.getString("event"))
        assertEquals(actions.toString(), input.getJSONArray("actions").toString())
        for (field in listOf("path", "profile", "engine", "key", "url", "system", "limit")) {
            assertFalse(input.has(field))
        }
    }

    private fun state(seq: Long, vararg ids: String) = JSONObject().put("phase","playing")
        .put("seq",seq).put("score",1).put("paused",true)
        .put("actions",JSONArray().apply { ids.forEach { put(JSONObject().put("id",it)) } })

    @Test fun helpingRequiresFreshPauseAndOnlyOneChoicePerTurn() {
        val moves = CompanionMoves()
        assertFalse(moves.requestPause())
        moves.interrupt(true)
        for (seq in 1L..3L) {
            assertTrue(moves.requestPause())
            assertFalse(moves.requestPause())
            assertNull(moves.paused(state(seq).put("paused", false)))
            val paused = state(seq, "guide")
            val ticket = requireNotNull(moves.paused(paused))
            assertNull(moves.paused(paused))
            assertTrue(moves.complete(ticket))
            assertFalse(moves.complete(ticket))
        }
    }

    @Test fun openingSettingsInvalidatesPendingMoveAndBackgroundRevokesHelping() {
        val moves = CompanionMoves()
        moves.interrupt(true)
        assertTrue(moves.requestPause())
        val old = requireNotNull(moves.paused(state(1, "guide")))
        assertTrue(moves.interrupt())
        assertTrue(moves.requestPause())
        val current = requireNotNull(moves.paused(state(2, "guide")))
        assertFalse(moves.complete(old))
        assertTrue(moves.interrupt(false))
        assertFalse(moves.complete(current))
        assertFalse(moves.requestPause())
        assertFalse(moves.busy)
    }

    @Test fun snapshotCannotForgeStateOrAuthorityAndDenialUpdatesPrivateState() {
        val seen = mutableListOf<String>()
        val turn = GodotTurn { request ->
            val action = request.getString("action")
            assertEquals("session", request.getString("op"))
            assertEquals(seen.size, request.optJSONObject("state")?.getInt("token") ?: 0)
            if (action == "publish") {
                assertFalse(request.has("active"))
                assertTrue(request.getJSONObject("snapshot").has("state"))
            }
            if (action == "consume") {
                assertEquals(3L, request.getLong("seq"))
                assertEquals("left", request.getString("id"))
                assertFalse(request.getBoolean("active"))
            }
            seen += action
            JSONObject().put("state", JSONObject().put("token", seen.size))
                .put("status", if (action == "consume") "inactive" else "accepted")
        }
        val snapshot = state(3, "left").put("state", JSONObject().put("token", 99)).put("active", true)
            .put("action", "consume")
        assertTrue(turn.accept(snapshot))
        assertFalse(turn.consume(3L, "left", false))
        turn.resume()
        assertEquals(listOf("publish", "consume", "resume"), seen)
    }

    @Test fun publicStateDoesNotRequireLegacyScoreOrTriggerLegacyFeedback() {
        val state = JSONObject("""{"publicStateVersion":2,"seq":1,"paused":false,"weather":"rain","actions":[]}""")
        MiniGameFeedback({ fail("unexpected score") }, { fail("unexpected prompt") }).apply {
            enabled = true
            assertNull(showProgress(state))
        }
    }

    private fun packet(id: Int, op: String, data: String) = JSONObject().put("v", 1).put("id", id)
        .put("op", op).put("data", JSONObject(data)).toString()

    @Test fun onlyExplicitEventsUseAdmissionWhileLegacyScoresRemainVisible() {
        var now = 0L
        val requests = mutableListOf<AgentContextTurn>()
        val page = fixturePage(AgentConfig(), "guest", { "guest" }, { now }).apply {
            setForeground(true)
            setRole("buddy")
            bind({ requests.add(it) }, {})
        }
        val agent = GodotAgentBridge(page)
        val notes = mutableListOf<String>()
        val feedback = MiniGameFeedback({ notes.add(it) }, { fail("legacy score requested a model") })
            .apply { enabled = true }
        fun publish(seq: Long, score: Int) {
            val snapshot = state(seq, "retry").put("score", score).put("paused", false).put("phase", "end")
            feedback.showProgress(snapshot)
        }

        assertEquals("ok", agent.handle(packet(1, "init", """{"version":1}"""))?.getString("status"))
        publish(1, 1)
        assertTrue(requests.isEmpty())
        assertEquals("accepted", agent.handle(packet(2, "emit", """{"event":"本局结束"}"""))?.getString("status"))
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
        fun page() = fixturePage(AgentConfig(), "guest", { "guest" }, { 0L }).apply {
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
        val page = fixturePage(AgentConfig(rules = "原规则"), "guest", { "guest" }, { 0L })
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

    @Test fun zeroScoreAndSettlementStayLocal() {
        val event = state(1,"retry").put("score",0).put("observation","本局已结束")
        val notes = mutableListOf<String>()
        val feedback = MiniGameFeedback({ notes.add(it) }, { fail("no score-based prompts") })
        feedback.enabled = true
        feedback.showProgress(event)
        feedback.showProgress(event.put("phase","end"))
        assertEquals(listOf("得分 0", "本局得分 0"), notes)
        assertEquals("", groundedGameReply("今天终于通关啦！ 🎮"))
        assertEquals("我陪你再试一次。", groundedGameReply("我陪你再试一次。"))
    }
}
