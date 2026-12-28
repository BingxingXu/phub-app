package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentContextPullTest {
    private var now = 0L
    private val owner = agentPageOwner(null, true)
    private val page = HostAgentContext(AgentConfig(), owner, { owner }, { now })
    private val turns = mutableListOf<AgentContextTurn>()
    private val timers = mutableListOf<() -> Unit>()
    private val ids = mutableListOf<Long>()
    private val frames = mutableListOf<AgentFrame?>()
    private fun hp(value: Int) = JSONObject().put("hp", value)
    private fun ask() = page.pullFrame { frames += it }
    init {
        page.setForeground(true)
        page.bind({ turns += it }, {})
        page.setRole("buddy")
        page.replace(hp(1))
        page.attachPull({ ids += it }, { ms, callback -> assertEquals(150L, ms); timers += callback })
    }

    @Test fun noRegistrationOrEmbeddedSnapshotNeverWaits() {
        ask()
        assertEquals(1.0, frames.single()?.snapshot?.get("hp"))
        page.registerPull(true)
        page.emit("score", snapshot = hp(2))
        assertEquals(2.0, turns.single().frame.snapshot["hp"])
        assertEquals(AgentEventStatus.BUSY, page.emit("busy"))
        assertTrue(ids.isEmpty())
    }

    @Test fun onlyAcceptedEventWaitsAndTimeoutUsesLatestPush() {
        page.registerPull(true)
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("question"))
        assertEquals(AgentEventStatus.BUSY, page.emit("busy"))
        assertTrue(turns.isEmpty())
        page.replace(hp(3))
        now = 150
        timers.single()()
        page.resolvePull(ids.single(), hp(4))
        assertEquals(3.0, turns.single().frame.snapshot["hp"])
        assertEquals(3.0, page.freeze().snapshot["hp"])
    }

    @Test fun unorderedOneShotRepliesNeverOverwriteCache() {
        page.registerPull(true)
        ask(); ask()
        page.resolvePull(ids.last(), hp(4))
        page.resolvePull(ids.first(), hp(2))
        page.resolvePull(ids.first(), hp(5))
        timers.forEach { it() }
        assertEquals(listOf(4.0, 2.0), frames.map { it?.snapshot?.get("hp") })
        assertEquals(1.0, page.freeze().snapshot["hp"])
    }

    @Test fun unregisterMalformedDeadlineAndPageReplacement() {
        page.registerPull(true)
        ask()
        page.resolvePull(ids.last(), JSONObject().put("hp", hp(3)))
        ask()
        now = 150
        page.resolvePull(ids.last(), hp(7))
        ask()
        page.registerPull(false)
        ask()
        assertEquals(List(4) { 1.0 }, frames.map { it?.snapshot?.get("hp") })
        page.registerPull(true)
        ask()
        page.destroy()
        page.resolvePull(ids.last(), hp(6))
        timers.forEach { it() }
        assertEquals(5, frames.size)
        assertNull(frames.last())
    }

    @Test fun bridgeMatchesGuestResponseAndHiddenUnsubscribe() {
        val bridge = AgentContextBridge(page)
        fun send(id: Int, op: String, data: JSONObject) = bridge.handle(
            JSONObject().put("v", 1).put("id", id).put("op", op).put("data", data)
        ).getBoolean("ok")
        assertTrue(send(1, "registerPull", JSONObject().put("enabled", true)))
        page.emit("question")
        assertTrue(send(2, "pullResult", JSONObject().put("requestId", ids.single()).put("context", hp(5))))
        assertEquals(5.0, turns.single().frame.snapshot["hp"])
        assertEquals("question", turns.single().frame.event)
        page.setForeground(false)
        assertTrue(send(3, "registerPull", JSONObject().put("enabled", false)))
        page.setForeground(true)
        ask()
        assertEquals(1, ids.size)
        assertTrue(frames.single()!!.snapshot.isEmpty())
    }

    @Test fun legacyPullKeepsOriginalDeadlineAndDropsExpiredTurns() {
        val legacy = HostAgentContext(AgentConfig(), owner, { owner }, { now })
        legacy.setForeground(true)
        legacy.bind({ turns += it }, {})
        legacy.setRole("buddy")
        legacy.attachPull({ ids += it }, { _, callback -> timers += callback })
        legacy.registerPull(true)
        now = 100L
        assertEquals(AgentEventStatus.ACCEPTED, legacy.emitLegacy("first", 1000L))
        now = 220L
        legacy.resolvePull(ids.single(), hp(6))
        assertEquals(880L, turns.single().deadlineMs - now)
        assertTrue(legacy.complete(turns.single()))

        now = 8100L
        assertEquals(AgentEventStatus.ACCEPTED, legacy.emitLegacy("expired", 1000L))
        now = 9100L // Main queue stalled beyond the pull timeout and the event deadline.
        timers.last()()
        legacy.resolvePull(ids.last(), hp(7))
        assertEquals(1, turns.size)
        assertEquals(AgentEventStatus.RATE_LIMITED, legacy.emitLegacy("released", 1000L))
        now = 16100L
        assertEquals(AgentEventStatus.ACCEPTED, legacy.emitLegacy("next", 1000L))
    }

    @Test fun dispatchExceptionFallsBackImmediately() {
        page.attachPull({ error("gone") }, { _, callback -> timers += callback })
        page.registerPull(true)
        ask()
        assertEquals(1.0, frames.single()?.snapshot?.get("hp"))
    }
}
