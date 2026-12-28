package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VideoTracksTest {
    private val raw="""{"duration":130000,"chunks":[{"offset":0,"dialogue":[[300,800,"hello"]],"narration":[[1700,2100,"a"]]},
        {"offset":65000,"dialogue":[],"narration":[[2300,4100,"b"]]}]}"""
    @Test fun badFrameDoesNotDiscardOtherValidCues() {
        val service = VideoService(null,null, emptyList(),0,5000,{}, {})
        service.state=4
        service.anchors.addAll(listOf(0,2500))
        service.scenes=VideoScenes()
        service.scenes.cuts.addAll(listOf(0,2100))
        service.lines=org.json.JSONArray()
        val result=service.finishTurn(JSONObject().put("text","""{"summary":"ok","cues":[[2,"b"],[77,"wrong"],["F1","a"],[2,"duplicate"]]}"""))
        val rows=result.getJSONArray("narration")
        assertEquals(2,rows.length())
        assertEquals("a",rows.getJSONArray(0).getString(2))
        assertEquals(2100,rows.getJSONArray(0).getInt(1))
        assertEquals("b",rows.getJSONArray(1).getString(2))
        assertThrows(java.io.IOException::class.java) {
            service.finishTurn(JSONObject().put("text","""{"summary":"bad","cues":[[3,"wrong"]]}"""))
        }
    }

    @Test fun nativeTimelineIsScopedAndNeverIncludesFramesOrDialogue() {
        val service = VideoService(null,null, emptyList(),0,5000,{}, {})
        assertThrows(java.io.IOException::class.java) { service.timeline() }
        service.state = 4
        service.anchors.addAll(listOf(0,2500))
        service.scenes = VideoScenes()
        service.scenes.cuts.addAll(listOf(0,2100))
        service.lines = org.json.JSONArray("""[[20,180,"local"]]""")
        service.images.put("private")
        val timeline = service.timeline()
        assertEquals(2, timeline.length())
        assertEquals("[0,2500]", timeline.getJSONArray("anchors").toString())
        assertEquals("[0,2100]", timeline.getJSONArray("shots").toString())
        val answer = JSONObject("""{"summary":"ok","narration":[[0,2100,"a"],[2500,5000,"b"]]}""")
        val chunk = service.finishTurn(answer)
        assertEquals(2, chunk.getInt("frames"))
        assertEquals(2, chunk.getInt("shots"))
        assertEquals(service.lines,chunk.getJSONArray("dialogue"))
        val old = service.finishTurn(JSONObject().put("text", """{"summary":"ok","cues":[["F1","a"],[2,"b"]]}"""))
        assertEquals(old.getJSONArray("narration").toString(),chunk.getJSONArray("narration").toString())
        assertThrows(java.io.IOException::class.java) {
            service.finishTurn(JSONObject().put("error","cues").put("text","{}"))
        }
    }

    @Test fun excessProposalsStayWithinBudgetAndKeepEndpoints() {
        val times = org.json.JSONArray((0..12).toList()+listOf(3,-1,99))
        val picks = VideoService.pickTimes(times,13)
        assertEquals(12,picks.size)
        assertEquals(0,picks.first())
        assertEquals(12,picks.last())
        assertThrows(java.io.IOException::class.java) {
            VideoService.pickTimes(org.json.JSONArray("[-2,15]"),13)
        }
    }

    @Test fun closingShotMapsToLastMillisecondOnly() {
        assertEquals(68364, VideoService.sampleTime(68365,68365))
        assertEquals(0, VideoService.sampleTime(0,68365))
        assertThrows(java.io.IOException::class.java) { VideoService.sampleTime(68366,68365) }
        assertThrows(java.io.IOException::class.java) { VideoService.sampleTime(-1,68365) }
    }

    @Test fun longSpeechSplitsAtQuietAudioWithoutDrift() {
        val samples = FloatArray(16_000 * 33) { 0.5f }
        samples.fill(0f, 48000-640, 48000+640)
        assertEquals(48000, VideoAsr.sliceEnd(samples, 0))
        var at = 0
        while (at < samples.size) {
            val end = VideoAsr.sliceEnd(samples, at)
            assertTrue(end-at in 16000..80000)
            at = end
        }
        assertEquals(samples.size, at)
    }

    @Test fun restoreAndSeek() {
        val source=VideoTracks(130000,JSONObject(raw))
        val plan=WatchPlan(130000).apply { applyVideo(source) }
        assertTrue(plan.save().contains("00:01:07,300 --> 00:01:09,100"))
        val saved=WatchPlan(130000).apply { restore(plan.save()) }
        val track=saved.track()!!
        assertNull(track.advance(0))
        assertEquals("a",track.advance(1710)?.text)
        assertNull(track.advance(66000))
        assertEquals("b",track.advance(67301)?.text)
        assertNull(track.advance(67301))
        assertEquals("hello",source.evidence(900).getJSONArray("dialogue").getJSONArray(0).getString(2))
        assertEquals(0,source.evidence(900).getJSONArray("narration").length())
        assertEquals(0,source.evidence(67000).getJSONArray("narration").length())
        assertEquals("[67300,69100,\"b\"]",source.evidence(67300).getJSONArray("narration").getJSONArray(0).toString())
        assertNull(WatchPlan(120000).apply { restore(plan.save()) }.track())
        saved.applyVideo(null)
        assertNull(saved.track())
    }
    @Test fun rejectInvalid() {
        for(invalid in listOf("-1500","130000","-3000")) {
            assertTrue(runCatching { VideoTracks(130000,JSONObject(raw.replace("65000",invalid))) }.isFailure)
        }
    }
}
