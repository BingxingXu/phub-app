package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class CompanionBudgetTest {
    @Test fun legacyAndContextEventsShareTheSamePageAllowance() {
        var now = 0L
        val calls = mutableListOf<AgentContextTurn>()
        val context = HostAgentContext(AgentConfig(rules = "static"), "player", { "player" }, { now })
        context.bind({ calls += it }, {})
        context.setForeground(true)
        context.setRole("buddy")
        assertEquals(AgentEventStatus.ACCEPTED, context.emitLegacy("legacy", 20_000))
        assertEquals("static", calls.single().frame.config.rules)
        assertEquals(AgentEventStatus.BUSY, context.emit("new"))
        assertTrue(context.complete(calls.single()))
        now = 7_999
        assertEquals(AgentEventStatus.RATE_LIMITED, context.emit("limited"))
        assertEquals(AgentEventStatus.INACTIVE, context.emitLegacy("legacy duplicate", 20_000))
        context.setRole(null)
        context.setRole("buddy")
        assertEquals(AgentEventStatus.RATE_LIMITED, context.emit("still limited"))
        now = 8_000
        assertEquals(AgentEventStatus.ACCEPTED, context.emit("now"))
    }

    @Test fun limitsBurstsEvenAfterStopAndRestart() {
        val budget = CompanionBudget()
        assertTrue(budget.accept(123))
        assertFalse(budget.accept(123))
        assertFalse(budget.accept(8122))
        assertTrue(budget.accept(8123))
        assertFalse(budget.accept(8124))
    }
}

class GameAuthorizationTest {
    private fun session(token: String) = HostSession(token, "refresh", 100L, "player", "", null)

    @Test fun retriesOnlyUnauthorizedOnceWithTheRejectedToken() {
        val seen = mutableListOf<String?>()
        val auth = GameAuthorization("player", { seen += it; session(if (it == null) "old" else "new") }, { "player" })
        val action = auth.run {
            if (it == "old") throw HostApiException(401)
            "slot0"
        }
        org.junit.Assert.assertEquals("slot0", action)
        org.junit.Assert.assertEquals(listOf(null, "old"), seen)
        seen.clear()
        val error = runCatching { auth.run { throw HostApiException(401) } }.exceptionOrNull()
        assertTrue(error is HostApiException)
        org.junit.Assert.assertEquals(2, seen.size)
    }

    @Test fun noRetryAfterCancellationOrServerError() {
        var calls = 0
        val auth = GameAuthorization("player", { session("access") }, { "player" })
        val call = HostChatCall()
        val failure = runCatching { auth.run(call) { calls++; call.cancel(); throw HostApiException(401) } }
        assertTrue(failure.exceptionOrNull() is HostChatCancelledException)
        runCatching { auth.run { calls++; throw HostApiException(503) } }
        org.junit.Assert.assertEquals(2, calls)
    }

    @Test fun refusesChangedAccountAndDropsInFlightReply() {
        var owner: String? = "player"
        val auth = GameAuthorization("player", { session("access") }, { owner })
        assertTrue(runCatching { auth.run { owner = "other"; "slot0" } }.exceptionOrNull() is HostAuthMissingException)
        owner = null
        assertTrue(runCatching { auth.run { error("request should not run") } }.exceptionOrNull() is HostAuthMissingException)
    }
}
