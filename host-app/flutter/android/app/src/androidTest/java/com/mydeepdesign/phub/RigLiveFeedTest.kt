package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RigLiveFeedTest {
    @org.junit.Before fun requireRuntime() = org.junit.Assume.assumeTrue(BuildConfig.PHUB_RIG)
    private val role = PromptRole("小桃", "俏皮地鼓励朋友", "先问证据🚀")
    private val frame = AgentFrame(AgentConfig(description = "迷宫", rules = "开三把锁", instructions = "别剧透"),
        mapOf("生命" to 1), listOf("已用药"), "被追上")

    private fun LiveFeed.signal(type: String, time: Long) =
        event(JSONObject().put("type",type).put("response",JSONObject().put("id","a")), time)

    private fun hp(n:Int, announce:Boolean=false) = JSONObject().put("state",JSONObject().put("hp",n)).apply {
        if (announce) put("announce",true).put("event","危险")
    }
    @Test fun newestSnapshotWinsAndNoToolsAreGranted() {
        val feed=LiveFeed(hp(100))
        assertEquals(0,feed.config().getJSONArray("tools").length())
        feed.offer(1,hp(90))
        assertNull(feed.poll(0,false))
        feed.signal("session.updated",0)
        feed.offer(2,hp(75))
        val update=feed.poll(0,false)!!
        assertTrue(update.text.contains("75"))
        assertFalse(update.speak)
        feed.offer(3,hp(70))
        assertNull(feed.poll(1000,false))
        feed.offer(4,hp(75))
        assertNull(feed.poll(2500,false))
        assertThrows(HostAgentTurnException::class.java) { feed.offer(3,hp(5,true)) }
        assertThrows(IllegalArgumentException::class.java) { feed.offer(5,hp(10).put("tools",true)) }
        assertThrows(IllegalArgumentException::class.java) { feed.offer(5,hp(10).put("state",JSONObject().put("x","字".repeat(400)))) }
    }
    @Test fun speechDoesNotInterruptOrReplay() {
        val feed=LiveFeed(hp(100))
        feed.config()
        feed.signal("session.updated",0)
        feed.offer(1,hp(80))
        assertFalse(feed.poll(0,false)!!.speak)
        feed.offer(2,hp(12,true))
        assertTrue(feed.poll(500,false)!!.speak)
        feed.signal("response.created",600)
        feed.signal("response.done",1000)
        feed.offer(3,hp(10,true))
        assertFalse(feed.poll(8000,false)!!.speak)
        feed.signal("input_audio_buffer.speech_started",10000)
        feed.offer(4,hp(8,true))
        assertFalse(feed.poll(11000,false)!!.speak)
        feed.signal("input_audio_buffer.speech_stopped",12000)
        assertNull(feed.poll(16000,false))
        feed.offer(5,hp(6,true))
        assertFalse(feed.poll(17000,true)!!.speak)
        feed.offer(6,hp(4,true))
        assertTrue(feed.poll(18500,false)!!.speak)
    }
    @Test fun liveBootstrapsOnceAndOrdinaryUpdatesNeverReachTheFeed() {
        val page = HostAgentContext(frame.config, "me", { "me" }, { 0L })
        page.setForeground(true)
        val feed = LiveFeed(JSONObject("""{"state":{"hp":10}}"""), role, page.freeze().config)
        val start = feed.config().getString("instructions")
        assertEquals(1, start.split("开三把锁").size - 1)
        assertEquals(1, start.split("先问证据🚀").size - 1)
        feed.signal("session.updated", 0)
        page.replace(JSONObject().put("hp", 3))
        assertNull(feed.poll(10000, false))
        feed.offer(1, JSONObject("""{"state":{"hp":2}}"""))
        assertFalse(feed.poll(11000, false)!!.text.contains("开三把锁"))
    }
}
