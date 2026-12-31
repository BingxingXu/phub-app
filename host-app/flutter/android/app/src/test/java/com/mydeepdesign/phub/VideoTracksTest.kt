package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VideoTracksTest {
    @Test fun progressIsBoundToTheExactOwnerJobVideoAndStage() {
        val task = DownloadPrep.Task("v","owner",false,"current-job")
        val arg = mapOf("id" to "v","jobId" to task.job,"preparing" to true)
        task.stage = "声音分析 · 31%"
        val reply = task.progress("owner",arg)
        assertEquals(mapOf("id" to "v","jobId" to task.job,"stage" to task.stage),reply)
        assertNull(task.progress("other",arg))
        for (bad in listOf("id" to "another","jobId" to "old","preparing" to 1,
            "preparing" to false,"preparing" to "true","preparing" to null))
            assertNull(task.progress("owner",arg+bad))
        assertNull(task.progress("owner",arg-"jobId"))
        assertNull(task.progress("owner",arg + ("extra" to 1)))
        task.call.cancel()
        assertNull(task.progress("owner",arg))
    }

    @Test fun previewPaginatesDenseTiesAndSkipsEmptyEvents() {
        val dir = java.nio.file.Files.createTempDirectory("timeline-page").toFile()
        try {
            val folder = dir.resolve("analysis").apply { mkdir() }
            val video = VideoTracks(130000,JSONObject(raw))
            folder.resolve("voice.track").writeText(VideoTrack("voice",FloatArray(260) { it/260f }).encode())
            val marks = mapOf(1 to "one",5 to "two",6 to "  ",89 to "three")
            folder.resolve("extension.track").writeText(VideoTrack("mark",FloatArray(120),marks,
                kind="event",source=VideoTimeline.source("extension")).encode())
            val args = mapOf("producer" to VideoTimeline.AUDIO,"trackId" to "voice","digest" to VideoTimeline.AUDIO,
                "startMs" to 0,"endMs" to 60000,"limit" to 64)
            fun page(vararg changes: Pair<String,Any>) =
                VideoTimeline.inspect(dir,video,mapOf("extension" to "demo"),args + changes)
            fun entries(p: Map<String,Any>) = (p.getValue("entries") as List<*>).map { it as Map<*,*> }
            val first = page()
            assertEquals(64,first["nextOffset"])
            val next = page("offset" to first.getValue("nextOffset"))
            assertFalse(next.containsKey("nextOffset"))
            assertEquals(List(115) { it*500L },(entries(first)+entries(next)).map { it["startMs"] })
            fun tied(offset: Int) = page("startMs" to 130000,"endMs" to 130001,"limit" to 2,"offset" to offset)
            assertEquals(listOf(2,4,null),listOf(0,2,4).map { tied(it)["nextOffset"] })
            assertEquals(List(5) { 127500L+it*500L },listOf(0,2,4).flatMap { entries(tied(it)) }.map { it["startMs"] })
            assertTrue(entries(tied(Int.MAX_VALUE)).isEmpty())
            assertFalse(tied(5).containsKey("nextOffset"))
            for (bad in listOf(-1,2147483648L,0.2,1.0,true,"3"))
                assertThrows(IllegalArgumentException::class.java) { page("offset" to bad) }
            for (bad in listOf("",1,"changed"))
                assertThrows(IllegalArgumentException::class.java) { page("digest" to bad) }
            fun sparse(offset: Int) = page("producer" to "demo","trackId" to "mark","digest" to "extension",
                "endMs" to 130001,"limit" to 2,"offset" to offset)
            assertEquals(2,sparse(0)["nextOffset"])
            assertEquals(listOf("three"),entries(sparse(2)).map { it["text"] })
            assertFalse(sparse(2).containsKey("nextOffset"))
        } finally { dir.deleteRecursively() }
    }

    @Test fun previewRequiresIntegerBoundsBeforeNarrowing() {
        val data = VideoTracks(130000, JSONObject(raw))
        val dir = java.nio.file.Files.createTempDirectory("timeline-read").toFile()
        try {
            val args = mapOf("producer" to VideoTimeline.AI, "trackId" to "dialogue",
                "startMs" to 0, "endMs" to 130001L, "limit" to 64L)
            fun preview(input: Map<String,Any>) = VideoTimeline.inspect(dir, data, emptyMap(), input)
            assertEquals(1,(preview(args)["entries"] as List<*>).size)
            for (invalid in listOf("startMs" to 0.5, "endMs" to 900.25, "limit" to 1.25,
                    "startMs" to Double.NaN, "limit" to 4294967297L)) {
                assertThrows(IllegalArgumentException::class.java) { preview(args + invalid) }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun hookWindowCannotDescribeFutureSceneDurationAndCutsOnlyWholeCharacters() {
        val item = VideoTracks(130000,JSONObject(raw.replace("\"a\"", "\"" + "中".repeat(319) + "🎬\"")))
        val tracks = setOf("scene.description")
        val hook = item.query(tracks, 0, 2000).getJSONObject(0)
        val scene = item.evidence(2000).getJSONArray("narration").getJSONArray(0)
        assertEquals(2000L,scene.getLong(1))
        assertEquals(0,item.evidence(799).getJSONArray("dialogue").length())
        assertEquals(2000L,hook.getLong("endMs"))
        assertEquals("中".repeat(319),hook.getString("text"))
        assertEquals(2100L,item.query(tracks,0,2000,preview=true).getJSONObject(0).getLong("endMs"))
    }
    @Test fun noNewTurnWhenOnlyTheLastSecondsRemain() {
        val video = VideoTracks(130000, JSONObject(raw))
        assertTrue(video.canStartTurn(126999))
        assertFalse(video.canStartTurn(127000))
        assertFalse(video.canStartTurn(130000))
    }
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
        assertEquals("[67300,67300,\"b\"]",source.evidence(67300).getJSONArray("narration").getJSONArray(0).toString())
        assertNull(WatchPlan(120000).apply { restore(plan.save()) }.track())
        saved.applyVideo(null)
        assertNull(saved.track())
    }
    @Test fun timestampsGateEveryKindAndExplicitGrants() {
        val data = JSONObject(raw)
        data.getJSONArray("chunks").getJSONObject(0).put("summary","first part")
        val video = VideoTracks(130000,data)
        assertEquals(0, video.evidence(799).getJSONArray("dialogue").length())
        assertEquals(0, video.evidence(64999).getJSONArray("analysis").length())
        assertEquals("first part", video.evidence(65000).getJSONArray("analysis").getJSONObject(0).getString("text"))
        assertEquals(0, video.query(setOf("dialogue"),800,5000).length())
        assertEquals(1, video.query(setOf("dialogue"),0,800).length())
        val curve = VideoTrack("activity", floatArrayOf(.5f, .9f),source=VideoTimeline.source("demo"))
        val audio = curve.copy(source=VideoTimeline.source(VideoTimeline.AUDIO))
        assertNull(VideoTimeline.recent(audio,10000,6999))
        assertEquals(7000,VideoTimeline.recent(audio,10000,7000)!!.getInt("availableAtMs"))
        assertNull(VideoTimeline.recent(curve,10000,4999))
        assertEquals(.5, VideoTimeline.recent(curve,10000,5000)!!.getDouble("value"),.00001)
        val event = curve.copy(kind="event",labels=mapOf(1 to "last"))
        assertNull(VideoTimeline.recent(event,10000,9999))
        assertEquals("last",VideoTimeline.recent(event,10000,10000)!!.getString("text"))
    }

    @Test fun visualRoundBoundsDenseCutsAndCoversTheEnding() {
        val scenes = VideoScenes()
        for (i in 0..89) {
            scenes.cuts.add(i*1000)
            scenes.samples[i*1000] = byteArrayOf(i.toByte())
        }
        val selected = scenes.select((1..12).map { it*2000 },3000,4500,90000)
        assertTrue(selected.size <= 12)
        assertEquals(true,selected[3000])
        assertEquals(89000,selected.lastKey())
    }

    @Test fun trackQueriesBoundCombinedRowsAndRespectPreviewEdges() {
        val data = JSONObject(raw)
        val rows = org.json.JSONArray()
        for (i in 0..99) rows.put(org.json.JSONArray().put(10*i).put(10*i+5).put("line $i"))
        data.getJSONArray("chunks").getJSONObject(0).put("dialogue",rows)
        val video = VideoTracks(130000,data)
        val dir = java.nio.file.Files.createTempDirectory("timeline-cues").toFile()
        try {
            fun page(offset: Int) = VideoTimeline.inspect(dir,video,emptyMap(),mapOf("producer" to VideoTimeline.AI,
                "trackId" to "dialogue","startMs" to 5,"endMs" to 1000,"limit" to 64,"offset" to offset))
            assertEquals(64,page(0)["nextOffset"])
            val next = page(64)
            val second = next.getValue("entries") as List<*>
            assertEquals(36,second.size)
            assertEquals("line 64",(second.first() as Map<*,*>)["text"])
            assertFalse(next.containsKey("nextOffset"))
        } finally { dir.deleteRecursively() }
        assertEquals(16,video.query(VideoTimeline.speech,0,130000).length())
        val first = video.query(setOf("dialogue"),5,15,64,true)
        assertEquals(1,first.length())
        assertEquals("line 0",first.getJSONObject(0).getString("text"))
        assertEquals(64,video.query(setOf("dialogue"),0,130001,64,true).length())
        assertEquals("line 1",video.query(setOf("dialogue"),5,15).getJSONObject(0).getString("text"))
        assertThrows(IllegalArgumentException::class.java) { video.query(setOf("dialogue"),0,100,65,true) }
        assertThrows(IllegalArgumentException::class.java) { video.query(setOf("private"),0,100) }
    }

    @Test fun rejectInvalid() {
        for(invalid in listOf("-1500","130000","-3000")) {
            assertTrue(runCatching { VideoTracks(130000,JSONObject(raw.replace("65000",invalid))) }.isFailure)
        }
    }
}
