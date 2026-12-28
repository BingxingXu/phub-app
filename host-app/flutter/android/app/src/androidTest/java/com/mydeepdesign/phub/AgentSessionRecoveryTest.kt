package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class AgentSessionRecoveryTest {
    @Test fun pendingBallotAndLostSeal() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner=agentId()
        fun db()=HostAgentStore(context,owner,"sample","v1")
        val h=db().create(JSONObject(),JSONObject()).getString("handle")
        val actors=listOf("A","B","C","D")
        val vote=JSONObject().put("actionId","secret")
        try {
            repeat(8) { i -> db().edit(h) {
                it.beginTurn("turn"+i,i,listOf("A"),"digest")
                it.stage("A",vote)
                it.commit(it.proposal()!!.getString("proposalId"),i,JSONArray())
            } }
            db().edit(h) { l ->
                l.beginTurn("ballot",8,actors,"digest")
                actors.take(2).forEach { l.stage(it,vote) }
            }
            val old=HostAgentStore(context,owner,"sample","v2").saved()!!
            assertFalse(old.getBoolean("compatible"))
            assertFalse(old.getJSONArray("steps").toString().contains("secret"))
            val next=db().resume().getString("handle")
            val id=db().edit(next) { l ->
                assertEquals(actors.drop(2),l.missing())
                l.missing().forEach { l.stage(it,vote) }
                l.proposal()!!.getString("proposalId")
            }
            val sealed=db().resume().getString("handle")
            repeat(2) { db().edit(sealed) { l -> l.commit(id,8,JSONArray().put("reveal")) } }
            val last=db().resume()
            assertEquals(9,last.getInt("revision"))
            repeat(2) { assertEquals(9,db().finish(last.getString("handle"),JSONObject()).getInt("revision")) }
            assertTrue(runCatching { db().finish(last.getString("handle"),JSONObject().put("bad",true)) }.isFailure)
            assertEquals(9,db().replays().single().steps.length())
            assertNull(db().saved())
        } finally { db().discard(); db().replays().forEach { db().deleteReplay(it.game,false) } }
    }
}
