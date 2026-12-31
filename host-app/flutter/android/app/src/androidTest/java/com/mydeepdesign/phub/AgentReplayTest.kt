package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentReplayTest {
    @Test fun savedSeatUsesCurrentRoleAndReplayTransaction() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = agentId()
        val db = HostAgentStore(context, owner, "offline", "r")
        val role = HostCharacter("one", "甲", "", "", "", "natural", false, marketVersion = "v1")
        val grant = agentGrant("测试", mapOf("A" to AgentRole("one", "旧名称", "v1")), "test", false, 0)
        try {
            val handle = db.create(JSONObject(), grant).getString("handle")
            db.finish(handle, JSONObject())
            val row = db.replays().single()
            val read = row.memoryPlan(listOf(role), emptyMap<String, Any>())
            assertEquals("甲", read.getJSONArray("offers").getJSONObject(0).getString("name"))
            assertFalse(read.has("write"))
            val save = mapOf("action" to "saveMemory", "seat" to "A", "text" to " 经历 ")
            assertTrue(runCatching { row.memoryPlan(listOf(role.copy(marketVersion = "v2")), save) }.isFailure)
            val write = row.memoryPlan(listOf(role), save).getJSONObject("write")
            assertTrue(runCatching { db.confirmReplay(row, write) { false } }.isFailure)
            assertTrue(runCatching {
                HostAgentStore(context,agentId(),"offline","r").confirmReplay(row, write) { true }
            }.isFailure)
            assertTrue(db.experiences("one").isEmpty())
            db.confirmReplay(row, write) { true }
            assertEquals("经历", db.experiences("one").single().text)
            db.deleteReplay(row.game, true)
            assertTrue(runCatching { db.confirmReplay(row, write) { true } }.isFailure)
            assertTrue(db.experiences("one").isEmpty())
        } finally {
            db.discard()
            db.replays().forEach { db.deleteReplay(it.game,true) }
        }
    }

    @Test fun completedOnlyAccountScopedAndCapped() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val owner=agentId()
        val db=HostAgentStore(context,owner,"offline","r")
        try {
            repeat(21) { n ->
                val h=db.create(JSONObject(),JSONObject().put("secret","never-replay")).getString("handle")
                assertEquals(n,db.replays().size)
                db.finish(h,JSONObject().put("n",n))
            }
            val replays=db.replays()
            assertEquals(20,replays.size)
            assertFalse(replays.toString().contains("never-replay"))
            assertTrue(HostAgentStore(context,agentId(),"offline","r").replays().isEmpty())
            assertEquals(20,replays.first().result.getInt("n"))
        } finally { db.discard(); db.replays().forEach { db.deleteReplay(it.game,false) } }
    }
}
