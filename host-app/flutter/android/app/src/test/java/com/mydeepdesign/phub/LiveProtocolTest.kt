package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveProtocolTest {
    private val input = JSONObject("""{"observation":{"turn":3},"expression":"lines","actions":[{"id":"inspect","label":"调档","lineIds":["request"]}]}""")
    private val tool = JSONObject().put("type","function_call").put("name","choose")
        .put("arguments","""{"actionId":"inspect","lineId":"request"}""")
    private val reply = JSONObject().put("status","completed").put("output",org.json.JSONArray().put(tool))

    @Test fun adviceCannotInvokeActions() {
        val coach = LiveProtocol.configure(input,true,false,"")
        assertEquals(0,coach.getJSONArray("tools").length())
        assertEquals("server_vad",coach.getJSONObject("turn_detection").getString("type"))
        val player = LiveProtocol.configure(input,false,true,"")
        assertTrue(player.isNull("turn_detection"))
        assertEquals("choose",player.getJSONArray("tools").getJSONObject(0).getString("name"))
        assertEquals("inspect",LiveProtocol.choice(reply,input)?.getString("actionId"))
    }

    @Test fun rejectLateOrInvalidChoice() {
        assertNull(LiveProtocol.choice(reply.put("status","cancelled"),input))
        reply.put("status","completed")
        tool.put("arguments","""{"actionId":"inspect","lineId":"other"}""")
        assertThrows(IllegalArgumentException::class.java) { LiveProtocol.choice(reply,input) }
        reply.getJSONArray("output").put(tool)
        assertThrows(IllegalArgumentException::class.java) { LiveProtocol.choice(reply,input) }
    }
}
