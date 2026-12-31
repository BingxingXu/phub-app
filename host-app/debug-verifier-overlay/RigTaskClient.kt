package __PACKAGE__

import android.util.Base64
import androidx.annotation.Keep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import org.json.JSONObject
import java.io.Closeable
import java.io.InterruptedIOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@Keep
internal fun interface OutputProbe { fun active(): Boolean }

@Keep
internal class RigTaskNative {
    init {
        check(BuildConfig.PHUB_RIG)
        System.loadLibrary("phub_rig")
    }

    external fun verifyModel(input: ByteArray, probe: OutputProbe?): Int
    external fun videoOutput(input: ByteArray, probe: OutputProbe?): Int
    private external fun call(input: ByteArray): ByteArray?

    fun execute(command: JSONObject): JSONObject {
        val result = checkNotNull(call(command.toString().toByteArray()))
        return JSONObject(result.decodeToString())
    }
}

/** Host-only policy calls. No page arguments or task instance can select this command. */
internal object HostCore {
    private val bridge by lazy { RigTaskNative() }

    fun call(operation: String, input: JSONObject): JSONObject {
        val reply = bridge.execute(input.put("cmd", "hostCore").put("op", operation))
        require(reply.optBoolean("ok")) { "Invalid host request" }
        return reply
    }

    fun verifyModel(file: java.io.File, size: Long, sha: String, probe: OutputProbe? = null): Boolean {
        val input = JSONObject().put("path", file.absolutePath).put("size", size).put("sha256", sha)
        return bridge.verifyModel(input.toString().toByteArray(), probe) == 1
    }

    fun output(file: java.io.File, action: String, text: String? = null, probe: OutputProbe? = null) {
        val input = JSONObject().put("path",file.absolutePath).put("action",action).put("text",text)
        check(bridge.videoOutput(input.toString().toByteArray(),probe) != 0) { "Video output failed" }
    }

    fun grant(action: String, body: JSONObject) = call("grant", body.put("action", action))

    fun authStatus(status: Int): String =
        call("authStatus", JSONObject().put("status", status)).getString("code")

    fun rejected(status: Int) = authStatus(status) == "unauthorized"

    fun next(page: HostMarketPage, visited: MutableSet<String>, privatePage: Boolean = false): String? {
        val reply = call("catalog", JSONObject().put("visited", org.json.JSONArray(visited))
            .put("count", page.apps.size).put("next", page.nextCursor).put("private", privatePage))
        return if (reply.isNull("cursor")) null else reply.getString("cursor").also { visited.add(it) }
    }
}

internal class RigTaskReply(val bytes: ByteArray? = null, val text: String? = null)
internal class RigTaskFailure(val code: String) : Exception(code)

internal fun rigTaskError(code: String) = JSONObject().put("ok", false).put("error", code)

/** One private Rust instance per authorized page. Only request() accepts script data.
 * The serial queue owns all transitions. Blocking HTTP runs separately per task. */
internal class RigTaskClient(
    private val root: String,
    private val owner: String,
    private val app: String,
    private val transport: (JSONObject, HostChatCall, (String) -> Unit) -> RigTaskReply,
) : Closeable {
    private val instance = UUID.randomUUID().toString()
    private val native by lazy(LazyThreadSafetyMode.NONE) { RigTaskNative() }
    private val serial = ScheduledThreadPoolExecutor(1) { runnable: Runnable -> Thread(runnable, "rig-task") }
    private val active = ConcurrentHashMap<String, HostChatCall>()
    private val closed = AtomicBoolean(false)
    private val queued = AtomicInteger()
    private var pumping = false

    private fun command(cmd: String, fields: JSONObject = JSONObject()) =
        native.execute(fields.put("cmd", cmd).put("owner", owner).put("app", app).put("instance", instance))

    private fun enqueue(work: () -> Unit): Boolean {
        if (closed.get()) return false
        return try {
            serial.execute { work() }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    fun request(raw: String, done: (JSONObject) -> Unit) {
        if (raw.toByteArray().size > 65536) return done(rigTaskError("invalid_request"))
        if (queued.incrementAndGet() > 12) {
            queued.decrementAndGet()
            return done(rigTaskError("busy"))
        }
        val accepted = enqueue {
            val result = runCatching {
                if (closed.get()) return@runCatching rigTaskError("closed")
                // raw stays a nested string. Never merge script keys into the command envelope.
                val response = command("request", JSONObject().put("root", root).put("raw", raw))
                if (response.optBoolean("ok") && response.has("task") && !pumping && !closed.get()) {
                    pumping = true
                    enqueue(::pump)
                }
                response
            }.getOrElse { rigTaskError("runtime") }
            queued.decrementAndGet()
            done(if (closed.get()) rigTaskError("closed") else result)
        }
        if (!accepted) {
            queued.decrementAndGet()
            done(rigTaskError("closed"))
        }
    }

    private fun pump() {
        if (closed.get()) return
        runCatching {
            val step = command("pump")
            val job = step.optJSONObject("job")
            if (job != null) {
                val task = job.getString("task")
                if (job.getString("op") == "cancel") active.remove(task)?.cancel()
                else start(task, job)
            }
            pumping = step.getBoolean("busy")
            if (pumping && !closed.get())
                serial.schedule(Runnable { pump() }, if (job == null) 20L else 0L, TimeUnit.MILLISECONDS)
        }.onFailure { close() }
    }

    private fun start(task: String, job: JSONObject) {
        val id = job.getString("id")
        fun address() = JSONObject().put("task", task).put("id", id)
        val call = HostChatCall()
        check(active.putIfAbsent(task, call) == null)
        fun live() = !closed.get() && !call.isCancelled && active[task] === call
        Dispatchers.IO.asExecutor().execute {
            if (!live()) return@execute
            val result = runCatching {
                val value = transport(job, call) { chunk ->
                    // Backpressure keeps complete SSE lines in order ahead of the final reply.
                    check(live())
                    serial.submit(Runnable {
                        if (live()) command("chunk", address().put("text", chunk))
                    }).get()
                }
                address().apply {
                    value.bytes?.let { put("data", Base64.encodeToString(it, Base64.NO_WRAP)) }
                    value.text?.let { put("text", it) }
                }
            }.getOrElse { error ->
                val code = when (error) {
                    is RigTaskFailure -> error.code
                    is HostNewApi.StudioRejected -> "http_" + error.status
                    is InterruptedIOException -> "timeout"
                    else -> "model_failed"
                }
                address().put("error", code)
            }
            enqueue {
                if (live() && active.remove(task, call)) {
                    runCatching { command("reply", result) }.onFailure { close() }
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        active.values.forEach { it.cancel() }
        serial.execute {
            active.values.forEach { it.cancel() }
            active.clear()
            runCatching { command("close") }
        }
        serial.shutdown()
    }
}
