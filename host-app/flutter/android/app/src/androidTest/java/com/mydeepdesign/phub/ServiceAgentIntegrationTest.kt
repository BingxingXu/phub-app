package com.mydeepdesign.phub

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit.*

class ServiceAgentIntegrationTest {
    @Test fun rig() {
        val args = InstrumentationRegistry.getArguments()
        val name = args.getString("rigSocket")
        assumeNotNull(name)
        val app = instrumentation.targetContext
        check(app.packageName == "com.mydeepdesign.phub.community.minigametest")
        val intent = android.content.Intent().setClassName(app, "com.mydeepdesign.phub.HostFlutterActivity")
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        androidx.test.core.app.ActivityScenario.launch<androidx.activity.ComponentActivity>(intent).use { scenario ->
            lateinit var activity: androidx.activity.ComponentActivity
            scenario.onActivity { activity = it }
            RigDevice(activity) { request, relay ->
                var result = JSONObject()
                ScoreboardHost(activity).use { host ->
                    host.install()
                    val handle = host.open()
                    host.set(handle, 7, 0, true)
                    val reader = host.consent(Policy(host), "getState")
                    var count = 0
                    var tool: JSONObject? = null
                    result = RigTurn { event ->
                        if (event.getString("op") != "tool") relay(event)
                        else {
                            check(++count == 1)
                            tool = event
                            RigProbe.readScore(reader,event).also {
                                check(it.getInt("score")==7 && it.getInt("revision")==1)
                            }
                        }
                    }.invoke(request)
                    check(count == 1)
                    host.revoke(reader)
                    assertThrows(IllegalStateException::class.java) { RigProbe.readScore(reader,checkNotNull(tool)) }
                    result.put("reads",count).put("revoked",true)
                }
                result
            }.serve(checkNotNull(name),args.getString("rigMic")=="yes")
        }
        if (args.getString("rigMic") != "yes") {
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val flutter = Class.forName("com.mydeepdesign.phub.HostFlutterActivity",true,app.classLoader)
                assertEquals(0, flutter.getMethod("liveEngines").invoke(null))
            }
            val after = RigProbe.local(File(app.cacheDir,"rig-qw08.gguf")).invoke(
                JSONObject().put("mode","local").put("prompt","只回答数字，七加六等于几？"))
            assertTrue(after.getString("text").let { "13" in it || "十三" in it })
        }
    }

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val clock = SystemClock::elapsedRealtime
    private val readPrompt = "Call score_get with an empty argument object to check my current score."
    private val writePrompt = "Call score_set with integer arguments score 8 and expectedRevision 1."

    private class Policy(host: ScoreboardHost) {
        private val read = ReviewedTool(host.id, host.release, host.digest, "getState", "read",
            "score_get", "Read score", setOf("score", "revision"), host.app.releaseId, 1)
        private val write = read.copy(method = "setScore", access = "control", toolName = "score_set",
            description = "Set score")
        @Volatile var allowWrite = true
        @Volatile var allowRead = true
        private val bridge = HostServiceToolBridge(host.broker.sessionRouter, SystemClock::elapsedRealtime,
            { host.app.accountId }, host.broker::sessionCurrent) { _, _ ->
            if (!allowRead) throw HostApiException(404)
            ServiceToolPolicy(host.digest, 1, 1, SystemClock.elapsedRealtime() + 60000,
                if (allowWrite) listOf(read, write) else listOf(read))
        }
        private val scope = host.app.pageScope
        fun offer() = bridge.offer(scope, "fixture") { true }
    }

    private fun ScoreboardHost.buttons(): List<Button> {
        val buttons = mutableListOf<Button>()
        fun visit(view: View) {
            if (view is Button && view.isShown && view.isEnabled) buttons += view
            if (view is ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
        }
        visit(activity.findViewById(android.R.id.content))
        return buttons
    }

    private fun ScoreboardHost.consent(policy: Policy, method: String): AgentToolSession {
        val offer = checkNotNull(policy.offer()) { "session: no active offer" }
        var accepted: AgentToolSession? = null
        instrumentation.runOnMainSync {
            HostServiceToolConsent.show(activity, offer) { accepted = it }
            val controls = buttons()
            val choices = controls.filterIsInstance<CheckBox>().filter {
                it.text.contains("getState") || it.text.contains("setScore")
            }
            assertEquals(2, choices.size)
            assertTrue(choices.none { it.isChecked })
            choices.single { it.text.contains(method) }.performClick()
            controls.single { it.text.toString() == tr(R.string.host_tool_allow) }.performClick()
        }
        return checkNotNull(accepted).also {
            assertEquals(listOf(method), it.tools().map { binding -> binding.review.method })
        }
    }

    private fun ScoreboardHost.revoke(session: AgentToolSession) {
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            val labels = listOf("", session.lastAction.orEmpty()).map { tr(R.string.host_tool_revoke, it) }
            buttons().single { it.text.toString() in labels }.performClick()
        }
        assertTrue(session.revoked)
        assertTrue(session.tools().isEmpty())
    }

    private fun ScoreboardHost.assertChange(score: Int, revision: Int) {
        val event = checkNotNull(events.poll(2, SECONDS)) { "Worker: missing change $revision" }
        assertEquals("stateChanged", event.getString("name"))
        val data = event.getJSONObject("data")
        assertEquals(score, data.getInt("score"))
        assertEquals(revision, data.getInt("revision"))
        assertNull("SDK: duplicate event", events.poll(200, MILLISECONDS))
    }

    private fun turn(session: AgentToolSession, prompt: String, post: (JSONObject) -> JSONObject) =
        HostAgentToolTurn(session, post, clock, { true }).run("guide", prompt, 1, clock() + 25000)

    private fun call(name: String, id: String, args: JSONObject = JSONObject()) = JSONObject().put("call",
        JSONObject().put("turnId", id).put("toolCallId", "id-$id").put("name", name).put("arguments", args))

    private fun writeArgs() = JSONObject().put("score", 8).put("expectedRevision", 1)

    private fun fake(session: AgentToolSession, name: String, score: Int, revision: Int) {
        var posts = 0
        val result = turn(session, if (name == "score_get") readPrompt else writePrompt) { body ->
            if (++posts == 1) {
                assertEquals("model: public request", 6, body.length())
                assertEquals("[\"$name\"]", body.getJSONArray("allowed").toString())
                call(name, name, if (name == "score_get") JSONObject() else writeArgs())
            } else {
                assertEquals("MCP: continuation", 3, body.length())
                assertTrue("MCP: missing public result", body.has("result"))
                val data = body.getJSONObject("result")
                assertEquals(2, data.length())
                assertEquals(score, data.getInt("score"))
                assertEquals(revision, data.getInt("revision"))
                JSONObject().put("reply", "ok")
            }
        }
        assertEquals("ok", result)
        assertEquals(2, posts)
    }

    @Test fun scoreboard() = exercise(null)

    private fun exercise(relay: ((JSONObject) -> JSONObject)?) = withScoreboard { host ->
        host.install()
        val a = host.open()
        val b = host.open()
        val policy = Policy(host)
        fun state(score: Int, revision: Int) {
            val value = host.invoke(b, "getState")
            assertEquals("Worker: score", score, value.getInt("score"))
            assertEquals("Worker: writes", revision, value.getInt("revision"))
        }
        state(0, 0)
        host.subscribe(b)
        host.set(a, 7, 0, true)
        host.assertChange(7, 1)
        state(7, 1)
        val reader = host.consent(policy, "getState")
        if (relay == null) fake(reader, "score_get", 7, 1)
        else assertFalse(turn(reader, readPrompt, relay).isNullOrBlank())
        assertThrows(IllegalArgumentException::class.java) {
            turn(reader, writePrompt) { call("score_set", "denied", writeArgs()) }
        }
        state(7, 1)
        host.revoke(reader)
        val writer = host.consent(policy, "setScore")
        assertThrows(IllegalArgumentException::class.java) {
            turn(writer, writePrompt) { call("ble_write", "forged", writeArgs()) }
        }
        assertEquals("blocked", turn(writer, writePrompt) {
            if (it.has("allowed")) call("score_set", "invalid", writeArgs().put("deviceId", "fake"))
            else {
                assertEquals("not_sent", it.getString("error"))
                JSONObject().put("reply", "blocked")
            }
        })
        assertEquals(0, host.hardware.get())
        state(7, 1)
        if (relay == null) {
            fake(writer, "score_set", 8, 2)
            assertThrows(IllegalStateException::class.java) {
                turn(writer, writePrompt) { call("score_set", "score_set", writeArgs()) }
            }
        } else assertFalse(turn(writer, writePrompt, relay).isNullOrBlank())
        host.assertChange(8, 2)
        state(8, 2)
        assertEquals("invoke invalid_params", runCatching { host.set(a, 9, 1) }.exceptionOrNull()?.message)
        host.assertOtherPageDenied()
        state(8, 2)
        assertThrows(IllegalStateException::class.java) {
            turn(writer, writePrompt) {
                host.revoke(writer)
                call("score_set", "late", writeArgs().put("expectedRevision", 2))
            }
        }
        state(8, 2)

        // Roll back writes before reads. The host learns about policy changes on the next request.
        val pending = checkNotNull(policy.offer()?.attach(setOf("setScore")))
        policy.allowWrite = false
        val rollback = runCatching {
            turn(pending, writePrompt) {
                assertTrue("no continuation after rollback", it.has("allowed"))
                call("score_set", "rollback", writeArgs().put("expectedRevision", 2))
            }
        }
        // The private handle may close before the pending result reaches the caller.
        rollback.exceptionOrNull()?.let { if (it !is IllegalStateException) throw it }
        assertTrue(pending.revoked)
        assertNull(pending.lastAction)
        state(8, 2)
        val readOnly = checkNotNull(policy.offer())
        assertEquals(listOf("score_get"), readOnly.choices.map { it.review.toolName })
        val remaining = checkNotNull(readOnly.attach(setOf("getState")))
        fake(remaining, "score_get", 8, 2)
        policy.allowRead = false
        assertNull(turn(remaining, readPrompt) { throw HostApiException(404) })
        assertTrue(remaining.revoked)
        assertNull(policy.offer())
        host.set(a, 9, 2)
        host.assertChange(9, 3)
        state(9, 3)
        host.release(a)
        host.release(b)
        host.awaitClosed()
        val reopened = host.open()
        assertEquals(0, host.invoke(reopened, "getState").getInt("score"))
        host.release(reopened)
    }

    @Test fun localModel() {
        val relay = InstrumentationRegistry.getArguments().getString("scoreRelay")
        assumeNotNull(relay)
        require(Regex("^tooltest[0-9]+$").matches(relay!!))
        var step = 0
        val files = mutableListOf<File>()
        try {
            exercise { body ->
                check(step < 4)
                val prefix = "$relay-${step++}"
                fun file(ext: String) = File(instrumentation.targetContext.cacheDir, "$prefix.$ext")
                    .also { files.add(it) }
                val staging = file("pending")
                val request = file("req")
                val response = file("res")
                file("tmp")
                staging.writeText(body.toString())
                check(staging.renameTo(request))
                val deadline = clock() + 20000
                while (!response.exists() && clock() < deadline) SystemClock.sleep(50)
                check(response.exists()) { "model: missing reply at $step" }
                JSONObject(response.readText())
            }
            assertEquals(4, step)
        } finally {
            files.forEach { it.delete() }
        }
    }
}
