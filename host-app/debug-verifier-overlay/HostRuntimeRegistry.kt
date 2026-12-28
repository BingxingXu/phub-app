package __PACKAGE__

import java.util.UUID

/**
 * Owned by the native main process. All entry points, Binder replies and observers
 * run on its main queue. An observer owns neither the task nor its lifecycle.
 */
internal class HostRuntimeRegistry(private val nextId: () -> String = { UUID.randomUUID().toString() }) {
    companion object {
        val shared = HostRuntimeRegistry()
    }

    private data class Account(val owner: String, val signedIn: String?)
    private data class Target(val app: String, val preview: Boolean, val game: String? = null)
    private data class Task(val id: Int, val focus: () -> Boolean, val close: () -> Boolean)
    private data class Request(val target: Target, val entryId: String, val receipt: Map<String, Any>)
    private class Session(var entryId: String, val id: String, val generation: Long) {
        var seq = 1L
        var state = "opening"
        var error: String? = null
        var task: Task? = null
        val terminal get() = state == "closed" || state == "failed"
        fun event() = buildMap<String, Any> {
            put("entryId", entryId)
            put("sessionId", id)
            put("generation", generation)
            put("seq", seq)
            put("state", state)
            error?.let { put("errorCode", it) }
        }
    }

    private var account: Account? = null
    // Only set while a native launcher synchronously allocates its existing verification ticket.
    var launchingId: String? = null
        private set
    private var generation = 0L
    private val entries = mutableMapOf<Target, String>()
    private val requests = mutableMapOf<String, Request>()
    // Keep only the latest tombstone per target for reconnecting observers.
    private val sessions = linkedMapOf<Target, Session>()
    private val listeners = mutableSetOf<(Map<String, Any>) -> Unit>()

    // A download can replace a whole directory. Hold its lease through the IO
    // commit (even after a switch of account) and serialize shared index writes.
    private var mutation: Target? = null

    fun beginDownloadChange(owner: String, signedIn: String?, appId: String): (() -> Unit)? {
        val target = Target(appId, false)
        if (account != Account(owner, signedIn) || mutation != null || sessions.any { (key, session) -> key.copy(game = null) == target && !session.terminal }) return null
        mutation = target
        return { if (mutation === target) mutation = null }
    }

    fun bindAccount(owner: String, signedIn: String?) {
        val current = Account(owner, signedIn)
        if (account == current) return
        val old = sessions.values.mapNotNull { it.task }
        account = current
        sessions.clear()
        requests.clear()
        entries.clear()
        // Detach first. A synchronous destroy from an old task must not affect a new account.
        old.forEach { runCatching { it.close() } }
    }

    fun registerEntry(entryId: String, appId: String, preview: Boolean) {
        val key = Target(appId, preview)
        entries[key] = entryId
        for ((target, session) in sessions.toMap()) {
            if (target.copy(game = null) != key || session.entryId == entryId) continue
            session.entryId = entryId
            session.seq++
            publish(session)
        }
    }

