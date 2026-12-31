package __PACKAGE__

import android.os.ParcelFileDescriptor
import androidx.annotation.Keep
import java.io.Closeable
import java.io.File
import org.json.JSONObject

/** One socket end per launch. Rust owns the framing and cancellation protocol.
 * Borrowers share the same fd, including the remote cancellation watcher. shutdown wakes
 * blocked native calls, then the last borrower releases the descriptor. */
@Keep
internal class RigGamePipe private constructor(
    private val socket: ParcelFileDescriptor?,
    override val model: String?,
    private val current: () -> Boolean,
    private val remote: ((GameMessage, HostChatCall) -> String)?,
) : LocalGameInference, Closeable {
    private external fun serve(fd: Int, config: ByteArray)
    private external fun watch(fd: Int)
    private external fun request(fd: Int, input: ByteArray): ByteArray
    private external fun shutdown(fd: Int)
    external fun poll(): ByteArray?
    external fun command(input: ByteArray): Boolean

    private val turns = Any()
    private var borrowers = 0
    @Volatile private var closed = false
    @Volatile private var active: HostChatCall? = null

    @Synchronized private fun acquire(): Int {
        if (closed) throw HostChatCancelledException()
        val fd = socket?.fd ?: throw unavailableGameModel()
        borrowers++
        return fd
    }

    @Synchronized private fun release() {
        if (--borrowers == 0 && closed) socket?.close()
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        cancelModel()
        val borrowed = socket ?: return
        if (borrowers == 0) borrowed.close() else shutdown(borrowed.fd)
    }

    // Called by the Rust watcher on its own JVM thread, even while HTTP is blocked.
    fun cancelModel() { active?.cancel() }

    fun exchange(bytes: ByteArray): ByteArray {
        val event = JSONObject(bytes.decodeToString())
        val reply = when (event.getString("op")) {
            "cancelled" -> JSONObject().put("cancelled", closed || !current() || active?.isCancelled == true)
            "model" -> {
                val call = HostChatCall()
                val send = remote ?: return failure("unavailable")
                active = call
                try {
                    if (closed || !current() || call.isCancelled) return failure("cancelled")
                    val text = send(GameMessage(event.getString("system"), event.getString("input")), call)
                    if (closed || !current() || call.isCancelled) return failure("cancelled")
                    if (BuildConfig.DEBUG) android.util.Log.i("RigGamePipe", "model returned " +
                        if (text.trim().toIntOrNull() != null) "integer" else "text")
                    JSONObject().put("text", text)
                } catch (e: Exception) {
                    // Keep one failed request from unwinding the entire native server loop.
                    val code = when {
                        call.isCancelled -> "cancelled"
                        e is HostApiException -> "http_${e.status}"
                        e is HostChatException -> e.code
                        else -> agentErrorCode(e)
                    }
                    if (BuildConfig.DEBUG) android.util.Log.w("RigGamePipe", "provider rejected: $code")
                    return failure(code)
                } finally {
                    active = null
                }
            }
            else -> return failure("invalid_request")
        }
        return reply.toString().toByteArray()
    }

    private fun failure(code: String) = JSONObject().put("error", code).toString().toByteArray()

    override fun generate(request: JSONObject, call: HostChatCall): String = synchronized(turns) {
        if (closed || call.isCancelled) throw HostChatCancelledException()
        val fd = acquire()
        active = call
        try {
            if (closed || call.isCancelled) throw HostChatCancelledException()
            val response = this.request(fd, request.toString().toByteArray())
            if (closed || call.isCancelled) throw HostChatCancelledException()
            checkedGameReply(request, JSONObject(response.decodeToString()))
        } finally {
            active = null
            release()
        }
    }

    private fun worker(name: String, action: (Int) -> Unit) {
        val fd = acquire()
        try {
            Thread({
                try {
                    if (!closed) action(fd)
                } finally {
                    close()
                    release()
                }
            }, name).start()
        } catch (e: Throwable) {
            release()
            throw e
        }
    }

    companion object {
        fun client(socket: ParcelFileDescriptor?, model: String?): RigGamePipe {
            System.loadLibrary("phub_rig")
            return RigGamePipe(socket, model, { true }, null)
        }

        fun server(socket: ParcelFileDescriptor, engine: String, pinned: Pair<LocalFiles, File>?,
                   current: () -> Boolean, remote: ((GameMessage, HostChatCall) -> String)?): RigGamePipe {
            // The launch grant pins the catalog entry. A removed or replaced download cannot
            // silently take its place between turns. verified() caches the verified file stamp.
            val pipe = RigGamePipe(socket, null, {
                current() && (pinned == null || pinned.first.verified(pinned.second))
            }, remote)
            try {
                val config = when (engine) {
                    "local" -> {
                        require(remote == null)
                        val verified = requireNotNull(pinned).gameAccess()
                        System.loadLibrary("phub_llm")
                        verified
                    }
                    "cloud", "custom" -> {
                        require(pinned == null && remote != null)
                        JSONObject().put("engine", engine)
                    }
                    else -> error("Unsupported game model")
                }
                System.loadLibrary("phub_rig")
                pipe.worker("rig-game-server") { pipe.serve(it, config.toString().toByteArray()) }
                if (remote != null) pipe.worker("rig-game-cancel") { pipe.watch(it) }
                return pipe
            } catch (e: Throwable) {
                pipe.close()
                throw e
            }
        }
    }
}
