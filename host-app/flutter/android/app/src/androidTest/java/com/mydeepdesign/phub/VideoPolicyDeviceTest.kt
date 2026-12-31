package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

// These policies now call the actual bundled Rust library over JNI.
class VideoPolicyDeviceTest {
    private val code get() = InstrumentationRegistry.getInstrumentation().targetContext.assets
        .open("video-hooks/brightness.js").bufferedReader().use { it.readText() }

    @Test fun noNewTurnWhenOnlyTheLastSecondsRemain() {
        val video = VideoTracks(130000, JSONObject("""{"duration":130000,"chunks":[{"offset":0,"dialogue":[],"narration":[[0,600,"字幕"]]}]}"""))
        assertTrue(video.clock(126999).getBoolean("due"))
        assertFalse(video.clock(127000).getBoolean("due"))
        assertFalse(video.clock(130000).getBoolean("due"))
        assertTrue(video.clock(1000, 2000, 30000).getBoolean("reset"))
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
        assertTrue(org.json.JSONObject(journal.encode()).getBoolean("reuseAudio"))
        assertEquals(true,journal.snapshot()["reuseAudio"])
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
}
