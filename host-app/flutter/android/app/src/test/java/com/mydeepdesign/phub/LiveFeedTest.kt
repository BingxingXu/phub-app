package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveFeedTest {
    private fun hp(n:Int, announce:Boolean=false) = JSONObject().put("state",JSONObject().put("hp",n)).apply {
        if (announce) put("announce",true).put("event","危险")
    }
    @Test fun onlyBoundedPublicSnapshotsReachTheCoach() {
        val feed = LiveFeed(hp(100))
        feed.offer(1, hp(90))
        assertNull(feed.poll(0, false))
        assertThrows(HostAgentTurnException::class.java) { feed.offer(1,hp(5,true)) }
        assertThrows(IllegalArgumentException::class.java) { feed.offer(2,hp(10).put("tools",true)) }
        assertThrows(IllegalArgumentException::class.java) {
            feed.offer(2,hp(10).put("state",JSONObject().put("x","字".repeat(400))))
        }
    }
}
