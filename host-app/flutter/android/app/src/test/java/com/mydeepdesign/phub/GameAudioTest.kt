package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GameAudioTest {
    @Test fun onlyBoundedIntegerTracksAreAccepted() {
        val input = JSONObject("""{"stepMs":200,"frequencies":[0,440]}""")
        assertEquals(4800,GameAudio.parse(input)?.beat)
        assertNull(GameAudio.parse(null))
        for (step in listOf(-1,0,49,2001,2.5,"200")) assertNull(GameAudio.parse(input.put("stepMs",step)))
        input.put("stepMs",100)
        for (values in listOf("[]","[-1]","[8001]","[300.5]","[null]",List(257){0}.toString()))
            assertNull(GameAudio.parse(input.put("frequencies",org.json.JSONArray(values))))
    }
}
