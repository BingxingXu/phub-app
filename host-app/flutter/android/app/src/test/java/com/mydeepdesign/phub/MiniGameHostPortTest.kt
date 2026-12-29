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

    private class Harness(val session: MiniGameSession, agent: AgentContextBridge? = null, lan: MiniGameLan? = null) {
        val states = mutableListOf<JSONObject>()
        val replies = mutableListOf<JSONObject>()
        val failures = mutableListOf<String>()
        val commits = mutableListOf<String>()
        val complete = mutableListOf<(Boolean) -> Unit>()
        var timeout: (() -> Unit)? = null
        val port = MiniGameHostPort(session, 2, snapshot = { states.add(it) }, agent = agent, send = { replies.add(it) },
            persist = { key, json, after -> commits.add("$key=$json"); complete.add(after) },
            notifyFailure = { failures.add(it) }, scheduleTimeout = { timeout = it }, lan = lan)
        fun send(type: String, data: JSONObject) = port.receive(session.sessionId, 2, type, data)
        fun save(revision: Int, json: String = "{}") = send("storage", JSONObject().put("revision", revision).put("json", json))
    }

    private class LanFixture(session: MiniGameSession) : MiniGameLan.Room {
        val decisions = mutableListOf<(Boolean) -> Unit>()
        val commands = mutableListOf<Pair<String, String>>()
        val events = ArrayDeque<Pair<String, String>>()
        val sent = mutableListOf<JSONObject>()
        val ticks = ArrayDeque<() -> Unit>()
        var openFor: String? = null
        val lan = MiniGameLan(session, this, { decisions.add(it); {} }, { ticks.add(it) }, { sent.add(it) })
        val host = Harness(session, lan = lan)
        override fun validAddress(ip: String) = ip == "100.80.0.1"
        override fun open(appId: String): Boolean { openFor = appId; return true }
        override fun command(op: String, value: String) { commands.add(op to value) }
        override fun poll() = events.removeFirstOrNull()
        override fun close() { openFor = null }
        fun packet(op: String, value: Any = "") = JSONObject().put("op", op).put("value", value)
        fun request(op: String, value: Any = "") = host.send("lan", packet(op, value))
    }

    @Test fun untrustedLanPacketsCannotPromptOrAccessTheNetwork() {
        val s = session()
        val f = LanFixture(s)
        f.request("scan")
        f.host.port.visibility(true)
        f.host.port.receive(s.sessionId, 1, "lan", f.packet("host"))
        f.host.port.receive("wrong", 2, "lan", f.packet("host"))
        f.host.send("lan", f.packet("host").put("appId", "different"))
        f.host.send("lan", JSONObject().put("op", "scan"))
        f.request("host", 0)
        f.request("scan", "other")
        f.request("join", "8.8.8.8")
        f.request("data", "early")
        f.request("listen")
        f.request("close")
        assertTrue(f.decisions.isEmpty())
        assertNull(f.openFor)
        f.request("scan")
        f.request("host")
        assertNull(f.openFor)
        f.decisions.single()(false)
        f.request("join", "100.80.0.1")
        assertEquals(1, f.decisions.size)
        assertEquals(2, f.sent.size)
        for (reply in f.sent) {
            assertEquals("lan", reply.getString("type"))
            assertEquals("error", reply.getString("event"))
            assertEquals("denied", reply.getString("value"))
        }
        assertNull(f.openFor)
    }

    @Test fun lanBindsVerifiedAppAndBoundsCommandsAndEventsAcrossFocusChanges() {
        val s = session()
        val f = LanFixture(s)
        f.host.port.visibility(true)
        f.request("join", "100.80.0.1")
        f.host.port.visibility(false) // Android dialogs temporarily take window focus.
        f.decisions.single()(true)
        assertNull(f.openFor)
        f.host.port.visibility(true)
        assertEquals(s.appId, f.openFor)
        f.request("data", "")
        f.request("data", "nul\u0000byte")
        f.request("data", "\ud800")
        f.request("data", "星".repeat(321))
        f.request("data", "星".repeat(320))
        f.request("join", "8.8.8.8")
        assertEquals(listOf("join" to "100.80.0.1", "data" to "星".repeat(320)), f.commands)
        repeat(20) { f.events.add("data" to "回合$it") }
        f.ticks.removeFirst()()
        assertEquals(16, f.sent.size)
        assertEquals("回合15", f.sent.last().getString("value"))
        f.host.port.visibility(false)
        f.ticks.removeFirst()()
        assertEquals(16, f.sent.size)
        f.host.port.close()
        assertNull(f.openFor)
        f.host.port.visibility(true)
        f.request("scan")
        assertNull(f.openFor)
    }

    @Test fun consentAfterTeardownCannotOpenOrDeliverAnything() {
        val f = LanFixture(session())
        f.host.port.visibility(true)
        f.request("host")
        f.lan.close()
        f.decisions.single()(true)
        f.request("host")
        assertNull(f.openFor)
        assertTrue(f.sent.isEmpty())
    }

    @Test fun backgroundReleasesRoomAndReportsClosureOnlyAfterResuming() {
        val f = LanFixture(session())
        f.host.port.visibility(true)
        f.request("host")
        f.decisions.single()(true)
        assertNotNull(f.openFor)
        f.host.port.visibility(false)
        f.lan.background()
        assertNull(f.openFor)
        assertTrue(f.sent.isEmpty())
        f.host.port.visibility(true)
        assertEquals("closed", f.sent.single().getString("event"))
        assertEquals("hidden", f.sent.single().getString("value"))
        f.request("host")
        assertNotNull(f.openFor)
        f.request("close")
        assertNull(f.openFor)
        assertEquals("self", f.sent.last().getString("value"))
        assertEquals(1, f.decisions.size)
    }

    @Test fun cancellingWhileTheConsentSheetIsOpenInvalidatesItsDecision() {
        val f = LanFixture(session())
        f.host.port.visibility(true)
        f.request("host")
        assertTrue(f.host.port.lanPrompting)
        f.request("close")
        assertFalse(f.host.port.lanPrompting)
        f.decisions.single()(true)
        assertNull(f.openFor)
        assertTrue(f.ticks.isEmpty())
    }

    @Test fun peerClosureStopsPollingAndPreservesTheReason() {
        val f = LanFixture(session())
        f.host.port.visibility(true)
        f.request("host")
        f.decisions.single()(true)
        f.events.add("closed" to "timeout")
        f.ticks.removeFirst()()
        assertEquals("timeout", f.sent.single().getString("value"))
        assertNull(f.openFor)
        assertTrue(f.ticks.isEmpty())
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
