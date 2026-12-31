package com.mydeepdesign.phub

import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Real Rig + llama.cpp, with isolated test seats and an in-memory host ledger. */
class RigGameDeviceTest {
    private fun pinned(): Pair<LocalFiles, File> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && BuildConfig.PHUB_RIG && context.packageName.endsWith(".minigametest"))
        val model = LocalFiles.qwen
        val file = listOf(model.file(context), File(context.cacheDir, "rig-qw08.gguf"))
            .firstOrNull(model::verified) ?: error("Install the pinned Qwen Q4_K_M.gguf in no_backup/llm")
        return model to file
    }

    private fun provider(spec: Pair<LocalFiles, File> = pinned()): DirectGameInference =
        DirectGameInference({ spec }).also { assertEquals(spec.first.name, it.prepare()) }

    @Test fun signedTurnPreservesGrant() {
        check(BuildConfig.DEBUG && InstrumentationRegistry.getInstrumentation()
            .targetContext.packageName.endsWith(".minigametest"))
        var calls = 0
        val response = JSONObject().put("callId", "original").put("choice", "left")
        val actual = rigStructuredTurn("one authorized request", HostChatCall()) {
            calls++
            response
        }
        assertSame(response, actual)
        assertEquals(1, calls)
    }

    @Test fun rustGameSessions() {
        // No model file or network required. Exercise the actual JNI state machine.
        check(BuildConfig.DEBUG && BuildConfig.PHUB_RIG)
        var now = 0L
        var owner = "player"
        val page = HostAgentContext(AgentConfig(), owner, { owner }, { now })
        val calls = mutableListOf<AgentContextTurn>()
        page.bind({ calls.add(it) }, {})
        page.setRole("buddy")
        page.setForeground(true)
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("start"))
        assertEquals("busy", page.beginDecision(1000L, true).status)
        page.setForeground(false)
        page.setForeground(true)
        assertFalse(page.complete(calls.single()))
        assertEquals(AgentEventStatus.RATE_LIMITED, page.emit("again"))
        now = 8000
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("next"))
        now = calls.last().deadlineMs
        assertFalse(page.complete(calls.last()))
        val first = page.beginDecision(1000L, true)
        assertEquals("accepted", first.status)
        page.cancelDecision()
        val second = page.beginDecision(1000L, true)
        assertTrue(second.ticket > first.ticket)
        assertFalse(page.finishDecision(first.ticket, true))
        assertFalse(page.finishDecision(second.ticket, false))
        assertFalse(page.finishDecision(second.ticket, true))
        val late = page.beginDecision(1000L, true)
        now = late.deadlineMs
        assertFalse(page.finishDecision(late.ticket, true))
        val current = page.beginDecision(1000L, true)
        assertTrue(page.finishDecision(current.ticket, true))
        assertFalse(page.finishDecision(current.ticket, true))
        val lost = page.beginDecision(1000L, true)
        owner = "other"
        assertFalse(page.finishDecision(lost.ticket, true))

        val turn = GodotTurn()
        val state = JSONObject("""{"publicStateVersion":2,"seq":1,"paused":false,"weather":"rain","actions":[]}""")
        assertTrue(turn.accept(state))
        state.put("seq", 2).put("paused", true)
            .put("actions", JSONArray("""[{"id":"wait","label":"等候"}]"""))
        assertFalse(turn.accept(state))
        state.put("observation", "雨还没有停")
        assertFalse(turn.accept(state.put("publicStateVersion", 3)))
        state.put("publicStateVersion", 2)
        assertFalse(turn.accept(state.put("nested", JSONObject())))
        state.remove("nested")
        assertFalse(turn.accept(state.put("paused", "true")))
        state.put("paused", true)
        assertFalse(turn.accept(state.put("seq", 9007199254740992L)))
        assertTrue(turn.accept(state.put("seq", 2)))
        assertFalse(turn.consume(2, "wait", false))
        assertFalse(turn.consume(2, "wait", true))
        assertTrue(turn.accept(state.put("seq", 3)))
        assertFalse(turn.consume(2, "wait", true))
        assertFalse(turn.consume(3, "retry", true))
        assertTrue(turn.consume(3, "wait", true))
        assertFalse(turn.consume(3, "wait", true))
        assertTrue(turn.accept(state.put("seq", 4)))
        assertFalse(turn.accept(state.put("seq", 3)))
        assertFalse(turn.consume(4, "wait", true))

        val legacy = JSONObject("""{"phase":"end","seq":5,"paused":true,"score":0,"actions":[{"id":"retry"}]}""")
        assertFalse(turn.accept(legacy.put("score", "NaN")))
        assertFalse(turn.accept(legacy.put("score", 0).put("actions", JSONArray("""[{"id":"/exit"}]"""))))
        assertFalse(turn.accept(legacy.put("actions", JSONArray("""[{"id":"retry"},{"id":"retry"}]"""))))
        legacy.put("actions", JSONArray("""[{"id":"retry"}]"""))
        assertTrue(turn.accept(legacy.put("paused", false)))
        assertFalse(turn.consume(5, "retry", true))
        assertTrue(turn.accept(legacy.put("seq", 6).put("paused", true)))
        turn.resume()
        assertFalse(turn.consume(6, "retry", true))
        assertTrue(turn.accept(legacy.put("seq", 7)))
        assertTrue(turn.consume(7, "retry", true))
        assertFalse(turn.consume(7, "retry", true))
        val scores = mutableListOf<String>()
        MiniGameFeedback({ scores.add(it) }, { fail("legacy score requested a model") }).apply {
            enabled = true
            showProgress(legacy)
            showProgress(state)
        }
        assertEquals(listOf("本局得分 0"), scores)
    }

    @Test fun rustGameTurns() {
        val spec = pinned()
        val local = provider(spec)
        val role = PromptRole("小雨", "用简短中文鼓励玩家。", null)
        val sockets = ParcelFileDescriptor.createSocketPair()
        val server = RigGamePipe.server(sockets[0], "local", spec, { true }, null)
        val ipc = RigGamePipe.client(sockets[1], local.model)
        try {
            val actions = JSONArray("""[{"id":"move_left","label":"向左移动"}]""")
            for (runtime in listOf(CompanionRuntime.LYNX, CompanionRuntime.GODOT)) {
                val route = CompanionRoute(runtime, HOST_GUEST, null, {
                    check(runtime == CompanionRuntime.LYNX)
                    local
                }, ipc)
                val page = route.page(AgentConfig(rules = "收集三颗星星"), { null }, { 1000L })
                var accepted: AgentContextTurn? = null
                page.bind({ accepted = it }, {})
                page.setRole("buddy")
                page.setForeground(true)
                assertEquals(AgentEventStatus.ACCEPTED, page.emit("我拿到了第一颗星星！",
                    snapshot = JSONObject().put("stars", 1)))
                val turn = requireNotNull(accepted)
                assertEquals(AgentEventStatus.BUSY, page.emit("still busy"))
                val request = gameRequest(role, requireNotNull(turn.frame.event), turn.frame.gameContext())
                val text = route.generate(request, HostChatCall()) { error("unexpected cloud fallback") }
                assertTrue(text.isNotBlank() && page.complete(turn))
                assertEquals(AgentEventStatus.RATE_LIMITED, page.emit("too soon"))
                val grant = page.beginDecision(30_000L, true)
                assertEquals("accepted", grant.status)
                val decision = gameRequest(role, "左边有星星。", actions = actions)
                val id = route.generate(decision, HostChatCall()) { error("unexpected cloud fallback") }
                assertEquals("move_left", id)
                assertTrue(page.finishDecision(grant.ticket, true))
                val state = JSONObject().put("publicStateVersion", 2).put("seq", 1).put("paused", true)
                    .put("observation", "左边有星星。").put("actions", actions)
                val authorization = GodotTurn()
                assertTrue(authorization.accept(state))
                assertFalse(authorization.consume(1, "move_right", true))
                assertTrue(authorization.consume(1, id, true))
                assertFalse(authorization.consume(1, id, true))
                page.destroy()
                android.util.Log.i("RigGameTest", "$runtime Qwen chars=" + text.length + " action=$id")
            }
            val bad = JSONArray("""[{"id":"move left","label":"向左移动"}]""")
            val invalid = runCatching {
                ipc.generate(gameRequest(role, "局面", actions = bad), HostChatCall())
            }.exceptionOrNull()
            assertEquals("invalid_actions", (invalid as HostAgentTurnException).code)
            val illegal = runCatching {
                RigGame(HostChatCall()) { "2" }.turn(gameRequest(role, "局面", actions = actions)
                    .put("engine", "custom"))
            }.exceptionOrNull()
            assertEquals("invalid_choice", (illegal as HostAgentTurnException).code)
            val cancel = HostChatCall()
            val worker = Thread { Thread.sleep(50); cancel.cancel() }
            worker.start()
            val cancelled = runCatching {
                ipc.generate(gameRequest(role, "请用一段话鼓励玩家。"), cancel)
            }.exceptionOrNull()
            worker.join()
            assertTrue("cancelled game returned a choice", cancelled is HostChatCancelledException)
            val next = gameRequest(role, "局面", actions = actions)
            assertEquals("move_left", ipc.generate(next, HostChatCall()))
        } finally {
            ipc.close()
            server.close()
        }
    }

    @Test fun remotePipeCancellation() {
        check(BuildConfig.DEBUG && InstrumentationRegistry.getInstrumentation()
            .targetContext.packageName.endsWith(".minigametest"))
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val sockets = ParcelFileDescriptor.createSocketPair()
        val sent = java.util.concurrent.atomic.AtomicInteger()
        val server = RigGamePipe.server(sockets[0], "custom", null, { true }) { message, call ->
            check(message.input.contains("星星"))
            if (sent.incrementAndGet() == 1) {
                entered.countDown()
                val until = android.os.SystemClock.elapsedRealtime() + 10_000L
                while (!call.isCancelled && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(10)
                if (call.isCancelled) interrupted.countDown()
                throw HostChatCancelledException()
            }
            "继续加油"
        }
        val ipc = RigGamePipe.client(sockets[1], null)
        try {
            val packet = gameRequest(PromptRole("小雨", "队友", null), "拿到星星！")
            val call = HostChatCall()
            val first = FutureTask { runCatching { ipc.generate(packet, call) }.exceptionOrNull() }
            Thread(first, "rig-cancel-fixture").start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            call.cancel()
            assertTrue(interrupted.await(5, TimeUnit.SECONDS))
            assertTrue(first.get(5, TimeUnit.SECONDS) is HostChatCancelledException)
            assertEquals("继续加油", ipc.generate(packet, HostChatCall()))
            val forbidden = JSONObject(packet.toString()).put("engine", "local").put("path", "/tmp/invalid")
            assertTrue(runCatching { ipc.generate(forbidden, HostChatCall()) }.isFailure)
            assertEquals(2, sent.get())
        } finally {
            ipc.close()
            server.close()
        }
    }

    @Test fun twoSeats() {
        val local = provider()
        val model = LocalFiles.qwen
        val roles = listOf(AgentRole("A", "阿青", "1"), AgentRole("B", "小白", "1"))
        val catalog = AgentCatalog(roles, emptyList()).withGameProviders(model.name)
        val spec = JSONObject("""{"protocolVersion":1,"seed":1,"expressions":["action","lines"],
            "budget":{"ttlMs":60000,"maxRequests":2},"rulesVersion":"v1",
            "seats":[{"seatId":"A","controller":"agent"},{"seatId":"B","controller":"agent"}]}""")
        val grant = agentGrant("本地决策", roles.associateBy { it.id }, RIG_GAME_PREFIX + model.name,
            true, System.currentTimeMillis() + 60000)
        val ledger = AgentLedger(JSONObject().put("spec", spec).put("grant", grant))
        val scheduler = AgentScheduler({ it(ledger) }, { true })
        val turn = JSONObject("""{"turnId":"turn-1","expectedRevision":0,"actors":["A","B"],"inputs":{
            "A":{"observation":"在本席选择一个动作，只回复数字编号。","actions":[{"id":"search","label":"搜索"},{"id":"wait","label":"等候"}]},
            "B":{"observation":"在本席选择一个台词，只回复数字编号。","expression":"lines","actions":[{"id":"tell","label":"陈述","lineIds":["B1","B2"]}]}
        }}""")
        for (id in scheduler.prepare(turn)) {
            val seat = scheduler.seat(id, catalog)
            var ticket: String? = null
            val choice = RigSeatChoices(seat.input).decide(PromptRole(requireNotNull(seat.role).name, "玩家", null),
                null, false, HostChatCall(), local, { true }) { ticket = scheduler.reserve(seat) }
            scheduler.accept(seat, choice, ticket)
            if (id == "A") assertNull(ledger.proposal())
        }
        assertEquals(2, ledger.data.getInt("used"))
        val proposal = requireNotNull(ledger.proposal())
        val proposalId = proposal.getString("proposalId")
        val receipt = ledger.commit(proposalId, 0, JSONArray())
        val restored = AgentLedger(JSONObject(ledger.data.toString()))
        assertEquals(receipt.toString(), restored.commit(proposalId, 0, JSONArray()).toString())
        assertEquals(1, restored.revision)
        assertEquals(2, restored.data.getInt("used"))
    }
}
