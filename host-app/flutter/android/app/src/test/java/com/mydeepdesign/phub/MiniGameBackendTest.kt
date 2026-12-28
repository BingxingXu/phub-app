package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class MiniGameBackendTest {
    private val a = parseMiniGame(gameFixture("development"))!!
    private val b = parseMiniGame(gameFixture("release"))!!
    private val c = parseMiniGame(gameFixture("release").apply {
        getJSONObject("miniGame").put("engine", "phaser").put("engineVersion", "3.90.0")
            .put("deviceOrientation", "landscape").put("webOnly", true)
    })!!

    private class Backend(override val id: String, val protocol: Int, val capabilities: Set<String>) : MiniGameBackend {
        override fun supports(spec: MiniGameSpec) = protocol == spec.protocol && capabilities.containsAll(spec.requires)
        override fun mount(session: MiniGameSession) = error("selection must not execute the game")
        override fun onShow() {}
        override fun onHide() {}
        override fun resize(width: Int, height: Int, pixelRatio: Float) {}
        override fun close() {}
    }

    private val marked = c.copy(webOnly = false, requires = c.requires + PHASER_NATIVE)
    private val web = Backend("webview", 1, marked.requires)
    private val native = Backend("native", 1, marked.requires)

    @Test fun existingPackagesRemainWebEvenWithNativeAvailable() {
        for (spec in listOf(a, b, c)) {
            assertSame(web, selectBackend(spec, listOf(web), true))
            assertSame(web, selectBackend(spec, listOf(native, web), false))
            assertSame(web, selectBackend(spec, listOf(native, web), true))
        }
    }

    @Test fun nativePhaserNeverFallsBackEvenWhenWebAdvertisesAllCapabilities() {
        assertSame(native, selectBackend(marked, listOf(web, native), true))
        assertTrue(runCatching { selectBackend(marked, listOf(web, native), false) }.isFailure)
        for (backends in listOf(listOf(web), listOf(web, Backend("native", 2, marked.requires)),
            listOf(web, Backend("native", 1, marked.requires - "image")))) {
            assertTrue(runCatching { selectBackend(marked, backends, true) }.isFailure)
        }
        for (bad in listOf(c.copy(webOnly = false), marked.copy(webOnly = true), marked.copy(engine = "none"))) {
            assertTrue(runCatching { selectBackend(bad, listOf(web, native), true) }.isFailure)
        }
    }

    @Test fun nativeFailuresNeverConstructTheWebBackend() {
        var webCreates = 0
        var nativeCreates = 0
        fun choose(verified: Boolean, factory: () -> MiniGameBackend) = createGameBackend(marked, verified,
            native = { nativeCreates++; factory() }, web = { webCreates++; web })
        assertTrue(runCatching { choose(false) { native } }.isFailure)
        assertEquals(0, nativeCreates)
        assertTrue(runCatching { choose(true) { error("native library missing") } }.isFailure)
        assertTrue(runCatching { choose(true) { Backend("native", 2, marked.requires) } }.isFailure)
        assertSame(native, choose(true) { native })
        assertEquals(3, nativeCreates)
        assertEquals(0, webCreates)
        assertSame(web, createGameBackend(c, true, { error("unexpected native backend") }, { web }))
    }

    @Test fun noFallbackToLynxOrAnUnverifiedRuntime() {
        for (available in listOf(emptyList(), listOf(native), listOf(Backend("webview", 2, b.requires)))) {
            val failure = runCatching { selectBackend(b, available, false) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException && failure.message!!.contains("WebView"))
        }
    }
}
