package com.mydeepdesign.phub

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RigGameTurnTest {
    private val role = PromptRole("侦探", "找证据", null)
    private fun input() = JSONObject("""{"expression":"lines","observation":"private-A","actions":[
        {"id":"show","label":"展示","lineIds":["a","b"]},{"id":"hide","label":"保留","lineIds":["c"]}]}""")
    private val prompt = RigSeatChoices(input()).request(role, null, false)
    private fun model(user: String) = JSONObject().put("op", "model")
        .put("system", "host").put("input", user).toString().toByteArray()

    @Test fun callbackCannotInvokeModelForLocalOrRepeatPaidRequest() {
        var sent = 0
        val turn = RigGame(HostChatCall()) { message ->
            assertEquals(GameMessage("host", "event"), message)
            sent++
            "reply"
        }
        assertThrows(HostAgentTurnException::class.java) { RigGame(HostChatCall()).exchange(model("event")) }
        assertThrows(HostAgentTurnException::class.java) { turn.exchange("""{"op":"tool"}""".toByteArray()) }
        assertEquals("reply", JSONObject(turn.exchange(model("event")).decodeToString()).getString("text"))
        assertThrows(HostAgentTurnException::class.java) { turn.exchange(model("event")) }
        assertEquals(1, sent)
    }

    @Test fun reservedLocalProviderCannotBeOfferedByServerOrBecomeDefault() {
        val catalog = AgentCatalog(emptyList(), listOf(RIG_GAME_PREFIX + "unexpected", "remote"))
        assertEquals(listOf("remote", LIVE_MODEL), catalog.withGameProviders(null).models)
        assertEquals(listOf("remote", LIVE_MODEL, RIG_GAME_PREFIX + "verified"),
            catalog.withGameProviders("verified").models)
    }

    @Test fun opaqueChoiceIsBoundToItsOwnLineAndExactSeat() {
        val options = RigSeatChoices(input())
        val entries = options.request(role, null, false).getJSONArray("actions")
        assertEquals(3, entries.length())
        val key = entries.getJSONObject(2).getString("id")
        val answer = options.resolve(key)
        assertEquals("hide", answer.getString("actionId"))
        assertEquals("c", answer.getString("lineId"))
        for (invalid in listOf("1", "3", "hide", "option_3", "$key ", " $key")) {
            val failure = assertThrows(HostAgentTurnException::class.java) { options.resolve(invalid) }
            assertEquals("invalid_action", failure.code)
        }
        val ballot = RigSeatChoices(JSONObject("""{"observation":{},"actions":[{"id":"vote:1","label":"投票"}]}"""))
        assertEquals("vote:1", ballot.request(role, null, false).getJSONArray("actions").getJSONObject(0).getString("id"))
        assertEquals(1, ballot.resolve("vote:1").length())
        assertEquals("private-A", prompt.getString("event"))
        assertFalse(prompt.toString().contains("private-B"))
        assertFalse(prompt.toString().contains("actionId"))
        assertTrue(options.request(role, null, true).getString("instruction").contains("上次选择无效"))
    }

    @Test fun onlyOriginalActionIdsCanReachGame() {
        val actions = JSONArray("""[{"id":"vote:1","label":"投票"}]""")
        val request = gameRequest(role, "局面", actions = actions)
        val valid = JSONObject().put("text", "vote:1").put("actionId", "vote:1")
        assertEquals("vote:1", checkedGameReply(request, valid))
        for (bad in listOf("1", "vote:2", "vote:1 ", "vote:1,wait")) {
            assertThrows(HostAgentTurnException::class.java) {
                checkedGameReply(request, JSONObject().put("text", bad).put("actionId", bad))
            }
        }
        assertThrows(HostAgentTurnException::class.java) {
            checkedGameReply(request, valid.put("actionId", "vote:2"))
        }
    }

    @Test fun oversizedExpandedChoicesDoNotReachProvider() {
        val payload = input()
        payload.getJSONArray("actions").getJSONObject(0).put("label", "A".repeat(2100))
        assertEquals("budget_exceeded", assertThrows(HostAgentTurnException::class.java) {
            RigSeatChoices(payload)
        }.code)
    }

    @Test fun cancellationBeforeOrDuringInferenceNeverReturnsChoice() {
        val call = HostChatCall()
        val event = model(prompt.getString("event"))
        assertThrows(HostChatCancelledException::class.java) {
            RigGame(call) { call.cancel(); "1" }.exchange(event)
        }
        val status = RigGame(call).exchange("""{"op":"cancelled"}""".toByteArray())
        assertTrue(JSONObject(status.decodeToString()).getBoolean("cancelled"))
        assertThrows(HostChatCancelledException::class.java) {
            RigGame(call) { error("already cancelled") }.exchange(event)
        }
    }
}
