package com.mydeepdesign.phub

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentDecisionTest {
    @Test fun sharedContract() {
        val samples = JSONObject(requireNotNull(javaClass.getResourceAsStream("/v1.json")).bufferedReader().use { it.readText() })
        AgentContract.validateInput(samples.getJSONObject("act"))
        val lines = samples.getJSONObject("lines")
        AgentContract.validateInput(lines)
        AgentContract.validateChoice(lines,samples.getJSONObject("choice"))
        agentSeats(samples.getJSONObject("sessionSpec"))
        assertThrows(IllegalArgumentException::class.java) { AgentContract.validateInput(lines.put("expression",JSONObject.NULL)) }
    }

    private fun seat(count: Int = 1) = JSONObject().put("observation", "开门🔑")
        .put("actions", JSONArray((1..count).map { JSONObject().put("id", "move:$it").put("label","移动") }))
        .put("expression", "free")

    @Test fun sizeAndCountBoundaries() {
        for (n in listOf(1,12)) AgentContract.validateInput(seat(n))
        for (n in listOf(0,13)) assertThrows(IllegalArgumentException::class.java) { AgentContract.validateInput(seat(n)) }
        val packet = seat()
        val existing = AgentContract.inputBytes(packet)
        packet.put("observation", "开门🔑"+"x".repeat(16384-existing))
        AgentContract.validateInput(packet)
        packet.put("observation", packet.getString("observation")+"x")
        assertThrows(IllegalArgumentException::class.java) { AgentContract.validateInput(packet) }
    }

    @Test fun rejectsUnlistedActionsAndPrivateOutput() {
        val packet = seat()
        val choice = JSONObject().put("actionId","move:1").put("reply","🔑".repeat(200))
        AgentContract.validateChoice(packet, choice)
        assertThrows(IllegalArgumentException::class.java) { AgentContract.validateChoice(packet, choice.put("reply","🔑".repeat(201))) }
        packet.put("expression","lines")
        packet.getJSONArray("actions").getJSONObject(0).put("lineIds",JSONArray().put("L1"))
        val line = JSONObject().put("actionId","move:1").put("lineId","L1")
        AgentContract.validateChoice(packet,line)
        for (field in listOf("lineId","actionId","reply","reason")) {
            assertThrows(IllegalArgumentException::class.java) {
                AgentContract.validateChoice(packet,JSONObject(line.toString()).put(field,"other"))
            }
        }
    }
}
