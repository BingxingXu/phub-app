package com.mydeepdesign.phub

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class PhaserViewportTest {
    @Test fun responsiveViewportMapsTheEntireStageInBothOrientations() {
        val canvas = PhaserCanvas.parse("""{"responsive":true,"height":1080,"width":1080}""")
        assertTrue(canvas.responsive)
        assertFalse(PhaserCanvas.LEGACY.responsive)
        for ((w,h) in listOf(390 to 844, 844 to 390, 1980 to 2690, 2800 to 1870)) {
            val view = PhaserViewport(0,0,w,h,canvas.width,canvas.height,true)
            val p = requireNotNull(view.map(w*.25f,h*.75f))
            assertEquals(270f, p.x, .001f)
            assertEquals(810f, p.y, .001f)
            assertEquals(GamePoint(1080f,0f), view.drag(w*2f,-1f))
        }
        for (extra in listOf("false", "1", "true,","true,\"responsive\":true")) {
            assertTrue(runCatching { PhaserCanvas.parse("""{"width":1080,"height":1080,"responsive":$extra}""") }.isFailure)
        }
    }

    @Test fun companionUsesActualLetterboxOnlyWhenItCanRemainTouchable() {
        val pad = phaserCompanionMargins(2800, 1872, 1080, 540, 160)
        assertEquals(0f, pad.x, 0f)
        assertEquals(235f / 1872, pad.y, .00001f)
        val wide = phaserCompanionMargins(2600, 1000, 1080, 540, 160)
        assertEquals(299f / 2600, wide.x, .00001f)
        assertEquals(0f, wide.y, 0f)
        for (height in listOf(0, 1100, 1150)) {
            assertEquals(GamePoint(0f,0f), phaserCompanionMargins(2200, height, 1080, 540, 160))
        }
    }

    @Test fun fitAndInverseUseSharedPhysicalPixelVectors() {
        val vectors = JSONArray(requireNotNull(javaClass.getResourceAsStream("/viewport.json")).bufferedReader().use { it.readText() })
        assertTrue(vectors.length() > 0)
        for (i in 0 until vectors.length()) {
            val vector = vectors.getJSONObject(i)
            val rect = vector.getJSONArray("rect")
            val canvas = vector.getJSONArray("canvas")
            val viewport = PhaserViewport(rect.getInt(0), rect.getInt(1), rect.getInt(2), rect.getInt(3),
                canvas.getInt(0), canvas.getInt(1))
            val fit = vector.getJSONArray("fit")
            assertEquals(fit.getDouble(0), viewport.ox.toDouble(), .001)
            assertEquals(fit.getDouble(1), viewport.oy.toDouble(), .001)
            assertEquals(fit.getDouble(2), viewport.scale.toDouble(), .001)
            val input = vector.getJSONArray("input")
            val point = viewport.map(input.getDouble(0).toFloat(), input.getDouble(1).toFloat())
            if (vector.isNull("mapped")) assertNull(point)
            else {
                val mapped = vector.getJSONArray("mapped")
                assertEquals(mapped.getDouble(0), point!!.x.toDouble(), .001)
                assertEquals(mapped.getDouble(1), point.y.toDouble(), .001)
            }
        }
    }

    @Test fun dragClampsButPressRejectsOutsideContent() {
        val fit = PhaserViewport(10, 80, 400, 200, 200, 100)
        assertNull(fit.map(10f, 79f))
        assertNull(fit.map(410f, 80f))
        assertNull(fit.map(Float.NaN, 80f))
        assertNull(PhaserViewport(0, 0, 0, 0, 200, 100).map(0f, 0f))
        assertEquals(GamePoint(0f, 100f), fit.drag(-40f, 900f))
    }

    @Test fun packageCanvasControlsInputAndCompanionSpace() {
        val size = PhaserCanvas.parse("""{"width":960,"height":640}""")
        val view = PhaserViewport(0,0,2400,1200,size.width,size.height)
        assertEquals(GamePoint(480f,320f), view.map(1200f,600f))
        assertNull(view.map(299f,600f))
        assertEquals(GamePoint(960f,640f), view.drag(2500f,1250f))
        val dock = phaserCompanionMargins(2400,1200,size.width,size.height,150)
        assertEquals(299f/2400,dock.x,.0001f)
        assertEquals(0f,dock.y,0f)
    }

    @Test fun readyNeedsSignalAndCurrentPresentedSurfaceExactlyOnce() {
        val state = PhaserPresentation()
        state.visibility(true)
        val old = state.epoch
        assertFalse(state.presented(old))
        state.visibility(false)
        state.signalReady()
        state.signalReady()
        assertFalse(state.presented(old))
        state.visibility(true)
        assertFalse(state.presented(old))
        assertTrue(state.presented(state.epoch))
        assertFalse(state.presented(state.epoch))
        state.visibility(false)
        state.visibility(true)
        assertFalse(state.presented(state.epoch))
    }
}
