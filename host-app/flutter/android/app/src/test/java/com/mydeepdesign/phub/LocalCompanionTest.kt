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
    private val prompt = HostPromptComposer.compose(PromptRole.from(card, null), PromptTask.COMPANION,
        AgentFrame(AgentConfig(), emptyMap(), emptyList(), "破纪录了"))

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
        override fun generate(prompt: HostPromptInput, call: HostChatCall, decision: Boolean): String {
            requests += prompt.user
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
            val page = route.page(AgentConfig(), { signedIn }, { now })
            val turns = mutableListOf<AgentContextTurn>()
            var cancelled = 0
            page.setForeground(true)
            page.bind({ turn ->
                turns += turn
                val input = HostPromptComposer.compose(PromptRole.from(card, null), PromptTask.COMPANION, turn.frame)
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
            assertEquals(runtime == CompanionRuntime.LYNX, route.restoreAllowed(null, false, false))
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
            val page = route.page(AgentConfig(), { owner }, { 0L })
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
        val page = stale.page(AgentConfig(), { "current" }, { 0L })
        assertNull(stale.avatarOwner(page))
        assertFalse(page.isCurrentPage())
        var owner: String? = null
        val guestRoute = CompanionRoute(CompanionRuntime.LYNX, "previous", owner, { Inference() })
        val guestPage = guestRoute.page(AgentConfig(), { owner }, { 0L })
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
        val direct = DirectGameInference(::choose) { file, request, limit ->
            calls++
            assertEquals(first.second, file)
            assertEquals(prompt.user, request.messages.single().content)
            assertEquals(if (request.gameTask == PromptTask.DECISION) 16 else 64, limit)
            "ok"
        }
        assertEquals(first.first.name, direct.prepare())
        assertEquals("ok", direct.generateWithBudget(prompt, HostChatCall()))
        assertEquals("ok", direct.generateWithBudget(prompt.copy(task = PromptTask.DECISION), HostChatCall()))
        assertTrue(first.second.delete())
        assertNull(choose())
        assertTrue(runCatching { direct.generateWithBudget(prompt, HostChatCall()) }.isFailure)
        assertEquals(2, calls)
    }
}
