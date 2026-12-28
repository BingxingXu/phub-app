package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HostRuntimeRegistryTest {
    private var serial = 0
    private val registry = HostRuntimeRegistry { "s${++serial}" }.apply { bindAccount("owner", "owner") }
    private val vectors = JSONObject(javaClass.getResource("/sessions.json")!!.readText()).getJSONArray("cases")
    private var launches = 0
    private var focuses = 0
    private var closes = 0

    private fun expect(name: String) {
        val vector = (0 until vectors.length()).map { vectors.getJSONObject(it) }.single { it.getString("name") == name }
        val actual = registry.snapshot()
        val expected = vector.getJSONArray("expected")
        assertEquals(name, expected.length(), actual.size)
        actual.forEachIndexed { index, map ->
            val state = expected.getJSONObject(index)
            assertEquals(name, state.keys().asSequence().toSet(), map.keys)
            for ((key, value) in map) {
                val expectedValue = state.get(key)
                assertEquals("$name.$key", if (expectedValue is Int) expectedValue.toLong() else expectedValue, value)
            }
        }
    }

    @Test fun independentGamesKeepTheirTasksAndBlockPackageChanges() {
        val focused = mutableListOf<String>()
        fun start(game: String, request: String, task: Int) =
            registry.open("entry", request, "app", false, game) { id ->
                assertEquals(id, registry.pendingId("owner", "owner", "app", false, game))
                assertEquals(id, registry.attach("owner", "owner", "app", false, task,
                    { focused.add(game); true }, { true }, game))
                registry.state(id, "ready")
            }
        val first = start("a", "1", 1)
        val second = start("b", "2", 2)
        assertNotEquals(first["sessionId"], second["sessionId"])
        assertEquals(first, start("a", "1", 1))
        assertEquals(true, start("a", "3", 3)["reused"])
        assertEquals(listOf("a"), focused)
        registry.state(first["sessionId"] as String, "closed")
        assertNull(registry.beginDownloadChange("owner", "owner", "app"))
        registry.state(second["sessionId"] as String, "closed")
        assertNotNull(registry.beginDownloadChange("owner", "owner", "app"))
    }

    private fun open(entry: String = "app", request: String = entry, task: Int = 10, preview: Boolean = false): Map<String, Any> {
        val app = if (preview) "app" else entry
        return registry.open(entry, request, app, preview) { id ->
            launches++
            assertEquals(id, registry.attach("owner", "owner", app, preview, task,
                focus = { focuses++; true }, close = { closes++; true }))
            registry.state(id, "ready")
        }
    }

    @Test fun downloadCannotReplaceAnOpeningRunningOrClosingRelease() {
        fun change() = registry.beginDownloadChange("owner", "owner", "app")
        registry.open("app", "open", "app", false) {}
        assertNull(change())
        assertEquals("s1", registry.attach("owner", "owner", "app", false, 10, { true }, { true }))
        registry.state("s1", "ready")
        assertNull(change())
        registry.state("s1", "background")
        assertNull(change())
        assertTrue(registry.close("s1", 1))
        assertNull(change())
        registry.state("s1", "closed")
        val end = checkNotNull(change())
        assertNull(change())
        assertNull(registry.beginDownloadChange("owner", "owner", "other"))
        assertThrows(IllegalStateException::class.java) { open(request = "blocked") }
        assertNull(registry.attach("owner", "owner", "app", false, 12, { true }, { true }))
        open("preview", task = 13, preview = true)
        end()
        val next = checkNotNull(change())
        end()
        assertNull(change())
        next()
        open(request = "after")
    }

    @Test fun downloadLeaseOutlivesAccountSwitchAndBlocksRetry() {
        registry.open("app", "first", "app", false) {}
        registry.fail("s1", "failed")
        val end = checkNotNull(registry.beginDownloadChange("owner", "owner", "app"))
        assertNull(registry.retry("s1"))
        registry.bindAccount("guest", null)
        assertNull(registry.beginDownloadChange("guest", null, "app"))
        end()
        assertNull(registry.beginDownloadChange("owner", "owner", "app"))
        assertNotNull(registry.beginDownloadChange("guest", null, "app"))
    }

    @Test fun duplicateRequestIsAnExactReplayAndAnotherRequestOnlyFocuses() {
        val first = open()
        assertEquals(mapOf("sessionId" to "s1", "generation" to 1L, "reused" to false), first)
        assertEquals(first, open())
        assertEquals(0, focuses)
        assertEquals(first + ("reused" to true), open(request = "again"))
        assertEquals(1, launches)
        assertEquals(1, focuses)
        assertTrue(runCatching { open("different", "app") }.isFailure)
        expect("duplicateRequest")
    }

    @Test fun fullSlotCancellationDoesNotCloseEitherTask() {
        open()
        open("web", task = 11)
        val slots = listOf(MiniSlot(0, "app"), MiniSlot(1, "web"))
        registry.open("third", "request3", "third", false) {
            assertEquals(SlotChoice.Full, chooseMiniSlot(slots, "third"))
            registry.cancel("owner", "owner", "third", false)
        }
        assertEquals(0, closes)
        expect("slotsFullCancelled")
    }

    @Test fun previewAndAccountArePartOfIdentityAndStaleRegistrationsCannotTakeOver() {
        open()
        open("preview", task = 11, preview = true)
        expect("ownerAndPreview")
        registry.bindAccount("next", "next")
        assertTrue(registry.snapshot().isEmpty())
        assertFalse(registry.focus("s1", 1))
        assertFalse(registry.close("s2", 2))
        assertNull(registry.attach("owner", "owner", "app", false, 10, { true }, { true }))
        val next = registry.open("app", "app", "app", false) {}
        assertEquals(3L, next["generation"])
        registry.state("s1", "ready")
        registry.cancel("owner", "owner", "app", false)
        assertTrue(registry.isOpening("s3"))
    }

    @Test fun lateEventsAndStaleCommandsCannotReviveOrCloseReplacement() {
        open()
        assertFalse(registry.close("s1", 2))
        assertTrue(registry.close("s1", 1))
        assertTrue(registry.close("s1", 1))
        assertEquals(1, closes)
        registry.state("s1", "ready")
        registry.state("s1", "closed")
        registry.state("s1", "ready")
        expect("lateAfterTerminal")
        open(request = "new")
        registry.state("s1", "closed")
        assertFalse(registry.focus("s1", 1))
        assertFalse(registry.close("s1", 1))
        assertEquals(1, closes)
        expect("reopenAndStaleSnapshot")
    }

    @Test fun reconnectSeesBothNativeTasksAndOnlyCurrentSubscriberGetsEvents() {
        val events = mutableListOf<Map<String, Any>>()
        val stop = registry.subscribe { events.add(it) }
        open()
        stop()
        open("web", task = 11)
        registry.state("s1", "background")
        assertEquals(listOf(1L, 2L), events.map { it["seq"] })
        expect("reconnect")
        assertTrue(registry.focus("s1", 1))
        assertEquals("background", registry.snapshot().first()["state"])
        registry.state("s1", "ready")
        assertEquals(4L, registry.snapshot().first()["seq"])
    }

    @Test fun startupFailureIsTerminalAndNeverForwardsRawException() {
        val receipt = registry.open("app", "request", "app", false) { error("https://example.test/?token=test") }
        assertEquals(receipt, registry.open("app", "request", "app", false) { fail("duplicate launch") })
        assertFalse(registry.isOpening("s1"))
        expect("launchFailure")
    }

    @Test fun requestsDuringVerificationShareOneLaunchAndAFailedFocusDoesNotReportReady() {
        val first = registry.open("app", "first", "app", false) { launches++ }
        val repeat = registry.open("app", "second", "app", false) { launches++ }
        assertEquals(first + ("reused" to true), repeat)
        assertEquals(1, launches)
        val id = registry.attach("owner", "owner", "app", false, 4, { false }, { true })!!
        registry.state(id, "ready")
        registry.open("app", "third", "app", false) { fail("must not replace a missing task implicitly") }
        assertEquals("task_unavailable", registry.snapshot().single()["errorCode"])
    }

    @Test fun nativeVerificationRetriesGetANewGenerationAndExpireWithTheAccount() {
        registry.open("app", "first", "app", false) { id ->
            assertEquals(id, registry.launchingId)
            registry.fail(id, "verification_failed")
        }
        assertNull(registry.launchingId)
        val retry = registry.retry("s1")
        assertEquals("s2", retry)
        assertNull(registry.retry("s1"))
        assertEquals(retry, registry.pendingId("owner", "owner", "app", false))
        registry.fail("s1", "cancelled")
        assertTrue(registry.isOpening("s2"))
        registry.fail("s2", "verification_failed")
        registry.bindAccount("owner", null)
        assertNull(registry.retry("s2"))
    }

    @Test fun aLateChooserCannotCancelASubsequentLaunchOrAnAttachedRoot() {
        registry.open("app", "a", "app", false) {}
        val pending = registry.pendingId("owner", "owner", "app", false)!!
        registry.fail(pending, "cancelled")
        registry.open("app", "b", "app", false) {}
        assertNotEquals(pending, registry.pendingId("owner", "owner", "app", false))
        registry.fail(pending, "cancelled")
        val id = registry.attach("owner", "owner", "app", false, 8, { true }, { true })!!
        assertNull(registry.pendingId("owner", "owner", "app", false))
        registry.cancel("owner", "owner", "app", false)
        assertTrue(registry.isOpening(id))
    }

    @Test fun nativeRootCanStartBeforeTheCatalogAndOutliveItsPage() {
        val id = registry.attach("owner", "owner", "app", false, 10, { focuses++; true }, { true })!!
        registry.state(id, "ready")
        registry.registerEntry("opaque", "app", false)
        assertEquals("opaque", registry.snapshot().single()["entryId"])
        val receipt = registry.open("opaque", "r", "app", false) { fail("already running") }
        assertEquals(id, receipt["sessionId"])
        assertEquals(true, receipt["reused"])
        assertEquals(1, focuses)
    }
}
