package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HostAgentContextTest {
    private class Page(account: String? = "player", role: String? = "buddy", local: Boolean = false) {
        var now = 0L
        var owner = account
        var cancelled = 0
        val calls = mutableListOf<AgentContextTurn>()
        val context = fixturePage(AgentConfig(description = "static", rules = "rule"),
            agentPageOwner(account, local), { agentPageOwner(owner, local) }, { now })
        init {
            context.bind({ calls += it }, { cancelled++ })
            context.setForeground(true)
            context.setRole(role)
        }
        fun replace(raw: String) = context.replace(JSONObject(raw))
        fun emit(event: String, silent: Boolean = false, snapshot: JSONObject? = null) = context.emit(event, silent, snapshot)
        fun finish() = context.complete(calls.last())
    }

    @Test fun battleTimelineAdmitsOnlyTwoOrdinaryTurns() {
        val page = Page()
        val starts = mutableListOf<Long>()
        for (second in 1..27) {
            page.now = second * 1000L
            val state = JSONObject().put("进度", second).put("生命", 34 - second)
            when (second) {
                12 -> assertEquals(AgentEventStatus.STORED, page.emit("用掉最后一瓶药", true, state))
                15 -> assertEquals(AgentEventStatus.ACCEPTED, page.emit("血量首次低于 20%", snapshot = state))
                16 -> assertEquals(AgentEventStatus.RATE_LIMITED, page.emit("仍在战斗", snapshot = state))
                27 -> assertEquals(AgentEventStatus.ACCEPTED, page.emit("击败 Boss", snapshot = state))
                else -> page.context.replace(state)
            }
            assertEquals((34 - second).toDouble(), page.context.freeze().snapshot["生命"])
            if (page.calls.size > starts.size) {
                starts += page.now
                assertEquals(listOf("用掉最后一瓶药"), page.calls.last().frame.recentEvents)
                assertTrue(page.finish())
            }
        }
        assertEquals(listOf(15_000L, 27_000L), starts)
        assertEquals(listOf(19.0, 7.0), page.calls.map { it.frame.snapshot["生命"] })
    }

    @Test fun questionFreshnessDependsOnHowOftenTheGamePushes() {
        // Synthetic 20s replay. The player asks after each change and any scheduled push.
        fun staleQuestions(period: Int): Int {
            val page = Page()
            page.context.replace(JSONObject().put("生命", 100))
            val stale = (1..20).count { second ->
                page.now = second * 1000L
                val hp = 100 - second
                if (second % period == 0) page.context.replace(JSONObject().put("生命", hp))
                val frame = page.context.freeze("还剩多少生命？")
                val prompt = HostPromptComposer.compose(PromptRole("小雨", "队友", null), frame)
                prompt.context!!.getJSONObject("snapshot").getInt("生命") != hp
            }
            assertTrue(page.calls.isEmpty())
            return stale
        }
        assertEquals(0, staleQuestions(1))
        assertEquals(16, staleQuestions(5))
    }

    @Test fun replaceDropsMissingKeys() {
        val page = Page()
        page.replace("""{"hp":10,"level":3}""")
        val old = page.context.freeze()
        page.replace("""{"hp":2}""")
        assertEquals(setOf("hp"), page.context.freeze().snapshot.keys)
        assertEquals(setOf("hp", "level"), old.snapshot.keys)
        assertEquals(2.0, (page.context.freeze().snapshot["hp"] as Number).toDouble(), 0.0)
        repeat(100) { page.replace("""{"hp":$it}""") }
        assertTrue(page.calls.isEmpty())
    }

    @Test fun localReplyUsesSourceAtAdmissionEvenWhenPushArrivesDuringPull() {
        val page = Page(account = null, local = true)
        val ids = mutableListOf<Long>()
        page.context.attachPull({ ids += it }, { _, _ -> })
        page.context.registerPull(true)
        assertEquals(AgentEventStatus.ACCEPTED, page.context.emitLegacy("分数 100", 1000))
        page.replace("""{"score":100}""")
        page.context.resolvePull(ids.single(), null)
        val reply = "恭喜通关！"
        assertEquals("", page.calls.single().localReply(reply))
        assertTrue(page.finish())
        page.now = 8000
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("玩家通关"))
        page.context.resolvePull(ids.last(), null)
        assertEquals(reply, page.calls.last().localReply(reply))
        assertEquals(80, page.calls.last().localReply("好".repeat(81)).length)
    }

    @Test fun whitespaceEventsRejectBeforeApplyingSnapshotOrConsumingBudget() {
        val page = Page()
        page.replace("""{"hp":2}""")
        val before = page.context.freeze()
        for (silent in listOf(false, true)) {
            for (text in listOf(" \t\n", "\u0085", "\u00a0\u2007\u202f", "\u2028\u2029\u3000")) {
                val error = runCatching { page.emit(text, silent, JSONObject().put("hp", 9)) }.exceptionOrNull()
                assertEquals("invalid_argument", (error as? AgentContextException)?.code)
                assertEquals(before, page.context.freeze())
            }
        }
        assertTrue(page.calls.isEmpty())
        assertEquals(AgentEventStatus.ACCEPTED, page.emit(" 通关 \u0085"))
        assertEquals(" 通关 \u0085", page.calls.single().frame.event)
    }

    @Test fun invalidBatchIsAtomic() {
        val page = Page()
        page.replace("""{"hp":2}""")
        val before = page.context.freeze()
        val result = runCatching { page.emit("", snapshot = JSONObject("""{"hp":9}""")) }
        assertEquals("invalid_argument", (result.exceptionOrNull() as AgentContextException).code)
        assertEquals(before, page.context.freeze())
        assertTrue(runCatching { page.emit("attack", snapshot = JSONObject("""{"nested":{}}""")) }.isFailure)
        assertEquals(before, page.context.freeze())
        assertTrue(page.calls.isEmpty())
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("attack"))
    }

    @Test fun silentExpires() {
        val page = Page()
        assertEquals(AgentEventStatus.STORED, page.emit("one", silent = true))
        assertEquals(AgentEventStatus.STORED, page.emit("two", silent = true))
        assertEquals(AgentEventStatus.STORED, page.emit("three", silent = true))
        assertEquals(AgentEventStatus.STORED, page.emit("three", silent = true))
        assertEquals(listOf("two", "three"), page.context.freeze().recentEvents)
        page.now = 30_000
        assertTrue(page.context.freeze().recentEvents.isEmpty())
        assertTrue(page.calls.isEmpty())
    }

    @Test fun oneCallPerWindow() {
        val page = Page()
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("first"))
        assertTrue(page.finish())
        page.now = 7999
        assertEquals(AgentEventStatus.RATE_LIMITED, page.emit("second"))
        page.now = 8000
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("third"))
        assertEquals(listOf("first", "third"), page.calls.map { it.frame.event })
    }

    @Test fun staleReplyAfterReset() {
        val page = Page()
        page.replace("""{"hp":1}""")
        page.emit("old")
        val first = page.calls.single()
        page.replace("{}")
        assertFalse(page.context.complete(first))
        assertTrue(page.context.freeze().snapshot.isEmpty())
        assertEquals(1, page.cancelled)
        page.now = 7999
        assertEquals(AgentEventStatus.RATE_LIMITED, page.emit("new"))
        page.now = 8000
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("new"))
        assertFalse(page.context.complete(first))
        assertTrue(page.finish())
    }

    @Test fun busyKeepsSnapshotWithoutQueuingOrChangingFrozenFrame() {
        val page = Page()
        page.emit("first", snapshot = JSONObject("""{"hp":7}"""))
        page.now = 8000
        assertEquals(AgentEventStatus.BUSY, page.emit("second", snapshot = JSONObject("""{"hp":2}""")))
        assertEquals(7, (page.calls.single().frame.snapshot["hp"] as Number).toInt())
        assertEquals(2, (page.context.freeze().snapshot["hp"] as Number).toInt())
        assertTrue(page.finish())
        assertEquals(1, page.calls.size)
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("third"))
    }

    @Test fun expiredReplacedAndRevokedTurnsCannotDeliverOrConsumeAnotherTicket() {
        val page = Page()
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("old"))
        page.now = page.calls.single().deadlineMs
        assertFalse(page.finish())
        val first = page.context.beginDecision(1000, true)
        assertEquals("accepted", first.status)
        assertEquals(AgentEventStatus.BUSY, page.emit("busy"))
        page.now = first.deadlineMs
        val next = page.context.beginDecision(1000, true)
        assertTrue(next.ticket > first.ticket)
        assertFalse(page.context.finishDecision(first.ticket, true))
        assertFalse(page.context.finishDecision(next.ticket, false))
        assertFalse(page.context.finishDecision(next.ticket, true))
        val revoked = page.context.beginDecision(1000, true)
        page.context.cancelDecision()
        assertFalse(page.context.finishDecision(revoked.ticket, true))
        val fresh = page.context.beginDecision(1000, true)
        assertTrue(page.context.finishDecision(fresh.ticket, true))
        assertFalse(page.context.finishDecision(fresh.ticket, true))
    }

    @Test fun closedAndHiddenPagesDoNotRequeueOrAcceptLateReplies() {
        val first = Page()
        first.emit("first")
        first.context.setForeground(false)
        first.now = 8000
        assertEquals(AgentEventStatus.INACTIVE, first.emit("hidden", silent = true))
        first.context.destroy()
        val second = Page()
        second.emit("second")
        assertFalse(first.finish())
        assertFalse(second.context.complete(first.calls.single()))
        assertTrue(second.finish())
        assertEquals(1, first.calls.size)
        assertTrue(first.context.freeze().recentEvents.isEmpty())
        assertEquals(AgentConfig(), first.context.freeze().config)
    }

    @Test fun pauseClearsStateAndKeepsRateLimit() {
        val page = Page()
        page.emit("silent", silent = true)
        page.emit("first", snapshot = JSONObject().put("hp", 1))
        page.context.setForeground(false)
        assertFalse(page.finish())
        assertTrue(page.context.freeze().snapshot.isEmpty())
        assertTrue(page.context.freeze().recentEvents.isEmpty())
        page.context.setForeground(true)
        assertEquals(AgentEventStatus.RATE_LIMITED, page.emit("early"))
        page.now = 8000
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("next"))
    }

    @Test fun disabledRoleAndMissingAccountAreInactive() {
        val guest = Page(account = null)
        assertEquals(AgentEventStatus.INACTIVE, guest.context.emitLegacy("guest", 20_000))
        assertEquals(AgentEventStatus.INACTIVE, guest.emit("guest"))
        val cloudGuest = Page(account = HOST_GUEST)
        assertEquals(AgentEventStatus.INACTIVE, cloudGuest.context.emitLegacy("guest", 20_000))
        assertEquals(AgentEventStatus.INACTIVE, cloudGuest.emit("guest"))
        assertTrue(cloudGuest.calls.isEmpty())
        val page = Page(role = null)
        page.replace("""{"hp":4}""")
        assertEquals(AgentEventStatus.INACTIVE, page.emit("disabled", silent = true))
        assertTrue(page.context.freeze().recentEvents.isEmpty())
        page.context.setRole("buddy")
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("first"))
        page.context.setRole(null)
        assertFalse(page.finish())
        page.now = 8000
        page.context.setRole("other")
        assertTrue(page.context.freeze().snapshot.isEmpty())
        assertEquals(1, page.calls.size)
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("second"))
    }

    @Test fun localGuestKeepsLocalCompanionAndGuestLoginCancelsOldPage() {
        val page = Page(account = HOST_GUEST, local = true)
        // No login and no remembered ID resolves to the same trusted local guest owner.
        page.owner = null
        assertEquals(AgentEventStatus.ACCEPTED, page.context.emitLegacy("legacy", 20_000))
        assertTrue(page.finish())
        page.now = 7999
        assertEquals(AgentEventStatus.RATE_LIMITED, page.emit("too early"))
        page.now = 8000
        page.context.init(JSONObject().put("version", 1).put("description", "guest configuration"))
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("next", snapshot = JSONObject().put("hp", 1)))
        assertEquals("guest configuration", page.calls.last().frame.config.description)
        page.owner = "signed-in-player"
        assertFalse(page.finish())
        assertEquals(AgentConfig(), page.context.freeze().config)
        assertTrue(page.context.freeze().snapshot.isEmpty())
        assertEquals(1, page.cancelled)
        assertEquals(AgentEventStatus.INACTIVE, page.emit("old guest page"))
        val signedInPage = Page(account = "signed-in-player", local = true)
        assertEquals(AgentEventStatus.ACCEPTED, signedInPage.emit("new page"))
        assertFalse(signedInPage.context.complete(page.calls.last()))
        assertTrue(signedInPage.finish())
    }

    @Test fun accountChangeAndRoleSwitchInvalidateStateAndCallbacks() {
        val page = Page()
        page.context.init(JSONObject("""{"version":1,"description":"runtime"}"""))
        page.emit("old", snapshot = JSONObject("""{"hp":3}"""))
        page.context.setRole("other")
        assertFalse(page.finish())
        assertTrue(page.context.freeze().snapshot.isEmpty())
        assertEquals("runtime", page.context.freeze().config.description)
        page.now = 8000
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("new"))
        page.owner = "different-player"
        assertFalse(page.finish())
        assertEquals(AgentConfig(), page.context.freeze().config)
        assertTrue(page.context.freeze().snapshot.isEmpty())
    }

    @Test fun sharedSnapshotAndEventBoundaries() {
        val fixture = JSONObject(javaClass.getResource("/context-v1.json")!!.readText())
        val page = Page()
        val unicode = fixture.getJSONObject("unicodeBoundary")
        page.context.replace(unicode.getJSONObject("context"))
        assertEquals(AgentEventStatus.ACCEPTED, page.context.emit(unicode.getJSONObject("event")))
        for (name in listOf("contextKeyCount", "jsonBoundary")) {
            val boundary = fixture.getJSONObject(name)
            page.context.replace(boundary.getJSONObject("accepted"))
            val before = page.context.freeze()
            val failure = runCatching { page.context.replace(boundary.getJSONObject("rejected")) }.exceptionOrNull()
            assertEquals("too_large", (failure as AgentContextException).code)
            assertEquals(before, page.context.freeze())
        }
        val keys = fixture.getJSONArray("reservedKey")
        for (index in 0 until keys.length()) {
            assertEquals("invalid_argument", (runCatching {
                page.context.replace(JSONObject().put(keys.getString(index), 1))
            }.exceptionOrNull() as AgentContextException).code)
        }
    }

    @Test fun configMergesAgainstStaticAndRejectsOversizeCombinedResult() {
        val page = Page()
        page.context.init(JSONObject("""{"version":1,"description":"new","rules":""}"""))
        assertEquals(AgentConfig(description = "new"), page.context.freeze().config)
        page.context.init(JSONObject("""{"version":1,"instructions":"hint"}"""))
        assertEquals(AgentConfig(description = "static", rules = "rule", instructions = "hint"), page.context.freeze().config)
        val before = page.context.freeze()
        val error = runCatching {
            page.context.init(JSONObject().put("version", 1).put("instructions", "😀".repeat(1000)))
        }.exceptionOrNull() as AgentContextException
        assertEquals("too_large", error.code)
        assertEquals(before, page.context.freeze())
    }

    @Test fun scopedWatchEventsRespectConsentCancellationAndRestorePreviousHandler() {
        val page = Page()
        val watch = mutableListOf<AgentContextTurn>()
        var cancelled = 0
        val release = page.context.bindScoped({ watch += it }, { cancelled++ })
        assertEquals(AgentEventStatus.INACTIVE, page.emit("home"))
        page.context.setRole("watch")
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("home", snapshot = JSONObject().put("seconds", 90)))
        assertEquals(90, (watch.single().frame.snapshot["seconds"] as Number).toInt())
        assertTrue(page.calls.isEmpty())
        page.replace("{}")
        assertFalse(page.context.complete(watch.single()))
        assertEquals(1, cancelled)
        assertEquals(AgentEventStatus.RATE_LIMITED, page.emit("search"))
        page.now += 8000
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("search"))
        release()
        assertFalse(page.context.complete(watch.last()))
        assertEquals(AgentEventStatus.INACTIVE, page.emit("search"))
        page.now += 8000
        page.context.setRole("buddy")
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("back"))
        assertEquals("back", page.calls.single().frame.event)
    }
}
