package com.mydeepdesign.phub

import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class AgentLedgerTest {
    private val actors = listOf("A","B","C","D")
    private fun newGame() = AgentLedger(JSONObject())
    private fun resume(l: AgentLedger) = AgentLedger(JSONObject(l.data.toString()))
    private fun start(l: AgentLedger) = l.beginTurn("turn-1",0,actors,"frozen")
    private fun stage(l: AgentLedger, seat:String) = l.stage(seat,JSONObject().put("actionId", "vote:"+seat))
    @Test fun sealedBatchAndLostReceipt() {
        val game = newGame()
        start(game)
        actors.take(2).forEach { stage(game,it) }
        assertNull(game.proposal())
        assertEquals(2,game.progress()!!.getInt("received"))
        assertFalse(game.progress().toString().contains("vote"))
        val mid = resume(game)
        start(mid)
        assertEquals(listOf("C","D"),mid.missing())
        assertThrows(HostAgentTurnException::class.java) {stage(mid,"A")}
        assertThrows(HostAgentTurnException::class.java) {mid.beginTurn("turn-1",0,actors,"substitute")}
        mid.missing().forEach { stage(mid,it) }
        val id = mid.proposal()!!.getString("proposalId")
        val sealed = resume(mid)
        assertEquals(id,sealed.proposal()!!.getString("proposalId"))
        val events = JSONArray().put("reveal")
        val receipt = sealed.commit(id,0,events)
        val committed = resume(sealed)
        assertEquals(receipt.toString(),committed.commit(id,0,events).toString())
        assertEquals(1,committed.revision)
        assertNull(committed.progress())
        assertThrows(HostAgentTurnException::class.java) {committed.commit(id,0,JSONArray())}
        assertThrows(HostAgentTurnException::class.java) {start(committed)}
    }
    @Test fun refusesPartialAndOutOfTurn() {
        val game=newGame()
        start(game)
        assertThrows(HostAgentTurnException::class.java) {stage(game,"X")}
        assertThrows(HostAgentTurnException::class.java) {game.commit("guess",0,JSONArray())}
        assertThrows(HostAgentTurnException::class.java) {game.beginTurn("turn-2",0,actors,"frozen")}
        assertEquals(0,game.revision)
    }
}
