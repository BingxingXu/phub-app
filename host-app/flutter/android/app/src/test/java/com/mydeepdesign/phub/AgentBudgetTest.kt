package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentBudgetTest {
    @Test fun expiryAndHardLimitsSurviveReload() {
        for (limit in listOf(11,14)) {
            val data = JSONObject().put("grant",JSONObject().put("until",50))
                .put("spec",JSONObject().put("budget",JSONObject().put("maxRequests",limit)))
            AgentBudget.reserve(data,1)
            assertEquals("session_expired",assertThrows(HostAgentTurnException::class.java) {
                AgentBudget.reserve(data,50)
            }.code)
            data.getJSONObject("grant").put("until",100)
            repeat(limit-1) { AgentBudget.reserve(data,60) }
            assertEquals("budget_exhausted",assertThrows(HostAgentTurnException::class.java) {
                AgentBudget.reserve(JSONObject(data.toString()),60)
            }.code)
            assertEquals(limit,data.getInt("used"))
        }
    }
}
