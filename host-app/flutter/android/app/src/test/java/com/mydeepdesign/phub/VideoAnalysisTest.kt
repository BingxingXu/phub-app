package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VideoAnalysisTest {
    @get:Rule val temp = TemporaryFolder()
    private val code = File("src/main/assets/video-hooks/brightness.js").readText()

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

    @Test fun tracksPreserveTimeIndexedLabels() {
        val file = temp.newFile()
        file.writeText("""{"name":"亮度","values":[0.1,0.9],"labels":{"0":"暗场"}}""")
        val track = VideoTrack.load(file)
        assertEquals("暗场",track.labels[0])
        assertArrayEquals(floatArrayOf(0.1f,0.9f),track.values,0f)
    }
}
