package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

// JVM fixtures do not load an Android .so. Device tests exercise the actual Rust policy.
internal fun fixturePage(config: AgentConfig, owner: String?, current: () -> String?, now: () -> Long) =
    HostAgentContext(config, owner, current, now, ::fixtureAdmission)

internal fun fixtureAdmission(input: JSONObject): JSONObject {
    check(input.getString("op") == "session")
    val state = input.optJSONObject("state") ?: JSONObject()
    val result = JSONObject().put("state", state)
    val now = input.optLong("nowMs")
    val status = when (input.getString("action")) {
        "cancel" -> {
            state.remove("pending")
            "accepted"
        }
        "finish" -> when {
            state.optLong("pending") != input.getLong("ticket") -> "stale"
            else -> {
                state.remove("pending")
                when {
                    !input.getBoolean("active") -> "inactive"
                    now >= state.getLong("until") -> "expired"
                    else -> "accepted"
                }
            }
        }
        "begin" -> when {
            !input.getBoolean("active") -> "inactive"
            input.getBoolean("busy") || state.has("pending") && now < state.getLong("until") -> "busy"
            input.getString("task") == "companion" && now < state.optLong("next") -> "rate_limited"
            else -> {
                val ticket = state.optLong("serial") + 1
                val until = now + input.getLong("ttlMs")
                state.put("serial", ticket).put("pending", ticket).put("until", until)
                if (input.getString("task") == "companion") state.put("next", now + 8_000)
                result.put("ticket", ticket).put("deadlineMs", until)
                "accepted"
            }
        }
        else -> error("Unknown policy action")
    }
    return result.put("status", status)
}

class CompanionBudgetTest {
    @Test fun legacyAndContextEventsShareTheSamePageAllowance() {
        var now = 0L
        val calls = mutableListOf<AgentContextTurn>()
        val context = fixturePage(AgentConfig(rules = "static"), "player", { "player" }, { now })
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

    @Test fun passesPrivateStateAndTicketAcrossEveryTransitionIncludingDenialAndCancel() {
        val actions = mutableListOf<String>()
        val page = HostAgentContext(AgentConfig(), "guest", { "guest" }, { 123L }) { input ->
            assertEquals("session", input.getString("op"))
            assertFalse(input.has("nextMs"))
            assertEquals(actions.size, input.optJSONObject("state")?.getInt("private") ?: 0)
            val action = input.getString("action")
            if (action == "finish") assertEquals(43L, input.getLong("ticket"))
            actions += action
            JSONObject().put("state", JSONObject().put("private", actions.size))
                .put("status", if (actions.size == 3) "rate_limited" else "accepted")
                .put("ticket", 43L).put("deadlineMs", 4321L)
        }
        page.bind({ assertEquals(4321L, it.deadlineMs); assertTrue(page.complete(it)) }, {})
        page.setForeground(true)
        page.setRole("buddy")
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("one", snapshot = JSONObject().put("state", 99)))
        assertEquals(AgentEventStatus.RATE_LIMITED, page.emit("two"))
        page.clearDynamic()
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("three"))
        assertEquals(listOf("begin", "finish", "begin", "cancel", "begin", "finish"), actions)
    }

    @Test fun refusesIncompletePolicyResponseWithoutReplayingThePriorState() {
        var calls = 0
        val session = RigGameSession {
            calls++
            JSONObject().put("status", "accepted").put("ticket", 1).put("deadlineMs", 9999L)
        }
        assertEquals("inactive", session.begin("decision", 0L, 5000L, true).status)
        assertFalse(session.finish(1L, 1L, true))
        assertEquals(1, calls)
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
