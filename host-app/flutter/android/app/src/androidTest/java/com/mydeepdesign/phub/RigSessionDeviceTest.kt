package com.mydeepdesign.phub

import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import androidx.core.os.bundleOf
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The offline portion of HostAgentController.collect: real SQLite, scheduler,
 * Rig and llama.cpp. Never invoke AgentInference.catalog (authenticated HTTP).
 * The grant is test-local. No HostSessionStore or account preferences are used.
 */
class RigSessionDeviceTest {
    private val roles = listOf(
        AgentRole("A", "林晓", "1", "播音员"), AgentRole("B", "周默", "1", "录音师"),
        AgentRole("C", "苏岚", "1", "制片人"), AgentRole("D", "侦探", "1", "侦探")
    )
    private val ids = roles.map { it.id }

    private fun isolated(test: Table.() -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(BuildConfig.PHUB_RIG && context.packageName == "com.mydeepdesign.phub.community.minigametest")
        val model = LocalFiles.qwen
        val file = File(context.cacheDir, "rig-qw08.gguf")
        check(model.verified(file))
        val provider = DirectGameInference({ model to file })
        assertEquals(model.name, provider.prepare())
        val directory = File(context.cacheDir, "rig-session-" + agentId())
        check(directory.mkdir())
        val isolated = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir(): File = directory
        }
        try {
            Table(isolated, provider, model.name).test()
        } finally {
            check(directory.deleteRecursively())
        }
    }

    private inner class Table(val context: Context, val local: DirectGameInference, model: String) {
        val owner = agentId()
        val catalog = AgentCatalog(roles, emptyList()).withGameProviders(model)
        val spec = JSONObject("""{"protocolVersion":1,"rulesVersion":"radio-v1","seed":711,
            "expressions":["lines","action"],"budget":{"maxRequests":14,"ttlMs":1800000}}""")
            .put("seats", JSONArray(ids.map { JSONObject().put("seatId", it).put("controller", "agent") }))
        val grant = agentGrant("静音七秒", roles.associateBy { it.id }, RIG_GAME_PREFIX + model,
            true, System.currentTimeMillis() + 1800000)

        fun db(account: String = owner) = HostAgentStore(context, account, "silent-seven", "v1")
        fun runner(handle: String, call: HostChatCall) =
            AgentScheduler({ work -> db().edit(handle, work) }, { !call.isCancelled })
        fun used() = requireNotNull(db().saved()).getInt("used")

        // Seed the eight prior public steps. Only the four sealed ballots below
        // use inference. The fixture is not a replay of the Lynx rules engine.
        fun open(): String {
            val handle = db().create(spec, grant, newSession = true).getString("handle")
            db().edit(handle) { ledger ->
                listOf("state:lobby", "claim:live", "state:entrance", "inspect:camera",
                    "question:B", "deny:scene", "show:photo", "inspect:playlist").forEachIndexed { i, action ->
                    val actor = ids[i % ids.size]
                    ledger.beginTurn("turn-" + (i + 1), i, listOf(actor), "fixture-$i")
                    AgentBudget.reserve(ledger.data, System.currentTimeMillis())
                    ledger.stage(actor, JSONObject().put("actionId", action))
                    val id = requireNotNull(ledger.proposal()).getString("proposalId")
                    ledger.commit(id, i, JSONArray().put(JSONObject().put("revision", i + 1)))
                }
            }
            return handle
        }

        fun ballot(): JSONObject {
            val inputs = JSONObject()
            for (role in roles) {
                val actions = roles.take(3).filter { it.id != role.id }.map {
                    JSONObject().put("id", "vote:" + it.id).put("label", "指认 " + it.name)
                }
                inputs.put(role.id, JSONObject().put("expression", "action")
                    .put("observation", "你是${role.name}。密封投票，选择一名嫌疑人，只回复数字编号。")
                    .put("actions", JSONArray(actions)))
            }
            return JSONObject().put("turnId", "turn-9").put("expectedRevision", 8)
                .put("actors", JSONArray(ids)).put("inputs", inputs)
        }

        fun decide(runner: AgentScheduler, seat: AgentSeat, call: HostChatCall): Pair<JSONObject, String> {
            val role = requireNotNull(seat.role)
            val choices = RigSeatChoices(seat.input)
            var correction = false
            while (true) {
                var ticket = ""
                try {
                    val choice = choices.decide(PromptRole(role.name, role.persona, null), null, correction,
                        call, local, { !call.isCancelled }) { ticket = runner.reserve(seat) }
                    return choice to ticket
                } catch (e: HostAgentTurnException) {
                    if (e.code != "invalid_action") throw e
                    runner.invalid(seat.id, ticket)
                    correction = true
                }
            }
        }

        fun vote(runner: AgentScheduler, call: HostChatCall, actor: String): JSONObject {
            val seat = runner.seat(actor, catalog)
            val (choice, ticket) = decide(runner, seat, call)
            runner.accept(seat, choice, ticket)
            return choice
        }
    }

    private fun denied(code: String, action: () -> Unit) {
        val error = runCatching(action).exceptionOrNull()
        assertNotNull("Expected $code", error)
        assertEquals(code, agentErrorCode(requireNotNull(error)))
    }

    /** Real radio-v1 rules run in an isolated QuickJS worker, with no host ports. */
    @Test fun fullLocalWatchFromOpeningToVerdict() = isolated {
        // A long-running background-only instrumentation can be frozen by the Pad.
        // Keep the actual sandbox host visible, as it is during a foreground game.
        check(BuildConfig.PHUB_FLUTTER_HOST)
        check(!context.getSharedPreferences("workbench_host_session", 0).contains("payload"))
        val launch = android.content.Intent().setClassName(context, "com.mydeepdesign.phub.HostFlutterActivity")
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        androidx.test.core.app.ActivityScenario.launch<android.app.Activity>(launch).use { scenario ->
            scenario.onActivity { it.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            playWatchGame()
        }
    }

    private fun Table.playWatchGame() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val code = instrumentation.context.assets.open("rig-session/radio.js").use { it.readBytes() }
        val session = agentId()
        val runtime = HostServiceRuntime(context)
        val worker = runtime.start(ServiceInstanceSpec("radio." + session.replace("-", ""), restricted = true),
            code, object : ServiceHostPort {
                override fun onEvent(eventJson: String) = Unit
                override fun onFailure(code: String, message: String) = Unit
            })
        val started = SystemClock.elapsedRealtime()
        fun trace(stage: String) {
            val elapsed = SystemClock.elapsedRealtime() - started
            instrumentation.sendStatus(2, bundleOf("stream" to "RADIO +${elapsed}ms $stage\n"))
        }
        fun rules(method: String, params: JSONObject = JSONObject()): JSONObject {
            val request = ServiceWireRequest(agentId(), session, method,
                SystemClock.elapsedRealtime() + 5000, params.toString())
            trace("dispatch $method")
            val response = worker.dispatch(request)
            trace("received $method")
            if (response is ServiceWireResponse.Error) error("radio.$method failed: " + response.code)
            check(response is ServiceWireResponse.Ok &&
                response.sessionId == session && response.requestId == request.requestId)
            return JSONObject(response.resultJson)
        }
        try {
            val watch = rules("spec")
            assertEquals(canonicalAgentJSON(spec), canonicalAgentJSON(watch))
            var handle = db().create(watch, grant, newSession = true).getString("handle")
            fun history() = db().edit(handle) { ledger ->
                JSONObject().put("spec", ledger.data.getJSONObject("spec"))
                    .put("revision", ledger.revision).put("records", ledger.records)
            }
            var decisions = 0
            for (revision in 0 until 9) {
                val turn = rules("collect", history())
                assertEquals(revision, turn.getInt("expectedRevision"))
                val actors = if (revision == 8) ids else listOf(ids[revision % 4])
                var call = HostChatCall()
                var scheduler = runner(handle, call)
                assertEquals(actors, scheduler.prepare(turn))
                for ((index, actor) in actors.withIndex()) {
                    if (index == 2) {
                        // Two private votes have been persisted. Drop the old call and
                        // handle, reconstruct the game from SQLite, and collect only C/D.
                        val paused = handle
                        call.cancel()
                        val spent = used()
                        val restored = db().resume()
                        handle = restored.getString("handle")
                        assertNotEquals(paused, handle)
                        assertEquals(2, restored.getJSONObject("pending").getInt("received"))
                        denied("closed") { db().edit(paused) { it.revision } }
                        val replayed = rules("collect", history())
                        check(canonicalAgentJSON(turn) == canonicalAgentJSON(replayed))
                        call = HostChatCall()
                        scheduler = runner(handle, call)
                        assertEquals(ids.drop(2), scheduler.prepare(replayed))
                        assertEquals(spent, used())
                    }
                    trace("start seat $actor")
                    vote(scheduler, call, actor)
                    trace("finish seat $actor")
                    decisions++
                    if (index < actors.lastIndex) assertNull(db().edit(handle) { it.proposal() })
                }
                val proposal = db().edit(handle) { requireNotNull(it.proposal()) }
                val choices = proposal.getJSONObject("choices")
                val events = rules("step", history().put("choices", choices)).getJSONArray("publicEvents")
                val receipt = db().edit(handle) {
                    it.commit(proposal.getString("proposalId"), revision, events)
                }
                assertEquals(revision + 1, receipt.getInt("revision"))
                val summary = JSONObject().put("revision", revision + 1).put("choices", choices)
                instrumentation.sendStatus(2, bundleOf("stream" to "SILENT_SEVEN $summary\n"))
            }
            assertEquals(12, decisions)
            assertTrue(used() in 12..14)
            // recoverGame replays every action and compares all nine public event lists.
            val completed = rules("status", history())
            assertTrue(completed.getBoolean("finished"))
            val verdict = completed.getJSONObject("result")
            assertEquals(ids.toSet(), verdict.getJSONObject("votes").keys().asSequence().toSet())
            assertEquals(9, db().finish(handle, verdict).getInt("revision"))
            assertNull(db().saved())
            val replay = db().replays().single()
            assertEquals(9, replay.steps.length())
            assertEquals("vote", replay.steps.getJSONArray(8).getJSONObject(0).getString("kind"))
            assertEquals(canonicalAgentJSON(verdict), canonicalAgentJSON(replay.result))
        } finally {
            worker.kill()
        }
    }

    @Test fun sealedBallotResumesAndCommitsOnce() = isolated {
        val first = open()
        val call = HostChatCall()
        val start = runner(first, call)
        assertEquals(ids, start.prepare(ballot()))
        val voted = JSONObject()
        ids.take(2).forEach { voted.put(it, vote(start, call, it)) }
        val spent = used()
        assertTrue(spent in 10..12)
        assertNull(db(agentId()).saved())
        assertNull(db().edit(first) { it.proposal() })

        val restored = db().resume()
        val next = restored.getString("handle")
        assertNotEquals(first, next)
        assertEquals(8, restored.getInt("revision"))
        val progress = restored.getJSONObject("pending")
        assertEquals(2, progress.getInt("received"))
        assertEquals(4, progress.getInt("total"))
        assertEquals(2, progress.length())
        assertFalse(restored.toString().contains("vote:"))
        denied("closed") { start.seat("C", catalog) }
        val resumed = runner(next, call)
        val changed = ballot()
        changed.getJSONObject("inputs").getJSONObject("A").put("observation", "changed")
        denied("stale_turn") { resumed.prepare(changed) }
        val remaining = resumed.prepare(ballot())
        assertEquals(ids.drop(2), remaining)
        assertEquals(spent, used())
        remaining.forEach { voted.put(it, vote(resumed, call, it)) }
        val proposal = db().edit(next) { requireNotNull(it.proposal()) }
        assertEquals(canonicalAgentJSON(voted), canonicalAgentJSON(proposal.getJSONObject("choices")))
        val proposalId = proposal.getString("proposalId")
        val charged = used()
        assertTrue(charged in 12..14)

        // Lost proposal reply: collecting the same turn must not ask any seat again.
        val recovered = db().resume().getString("handle")
        assertTrue(runner(recovered, call).prepare(ballot()).isEmpty())
        assertEquals(proposalId, db().edit(recovered) { requireNotNull(it.proposal()).getString("proposalId") })
        val events = JSONArray().put(JSONObject().put("kind", "vote").put("revision", 9))
        val receipt = db().edit(recovered) { it.commit(proposalId, 8, events) }
        val last = db().resume().getString("handle")
        val retry = db().edit(last) { it.commit(proposalId, 8, events) }
        assertEquals(canonicalAgentJSON(receipt), canonicalAgentJSON(retry))
        denied("stale_turn") { db().edit(last) { it.commit(proposalId, 8, JSONArray()) } }
        assertEquals(charged, used())
        repeat(2) { assertEquals(9, db().finish(last, JSONObject()).getInt("revision")) }
        assertNull(db().saved())
        val replay = db().replays().single()
        assertEquals(9, replay.steps.length())
        assertFalse(replay.steps.toString().contains("vote:"))
    }

    @Test fun cancelledResultCannotSurviveAbort() = isolated {
        val handle = open()
        val call = HostChatCall()
        val scheduler = runner(handle, call)
        scheduler.prepare(ballot())
        val seat = scheduler.seat("A", catalog)
        val (choice, ticket) = decide(scheduler, seat, call)
        val spent = used()
        assertTrue(spent in 9..10)
        // Deterministic pause after real inference but before accepting its output.
        call.cancel()
        denied("cancelled") { scheduler.accept(seat, choice, ticket) }
        denied("cancelled") { decide(scheduler, seat, call) }
        assertEquals(spent, used())
        val next = db().resume().getString("handle")
        assertEquals(ids, runner(next, HostChatCall()).prepare(ballot()))
        denied("closed") { db().abort(handle) }
        assertEquals(spent, used())
        db().abort(next)
        denied("closed") { db().resume() }
        assertNull(db().saved())
        assertTrue(db().replays().isEmpty())
    }
}
