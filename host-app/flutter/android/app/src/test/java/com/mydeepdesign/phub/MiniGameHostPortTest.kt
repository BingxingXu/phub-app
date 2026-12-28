package com.mydeepdesign.phub

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MiniGameHostPortTest {
    private fun session(user: String = "owner", storage: Boolean = true): MiniGameSession {
        val game = gameFixture("release")
        val app = game.getString("appId")
        val release = game.getString("releaseId")
        val build = game.getString("buildId")
        val spec = parseMiniGame(game)!!.copy(engine = "phaser", engineVersion = PHASER_VERSION,
            requires = phaserCapabilities)
        val files = listOf("game.js", "game.json", "phub-game.json").map { MiniGameFile(it, 1, "0".repeat(64)) }
        return MiniGameSession(File("."), user, app, release, build, MiniGamePackage(app, release, build, spec, files), storage)
    }

    private class Harness(val session: MiniGameSession, agent: AgentContextBridge? = null) {
        val states = mutableListOf<JSONObject>()
        val replies = mutableListOf<JSONObject>()
        val failures = mutableListOf<String>()
        val commits = mutableListOf<String>()
        val complete = mutableListOf<(Boolean) -> Unit>()
        var timeout: (() -> Unit)? = null
        val port = MiniGameHostPort(session, 2, snapshot = { states.add(it) }, agent = agent, send = { replies.add(it) },
            persist = { key, json, after -> commits.add("$key=$json"); complete.add(after) },
            notifyFailure = { failures.add(it) }, scheduleTimeout = { timeout = it })
        fun send(type: String, data: JSONObject) = port.receive(session.sessionId, 2, type, data)
        fun save(revision: Int, json: String = "{}") = send("storage", JSONObject().put("revision", revision).put("json", json))
    }

    @Test fun onlyCurrentVisibleSessionCanPublishAndEachRoundSettlesOnce() {
        val host = Harness(session())
        val state = JSONObject("""{"phase":"play","score":0,"round":1}""")
        val initial = JSONObject().put("state", state)
        host.send("snapshot", initial)
        host.port.visibility(true)
        assertNull(host.port.receive(session().sessionId, 2, "snapshot", initial))
        assertNull(host.port.receive(host.session.sessionId, 1, "snapshot", initial))
        host.send("snapshot", JSONObject(initial.toString()).put("extra", true))
        host.send("snapshot", JSONObject().put("state", JSONObject(state.toString()).put("data", "a".repeat(4096))))
        assertTrue(host.states.isEmpty())
        host.send("snapshot", initial)
        val end = JSONObject("""{"name":"settlement","state":{"score":3,"round":1}}""")
        repeat(2) { host.send("event", end) }
        host.send("snapshot", initial)
        host.send("snapshot", JSONObject().put("state", state.put("round", 2)))
        host.send("event", end)
        host.session.close()
        host.send("event", end.apply { getJSONObject("state").put("round", 2) })
        assertEquals(listOf("play", "end", "play"), host.states.map { it.getString("phase") })
    }

    @Test fun grantsUsersQuotaAndRevisionAreCheckedBeforeSchedulingStorage() {
        val denied = Harness(session(storage = false))
        denied.save(1)
        assertTrue(denied.commits.isEmpty())
        assertEquals("storageError", denied.replies.single().getString("type"))
        val host = Harness(session())
        val other = Harness(session("other"))
        host.save(2)
        host.save(1, "[]")
        host.save(1, JSONObject().put("x", "星".repeat(22000)).toString())
        host.save(1)
        host.save(1)
        other.save(1)
        assertEquals(4, host.failures.size)
        assertEquals(listOf("owner/" + host.session.appId + "={}"), host.commits)
        assertEquals(listOf("other/" + host.session.appId + "={}"), other.commits)
        host.port.close()
        host.complete.single()(true)
        host.save(2)
        assertEquals(1, host.commits.size)
        assertEquals(4, host.replies.size)
    }

    @Test fun webFlushAcceptsHideAutosaveUntilAcknowledgementThenWaitsForAllCommits() {
        val host = Harness(session())
        host.port.visibility(true)
        host.save(1)
        host.port.visibility(false)
        var done = 0
        var requested = 0
        host.port.flush({ done++ }) { requested++ }
        assertEquals(1, requested)
        host.save(2)
        host.send("flushed", JSONObject())
        host.save(3)
        assertEquals(2, host.commits.size)
        host.complete[0](true)
        assertEquals(0, done)
        host.complete[1](false)
        assertEquals(1, host.failures.size)
        host.timeout?.invoke()
        assertEquals(1, done)
        assertEquals(listOf("storageSaved", "storageError"), host.replies.map { it.getString("type") })
    }

    @Test fun nativeFlushIncludesAnExactQuotaAutosaveAndRetryGetsItsOwnRevision() {
        val host = Harness(session())
        host.port.visibility(true)
        host.port.visibility(false)
        val full = JSONObject().put("x", "a".repeat(65536 - 8)).toString()
        assertEquals(65536, full.toByteArray().size)
        host.save(1, full)
        var done = 0
        host.port.flush({ done++ })
        assertEquals(0, done)
        host.complete.single()(true)
        assertEquals(1, done)
        assertEquals(1, host.replies.single().getInt("revision"))
        val retry = Harness(session())
        retry.port.receive(host.session.sessionId, 2, "storage", JSONObject("""{"revision":1,"json":"{}"}"""))
        assertTrue(retry.commits.isEmpty())
        retry.save(1)
        assertEquals(listOf(host.session.storageKey + "={}"), retry.commits)
    }

    @Test fun nativeFlushTimesOutVisiblyOnceAndLateCompletionsCannotReopenThePort() {
        val host = Harness(session())
        var done = 0
        host.save(1)
        host.port.flush({ done++ })
        assertEquals(0, done)
        host.timeout!!()
        assertEquals(1, done)
        assertEquals(1, host.failures.size)
        host.complete.single()(true)
        host.save(2)
        assertEquals(1, done)
        assertEquals(1, host.commits.size)
        assertEquals(1, host.replies.size)
    }

    @Test fun agentUsesCurrentAccountVisibilityAndExistingAuthorization() {
        var user = "owner"
        val page = HostAgentContext(AgentConfig(), user, { user }, { 10_000L })
        var calls = 0
        page.bind({ calls++ }, {})
        page.setForeground(true)
        val host = Harness(session(), AgentContextBridge(page))
        fun emit(id: Int) = host.send("agentContext",
            JSONObject("""{"v":1,"id":$id,"op":"emit","data":{"event":"win","context":{"score":3}}}"""))!!
        assertFalse(emit(1).getBoolean("ok"))
        host.port.visibility(true)
        assertEquals("inactive", emit(2).getString("status"))
        page.setRole("buddy")
        assertEquals(0, calls)
        assertEquals("accepted", emit(3).getString("status"))
        assertFalse(emit(3).getBoolean("ok"))
        user = "other"
        assertFalse(emit(4).getBoolean("ok"))
        assertEquals(1, calls)
    }
}
