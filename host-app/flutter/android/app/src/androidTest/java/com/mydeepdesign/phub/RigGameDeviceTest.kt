package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Real Rig + llama.cpp, with isolated test seats and an in-memory host ledger. */
class RigGameDeviceTest {
    @Test fun twoSeats() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(BuildConfig.PHUB_RIG && context.packageName == "com.mydeepdesign.phub.community.minigametest")
        val model = LocalFiles.qwen
        val file = File(context.cacheDir, "rig-qw08.gguf")
        check(model.verified(file))
        val local = DirectGameInference({ model to file })
        assertEquals(model.name, local.prepare())
        val roles = listOf(AgentRole("A", "阿青", "1"), AgentRole("B", "小白", "1"))
        val catalog = AgentCatalog(roles, emptyList()).withGameProviders(model.name)
        val spec = JSONObject("""{"protocolVersion":1,"seed":1,"expressions":["action","lines"],
            "budget":{"ttlMs":60000,"maxRequests":2},"rulesVersion":"v1",
            "seats":[{"seatId":"A","controller":"agent"},{"seatId":"B","controller":"agent"}]}""")
        val grant = agentGrant("本地决策", roles.associateBy { it.id }, RIG_GAME_PREFIX + model.name,
            true, System.currentTimeMillis() + 60000)
        val ledger = AgentLedger(JSONObject().put("spec", spec).put("grant", grant))
        val scheduler = AgentScheduler({ it(ledger) }, { true })
        val turn = JSONObject("""{"turnId":"turn-1","expectedRevision":0,"actors":["A","B"],"inputs":{
            "A":{"observation":"在本席选择一个动作，只回复数字编号。","actions":[{"id":"search","label":"搜索"},{"id":"wait","label":"等候"}]},
            "B":{"observation":"在本席选择一个台词，只回复数字编号。","expression":"lines","actions":[{"id":"tell","label":"陈述","lineIds":["B1","B2"]}]}
        }}""")
        for (id in scheduler.prepare(turn)) {
            val seat = scheduler.seat(id, catalog)
            var ticket: String? = null
            val choice = RigSeatChoices(seat.input).decide(PromptRole(requireNotNull(seat.role).name, "玩家", null),
                null, false, HostChatCall(), local, { true }) { ticket = scheduler.reserve(seat) }
            scheduler.accept(seat, choice, ticket)
            if (id == "A") assertNull(ledger.proposal())
        }
        assertEquals(2, ledger.data.getInt("used"))
        val proposal = requireNotNull(ledger.proposal())
        val proposalId = proposal.getString("proposalId")
        val receipt = ledger.commit(proposalId, 0, JSONArray())
        val restored = AgentLedger(JSONObject(ledger.data.toString()))
        assertEquals(receipt.toString(), restored.commit(proposalId, 0, JSONArray()).toString())
        assertEquals(1, restored.revision)
        assertEquals(2, restored.data.getInt("used"))
    }
}