    fun subscribe(listener: (Map<String, Any>) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    fun snapshot(): List<Map<String, Any>> = sessions.values.map { it.event() }

    private fun publish(session: Session) {
        val event = session.event()
        listeners.toList().forEach { runCatching { it(event) } }
    }

    private fun newSession(key: Target, entryId: String): Session =
        Session(entryId, nextId(), ++generation).also { sessions[key] = it }

    fun open(entryId: String, requestId: String, appId: String, preview: Boolean,
             game: String? = null, launch: (String) -> Unit): Map<String, Any> {
        check(account != null) { "account_changed" }
        val key = Target(appId, preview, game)
        check(key.copy(game = null) != mutation) { "download_busy" }
        requests[requestId]?.let {
            check(it.target == key && it.entryId == entryId) { "request_conflict" }
            return it.receipt
        }
        val previous = sessions[key]?.takeUnless { it.terminal }
        check(previous?.state != "closing") { "closing" }
        val session = previous ?: newSession(key, entryId)
        val receipt = mapOf("sessionId" to session.id, "generation" to session.generation, "reused" to (previous != null))
        // Commit before launching. A native activity can fail or call back synchronously.
        requests[requestId] = Request(key, entryId, receipt)
        if (previous == null) {
            publish(session)
            if (isOpening(session.id)) {
                val outer = launchingId
                launchingId = session.id
                try { launch(session.id) }
                catch (_: Exception) { fail(session.id, "launch_failed") }
                finally { launchingId = outer }
            }
        } else {
            if (previous.entryId != entryId) registerEntry(entryId, appId, preview)
            if (previous.task != null && !focus(previous.id, previous.generation)) {
                fail(previous.id, "task_unavailable")
            }
        }
        return receipt
    }

    /** A native verification page can retry only while its own failure is still current. */
    fun retry(sessionId: String): String? {
        val (key, failed) = sessions.entries.firstOrNull { it.value.id == sessionId } ?: return null
        if (failed.state != "failed" || key.copy(game = null) == mutation) return null
        val next = newSession(key, failed.entryId)
        publish(next)
        return next.id
    }

    /** A native root may predate any UI or catalog. Only a validated root may supply controls. */
    fun attach(owner: String, signedIn: String?, appId: String, preview: Boolean, taskId: Int,
               focus: () -> Boolean, close: () -> Boolean, game: String? = null): String? {
        if (account == null) bindAccount(owner, signedIn)
        if (account != Account(owner, signedIn)) return null
        val key = Target(appId, preview, game)
        if (key.copy(game = null) == mutation) return null
        val current = sessions[key]?.takeUnless { it.terminal }
        if (current?.state == "closing") return null
        if (current?.task != null && current.task?.id != taskId) return null
        val session = current ?: newSession(key, entries[key.copy(game = null)] ?: UUID.randomUUID().toString())
        session.task = Task(taskId, focus, close)
        if (current == null) publish(session)
        return session.id
    }

    /** A delayed dialog or ticket timeout must never reject a subsequent attempt. */
    fun pendingId(owner: String, signedIn: String?, appId: String, preview: Boolean, game: String? = null): String? {
        if (account != Account(owner, signedIn)) return null
        val session = sessions[Target(appId, preview, game)] ?: return null
        return session.id.takeIf { session.state == "opening" && session.task == null }
    }

    fun cancel(owner: String, signedIn: String?, appId: String, preview: Boolean, code: String = "cancelled") {
        pendingId(owner, signedIn, appId, preview)?.let { fail(it, code) }
    }

    private fun find(id: String) = sessions.values.firstOrNull { it.id == id }
    fun isOpening(sessionId: String) = find(sessionId)?.state == "opening"

    fun focus(sessionId: String, generation: Long): Boolean {
        val session = find(sessionId) ?: return false
        if (session.generation != generation || session.terminal || session.state == "closing") return false
        val task = session.task ?: return false
        return runCatching { task.focus() }.getOrDefault(false)
    }

    fun close(sessionId: String, generation: Long): Boolean {
        val session = find(sessionId) ?: return false
        if (session.generation != generation || session.terminal) return false
        if (session.state == "closing") return true
        val task = session.task ?: return false
        if (!runCatching { task.close() }.getOrDefault(false)) return false
        state(sessionId, "closing")
        return true
    }

    fun fail(sessionId: String, code: String) = state(sessionId, "failed", code)

    fun state(sessionId: String, state: String, errorCode: String? = null) {
        val session = find(sessionId) ?: return
        if (session.terminal || session.state == state) return
        when (state) {
            "ready" -> if (session.state !in setOf("opening", "background") || session.task == null) return
            "background" -> if (session.state != "ready") return
            "closed", "closing", "failed" -> Unit
            else -> return
        }
        session.state = state
        session.seq++
        if (session.terminal) session.task = null
        if (state == "failed") {
            session.error = errorCode?.takeIf { it.matches(Regex("[a-z][a-z0-9_]{0,63}")) } ?: "launch_failed"
        }
        publish(session)
    }
}
