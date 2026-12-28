package com.mydeepdesign.phub

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import java.lang.reflect.InvocationTargetException
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

class BusinessConversationTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val account = UUID.randomUUID().toString()
    private val home = HostChatLimits.SCOPE_HOME
    private val store by lazy { HostChatStore.get(app) }
    private val builtin by lazy { BuiltinRole.card(app) }

    @Before fun requireSandbox() {
        assumeTrue(BuildConfig.PHUB_FLUTTER_HOST &&
            app.packageName in setOf("com.mydeepdesign.phub.community.minigametest",
                "com.mydeepdesign.phub.community.parity.minigametest"))
    }

    // The optional Flutter source set is absent from legacy native test builds.
    private inner class Threads(accountId: String) {
        private val ownerType = app.classLoader.loadClass("com.mydeepdesign.phub.HostOwner")
        private val type = app.classLoader.loadClass("com.mydeepdesign.phub.BusinessThreads")
        private val owner = ownerType.getConstructor(String::class.java, String::class.java)
            .newInstance(accountId, accountId)
        private val threads = type.getConstructor(Context::class.java, ownerType).newInstance(app, owner)

        @Suppress("UNCHECKED_CAST")
        fun rows() = type.getMethod("conversations").invoke(threads) as List<Map<String, Any>>

        fun call(op: String, args: Map<String, *>) =
            type.getMethod(op, Map::class.java).invoke(threads, args)

        fun rejectReplay(args: Map<String, *>) {
            val error = assertThrows(InvocationTargetException::class.java) { call("replayMessage", args) }
            assertEquals("invalid", error.cause?.message)
        }

        fun reject(args: Map<String, *>) {
            for (op in listOf("resolve", "history", "clear")) {
                val error = assertThrows(InvocationTargetException::class.java) { call(op, args) }
                assertEquals("invalid", error.cause?.message)
            }
        }
    }

    @Test fun visibleRolesNewestFirstWithBoundedPreviewsAndIsolatedSessions() {
        val other = UUID.randomUUID().toString()
        val library = RoleLibrary(app, account)
        val local = builtin.copy(id = "local:$account", persona = "private prompt")
        val missing = builtin.copy(id = "missing:$account")
        val session = HostChatLimits.newSession()
        val malformed = HostChatLimits.SESSION_PREFIX + "not-a-uuid"
        val game = HostChatLimits.scopeForApp("test")
        val now = 1_800_000_000_000L
        val preview = "⭐".repeat(160)
        val threads = Threads(account)
        val role = mapOf("role" to builtin.id)
        try {
            library.keepIfMissing(local)
            store.appendTurn(account, home, builtin, "older", "old", now)
            store.appendTurn(account, home, local, "question", "local", now + 10)
            store.appendTurn(account, home, builtin, "newer", preview + "excluded", now + 20)
            store.appendTurn(account, home, missing, null, "missing", now + 30)
            store.appendTurn(account, session, builtin, null, "session", now + 40)
            store.appendTurn(account, game, builtin, null, "game", now + 50)
            store.appendTurn(other, session, builtin, null, "other", now + 60)
            store.appendTurn(account, malformed, builtin, null, "malformed", now + 70)
            val rows = threads.rows()
            val token = rows.first().getValue("thread") as String
            assertTrue(token.isNotBlank())
            assertNotEquals(session.removePrefix(HostChatLimits.SESSION_PREFIX), token)
            val args = role + ("thread" to token)
            assertEquals(listOf(
                args + mapOf("text" to "session", "updatedAt" to now + 41),
                mapOf("role" to builtin.id, "text" to preview, "updatedAt" to now + 21),
                mapOf("role" to local.id, "text" to "local", "updatedAt" to now + 11),
            ), rows)
            assertEquals(rows, threads.rows())
            assertEquals(listOf(mapOf("role" to "assistant", "text" to "session")),
                threads.call("history", args))
            val replay = args + ("text" to "session")
            assertEquals(builtin.id to "session", threads.call("replayMessage", replay))
            val exact = preview + "excluded"
            assertEquals(builtin.id to exact, threads.call("replayMessage", role + ("text" to exact)))
            for (bad in listOf("", null, 123, preview, "newer", "session", "old ", "game", "missing")) {
                threads.rejectReplay(role + ("text" to bad))
            }
            threads.rejectReplay(args + ("text" to "other"))
            threads.rejectReplay(replay + ("role" to local.id))
            threads.rejectReplay(replay + ("thread" to session))
            val secondOwner = Threads(other)
            secondOwner.rejectReplay(replay)
            assertNotEquals(token, secondOwner.rows().single()["thread"])
            secondOwner.reject(args)
            Threads(account).reject(args)
            threads.reject(args + ("role" to local.id))
            for (bad in listOf("", null, 123, game, home, session, malformed, UUID.randomUUID().toString())) {
                threads.reject(role + ("thread" to bad))
            }
            threads.call("clear", args)
            threads.rejectReplay(replay)
            threads.reject(args)
            assertTrue(store.history(account, session, builtin.id).isEmpty())
            assertEquals(4, store.history(account, home, builtin.id).size)
            assertEquals("game", store.history(account, game, builtin.id).single().content)
            assertEquals("other", store.history(other, session, builtin.id).single().content)
            threads.call("clear", role)
            val localRole = mapOf("role" to local.id)
            val draft = threads.call("newThread", localRole)
            app.getSharedPreferences("chat-settings", 0).edit()
                .putStringSet("removed-$account", setOf(local.id)).apply()
            threads.reject(localRole + ("thread" to draft))
            threads.reject(localRole)
            assertTrue(threads.rows().isEmpty())

            // The archive API accepts only immutable, engine-issued snapshots.
            val history = BusinessThreads(app, HostOwner(account, account))
            val archive = history.allConversations()
            assertEquals(setOf("local", "missing"), archive.map { it["text"] }.toSet())
            assertTrue(archive.all { "role" !in it && "thread" !in it })
            val lost = archive.single { it["text"] == "missing" }
            val request = mapOf("archive" to lost.getValue("archive"), "role" to builtin.id)
            assertThrows(BusinessFailure::class.java) {
                BusinessThreads(app, HostOwner(other, other)).changeConversation(request, false)
            }
            store.appendTurn(account, home, missing, null, "updated", now + 80)
            assertThrows(HostChatInputException::class.java) { history.changeConversation(request, false) }
            val updated = history.allConversations().single { it["text"] == "updated" }
            val move = request + ("archive" to updated.getValue("archive"))
            val target = role + ("thread" to history.changeConversation(move, false))
            try {
                assertEquals(listOf("missing", "updated"), history.history(target).map { it["text"] })
                assertTrue(store.history(account, home, missing.id).isEmpty())
                assertThrows(BusinessFailure::class.java) { history.changeConversation(move, false) }
                val removed = history.allConversations().single { it["text"] == "local" }
                history.changeConversation(removed, true)
                assertTrue(store.history(account, home, local.id).isEmpty())
                assertEquals("game", store.history(account, game, builtin.id).single().content)
            } finally {
                history.clear(target)
            }
        } finally {
            for (card in listOf(builtin, local, missing)) store.clearThread(account, home, card.id)
            for (scope in listOf(session, game, malformed)) store.clearThread(account, scope, builtin.id)
            store.clearThread(other, session, builtin.id)
            val edit = app.getSharedPreferences("home_role_profiles", 0).edit()
            library.remove(edit, local.id)
            edit.apply()
            app.getSharedPreferences("chat-settings", 0).edit().remove("removed-$account").apply()
        }
    }

    @Test fun draftIsReusableUntilFirstWriteAndRevokedOnClear() {
        val threads = Threads(account)
        val role = mapOf("role" to builtin.id)
        val first = threads.call("newThread", role) as String
        assertTrue(first.isNotBlank())
        assertEquals(first, threads.call("newThread", role))
        val draft = role + ("thread" to first)
        assertEquals(emptyList<Any>(), threads.call("history", draft))
        assertTrue(threads.rows().isEmpty())
        Threads(account).reject(draft)
        threads.call("clear", draft)
        threads.reject(draft)

        val token = threads.call("newThread", role) as String
        assertNotEquals(first, token)
        val args = role + ("thread" to token)
        val target = threads.call("resolve", args)
        val key = target.javaClass.getMethod("getKey").invoke(target) as ThreadKey
        assertEquals(account, key.account)
        assertEquals(builtin.id, key.character)
        assertTrue(key.scope.startsWith(HostChatLimits.SESSION_PREFIX))
        assertEquals(false, target.javaClass.getMethod("getExisting").invoke(target))
        try {
            store.appendTurn(account, key.scope, builtin, "prompt", "reply", 100)
            assertEquals(token, threads.rows().single()["thread"])
            assertNotEquals(token, threads.call("newThread", role))
            assertEquals(true, target.javaClass.getMethod("getExisting").invoke(threads.call("resolve", args)))
            // The stored assistant reply is row 200 from the end, then row 201.
            repeat(99) { store.appendTurn(account, key.scope, builtin, "q", "a", 200L + it * 2) }
            store.appendTurn(account, key.scope, builtin, null, "next", 500)
            val replay = args + mapOf("text" to "reply", "limit" to 500)
            assertEquals(builtin.id to "reply", threads.call("replayMessage", replay))
            store.appendTurn(account, key.scope, builtin, null, "last", 600)
            threads.rejectReplay(replay)
            store.clearThread(account, key.scope, builtin.id)
            threads.reject(args)
            assertThrows(HostChatCancelledException::class.java) {
                store.appendTurn(account, key.scope, builtin, "late", "answer", 200,
                    requireExistingThread = true)
            }
            assertTrue(store.conversations(account).isEmpty())
        } finally {
            store.clearThread(account, key.scope, builtin.id)
        }
    }
}
