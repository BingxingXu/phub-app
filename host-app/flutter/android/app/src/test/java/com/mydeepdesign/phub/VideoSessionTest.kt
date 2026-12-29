package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class VideoSessionTest {
    @Test fun playbackControlsAreBoundToOneSourceAndGeneration() {
        val journal = VideoSession()
        journal.emit("ready", 1200, 5000, false)
        val opened = journal.snapshot()
        val first = opened["session"] as Map<*,*>
        assertThrows(IllegalArgumentException::class.java) { VideoSession().validate(first, false) }
        journal.invalidate()
        journal.emit("seeked", 400, 5000, false)
        journal.validate(first, true)
        assertThrows(IllegalArgumentException::class.java) { journal.validate(first, false) }
        val current = journal.snapshot()["session"] as Map<*,*>
        journal.validate(current, false)
        journal.emit("closed", 400, 5000, false)
        assertThrows(IllegalArgumentException::class.java) { journal.validate(current, false) }
        assertEquals("closed", (journal.snapshot()["player"] as Map<*,*>)["type"])
    }

    @Test fun stateIsBoundedAndProgressCoalescesEvenOnLongVideos() {
        val journal = VideoSession()
        journal.emit("ready", 0, Long.MIN_VALUE, false)
        assertEquals(0L, (journal.snapshot()["player"] as Map<*,*>)["durationMs"])
        repeat(1000) { journal.emit("progress", it.toLong(), 2000, true) }
        assertEquals(2, (journal.snapshot(0)["events"] as List<*>).size)
        repeat(70) { journal.emit("paused", 1000, 2000, false) }
        assertEquals(32, (journal.snapshot(0)["events"] as List<*>).size)
        assertEquals(1, (journal.snapshot(journal.sequence-1)["events"] as List<*>).size)
    }

    @Test fun malformedOrUnsupportedOnlineInputCannotReachPlayer() {
        for (id in listOf("","https://example.org/video","file:///storage","../../other")) {
            assertThrows(IllegalArgumentException::class.java) {
                VideoSession.authorizedId(mapOf("authorizedSourceId" to id))
            }
        }
        val source = java.util.UUID.randomUUID().toString()
        for (key in listOf("id","roleId","destination","url","headers","persona","cookie")) {
            assertThrows(IllegalArgumentException::class.java) {
                VideoSession.authorizedId(mapOf("authorizedSourceId" to source, key to "other"))
            }
        }
        assertEquals(source, VideoSession.authorizedId(mapOf("authorizedSourceId" to source)))
        for (input in listOf(mapOf("op" to "watch"), mapOf("op" to "seek","positionMs" to 2.3),
            mapOf("op" to "speed","value" to Double.NaN), mapOf("op" to "volume","value" to 1.1))) {
            assertThrows(IllegalArgumentException::class.java) { VideoCommand.read(input) }
        }
    }
}
