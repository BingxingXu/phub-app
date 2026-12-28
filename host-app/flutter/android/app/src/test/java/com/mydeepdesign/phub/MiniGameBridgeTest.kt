package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MiniGameBridgeTest {
    private fun score(n: Int) = JSONObject().put("round", 1).put("score", n)
    private val play = JSONObject("""{"phase":"play","turn":1,"round":1,"summary":"玩家完成一回合"}""")

    @Test fun flushWaitsForEveryOrderedWriteIncludingAnAutosave() {
        val writes = MiniGameWrites()
        assertTrue(writes.settled)
        assertTrue(writes.begin(1))
        assertFalse(writes.begin(1))
        assertFalse(writes.begin(3))
        assertTrue(writes.begin(2))
        writes.complete()
        assertFalse(writes.settled)
        writes.complete()
        assertTrue(writes.settled)
    }

    @Test fun publicOnlyAndNoModelBeforeOptIn() {
        val notes = mutableListOf<String>()
        var calls = 0
        val sink = MiniGameFeedback({ notes.add(it) }, { calls++ })
        val game = MiniGameEvents("none")
        assertNull(game.receive("event", "exec", play))
        for (invalid in listOf("隐藏\n事件", "隐藏\u202e", "a".repeat(97), JSONObject(), 3)) {
            assertNull(game.receive("snapshot", null, play.put("summary", invalid)))
        }
        val safe = game.receive("snapshot", null, play.put("summary", "玩家完成一回合").put("hand", "private"))!!
        assertFalse(safe.has("hand"))
        sink.accept(safe)
        assertNull(game.receive("event", "move", play))
        assertEquals(listOf("玩家完成一回合"), notes)
        assertEquals(0, calls)
        sink.enabled = true
        sink.accept(game.receive("snapshot", null, play.put("turn", 2).put("summary", ""))!!)
        assertEquals(0, calls)
        assertNull(game.receive("event", "move", play.put("phase", "end").put("turn", 3)))
        sink.accept(game.receive("event", "move", play.put("summary", "本局结束"))!!)
        assertNull(game.receive("event", "move", play.put("turn", 4)))
        assertEquals(1, calls)
    }

    @Test fun phaserSnapshotsAndEventsShareOneTerminalStatePerRound() {
        val events = MiniGameEvents("phaser")
        val local = mutableListOf<String>()
        val feedback = MiniGameFeedback({ local.add(it) }, { fail("cloud not enabled") })
        events.receive("snapshot", null, score(3).put("phase", "end"))?.let(feedback::accept)
        events.receive("event", "settlement", score(3))?.let(feedback::accept)
        events.receive("event", "score", score(4))?.let(feedback::accept)
        events.receive("event", "settlement", score(2).put("round", 2))?.let(feedback::accept)
        assertEquals(listOf("本局得分 3", "本局得分 2"), local)
    }

    @Test fun scoresAreBoundedAndSettlementWorksOffline() {
        val game = MiniGameEvents("phaser")
        assertNull(game.receive("snapshot", null, play))
        assertNull(game.receive("event", "score", score(-1)))
        assertNull(game.receive("event", "score", score(1).put("extra", "A".repeat(4096))))
        val notes = mutableListOf<String>()
        val sink = MiniGameFeedback({ notes.add(it) }, { error("offline") })
        sink.enabled = true
        val safe = game.receive("event", "score", score(2).put("hand", "private"))!!
        assertEquals(setOf("round", "score", "phase"), safe.keys().asSequence().toSet())
        sink.accept(safe)
        assertNull(game.receive("event", "score", score(1)))
        sink.accept(game.receive("event", "settlement", score(3))!!)
        assertEquals(2, notes.size)
        assertTrue(notes.last().contains("3"))
        assertNull(game.receive("event", "settlement", score(3)))
    }
}
