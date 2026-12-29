package __PACKAGE__

import androidx.annotation.Keep
import org.json.JSONObject

/** A single launch owns the consent and the nonblocking room. Only the main thread calls either. */
internal class MiniGameLan(
    private val session: MiniGameSession,
    private val room: Room,
    private val ask: ((Boolean) -> Unit) -> (() -> Unit),
    private val schedule: (() -> Unit) -> Unit,
    private val send: (JSONObject) -> Unit,
) : AutoCloseable {
    interface Room : AutoCloseable {
        fun validAddress(ip: String): Boolean
        fun open(appId: String): Boolean
        fun command(op: String, value: String)
        fun poll(): Pair<String, String>?
    }

    private var granted: Boolean? = null
    private var dismiss: (() -> Unit)? = null
    private var consentTicket = 0
    val prompting get() = dismiss != null
    private var deferred: (() -> Unit)? = null
    private var visible = false
    private var closed = false
    private var opened = false
    private var scheduled = false
    private val active get() = visible && !closed && session.accepts(session.sessionId)

    fun visibility(show: Boolean) {
        visible = show
        if (!active) return
        val resume = deferred
        deferred = null
        resume?.invoke()
        schedulePoll()
    }

    fun receive(payload: JSONObject) {
        if (!active || payload.length() != 2) return
        val op = payload.opt("op") as? String ?: return
        val value = payload.opt("value") as? String ?: return
        if (value.length > 960 || '\u0000' in value) return
        val bytes = value.encodeToByteArray()
        if (bytes.size > 960 || bytes.decodeToString() != value) return
        when (op) {
            "host", "scan" -> if (value.isNotEmpty()) return
            "join" -> if (!room.validAddress(value)) return
            "data" -> if (!opened || value.isEmpty()) return
            "close" -> {
                if (value.isEmpty() && (opened || prompting)) {
                    cancelPrompt()
                    disconnect()
                    reply("closed", "self")
                }
                return
            }
            else -> return
        }
        if (dismiss != null || deferred != null) return
        if (granted == null) {
            val ticket = ++consentTicket
            dismiss = ask { allowed ->
                if (closed || ticket != consentTicket || !prompting) return@ask
                dismiss = null
                granted = allowed
                // A native sheet can dismiss before Phaser regains window focus.
                if (active) execute(op, value) else deferred = { execute(op, value) }
            }
        } else execute(op, value)
    }

    private fun execute(op: String, value: String) {
        if (!active) return
        if (granted != true) return reply("error", "denied")
        if (!opened) opened = room.open(session.appId)
        if (!opened) return reply("error", "unavailable")
        room.command(op, value)
        schedulePoll()
    }

    private fun reply(event: String, value: String) {
        if (active) send(JSONObject().put("type", "lan").put("event", event).put("value", value))
    }

    private fun schedulePoll() {
        if (scheduled || !opened || !active) return
        scheduled = true
        schedule {
            scheduled = false
            for (i in 0 until 16) {
                if (!opened || !active) break
                val (event, value) = room.poll() ?: break
                if (event == "closed") disconnect()
                reply(event, value)
            }
            schedulePoll()
        }
    }

    private fun disconnect() {
        if (opened) {
            room.close()
            opened = false
        }
    }

    private fun cancelPrompt() {
        consentTicket++
        val cancel = dismiss
        dismiss = null
        cancel?.invoke()
    }

    /** A host pause is different from temporary loss of window focus to our own consent sheet. */
    fun background() {
        visible = false
        if (closed) return
        if (opened || prompting || deferred != null) {
            cancelPrompt()
            disconnect()
            deferred = { reply("closed", "hidden") }
        }
    }

    override fun close() {
        closed = true
        deferred = null
        cancelPrompt()
        disconnect()
    }
}

/** Keep payloads in standard UTF-8. JNI modified UTF-8 cannot represent every game message. */
@Keep
internal class MiniGameLanJni : MiniGameLan.Room {
    companion object {
        val supported by lazy { runCatching { System.loadLibrary("phub_lan") }.isSuccess }
    }

    private var handle = 0L
    override fun validAddress(ip: String) = valid(ip.encodeToByteArray())
    override fun open(appId: String): Boolean {
        check(handle == 0L)
        handle = create(appId.encodeToByteArray())
        return handle != 0L
    }
    override fun command(op: String, value: String) = post(handle, op.encodeToByteArray(), value.encodeToByteArray())
    override fun poll(): Pair<String, String>? {
        val bytes = read(handle) ?: return null
        val split = bytes.indexOf(0)
        if (split <= 0) return null
        return bytes.decodeToString(0, split) to bytes.decodeToString(split + 1)
    }
    override fun close() {
        if (handle != 0L) destroy(handle)
        handle = 0L
    }

    private external fun valid(ip: ByteArray): Boolean
    private external fun create(appId: ByteArray): Long
    private external fun post(handle: Long, op: ByteArray, value: ByteArray)
    private external fun read(handle: Long): ByteArray?
    private external fun destroy(handle: Long)
}
