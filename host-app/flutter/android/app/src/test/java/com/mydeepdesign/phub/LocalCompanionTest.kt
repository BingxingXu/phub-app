package com.mydeepdesign.phub

import java.io.File
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalCompanionTest {
    @get:Rule val folder = TemporaryFolder()
    private val guest = HOST_GUEST
    private val card = HostCharacter("guest-role", "游客角色", "", "一起玩", "", "natural", false)
    private val prompt = gameRequest(PromptRole.from(card, null), "破纪录了")

    @Test fun onlySavedGameChoicesOverrideTheAccountDefault() {
        val policy = CompanionAccess("a")
        val roles = listOf("builtin", "default", "chosen")
        assertEquals("chosen", policy.preferred("chosen", "default", roles))
        assertEquals("default", policy.preferred("removed", "default", roles))
        assertEquals("default", policy.preferred(null, "default", roles))
        assertEquals("builtin", policy.preferred(null, "removed", roles))
        assertNotEquals(policy.defaultRole, CompanionAccess("b").defaultRole)
        assertNotEquals(policy.policy, CompanionAccess("b").policy)
    }

    @Test fun disablingOnlyClearsThisAccountsRestorationAndOffOnInvalidatesTheOldGrant() {
        val policy = CompanionAccess("a")
        val keys = setOf("a/game/enabled", "a/game/engine", "a/game/grant", "a/second/enabled",
            "a/game/audio", "a/game", "aa/game/enabled", "b/second/enabled", policy.defaultRole)
        assertEquals(setOf("a/game/enabled", "a/game/engine", "a/game/grant", "a/second/enabled"),
            policy.grants(keys).toSet())
        assertTrue(policy.allowed(0))
        assertFalse(policy.current(0, 1))
        assertFalse(policy.current(1, 1))
        assertFalse(policy.current(0, 2))
        assertTrue(policy.current(2, 2))
    }

    @Test fun revocationBlocksNewEventsAndLateRepliesButScopedWatchIsIndependent() {
        val access = CompanionAccess("a")
        var revision = 0L
        val page = fixturePage(AgentConfig(), "a", { "a" }, { 0L })
        val calls = mutableListOf<AgentContextTurn>()
        page.bind({ calls.add(it) }, {}, allowed = { access.current(0, revision) })
        page.setForeground(true)
        page.setRole("buddy")
        assertEquals(AgentEventStatus.ACCEPTED, page.emit("one"))
        revision = 1
        assertEquals(AgentEventStatus.INACTIVE, page.emit("two"))
        revision = 2
        assertFalse(page.complete(calls.single()))
        assertEquals("inactive", page.beginDecision(1000, true).status)
        assertEquals(AgentEventStatus.INACTIVE, page.emit("three"))
        val release = page.bindScoped({}, {})
        page.setRole("watch")
        assertEquals(AgentEventStatus.STORED, page.emit("watch", silent = true))
        release()
        page.setRole("buddy")
        assertEquals(AgentEventStatus.INACTIVE, page.emit("four", silent = true))
        assertEquals(1, calls.size)
    }

    @Test fun revokingTheToggleRejectsAnInFlightSingleStep() {
        var allowed = true
        val page = fixturePage(AgentConfig(), "a", { "a" }, { 0L })
        page.bind({}, {}, allowed = { allowed })
        val ticket = page.beginDecision(1000, true)
        assertEquals("accepted", ticket.status)
        allowed = false
        assertFalse(page.finishDecision(ticket.ticket, true))
        allowed = true
        assertFalse(page.finishDecision(ticket.ticket, true))
        assertEquals("accepted", page.beginDecision(1000, true).status)
    }

    @Test fun signedInCompanionUsesLocalWithoutChangingOwnerChecks() {
        val model = Inference()
        for (runtime in listOf(CompanionRuntime.LYNX, CompanionRuntime.WEBVIEW)) {
            val route = CompanionRoute(runtime, "p", "p", { model }, selection = GameModelSelection("local"))
            assertSame(model, route.local)
            assertTrue(route.admitted(null))
            assertFalse(CompanionRoute(runtime, "p", "other", { model }, selection = GameModelSelection("local")).admitted(null))
        }
    }

    @Test fun explicitSelectionIsIndependentOfRuntimeAndInstalledWeights() {
        for (runtime in CompanionRuntime.values()) {
            val direct = Inference("direct")
            val ipc = Inference("ipc")
            val offline = CompanionRoute(runtime, "player", "player", { direct }, ipc, GameModelSelection("local"))
            assertSame(if (runtime == CompanionRuntime.GODOT) ipc else direct, offline.local)
            val custom = CompanionRoute(runtime, "player", "player", { direct }, ipc, GameModelSelection("custom"))
            assertNull(custom.local)
            val personal = card.copy(id = "local:custom")
            assertEquals(listOf(personal), custom.cards({ listOf(personal) }))
            assertTrue(runCatching { custom.generate(prompt, HostChatCall()) { error("API offline") } }.isFailure)
            assertTrue(ipc.requests.isEmpty() && direct.requests.isEmpty())
        }
    }

    @Test fun cloudInferenceStillSelectsOnlySavedCards() {
        val route = CompanionRoute(CompanionRuntime.LYNX, "p", "p", { error("unexpected inference") })
        val custom = card.copy(id = "local:custom")
        val legacy = card.copy(id = "legacy")
        val saved = companionCards(card, setOf(legacy.id, custom.id, "cached"),
            listOf(legacy, card, custom, card.copy(id = "removed")))
        assertEquals(listOf(card, legacy), saved)
        assertEquals(listOf(card), companionCards(card, emptySet(), emptyList()))
        assertEquals(listOf(card, legacy), route.cards({ owner -> assertEquals("p", owner); saved }))
        assertTrue(route.cards({ emptyList() }).isEmpty())
        val offline = CompanionRoute(CompanionRuntime.LYNX, "p", "p", { Inference() }, selection = GameModelSelection("local"))
        assertEquals(saved, offline.cards({ saved }))
    }

    @Test fun agentSelectionKeepsOnlySavedRolesWithActionVersions() {
        val remote = AgentRole(card.id, "线上名字", "v1", "persona")
        val catalog = AgentCatalog(listOf(remote, remote.copy(id = "market")), listOf("model"))
        val selected = catalog.forSavedRoles(listOf(card, card.copy(id = "unavailable")))
        assertEquals(listOf(remote.copy(name = card.name)), selected.roles)
        assertEquals(catalog.models, selected.models)
    }

    private class Inference(override val model: String? = "ready") : LocalGameInference {
        val requests = mutableListOf<String>()
        var fail = false
        override fun generate(request: JSONObject, call: HostChatCall): String {
            requests += request.toString()
            check(!fail)
            return "太棒了！"
        }
    }

    @Test fun offlineStartRestoreLegacyAndNewEventsRespectOwnerAndClose() {
        for (runtime in CompanionRuntime.values()) {
            val direct = Inference()
            val ipc = Inference()
            var signedIn: String? = null
            var now = 0L
            var auth = 0
            var cloud = 0
            val authorization = GameAuthorization("old", { auth++; error("auth") }, { "old" })
            // The app may still use an old download/storage key after logout.
            val route = CompanionRoute(runtime, "old", signedIn, { direct }, ipc)
            assertTrue(route.admitted(null))
            assertEquals(guest, route.account)
            val page = route.page(AgentConfig(), { signedIn }, { now }, ::fixtureAdmission)
            val turns = mutableListOf<AgentContextTurn>()
            var cancelled = 0
            page.setForeground(true)
            page.bind({ turn ->
                turns += turn
                val input = gameRequest(PromptRole.from(card, null), requireNotNull(turn.frame.event),
                    turn.frame.gameContext())
                assertEquals("太棒了！", route.generate(input, HostChatCall()) {
                    authorization.run { cloud++; "cloud" }
                })
            }, { cancelled++ })
            fun start() {
                val chosen = route.cards({ owner -> assertEquals(guest, owner); listOf(card) }).single()
                page.setRole(chosen.id, chosen)
            }
            start()
            assertEquals(AgentEventStatus.ACCEPTED, page.emitLegacy("得分", 20000))
            assertTrue(page.complete(turns.single()))
            page.setForeground(false)
            page.setRole(null)
            assertEquals(AgentEventStatus.INACTIVE, page.emit("hidden"))
            page.setForeground(true)
            assertFalse(route.restoreAllowed(enabled = false, active = false, granted = false))
            assertEquals(AgentEventStatus.INACTIVE, page.emitLegacy("closed", 20000))
            assertTrue(route.restoreAllowed(enabled = true, active = false, granted = false))
            start()
            now += 8000
            assertEquals(AgentEventStatus.ACCEPTED, page.emit("胜利", snapshot = JSONObject().put("hp", 2)))
            assertTrue(page.complete(turns.last()))
            now += 8000
            assertEquals(AgentEventStatus.ACCEPTED, page.emit("未完成"))
            val before = cancelled
            signedIn = "old"
            assertFalse(page.complete(turns.last()))
            assertTrue(cancelled > before)
            assertEquals(AgentEventStatus.INACTIVE, page.emit("已登录"))
            assertEquals(if (runtime == CompanionRuntime.GODOT) 0 else 3, direct.requests.size)
            assertEquals(if (runtime == CompanionRuntime.GODOT) 3 else 0, ipc.requests.size)
            assertTrue((direct.requests + ipc.requests)[1].contains("hp"))
            assertEquals(0, auth + cloud)
        }
    }

    @Test fun guestsNeverSendRepliesToOnlineSpeechOrSilentlyOptInOnNativeGameLaunch() {
        for (runtime in CompanionRuntime.values()) {
            val route = CompanionRoute(runtime, guest, null, { Inference() }, Inference())
            assertFalse(route.allowVoice(VoiceStyle.CLOUD))
            assertTrue(route.allowVoice(VoiceStyle.LTVOX))
            assertFalse(route.restoreAllowed(null, false, false))
            assertFalse(route.restoreAllowed(true, true, false))
            assertFalse(route.restoreAllowed(true, false, true))
            assertTrue(route.restoreAllowed(true, false, false))
            val signedIn = CompanionRoute(runtime, "player", "player", { Inference() }, Inference())
            assertTrue(signedIn.allowVoice(VoiceStyle.CLOUD))
        }
    }

    @Test fun unavailableAndFailedLocalInferenceNeverUseCloud() {
        for (runtime in CompanionRuntime.values()) {
            var remote = 0
            val missing = Inference(null)
            val route = CompanionRoute(runtime, guest, null, { missing }, missing)
            val failure = runCatching { route.cards({ emptyList() }) }.exceptionOrNull()
            assertEquals("local_model_unavailable", (failure as HostAgentTurnException).code)
            // A user must be able to reopen settings and stop after the model disappears.
            assertEquals(listOf(card), route.cards({ listOf(card) }, activeSettings = true))
            val failed = Inference().apply { fail = true }
            val ready = CompanionRoute(runtime, guest, null, { failed }, failed)
            assertTrue(ready.cards({ emptyList() }).isEmpty())
            assertTrue(runCatching { ready.generate(prompt, HostChatCall()) { remote++; "cloud" } }.isFailure)
            assertEquals(0, remote)
        }
    }

    @Test fun signedInCloudStartAndRestoreIgnoreLocalFilesAcrossRuntimes() {
        for (runtime in CompanionRuntime.values()) for (model in listOf(null, "installed")) {
            val ipc = Inference(model)
            val route = CompanionRoute(runtime, "user", "user", { error("local") }, ipc)
            assertNull("cloud must bypass local enable check for $runtime", route.local)
            assertEquals(listOf(card), route.cards({ listOf(card) }))
            assertEquals("cloud", route.generate(prompt, HostChatCall()) { "cloud" })
            assertTrue(ipc.requests.isEmpty())
        }
    }

    @Test fun signedInRoutesAndLogoutDoNotReusePrivateRoles() {
        for (runtime in CompanionRuntime.values()) {
            val ipc = Inference()
            var owner: String? = "account"
            val route = CompanionRoute(runtime, "account", owner, { error("unexpected direct model") }, ipc)
            assertEquals(runtime != CompanionRuntime.LYNX, route.admitted(null))
            assertTrue(route.admitted("token"))
            assertEquals("cloud",
                route.generate(prompt, HostChatCall()) { "cloud" })
            val page = route.page(AgentConfig(), { owner }, { 0L }, ::fixtureAdmission)
            page.setForeground(true)
            page.setRole("private")
            var pending: AgentContextTurn? = null
            page.bind({ pending = it }, {})
            assertEquals(AgentEventStatus.ACCEPTED, page.emit("event"))
            owner = null
            assertFalse(page.complete(requireNotNull(pending)))
            assertFalse(page.isCurrentPage())
            val mismatch = CompanionRoute(runtime, "previous", "another", { Inference() }, ipc)
            assertFalse(mismatch.admitted("token"))
        }
    }

    @Test fun onlyCurrentPageCanMountItsAvatar() {
        val stale = CompanionRoute(CompanionRuntime.LYNX, "previous", "current", { Inference() })
        val page = stale.page(AgentConfig(), { "current" }, { 0L }, ::fixtureAdmission)
        assertNull(stale.avatarOwner(page))
        assertFalse(page.isCurrentPage())
        var owner: String? = null
        val guestRoute = CompanionRoute(CompanionRuntime.LYNX, "previous", owner, { Inference() })
        val guestPage = guestRoute.page(AgentConfig(), { owner }, { 0L }, ::fixtureAdmission)
        assertEquals(guest, guestRoute.avatarOwner(guestPage))
        owner = "new"
        assertNull(guestRoute.avatarOwner(guestPage))
    }

    @Test fun restoreSurvivesEarlyResumeBackgroundAndTransientRejection() {
        val restore = LocalCompanionRestore()
        val active = JSONObject().put("ok", true).put("active", true)
        assertFalse(restore.begin(false))
        assertTrue(restore.begin(true))
        assertFalse(restore.begin(true))
        assertNull(restore.complete(false, active))
        for (code in listOf("busy", "cancelled")) {
            assertTrue(restore.begin(true))
            assertNull(restore.complete(true, JSONObject(HostCapabilityJson.errorString(code, ""))))
        }
        assertTrue(restore.begin(true))
        assertEquals(true, restore.complete(true, active))
        assertFalse(restore.begin(true))
        for (reply in listOf(JSONObject().put("ok", true).put("active", false),
                JSONObject(HostCapabilityJson.errorString("local_model_unavailable", "")))) {
            val disabled = LocalCompanionRestore()
            assertTrue(disabled.begin(true))
            assertEquals(false, disabled.complete(true, reply))
            assertFalse(disabled.begin(true))
        }
    }

    @Test fun preferredVerifiedFileThenOtherDownloadAndNoCorruptOrRemovedFile() {
        fun candidate(name: String): Pair<LocalFiles, File> {
            val file = folder.newFile(name).also { it.writeText(name) }
            val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
            return LocalFiles(name, file.length(), digest) to file
        }
        val first = candidate("first")
        val selected = candidate("preferred")
        val files = mapOf(first, selected)
        fun choose() = selectGameModel(selected.first, files.keys.toList()) { files.getValue(it) }
        assertEquals(selected, choose())
        selected.second.writeText("corrupted")
        selected.second.setLastModified(selected.second.lastModified() + 5000)
        assertEquals(first, choose())
        var calls = 0
        val direct = DirectGameInference(::choose) { request, _ ->
            calls++
            assertEquals(first.second.absolutePath, request.getString("path"))
            assertEquals("qwen", request.getString("profile"))
            assertEquals("local", request.getString("engine"))
            assertEquals(prompt.getString("event"), request.getString("event"))
            assertEquals(if (calls == 1) "companion" else "decision", request.getString("task"))
            "ok"
        }
        assertEquals(first.first.name, direct.prepare())
        assertEquals("ok", direct.generate(prompt, HostChatCall()))
        assertFalse(prompt.has("path"))
        val ballot = gameRequest(PromptRole.from(card, null), "破纪录了",
            actions = org.json.JSONArray("""[{"id":"wait","label":"等候"}]"""))
        assertEquals("ok", direct.generate(ballot, HostChatCall()))
        assertTrue(first.second.delete())
        assertNull(choose())
        assertTrue(runCatching { direct.generate(prompt, HostChatCall()) }.isFailure)
        assertEquals(2, calls)
    }
}
