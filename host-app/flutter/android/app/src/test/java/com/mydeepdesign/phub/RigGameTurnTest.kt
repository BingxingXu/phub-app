package com.mydeepdesign.phub

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RigGameTurnTest {
    private val role = PromptRole("侦探", "找证据", null)
    private fun input() = JSONObject("""{"expression":"lines","observation":"private-A","actions":[
        {"id":"show","label":"展示","lineIds":["a","b"]},{"id":"hide","label":"保留","lineIds":["c"]}]}""")
    private val prompt = RigSeatChoices(input()).compose(role, null, false)
    private fun model(user: String) = JSONObject().put("op", "model").put("body", JSONObject().put(
        "messages", JSONArray().put(JSONObject().put("role", "user").put("content", user))))

    @Test fun hostedTurnRejectsChangedInputAndCannotChargeTwice() {
        val event = input().toString()
        var sent = 0
        val reply = JSONObject().put("actionId", "hide").put("lineId", "c").toString()
        fun turn() = RigGameExchange(event, HostChatCall()) { sent++; reply }
        assertThrows(HostAgentTurnException::class.java) { turn().exchange(model("different seat")) }
        assertEquals(0, sent)
        val active = turn()
        assertEquals(reply, active.exchange(model(event)).getString("local"))
        assertThrows(HostAgentTurnException::class.java) { active.exchange(model(event)) }
        assertEquals(1, sent)
    }

    @Test fun reservedLocalProviderCannotBeOfferedByServerOrBecomeDefault() {
        val catalog = AgentCatalog(emptyList(), listOf(RIG_GAME_PREFIX + "unexpected", "remote"))
        assertEquals(listOf("remote", LIVE_MODEL), catalog.withGameProviders(null).models)
        assertEquals(listOf("remote", LIVE_MODEL, RIG_GAME_PREFIX + "verified"),
            catalog.withGameProviders("verified").models)
    }

    @Test fun choiceIndexIsBoundToItsOwnLineAndExactSeat() {
        val options = RigSeatChoices(input())
        val answer = options.parse(" 3\n")
        assertEquals("hide", answer.getString("actionId"))
        assertEquals("c", answer.getString("lineId"))
        for (invalid in listOf("-1", "0", "2.0", "03", "4", "1\n2", "hide", "2 附加信息")) {
            val failure = assertThrows(HostAgentTurnException::class.java) { options.parse(invalid) }
            assertEquals("invalid_action", failure.code)
        }
        val ballot = RigSeatChoices(JSONObject("""{"observation":{},"actions":[{"id":"vote:1","label":"投票"}]}"""))
        assertEquals(1, ballot.parse("1").length())
        assertTrue(prompt.user.contains("private-A"))
        assertFalse(prompt.user.contains("private-B"))
        assertTrue(options.compose(role, null, true).user.contains("上次选择无效"))
    }

    @Test fun onlyBoundSeatChoicesConstrainTheLocalDecoder() {
        val request = prompt.localRequest(HostChatCall())
        assertEquals(3, request.choiceCount)
        assertEquals(3, prompt.copy(context = null).localRequest(HostChatCall()).choiceCount)
        assertEquals(0, HostPromptComposer.compose(role, PromptTask.DECISION, null).localRequest(HostChatCall()).choiceCount)
        assertEquals(0, HostPromptComposer.compose(role, PromptTask.CHAT, null).localRequest(HostChatCall()).choiceCount)
        assertThrows(IllegalArgumentException::class.java) { request.copy(choiceCount = 129) }
        assertThrows(IllegalArgumentException::class.java) { request.copy(gameTask = PromptTask.CHAT) }
    }

    @Test fun oversizedExpandedChoicesDoNotReachProvider() {
        val payload = input()
        payload.getJSONArray("actions").getJSONObject(0).put("label", "A".repeat(2100))
        assertEquals("budget_exceeded", assertThrows(HostAgentTurnException::class.java) {
            RigSeatChoices(payload)
        }.code)
    }

    @Test fun duplicateOrSubstitutedRigCallbacksCannotChargeTheSeat() {
        var charges = 0
        fun exchange() = RigGameExchange(prompt, HostChatCall()) { charges++; "2" }
        assertThrows(HostAgentTurnException::class.java) { exchange().exchange(model("private-B")) }
        assertThrows(HostAgentTurnException::class.java) { exchange().exchange(JSONObject().put("op", "tool")) }
        assertEquals(0, charges)
        val turn = exchange()
        assertEquals("2", turn.exchange(model(prompt.user)).getString("local"))
        assertThrows(HostAgentTurnException::class.java) { turn.exchange(model(prompt.user)) }
        assertEquals(1, charges)
    }

    @Test fun cancellationBeforeOrDuringInferenceNeverReturnsChoice() {
        val call = HostChatCall()
        val event = model(prompt.user)
        assertThrows(HostChatCancelledException::class.java) {
            RigGameExchange(prompt, call) { call.cancel(); "1" }.exchange(event)
        }
        assertThrows(HostChatCancelledException::class.java) {
            RigGameExchange(prompt, call) { error("already cancelled") }.exchange(event)
        }
    }
}
