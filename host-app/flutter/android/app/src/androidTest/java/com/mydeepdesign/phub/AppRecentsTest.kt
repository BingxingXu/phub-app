package com.mydeepdesign.phub

import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class AppRecentsTest {
    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = File(target.cacheDir,UUID.randomUUID().toString()).apply { mkdirs() }
    private val context = object : ContextWrapper(target) {
        override fun getNoBackupFilesDir() = folder
    }

    @org.junit.After fun cleanup() { folder.deleteRecursively() }

    @Test fun miniappManagesOnlyItsOwnHistoryWhileHostListsVisits() {
        val app = HostAgentStore(context, "alice", "radio", "v1")
        app.visit()
        app.create(JSONObject(), JSONObject().put("model","private"))
        val item = app.sessionHistory().getJSONArray("items").getJSONObject(0)
        val id = item.getString("id")
        app.create(JSONObject(), JSONObject(), newSession = true)
        assertEquals(2, app.sessionHistory().getJSONArray("items").length())
        assertNull(app.appVisits().single().game)
        assertNotNull(app.saved(id))
        val handle = app.resume().getString("handle")
        app.finish(handle, JSONObject().put("label","finished"))
        val replay = app.publicHistory(id)
        assertEquals("finished", replay.getJSONObject("result").getString("label"))
        assertFalse(replay.has("seal"))
        assertFalse(replay.toString().contains("private"))
        for (other in listOf(HostAgentStore(context,"bob","radio","v1"), HostAgentStore(context,"alice","other","v1"))) {
            assertEquals(0, other.sessionHistory().getJSONArray("items").length())
            assertNull(other.saved(id))
            assertTrue(runCatching { other.publicHistory(id) }.isFailure)
            assertTrue(runCatching { other.deleteHistory(id, app.replays().single().created, true) }.isFailure)
        }
        assertTrue(runCatching { app.deleteHistory(id,item.getLong("time"),false) }.isFailure)
        app.deleteHistory(id,app.replays().single().created,true)
        assertEquals(1, app.sessionHistory().getJSONArray("items").length())
        assertEquals(1, app.appVisits().size)
    }

    @Test fun removingRecentPreservesSessionsAndReplays() {
        fun store(game: String? = null) = HostAgentStore(context, "user", "game", "v1", game)
        val app = store()
        app.visit()
        app.removeRecent(app.recent().single())
        assertTrue(store().recent().isEmpty())
        app.visit()
        assertNull(app.recent().single().game)
        app.create(JSONObject(), JSONObject())
        val first = app.recent().single()
        app.create(JSONObject(), JSONObject(), newSession = true)
        app.removeRecent(first)
        assertNotEquals(first.game, store().recent().single().game)
        val resumed = store(first.game)
        val handle = resumed.resume().getString("handle")
        assertEquals(2, app.recent().size)
        resumed.finish(handle, JSONObject())
        app.removeRecent(app.recent().single { it.finished })
        assertFalse(store().recent().single().finished)
        assertEquals(first.game, app.replays().single().game)
    }

    @Test fun newLaunchNeverReadsOrReplacesAnotherGame() {
        val first = agentId()
        val second = agentId()
        fun start(id: String) = HostAgentStore(context, "user", "app", "v1", fresh = id)
        start(first).create(JSONObject(), JSONObject())
        val other = start(second)
        assertNull(other.saved())
        other.create(JSONObject(), JSONObject())
        assertEquals(setOf(first, second), other.recent().map { it.game }.toSet())
        val reopened = HostAgentStore(context, "user", "app", "v1", first)
        reopened.abort(reopened.resume().getString("handle"))
        assertEquals(second, other.recent().single().game)
    }

    @Test fun progressBelongsOnlyToTheLatestVisibleVisitOfThisAccount() {
        SQLiteDatabase.openOrCreateDatabase(File(folder,"agent-v1.db"),null).use { db ->
            db.execSQL("CREATE TABLE visits(owner TEXT, app TEXT, touched INTEGER, PRIMARY KEY(owner,app))")
            db.execSQL("INSERT INTO visits VALUES('a','game',1)")
        }
        val first = HostAgentStore(context, "a", "game", "v1")
        val other = HostAgentStore(context, "b", "game", "v1")
        assertTrue(first.recent().single().progress.isEmpty())
        first.visit("old")
        other.visit("other")
        first.visit("new", mapOf("level" to 2))
        val time = first.recent().single().time
        first.updateVisit("old", mapOf("level" to 4))
        assertEquals(2, first.recent().single().progress["level"])
        first.updateVisit("new", mapOf("level" to 3))
        val updated = first.recent().single()
        assertEquals(time, updated.time)
        assertEquals(3, updated.progress["level"])
        assertTrue(other.recent().single().progress.isEmpty())
        first.removeRecent(updated)
        first.updateVisit("new", mapOf("level" to 5))
        assertTrue(first.recent().isEmpty())
    }

    @Test fun explicitProgressSurvivesReopenAndClearsWithoutReorderingOrLeaking() {
        val db = HostAgentStore(context, "a", "sample", "r1")
        val page = HostAgentContext(AgentConfig(), "a", { "a" }, { 0L })
        val visit = GameVisit()
        val bridge = AgentContextBridge(page)
        var sequence = 0
        fun report(body: String) {
            val result = bridge.handle(JSONObject().put("op","setRecentProgress").put("v",1)
                .put("id",++sequence).put("data",JSONObject(body)))
            assertTrue(result.getBoolean("ok"))
        }
        fun ui(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync { block() }
        fun awaitProgress(expected: Map<String, Int>): HostAgentStore.Recent {
            repeat(100) {
                val row = HostAgentStore(context, "a", "sample", "r2").recent().singleOrNull()
                if (row != null && row.progress == expected) return row
                Thread.sleep(40)
            }
            error("missing progress $expected")
        }
        ui {
            page.setForeground(true)
            page.onRecentProgress = visit::report
            page.onProgress = visit::context
            report("""{"current":0,"total":8}""")
            visit.start(db)
        }
        val first = awaitProgress(mapOf("current" to 0,"total" to 8))
        ui {
            report("""{"percent":22}""")
            report("""{"percent":47}""")
            page.replace(JSONObject().put("level",99).put("notes","private"))
        }
        assertEquals(first.time, awaitProgress(mapOf("percent" to 47)).time)
        assertTrue(HostAgentStore(context,"b","sample","r2").recent().isEmpty())
        ui { report("""{"clear":true}"""); visit.flush() }
        assertEquals(first.time, awaitProgress(emptyMap()).time)
        db.visit("new",mapOf("percent" to 60))
        ui { report("""{"percent":88}"""); visit.flush(); page.destroy() }
        // A write from another page queued on the same executor is our completion fence.
        val newer = GameVisit()
        ui { newer.report(mapOf("percent" to 17)); newer.start(HostAgentStore(context,"b","sample","r2")) }
        val other = HostAgentStore(context,"b","sample","r2")
        for (i in 1..100) {
            if (other.recent().isNotEmpty()) break
            Thread.sleep(40)
        }
        assertEquals(17, other.recent().single().progress["percent"])
        assertEquals(60, db.recent().single().progress["percent"])
    }

    @Test fun standaloneLynxProgressUsesOnlyTheActiveVisit() {
        val db = HostAgentStore(context, "alice", "player", "v1")
        val recorder = GameVisit()
        var current: GameVisit? = null
        val port = RecentProgressPort { current }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        lateinit var module: RecentProgressModule
        instrumentation.runOnMainSync {
            module = RecentProgressModule(target, port)
            recorder.start(db)
            current = recorder
        }
        fun send(value: String): JSONObject {
            val replies = java.util.concurrent.LinkedBlockingQueue<JSONObject>()
            module.recentProgress(value, com.lynx.react.bridge.Callback { args ->
                replies.add(JSONObject(args.single() as String))
            })
            return requireNotNull(replies.poll(4, java.util.concurrent.TimeUnit.SECONDS))
        }
        fun awaitRow(expected: Map<String, Int>): HostAgentStore.Recent {
            repeat(100) {
                val row = db.appVisits().singleOrNull()
                if (row != null && row.progress == expected) return row
                Thread.sleep(40)
            }
            error("missing readback")
        }
        assertTrue(send("r4/12").getBoolean("ok"))
        val first = awaitRow(mapOf("current" to 4, "total" to 12))
        assertFalse(send("p101").getBoolean("ok"))
        assertTrue(send("p47").getBoolean("ok"))
        instrumentation.runOnMainSync { recorder.flush(); current = null }
        assertFalse(send("c").getBoolean("ok"))
        assertEquals(first.time, awaitRow(mapOf("percent" to 47)).time)
        assertTrue(HostAgentStore(context, "bob", "player", "v1").appVisits().isEmpty())
        instrumentation.runOnMainSync { current = recorder }
        assertTrue(send("c").getBoolean("ok"))
        instrumentation.runOnMainSync { recorder.flush(); current = null }
        assertEquals(first.time, awaitRow(emptyMap()).time)
    }

    @Test fun existingGameMigratesOnce() {
        val data = JSONObject().put("game","legacy").put("handle","original")
            .put("release","v1").put("spec",JSONObject()).put("grant",JSONObject())
        SQLiteDatabase.openOrCreateDatabase(File(folder,"agent-v1.db"),null).use { db ->
            db.execSQL("CREATE TABLE active(owner TEXT, app TEXT, body TEXT NOT NULL, PRIMARY KEY(owner,app))")
            db.execSQL("INSERT INTO active VALUES(?,?,?)",arrayOf("user","game",data.toString()))
        }
        val store = HostAgentStore(context,"user","game","v1","legacy")
        assertEquals("legacy",store.recent().single().game)
        assertNotEquals("original",store.resume().getString("handle"))
        store.create(JSONObject(),JSONObject(),newSession = true)
        assertEquals(2,store.recent().size)
    }

    @Test fun separateGamesSurviveResumeFinishAndAbort() {
        val owner = UUID.randomUUID().toString()
        fun store(id: String? = null) = HostAgentStore(context,owner,"game","v1",id)
        val session = store()
        session.visit()
        session.visit()
        assertNull(session.recent().single().game)
        val firstHandle = session.create(JSONObject(),JSONObject()).getString("handle")
        val first = requireNotNull(session.recent().single().game)
        val secondHandle = session.create(JSONObject(),JSONObject(),newSession = true).getString("handle")
        val second = requireNotNull(session.recent().single { it.game != first }.game)
        try {
            assertEquals(2,session.recent().size)
            assertTrue(HostAgentStore(context,owner+"2","game","v1").recent().isEmpty())
            assertTrue(runCatching { store(second).abort(firstHandle) }.isFailure)
            val resumed = store(first)
            val handle = resumed.resume().getString("handle")
            assertNotEquals(firstHandle,handle)
            resumed.finish(handle,JSONObject().put("label","完成"))
            assertTrue(session.recent().single { it.game == first }.finished)
            assertFalse(session.recent().single { it.game == second }.finished)
            assertTrue(runCatching { store(first).resume() }.isFailure)
            store(second).abort(secondHandle)
            assertEquals(first,session.recent().single().game)
        } finally {
            store(first).discard()
            store(second).discard()
            session.deleteReplay(first,false)
        }
    }
}
