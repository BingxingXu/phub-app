package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VideoAnalysisTest {
    @get:Rule val temp = TemporaryFolder()
    private val code = File("src/main/assets/video-hooks/brightness.js").readText()

    @Test fun selectedDigestsBindDisplayedScriptsUntilExecution() {
        val builtin = VideoHook(code)
        val script = File("src/main/assets/video-hooks/dark-scene.js").readText()
        val initial = VideoHook(script)
        val changed = VideoHook(script + "\n")
        val args = mapOf("selected" to listOf(VideoTimeline.LIGHT,initial.id),
            "selectedDigests" to mapOf(initial.id to initial.digest))
        val catalog = VideoTimeline.catalog(listOf(builtin,initial),builtin.digest,true)
        val next = VideoTimeline.catalog(listOf(builtin,changed),builtin.digest,true)
        val request = VideoTimeline.request(args,catalog)
        assertTrue(request.restart)
        assertFalse(request.prepare)
        assertEquals(VideoPlan(false,setOf(builtin.digest,initial.digest)),request.plan)
        assertEquals(request,VideoTimeline.request(args - "selectedDigests",catalog))
        assertThrows(IllegalArgumentException::class.java) { VideoTimeline.request(args,next) }
        for (pins in listOf(null,1,emptyMap<String,String>(),mapOf(initial.id to 1),
                mapOf(initial.id to initial.digest,VideoTimeline.LIGHT to builtin.digest),
                mapOf("unused" to initial.digest))) {
            assertThrows(IllegalArgumentException::class.java) {
                VideoTimeline.request(args + ("selectedDigests" to pins),catalog)
            }
        }
    }

    @Test fun audioReuseNeedsAnExplicitDependencyAndSurvivesOnlyWhileNeeded() {
        val light = VideoHook(code)
        val audio = VideoHook(code.replace("video.frames.read","video.audio.read")
            .replace("frames.analyze","audio.ready").replace("example.brightness","demo.voice"))
        val hooks = listOf(light,audio)
        val catalog = VideoTimeline.catalog(hooks,light.digest,true)
        val args = mapOf("selected" to listOf(audio.id,VideoTimeline.LIGHT),"reuseAudio" to true,
            "selectedDigests" to mapOf(audio.id to audio.digest))
        val plan = VideoTimeline.request(args,catalog).plan.resolve(hooks)
        assertTrue(plan.reuseAudio)
        assertFalse(plan.sound)
        val journal = AnalysisResume("a".repeat(64),plan)
        assertEquals(journal,AnalysisResume.parse(journal.encode(),journal.stamp))
        assertEquals(true,journal.snapshot()["reuseAudio"])
        assertTrue(journal.completed(light.digest,hooks)!!.plan.reuseAudio)
        assertFalse(journal.completed(audio.digest,hooks)!!.plan.reuseAudio)
        assertFalse(journal.matches(VideoPlan(true,plan.plugins)))
        assertThrows(IllegalArgumentException::class.java) { VideoTimeline.request(args - "reuseAudio",catalog) }
        for (flag in listOf(false,1,null,"true")) assertThrows(IllegalArgumentException::class.java) {
            VideoTimeline.request(args + ("reuseAudio" to flag),catalog)
        }
        val explicit = args + ("selected" to listOf(VideoTimeline.AUDIO,audio.id))
        assertThrows(IllegalArgumentException::class.java) { VideoTimeline.request(explicit,catalog) }
        assertTrue(VideoTimeline.request(explicit - "reuseAudio",catalog).plan.sound)
        assertThrows(IllegalArgumentException::class.java) {
            VideoTimeline.request(mapOf("selected" to listOf(VideoTimeline.LIGHT),"reuseAudio" to true),catalog)
        }
        assertThrows(IllegalArgumentException::class.java) {
            plan.copy(plugins=setOf(light.digest)).resolve(hooks)
        }
    }

    @Test fun verifyMediaBoundAudioWithoutReplayingOrExportingCurves() {
        val dir = temp.newFolder("reuse")
        val output = dir.resolve("analysis").apply { mkdir() }
        val media = dir.resolve("video.mp4").apply { writeText("media") }
        val stamp = dir.resolve("media.sha256").apply { writeText("a".repeat(64)) }
        val duration = 4000L
        fun publish() {
            val stage = output.resolve("stage").apply { mkdirs() }
            for (id in VideoTimeline.audio) stage.resolve("$id.track").writeText(
                VideoTrack(id,FloatArray(8) { it/8f }).encode())
            stage.resolve("events.jsonl").writeText("[]")
            AudioOutputs.bind(media,stage,duration)
            AudioOutputs.commit(output,stage)
        }
        publish()
        assertTrue(AudioOutputs.reusable(dir))
        assertEquals(3,AudioOutputs.inputs(dir,duration).size)
        assertTrue(runCatching { AudioOutputs.inputs(dir,duration+1) }.isFailure)
        val voice = output.resolve("voice.track")
        val original = voice.lastModified()
        voice.writeText(voice.readText().replace("0.125","0.625"))
        assertTrue(voice.setLastModified(original))
        assertTrue(runCatching { AudioOutputs.inputs(dir,duration) }.isFailure)
        voice.delete()
        assertFalse(AudioOutputs.reusable(dir))
        publish()
        stamp.writeText("b".repeat(64))
        assertFalse(AudioOutputs.reusable(dir))
        stamp.writeText("a".repeat(64))
        assertTrue(AudioOutputs.reusable(dir))
        media.appendText("replaced")
        assertFalse(AudioOutputs.reusable(dir))
        publish()
        val silent = output.resolve("silent-stage").apply { mkdir(); resolve("silent").writeText("1") }
        AudioOutputs.commit(output,silent)
        assertFalse(AudioOutputs.reusable(dir))
        assertFalse(output.resolve(AudioOutputs.BINDING).exists())
    }

    @Test fun continuationIsOnlyLocalAndRequiresABoolean() {
        val builtin = VideoHook(code)
        val catalog = VideoTimeline.catalog(listOf(builtin),builtin.digest,true)
        val args = mapOf("selected" to listOf(VideoTimeline.LIGHT),
            "restart" to false, "selectedDigests" to emptyMap<String,String>())
        assertFalse(VideoTimeline.request(args,catalog).restart)
        for (extra in listOf("selected" to listOf(VideoTimeline.AI),"destination" to "cloud",
                "asrDir" to "old","restart" to 0,"restart" to "false","restart" to null)) {
            assertThrows(IllegalArgumentException::class.java) { VideoTimeline.request(args + extra,catalog) }
        }
    }

    @Test fun localResumeNeverRestoresCloudOrCompletedStages() {
        val frame = VideoHook(code)
        val audio = VideoHook(code.replace("video.frames.read","video.audio.read")
            .replace("frames.analyze","audio.ready").replace("example.brightness","demo.voice"))
        val plan = VideoPlan(true,setOf(frame.digest,audio.digest))
        val pending = AnalysisResume("a".repeat(64),plan)
        val scored = pending.completed(VideoTimeline.AUDIO, listOf(frame,audio))!!
        assertTrue(scored.audioReady)
        assertTrue(scored.plan.sound)
        val framesOnly = scored.completed(audio.digest,listOf(frame,audio))!!
        assertEquals(VideoPlan(false,setOf(frame.digest)),framesOnly.plan)
        assertEquals(mapOf("plugins" to listOf(frame.digest),"sound" to false),framesOnly.snapshot())
        assertNull(framesOnly.completed(frame.digest,listOf(frame,audio)))
        assertNull(AnalysisResume.parse(pending.encode().replace(frame.digest,VideoTimeline.AI),pending.stamp))
    }

    @Test fun resumeRejectsChangedMediaAndChangedScriptsAndTruncatedState() {
        val hook = VideoHook(code)
        val plan = VideoPlan(false,setOf(hook.digest))
        val stamp = "a".repeat(64)
        val resume = AnalysisResume(stamp,plan)
        assertEquals(resume,AnalysisResume.parse(resume.encode(),stamp))
        assertNull(AnalysisResume.parse(resume.encode(),"b".repeat(64)))
        assertNull(AnalysisResume.parse(resume.encode().dropLast(1),stamp))
        assertNull(AnalysisResume.parse(resume.encode().replace(hook.digest,"../file"),stamp))
        assertFalse(resume.matches(VideoPlan(false,setOf(VideoHook(code+" ").digest))))
        assertFalse(resume.matches(plan.copy(sound=true)))
    }

    @Test fun v2DoesNotCoerceHeaderNumbersOrAcceptAmbiguousProducerAliases() {
        val v2 = File("src/main/assets/video-hooks/dark-scene.js").readText()
        val hook = VideoHook(v2)
        val catalog = VideoTimeline.catalog(listOf(hook),null,true)
        assertTrue(runCatching { VideoTimeline.plan(listOf(hook.id,hook.digest),catalog) }.isFailure)
        for (invalid in listOf(v2.removePrefix("// "),v2.replace("\"apiVersion\":2","\"apiVersion\":2.4"),
            v2.replace("\"intervalMs\":${hook.interval}","\"intervalMs\":\"${hook.interval}\""),
            v2.replace("\"name\":\"${hook.name}\"","\"name\":13"))) {
            assertNotEquals(invalid,v2)
            assertTrue(runCatching { VideoHook(invalid) }.isFailure)
        }
    }

    @Test fun plansPreserveLegacySoundAndAllowBrightnessAlone() {
        val task = org.json.JSONObject().put("keep",false)
        assertEquals(VideoPlan(true),VideoPlan.read(task))
        val brightness = VideoHook(code)
        val plan = VideoPlan(false,setOf(brightness.digest))
        plan.write(task)
        assertEquals(plan,VideoPlan.read(task).resolve(listOf(brightness)))
        assertTrue(runCatching { plan.resolve(emptyList()) }.isFailure)
    }

    @Test fun audioHooksRequireBuiltInCurves() {
        val audio = VideoHook(code.replace("video.frames.read","video.audio.read")
            .replace("frames.analyze","audio.ready"))
        assertTrue(VideoPlan(false,setOf(audio.digest)).resolve(listOf(audio)).sound)
    }

    @Test fun hookGrantsAreExplicitAndBoundToCode() {
        val sample = VideoHook(code)
        assertTrue(sample.frames)
        assertFalse(sample.audio)
        assertNotEquals(sample.digest,VideoHook(code+"\n").digest)
        for ((before,after) in listOf("video.frames.read" to "network.request",
            "frames.analyze" to "audio.ready","10000" to "0","example.brightness" to "../other")) {
            assertTrue(after, runCatching { VideoHook(code.replace(before,after)) }.isFailure)
        }
    }

    @Test fun catalogIncludesThreeBuiltinsAndScopedV2() {
        val script = """// {"apiVersion":2,"id":"demo","name":"Note","version":"1","hook":"tracks.analyze","intervalMs":2000,"permissions":["video.tracks.read"],"inputs":["dialogue"],"output":{"id":"marker","kind":"event","name":"Note"}}"""
        val other = VideoHook(script)
        val builtin = VideoHook(code)
        assertEquals(3,VideoTimeline.catalog(listOf(builtin,other),builtin.digest,true).count { it["bundled"] == true })
        assertEquals("event",other.kind)
        for (bad in listOf(script.replace("video.tracks.read","video.audio.read"),
            script.replace("dialogue","private"), script.replace("event","bogus"),script.replace("marker","../path")))
            assertTrue(runCatching { VideoHook(bad) }.isFailure)
    }

    @Test fun registrySeparatesStableProducersFromDigestAndNeverInfersCloudConsent() {
        val script = """// {"apiVersion":2,"id":"demo","name":"Note","version":"1","hook":"tracks.analyze","intervalMs":2000,"permissions":["video.tracks.read"],"inputs":["dialogue"],"output":{"id":"marker","kind":"event","name":"Note"}}"""
        val imported = VideoHook(script)
        val builtin = VideoHook(code)
        val catalog = VideoTimeline.catalog(listOf(builtin, imported),builtin.digest,true)
        assertEquals(listOf(VideoTimeline.AI, VideoTimeline.AUDIO, VideoTimeline.LIGHT, "demo"),catalog.map { it["id"] })
        assertEquals(listOf(VideoTimeline.AI),catalog.last()["requires"])
        assertEquals(false to VideoPlan(false,setOf(imported.digest)),VideoTimeline.plan(listOf("demo"),catalog))
        assertEquals(true to VideoPlan(true,setOf(builtin.digest)),
            VideoTimeline.plan(listOf(VideoTimeline.LIGHT,VideoTimeline.AI,VideoTimeline.AUDIO),catalog))
        assertThrows(IllegalArgumentException::class.java) { VideoHook(script.replace("demo","builtin.audio")) }
        assertTrue(runCatching { VideoTimeline.plan(listOf("unknown"),catalog) }.isFailure)
        assertTrue(runCatching { VideoTimeline.plan(listOf(VideoTimeline.AI),VideoTimeline.catalog(emptyList(),null,false)) }.isFailure)
    }

    @Test fun acceptsFlutterTempOnlyUnderPrivateCacheRoots() {
        val cache = temp.newFolder("cache")
        val code = temp.newFolder("code_cache")
        for (root in listOf(cache,code)) {
            val mailbox = root.resolve("phub-asr-AMNXUD").apply { mkdir() }
            assertTrue(validVideoMailbox(mailbox,cache,code))
            assertFalse(validVideoMailbox(mailbox.resolve("phub-asr-ABCDEF").apply { mkdir() },cache,code))
            assertFalse(validVideoMailbox(root.resolve("ordinary").apply { mkdir() },cache,code))
        }
        assertFalse(validVideoMailbox(temp.newFolder("phub-asr-ABCDEF"),cache,code))
    }

    @Test fun thumbnailAndMultibyteRowsRespectTheBridgeByteLimit() {
        val rows = org.json.JSONArray()
        repeat(16) { rows.put(org.json.JSONObject().put("text","字".repeat(320))) }
        val params = org.json.JSONObject().put("frame","0".repeat(96*96*6)).put("tracks",rows)
        val input = VideoHook(code).boundedInput(params)
        assertTrue(input.toByteArray().size in 64000..65536)
        assertTrue(org.json.JSONObject(input).getJSONArray("tracks").length() in 1..15)
    }

    @Test fun samplingCoversShortAndLongFilms() {
        val hook = VideoHook(code)
        assertEquals(1,hook.sampleCount(1))
        assertEquals(1,hook.sampleCount(10000))
        assertEquals(2,hook.sampleCount(10001))
        assertEquals(10000,VideoHook(code.replace("10000","1000")).sampleCount(86400000))
        assertTrue(runCatching { hook.sampleCount(0) }.isFailure)
    }

    @Test fun interruptedFrameIsRecomputedAndMismatchedTailIsDropped() {
        val path = temp.newFile()
        val scores = FloatArray(7) { it/10f }
        AudioScoreCache(path).use { cache ->
            for (t in listOf(0L,500L,1000L)) cache.getOrCompute(t) { scores }
        }
        java.io.RandomAccessFile(path,"rw").use { it.setLength(it.length()-1) }
        AudioScoreCache(path).use { cache ->
            for (t in listOf(0L,500L)) assertArrayEquals(scores,cache.getOrCompute(t) { error("recomputed") },0f)
            assertArrayEquals(scores,cache.getOrCompute(1000L) { scores },0f)
        }
        AudioScoreCache(path).use { cache -> cache.getOrCompute(10L) { scores } }
        assertEquals(36L,path.length())
    }

    @Test fun audioPublicationRollsBackEveryFileAndPreservesOtherProducers() {
        val folder = temp.newFolder("audio")
        val unrelated = folder.resolve("brightness.track").apply { writeText("keep") }
        val names = listOf("voice.track","activity.track","whisper.track","events.jsonl")
        fun fill(dir: File, value: String) = names.forEach { dir.resolve(it).writeText(value) }
        fill(folder,"previous")
        val ready = folder.resolve("stage").apply { mkdir() }
        fill(ready,"replacement")
        var calls = 0
        assertThrows(InterruptedException::class.java) {
            AudioOutputs.commit(folder,ready) {
                if (++calls == 3) throw InterruptedException()
            }
        }
        assertTrue(names.all { folder.resolve(it).readText() == "previous" })
        val silent = folder.resolve("zero").apply { mkdir(); resolve("silent").writeText("1") }
        AudioOutputs.commit(folder,silent)
        assertTrue(folder.resolve("silent").isFile)
        assertTrue(names.none { folder.resolve(it).exists() })
        fill(ready,"current")
        AudioOutputs.commit(folder,ready)
        assertFalse(folder.resolve("silent").exists())
        assertTrue(names.all { folder.resolve(it).readText() == "current" })
        assertEquals("keep",unrelated.readText())
    }

    @Test fun unfinishedAudioPublicationRecoveredAfterProcessExit() {
        val folder = temp.newFolder("analysis")
        val rollback = folder.resolve(".audio-rollback").apply { mkdir() }
        rollback.resolve("silent").writeText("1")
        rollback.resolve("restore").writeText("silent")
        folder.resolve("activity.track").writeText("partial")
        assertTrue(AudioOutputs.read(folder) { folder.resolve("silent").isFile })
        assertFalse(folder.resolve("activity.track").exists())
        assertFalse(rollback.exists())
        val stage = folder.resolve("partial").apply { mkdir(); resolve("activity.track").writeText("bad") }
        assertThrows(IllegalArgumentException::class.java) { AudioOutputs.commit(folder,stage) }
        assertTrue(folder.resolve("silent").isFile)
    }

    @Test fun timelineCachesOnlyCurrentVideoAndInvalidatesOnPublicationAndRemoval() {
        val reader = VideoTimeline.Reader()
        val dir = temp.newFolder("video")
        val out = dir.resolve("analysis").apply { mkdir() }
        val file = out.resolve("activity.track")
        val raw = """{"duration":24000,"video":{"duration":24000,"chunks":[{"offset":0,"dialogue":[],"narration":[[10,800,"ok"]]}]}}"""
        dir.resolve("prep.json").writeText(raw)
        fun publish(value: Float) = file.writeText(VideoTrack("A",floatArrayOf(value,1f),id="activity").encode())
        fun preview(revision: Long, aliases: Map<String,String> = emptyMap()): Double {
            val args = mapOf("producer" to VideoTimeline.AUDIO,"trackId" to "activity","startMs" to 0L,"endMs" to 19000L,"limit" to 1)
            val rows = reader.inspect(dir,revision,aliases,args).getValue("entries") as List<*>
            return (rows.single() as Map<*,*>)["value"] as Double
        }
        publish(.25f)
        assertEquals(.25,preview(0),0.0)
        assertEquals(4,(reader.inspect(dir,0,emptyMap(),null)["tracks"] as List<*>).size)
        val old = file.lastModified()
        publish(.75f)
        file.setLastModified(old)
        assertEquals(.75,preview(1),0.0)
        assertTrue(file.delete())
        assertTrue(runCatching { preview(1) }.isFailure)
        assertEquals(3,(reader.inspect(dir,1,emptyMap(),null)["tracks"] as List<*>).size)
        val other = temp.newFolder("other")
        other.resolve("prep.json").writeText(raw.replace("ok","other"))
        assertEquals("other",reader.video(other,1)!!.narration.single().text)
        assertEquals("ok",reader.video(dir,1)!!.narration.single().text)
        assertTrue(dir.resolve("prep.json").delete())
        assertNull(reader.video(dir,1))
    }

    @Test fun v2DoesNotSilentlyChangeScriptIntervalOrAcceptOldCheckpoints() {
        val script = """// {"apiVersion":2,"id":"demo","name":"Note","version":"1","hook":"tracks.analyze","intervalMs":1000,"permissions":["video.tracks.read"],"inputs":["dialogue"],"output":{"id":"marker","kind":"event","name":"Note"}}"""
        assertThrows(IllegalArgumentException::class.java) { VideoHook(script).sampleCount(10000001) }
        assertEquals(10000,VideoHook(script).sampleCount(10000000))
        val folder = temp.newFolder("stamp")
        val file = folder.resolve("video.mp4").apply { writeText("stream") }
        val stamp = folder.resolve("media.sha256").apply { writeText("a".repeat(64)) }
        val hook = VideoHook(code)
        val partial = folder.resolve("progress.partial")
        val rows = VideoTrack("light",FloatArray(16))
        val key = hook.checkpointKey(file,240000)!!
        partial.writeText(rows.encode())
        assertNull(hook.resume(partial,key,24))
        partial.writeText(hook.progressTrack(key,rows.values,emptyMap()).encode())
        assertEquals(16,hook.resume(partial,key,24)!!.values.size)
        assertNull(hook.resume(partial,hook.checkpointKey(file,230000),23))
        val prep = folder.resolve("prep.json").apply { writeText("A") }
        val imported = VideoHook(script)
        val before = imported.checkpointKey(file,240000)
        prep.writeText("B")
        assertNotEquals(before,imported.checkpointKey(file,240000))
        assertEquals(key,hook.checkpointKey(file,240000))
        stamp.writeText("b".repeat(64))
        assertNull(hook.resume(partial,hook.checkpointKey(file,240000),24))
        partial.writeText("{")
        assertNull(hook.resume(partial,key,24))
    }

    @Test fun bulletClockFollowsDisplayFramesDespiteCoarseMediaTicks() {
        val clock = BulletClock()
        val positions = (0..120).map { i ->
            val frame = i*16L
            clock.time(frame,frame/100*100,1f)
        }
        assertTrue(positions.zipWithNext().all { (a,b) -> b-a in 13.0..19.0 })
        assertEquals(2000.0,clock.time(2040,2000,0f),0.0)
        assertEquals(2000.0,clock.time(3060,2000,0f),0.0)
        assertEquals(30.0,clock.time(3080,30,2f),0.0)
        assertEquals(62.0,clock.time(3096,30,2f),0.0)
        assertEquals(6090.0,clock.time(3112,6090,2f),0.0)
        clock.reset()
        assertEquals(6060.0,clock.time(3128,6060,2f),0.0)
    }

    @Test fun bulletWindowRejectsOversizedUnorderedAndUntrustedInput() {
        val row = """{"atMs":42,"text":"字"}"""
        assertEquals(1,BulletCue.parse("[$row,$row]").size)
        for (bad in listOf("not json", "[$row,"+row.replace("42","1")+"]",
            "[$row]".replace("42","42.5"),"[$row]".replace("42","-2"),
            "[$row]".replace("字","x".repeat(101)), "[$row]".replace("字","\\n"),
            List(65) { row }.joinToString(",","[","]"),"[$row]"+" ".repeat(33000))) {
            assertTrue(BulletCue.parse(bad).isEmpty())
        }
    }

    @Test fun tracksPreserveTimeIndexedLabels() {
        val file = temp.newFile()
        file.writeText("""{"name":"亮度","values":[0.1,0.9],"labels":{"0":"暗场"}}""")
        val track = VideoTrack.load(file)
        assertEquals("暗场",track.labels[0])
        assertArrayEquals(floatArrayOf(0.1f,0.9f),track.values,0f)
    }
}
