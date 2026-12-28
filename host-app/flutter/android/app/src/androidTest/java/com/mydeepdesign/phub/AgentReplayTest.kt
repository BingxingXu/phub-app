package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentReplayTest {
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
