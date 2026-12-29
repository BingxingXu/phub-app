package com.mydeepdesign.phub

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import androidx.core.os.bundleOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

// Both sides run on their own main looper. The launch verifier passes a private
// capability, never an exported service, path, URL, owner ID or network headers.
private const val ROUND_TRIP_MS = 2000L
private const val DETACH = 1

private fun Map<*,*>.fields() = bundleOf(*map { (k,v) -> (k as String) to v }.toTypedArray())
@Suppress("DEPRECATION")
private fun Bundle.fields() = keySet().associateWith { get(it) }

private fun Bundle.snapshot(): Map<String, Any?> {
    val session = getBundle("session") ?: throw BusinessFailure("invalid")
    val player = requireNotNull(getBundle("player"))
    @Suppress("DEPRECATION")
    val events = getParcelableArrayList<Bundle>("events").orEmpty()
    require(events.size <= 32)
    return mapOf("session" to session.fields(), "player" to player.fields(),
        "events" to events.map { it.fields() })
}

internal class OnlineVideo(
    private val publish: (String, Messenger?) -> Unit,
    private val allowed: () -> Boolean,
    private val position: () -> Long,
    private val duration: () -> Long,
    private val playing: () -> Boolean,
    private val command: (VideoCommand) -> Unit,
) {
    private var source: String? = null
    private var session: VideoSession? = null
    private val endpoint = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (message.sendingUid != Process.myUid()) return@Handler true
        val data = message.data
        val reply = runCatching {
            require(source != null && data.getString("source") == source)
            require(SystemClock.uptimeMillis() <= data.getLong("deadline"))
            if (message.what == DETACH) {
                if (session?.handle == data.getString("handle")) session = null
                return@runCatching Bundle()
            }
            if (!allowed()) {
                retire()
                throw BusinessFailure("unavailable")
            }
            respond(data)
        }.getOrElse { Bundle() }
        try { message.replyTo?.send(Message.obtain().apply { this.data = reply }) }
        catch (_: RemoteException) { /* The controlling task has closed. */ }
        true
    })

    fun ready() {
        if (source != null || !allowed()) return
        source = UUID.randomUUID().toString().also { publish(it, endpoint) }
    }

    fun retire() {
        val id = source ?: return
        source = null
        session = null
        publish(id, null)
    }

    fun emit(type: String, invalidate: Boolean = false) {
        val current = session ?: return
        if (invalidate) current.invalidate()
        current.emit(type, position(), duration(), playing())
    }

    private fun respond(data: Bundle): Bundle {
        val action = data.getString("action")
        val after: Long
        if (action == "open") {
            session = VideoSession()
            emit("ready")
            emit(if (playing()) "playing" else "paused")
            after = 0
        } else {
            val current = requireNotNull(session)
            current.validate(mapOf("id" to data.getString("handle"), "generation" to data.getLong("generation")),
                action == "events")
            after = if (action == "events") data.getLong("after") else current.sequence
            when (action) {
                "events" -> Unit
                "command" -> command(VideoCommand.read(data.fields()))
                "close" -> emit("closed", true)
                else -> throw IllegalArgumentException()
            }
            // A command may synchronously lose the source or trigger a grant change.
            require(session === current && source == data.getString("source"))
            if (action != "close" && (playing() || (action == "command" && current.sequence == after))) emit("progress")
        }
        val result = requireNotNull(session).snapshot(after)
        if (action == "close") session = null
        return Bundle().apply {
            putBundle("session", (result["session"] as Map<*,*>).fields())
            putBundle("player", (result["player"] as Map<*,*>).fields())
            putParcelableArrayList("events", ArrayList((result["events"] as List<*>).map { (it as Map<*,*>).fields() }))
        }
    }
}

/** Only the most recently published visible view of each native task is offered. */
internal object OnlineSources {
    private val active = linkedMapOf<Any, OnlineRoute>()

    fun update(task: Any, owner: String, source: String, endpoint: Messenger?) {
        if (endpoint == null) {
            if (active[task]?.id == source) clear(task)
            return
        }
        clear(task)
        active[task] = OnlineRoute(owner, source, endpoint)
    }
    fun clear(task: Any) { active.remove(task)?.invalidate() }
    fun latest(owner: String) = active.values.lastOrNull { it.owner == owner && it.valid }
    fun lookup(owner: String, id: String): OnlineRoute = active.values.singleOrNull {
        it.owner == owner && it.id == id && it.valid
    } ?: throw BusinessFailure("unavailable")
}

internal class OnlineRoute(val owner: String, val id: String, private val endpoint: Messenger) {
    private var expired = false
    val valid get() = !expired && endpoint.binder.isBinderAlive
    fun invalidate() { expired = true }

    private fun message() = Message.obtain().apply {
        data = bundleOf("source" to id, "deadline" to SystemClock.uptimeMillis() + ROUND_TRIP_MS)
    }

    fun detach(handle: String) {
        if (valid) runCatching {
            endpoint.send(message().apply { what = DETACH; data.putString("handle", handle) })
        }
    }

    suspend fun send(action: String, args: Map<*,*>): Map<String, Any?> {
        if (!valid) throw BusinessFailure("unavailable")
        val request = message()
        val data = request.data
        data.putString("action", action)
        if (action != "open") {
            val session = requireNotNull(args["session"] as? Map<*,*>)
            data.putString("handle", session["id"] as String)
            val generation = session["generation"]
            require(generation is Long || generation is Int)
            data.putLong("generation", (generation as Number).toLong())
            when (action) {
                "events" -> data.putLong("after", (args["after"] as? Number)?.toLong() ?: 0L)
                "command" -> {
                    val cmd = VideoCommand.read(args)
                    data.putString("op", cmd.op)
                    data.putLong("positionMs", cmd.position)
                    data.putFloat("value", cmd.value)
                }
                "close" -> Unit
                else -> throw BusinessFailure("invalid")
            }
        }
        val result = CompletableDeferred<Bundle>()
        request.replyTo = Messenger(Handler(Looper.getMainLooper()) {
            if (it.sendingUid == Process.myUid()) result.complete(it.data)
            true
        })
        try { endpoint.send(request) }
        catch (_: RemoteException) { throw BusinessFailure("unavailable") }
        val reply = withTimeoutOrNull(ROUND_TRIP_MS) { result.await() }
        if (!valid || reply == null) throw BusinessFailure("unavailable")
        return reply.snapshot()
    }
}
