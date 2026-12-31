package __PACKAGE__

import android.content.Context
import java.security.MessageDigest
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import org.json.JSONArray
import org.json.JSONObject

internal class HostAgentStore(context: Context, private val account: String, private val app: String,
                              private val release: String, private var selected: String? = null, private var fresh: String? = null) {
    init { if (selected == null) selected = fresh }
    private val path = context.noBackupFilesDir.resolve("agent-v1.db")
    private val key = arrayOf(account,app)

    private fun <T> transaction(work: (SQLiteDatabase) -> T): T = try {
        synchronized(lock) {
            SQLiteDatabase.openOrCreateDatabase(path,null).use { db ->
                db.beginTransaction()
                try {
                    db.execSQL("CREATE TABLE IF NOT EXISTS sessions(owner TEXT, app TEXT, game TEXT, touched INTEGER, steps INTEGER, body TEXT NOT NULL, PRIMARY KEY(owner,app,game))")
                    db.execSQL("CREATE TABLE IF NOT EXISTS visits(owner TEXT, app TEXT, touched INTEGER, PRIMARY KEY(owner,app))")
                    if (db.version == 0) {
                        val legacy = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='active'",null).use { it.moveToFirst() }
                        if (legacy) {
                            db.rawQuery("SELECT owner,app,body FROM active",null).use { rows ->
                                while (rows.moveToNext()) {
                                    val data = JSONObject(rows.getString(2))
                                    db.execSQL("INSERT INTO sessions VALUES(?,?,?,?,?,?)",arrayOf(rows.getString(0),
                                        rows.getString(1),data.getString("game"),0,AgentLedger(data).revision,rows.getString(2)))
                                }
                            }
                            db.execSQL("DROP TABLE active")
                        }
                        db.version = 1
                    }
                    db.execSQL("CREATE TABLE IF NOT EXISTS replay(owner TEXT, app TEXT, game TEXT PRIMARY KEY, created INTEGER, body TEXT NOT NULL)")
                    db.execSQL("CREATE TABLE IF NOT EXISTS experience(owner TEXT, id TEXT PRIMARY KEY, game TEXT, role TEXT, content TEXT, approved INTEGER, updated INTEGER)")
                    if (db.version == 1) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS hidden_recent(owner TEXT, app TEXT, game TEXT, PRIMARY KEY(owner,app,game))")
                        for (table in listOf("sessions", "replay")) {
                            db.execSQL("""CREATE TRIGGER IF NOT EXISTS clear_hidden_$table AFTER DELETE ON $table
                                BEGIN DELETE FROM hidden_recent WHERE owner=OLD.owner AND app=OLD.app AND game=OLD.game; END""")
                        }
                        db.version = 2
                    }
                    if (db.version == 2) {
                        db.execSQL("ALTER TABLE visits ADD COLUMN token TEXT")
                        db.execSQL("ALTER TABLE visits ADD COLUMN progress TEXT")
                        db.version = 3
                    }
                    work(db).also { db.setTransactionSuccessful() }
                } finally { db.endTransaction() }
            }
        }
    } catch (_: SQLiteException) { throw HostAgentTurnException("storage_error","无法保存本局，请检查可用空间") }

    private fun read(db: SQLiteDatabase): JSONObject? {
        val game = selected
        val query = if (game == null) "ORDER BY touched DESC,rowid DESC LIMIT 1" else "AND game=?"
        return db.rawQuery("SELECT body FROM sessions WHERE owner=? AND app=? $query",
            if (game == null) key else key + game).use {
            if (it.moveToFirst()) JSONObject(it.getString(0)).also { data -> selected = data.getString("game") } else null
        }
    }

    fun visit(token: String = agentId(), progress: Map<String, Int> = emptyMap()) = transaction { db ->
        db.execSQL("INSERT OR REPLACE INTO visits(owner,app,touched,token,progress) VALUES(?,?,?,?,?)",
            arrayOf<Any>(account, app, System.currentTimeMillis(), token, JSONObject(progress).toString()))
    }

    // A delayed frame must neither restore a hidden row nor modify a newer launch.
    // Keep the launch time unchanged so score updates never reshuffle the list.
    fun updateVisit(token: String, progress: Map<String, Int>) = transaction { db ->
        db.execSQL("UPDATE visits SET progress=? WHERE owner=? AND app=? AND token=?",
            arrayOf(JSONObject(progress).toString(), account, app, token))
    }

    data class Recent(val app: String, val game: String?, val time: Long, val steps: Int, val finished: Boolean,
                      val progress: Map<String, Int> = emptyMap())

    fun removeRecent(item: Recent) = transaction { db ->
        if (item.game == null) {
            db.delete("visits", "owner=? AND app=? AND touched=?", arrayOf(account, item.app, item.time.toString()))
        } else {
            visibility(db, item.app, item.game, item.finished, "hide")
        }
        Unit
    }

    private fun visibility(db: SQLiteDatabase, appId: String, game: String, finished: Boolean, action: String) {
        val args = arrayOf(account, appId, game)
        val hidden = db.rawQuery("SELECT 1 FROM hidden_recent WHERE owner=? AND app=? AND game=?", args)
            .use { it.moveToFirst() }
        if (action == "restore" && !hidden) return
        val plan = HostCore.call("replayAction", JSONObject().put("action", action)
            .put("finished", finished).put("hidden", hidden))
        when (plan.getString("next")) {
            "restore" -> db.delete("hidden_recent", "owner=? AND app=? AND game=?", args)
            "hide" -> db.execSQL("INSERT INTO hidden_recent VALUES(?,?,?)", args)
        }
    }

    // The host shows one visit per app. Only that app can enumerate its sessions.
    fun appVisits() = transaction { db ->
        db.rawQuery("SELECT app,touched,progress FROM visits WHERE owner=? ORDER BY touched DESC,rowid DESC",
            arrayOf(account)).use { rows ->
            buildList {
                while (rows.moveToNext()) add(Recent(rows.getString(0), null, rows.getLong(1), 0, false,
                    VisitProgress.decode(rows.getString(2))))
            }
        }
    }

    fun sessionHistory() = transaction { db ->
        val items = JSONArray()
        db.rawQuery("""SELECT game,touched,steps,0 FROM sessions WHERE owner=? AND app=?
            UNION ALL SELECT game,created,0,1 FROM replay WHERE owner=? AND app=?
            ORDER BY 2 DESC""", key + key).use { rows ->
            while (rows.moveToNext()) items.put(JSONObject().put("id", rows.getString(0))
                .put("time", rows.getLong(1)).put("steps", rows.getInt(2)).put("finished", rows.getInt(3) == 1))
        }
        JSONObject().put("items", items)
    }

    fun publicHistory(game: String) = transaction { db ->
        db.rawQuery("SELECT body FROM replay WHERE owner=? AND app=? AND game=?",key + game).use { rows ->
            if (rows.moveToFirst()) {
                val data = JSONObject(rows.getString(0))
                return@transaction JSONObject().put("steps", data.getJSONArray("steps")).put("result",data.get("result"))
            }
        }
        db.rawQuery("SELECT body FROM sessions WHERE owner=? AND app=? AND game=?",key + game).use { rows ->
            agentCheck(rows.moveToFirst(), "closed")
            JSONObject().put("steps", AgentLedger(JSONObject(rows.getString(0))).publicSteps())
        }
    }

    fun deleteHistory(game: String, time: Long, finished: Boolean) = transaction { db ->
        val args = key + game + time.toString()
        val count = if (finished) db.delete("replay", "owner=? AND app=? AND game=? AND created=?", args)
            else db.delete("sessions", "owner=? AND app=? AND game=? AND touched=?", args)
        agentCheck(count == 1)
        if (selected == game) selected = null
    }

    fun recent() = transaction { db ->
        val items = mutableListOf<Recent>()
        db.rawQuery("SELECT app,game,touched,steps FROM sessions WHERE owner=?",arrayOf(account)).use {
            while (it.moveToNext()) items += Recent(it.getString(0),it.getString(1),it.getLong(2),it.getInt(3),false)
        }
        db.rawQuery("SELECT app,game,created FROM replay WHERE owner=?",arrayOf(account)).use {
            while (it.moveToNext()) items += Recent(it.getString(0),it.getString(1),it.getLong(2),0,true)
        }
        val agents = items.mapTo(hashSetOf()) { it.app }
        db.rawQuery("SELECT app,touched,progress FROM visits WHERE owner=?",arrayOf(account)).use {
            while (it.moveToNext()) if (it.getString(0) !in agents)
                items += Recent(it.getString(0),null,it.getLong(1),0,false, VisitProgress.decode(it.getString(2)))
        }
        // Keep hidden games in agents above so their app visit doesn't replace them.
        val hidden = mutableSetOf<Pair<String, String>>()
        db.rawQuery("SELECT app,game FROM hidden_recent WHERE owner=?", arrayOf(account)).use {
            while (it.moveToNext()) hidden += it.getString(0) to it.getString(1)
        }
        items.filterNot { it.game != null && (it.app to it.game) in hidden }.sortedByDescending { it.time }
    }

    private fun write(db: SQLiteDatabase, data: JSONObject) {
        val body = data.toString()
        agentCheck(body.toByteArray().size <= 1024*1024,"storage_error")
        val game = data.getString("game")
        db.execSQL("INSERT OR REPLACE INTO sessions VALUES(?,?,?,?,?,?)",
            arrayOf(account,app,game,System.currentTimeMillis(),AgentLedger(data).revision,body))
        visibility(db, app, game, false, "restore")
        selected = game
    }

    fun create(spec: JSONObject, grant: JSONObject, newSession: Boolean = false) = transaction { db ->
        agentCheck(newSession || read(db) == null,"busy")
        // A fresh launch reserves its own game before the SDK first calls resume.
        // Never let a recreated renderer overwrite an existing ledger.
        val reserved = fresh?.takeIf { read(db) == null &&
            !db.rawQuery("SELECT 1 FROM replay WHERE game=?", arrayOf(it)).use { rows -> rows.moveToFirst() } }
        val ledger = AgentLedger(JSONObject().put("handle",agentId()).put("game",reserved ?: agentId())
            .put("release",release).put("spec",spec).put("grant",grant))
        write(db,ledger.data)
        fresh = null
        ledger.view()
    }

    private fun load(db: SQLiteDatabase, handle: String?): AgentLedger {
        val data = read(db) ?: throw HostAgentTurnException("closed","没有未完成的对局")
        agentCheck(data.getString("release") == release,"version_mismatch")
        agentCheck(handle == null || data.getString("handle") == handle,"closed")
        return AgentLedger(data)
    }

    fun resume() = transaction { db ->
        val ledger = load(db,null)
        ledger.data.put("handle",agentId())
        write(db,ledger.data)
        ledger.view()
    }

    fun <T> edit(handle: String, work: (AgentLedger) -> T) = transaction { db ->
        val ledger = load(db,handle)
        work(ledger).also { write(db,ledger.data) }
    }

    fun saved(game: String? = null): JSONObject? = transaction { db ->
        if (game != null) selected = game
        read(db)?.let { data ->
            val ledger = AgentLedger(data)
            JSONObject().put("spec",data.getJSONObject("spec")).put("grant",data.getJSONObject("grant"))
                .put("used",data.optInt("used")).put("steps",ledger.publicSteps())
                .put("compatible",release == data.getString("release"))
        }
    }

    fun finish(handle: String, result: Any): JSONObject = transaction { db ->
        fun receipt(revision: Int) = JSONObject().put("revision",revision).put("publicEvents",org.json.JSONArray())
        val fingerprint = MessageDigest.getInstance("SHA-256").digest((release+"|"+handle).toByteArray())
            .joinToString("") { "%02x".format(it) }
        db.rawQuery("SELECT body FROM replay WHERE owner=? AND app=?",key).use { rows ->
            while (rows.moveToNext()) {
                val previous = JSONObject(rows.getString(0))
                if (previous.optString("seal") == fingerprint) {
                    agentCheck(canonicalAgentJSON(previous.get("result")) == canonicalAgentJSON(result))
                    return@transaction receipt(previous.getJSONArray("steps").length())
                }
            }
        }
        val ledger = load(db,handle)
        agentCheck(ledger.progress() == null)
        // Retain only the binding; grants, credentials and hidden turns stay out of the archive.
        val bindings = JSONObject()
        ledger.data.getJSONObject("grant").optJSONObject("roles")?.let { roles ->
            for (seat in roles.keys()) {
                val role = roles.getJSONObject(seat)
                bindings.put(seat, JSONObject().put("id", role.optString("id"))
                    .put("version", role.optString("version")))
            }
        }
        val body = JSONObject().put("bindings",bindings).put("seal",fingerprint).put("steps",ledger.publicSteps()).put("result",result)
            .put("title",ledger.data.getJSONObject("grant").optString("title",app))
            .put("watch",ledger.data.getJSONObject("spec").optJSONArray("seats")?.let { seats ->
                (0 until seats.length()).none { seats.getJSONObject(it).getString("controller")=="human" }
            } ?: false)
        agentCheck(body.toString().toByteArray().size <= 1024*1024,"storage_error")
        db.execSQL("INSERT INTO replay VALUES(?,?,?,?,?)",arrayOf(account,app,ledger.data.getString("game"),
            System.currentTimeMillis(),body.toString()))
        db.execSQL("DELETE FROM replay WHERE owner=? AND game NOT IN (SELECT game FROM replay WHERE owner=? ORDER BY created DESC,rowid DESC LIMIT 20)",arrayOf(account,account))
        db.delete("sessions","owner=? AND app=? AND game=?",key + ledger.data.getString("game"))
        receipt(ledger.revision)
    }

    fun replays() = transaction { db ->
        db.rawQuery("SELECT game,created,body,EXISTS(SELECT 1 FROM experience e WHERE e.owner=replay.owner AND e.game=replay.game) FROM replay WHERE owner=? ORDER BY created DESC,rowid DESC LIMIT 20",arrayOf(account)).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val data = JSONObject(rows.getString(2))
                    add(PublicReplay(rows.getString(0),data.getString("title"),rows.getLong(1),data.getJSONArray("steps"),
                        data.optJSONObject("result") ?: JSONObject().put("result",data.get("result")),data.optBoolean("watch"),rows.getInt(3) != 0,
                        data.optJSONObject("bindings") ?: JSONObject()))
                }
            }
        }
    }

    fun confirmReplay(row: PublicReplay, write: JSONObject, current: () -> Boolean) = transaction { db ->
        db.rawQuery("SELECT created,body FROM replay WHERE owner=? AND game=?",arrayOf(account,row.game)).use {
            require(it.moveToFirst() && it.getLong(0) == row.created)
            val stored = JSONObject(it.getString(1)).getJSONObject("bindings")
            require(canonicalAgentJSON(stored) == canonicalAgentJSON(row.bindings))
        }
        require(current() && write.getBoolean("approved"))
        insertExperience(db, row.game, write.getString("role"), write.getString("text"))
    }

    fun saveExperience(game: String, role: String, text: String): String = transaction { db ->
        insertExperience(db, game, role, text)
    }

    private fun insertExperience(db: SQLiteDatabase, game: String, role: String, text: String): String {
        require(validExperience(text))
        val id = agentId()
        db.execSQL("INSERT INTO experience VALUES(?,?,?,?,?,1,?)",
            arrayOf<Any>(account,id,game,role,text,System.currentTimeMillis()))
        return id
    }

    fun modifyExperience(id: String, text: String, approved: Boolean) = transaction { db ->
        require(validExperience(text))
        db.execSQL("UPDATE experience SET content=?,approved=?,updated=? WHERE owner=? AND id=?",
            arrayOf<Any>(text,if (approved) 1 else 0,System.currentTimeMillis(),account,id))
    }

    fun deleteExperience(id: String) = transaction { db ->
        db.delete("experience","owner=? AND id=?",arrayOf(account,id))
    }

    fun writeMemory(role: String, id: String, previous: String, wasApproved: Boolean,
                    text: String?, approved: Boolean): Boolean = transaction { db ->
        val where = "owner=? AND role=? AND id=?"
        val args = arrayOf(account, role, id)
        val current = db.rawQuery("SELECT content,approved FROM experience WHERE $where", args).use {
            if (!it.moveToFirst()) return@transaction false
            JSONObject().put("id", id).put("text", it.getString(0)).put("approved", it.getInt(1) == 1)
        }
        val change = HostCore.call("memoryCommit", JSONObject().put("current", current)
            .put("memory", id).put("expectedText", previous).put("expectedApproval", wasApproved)
            .put("delete", text == null).put("text", text).put("approved", approved))
        if (change.optBoolean("conflict")) return@transaction false
        if (change.optBoolean("delete")) return@transaction db.delete("experience", where, args) == 1
        val value = change.getJSONObject("value")
        val values = android.content.ContentValues().apply {
            put("content", value.getString("text"))
            put("approved", if (value.getBoolean("approved")) 1 else 0)
            put("updated", System.currentTimeMillis())
        }
        db.update("experience", values, where, args) == 1
    }

    fun experiences(role: String, approvedOnly: Boolean = false) = transaction { db ->
        val filter = if (approvedOnly) " AND approved=1" else ""
        // The common Rust projector filters duplicates before applying the prompt budget.
        val limit = if (approvedOnly) " LIMIT 32" else ""
        db.rawQuery("SELECT id,content,approved FROM experience WHERE owner=? AND role=?"+filter+
            " ORDER BY updated DESC,rowid DESC"+limit,arrayOf(account,role)).use { rows ->
            buildList { while (rows.moveToNext()) add(Experience(rows.getString(0),rows.getString(1),rows.getInt(2)==1)) }
        }
    }

    fun approvedForHome(role: String) = experiences(role,true).map { it.text }

    fun deleteReplay(game: String, alsoExperiences: Boolean) = transaction { db ->
        if (alsoExperiences) db.delete("experience","owner=? AND game=?",arrayOf(account,game))
        db.delete("replay","owner=? AND game=?",arrayOf(account,game))
    }

    fun abort(handle: String) = transaction { db ->
        val ledger = load(db,handle)
        db.delete("sessions","owner=? AND app=? AND game=?",key + ledger.data.getString("game"))
    }
    fun discard() = transaction { db ->
        read(db)?.let { db.delete("sessions","owner=? AND app=? AND game=?",key + it.getString("game")) }
    }

    companion object { private val lock = Any() }
}
