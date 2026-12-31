package __PACKAGE__

import android.app.AlertDialog
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** The verified Activity owns consent, credentials and transport. No engine is needed. */
internal class RigAgentBridge(private val host: ComponentActivity, private val app: String) : DefaultLifecycleObserver {
    private val context = host.applicationContext
    private val store = HostSessionStore(host)
    private val session = store.load()
    private val owner = session?.userId ?: HOST_GUEST
    private var tasks: RigTaskClient? = null
    private var allowed: Boolean? = null
    private var alert: AlertDialog? = null
    @Volatile private var closed = false
    private val auth by lazy {
        hostClientConfig.takeIf { it.configured && session != null }?.let {
            HostAuthClient(requireNotNull(it.authOrigin), it.authKey, store).apply { restore() }
        }
    }
    private var unwatch: (() -> Unit)? = null
    init {
        val detach = store.watchLogin(session?.userId,session?.loginId) { close() }
        if (closed) detach() else {
            unwatch = detach
            host.lifecycle.addObserver(this)
        }
    }
    private fun sameLogin(): Boolean {
        val live = store.load()
        return !closed && live?.userId == session?.userId && live?.loginId == session?.loginId
    }

    private fun current() = !closed && !host.isFinishing && !host.isDestroyed && sameLogin() &&
        (host !is GodotGameActivity || (host.companionAccount == session?.userId &&
            host.agentContext?.isCurrentPage() == true))

    private fun started() = host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    fun request(raw: String, done: (String)->Unit) {
        fun fail(code: String) = done(JSONObject().put("ok",false).put("error",code).toString())
        if (!current()) return fail("closed")
        if (!started()) return fail("background")
        if (raw == "authorizeAgent") {
            fun answer(grant:Boolean) {
                if (!current()) return fail("closed")
                if (!started()) return fail("background")
                if (grant && !host.hasWindowFocus()) {
                    // AlertDialog's button callback runs before the dialog loses focus.
                    // Deliver consent only once the verified activity regains focus.
                    fun resume(attempt: Int) {
                        when {
                            !current() -> fail("closed")
                            host.hasWindowFocus() -> answer(true)
                            attempt == 0 -> fail("background")
                            else -> host.window.decorView.postDelayed({ resume(attempt - 1) }, 32)
                        }
                    }
                    host.window.decorView.post { resume(50) }
                    return
                }
                allowed = grant && current()
                done(JSONObject().put("ok",true).put("granted",allowed).toString())
            }
            allowed?.let { return answer(it) }
            if (alert != null || !host.hasWindowFocus()) return fail("busy")
            alert = AlertDialog.Builder(host)
                .setTitle("允许此应用在本次使用 AI 工具？")
                .setMessage("应用可保存自己的 Skill 和文件，向模型发送任务、工具结果和所选素材，接收回答和图片。可能调用应用工具、已开启的搜索及生图服务并多次扣费。关闭应用后授权失效。")
                .setPositiveButton("允许本次") { _, _ -> answer(true) }
                .setNegativeButton("拒绝") { _, _ -> answer(false) }
                .setOnCancelListener { answer(false) }
                .setOnDismissListener { if (alert === it) alert = null }.show()
            return
        }
        if (allowed != true) return fail("denied")
        if (!raw.startsWith("v3:") || raw.toByteArray().size>65539) return fail("invalid_request")
        val payload = raw.substring(3)
        val op = runCatching { JSONObject(payload).optString("op") }.getOrNull() ?: return fail("invalid_request")
        if (op !in listOf("poll","cancel","resolve") && !host.hasWindowFocus()) return fail("background")
        if (!BuildConfig.PHUB_RIG) return fail("unavailable")
        val client = tasks ?: RigTaskClient(context.filesDir.absolutePath, owner, app, ::transport)
            .also { tasks = it }
        client.request(payload) { response ->
            host.runOnUiThread {
                when {
                    !current() -> fail("closed")
                    client !== tasks || !started() -> fail("background")
                    else -> done(response.toString())
                }
            }
        }
    }

    private fun transport(job: JSONObject, call: HostChatCall, chunk: (String) -> Unit): RigTaskReply {
        if (!sameLogin() || session == null || call.isCancelled) throw RigTaskFailure("unauthorized")
        val client = auth ?: throw RigTaskFailure("unauthorized")
        val op = job.getString("op")
        return when (op) {
            "download" -> RigTaskReply(bytes = RigTaskDownload.get(job.getString("url"), call))
            "search" -> RigTaskReply(text = RigSearch(context, HostOwner.read(context).local)
                .lookup("chat", "/search " + job.getString("query"), call))
            "stream", "chat", "generate", "edit" -> {
                val bytes = android.util.Base64.decode(job.getString("body"), android.util.Base64.NO_WRAP)
                val mime = job.getString("mime")
                val data = client.forUser(owner) { token ->
                    if (!sameLogin() || call.isCancelled) throw RigTaskFailure("cancelled")
                    HostNewApi.shared.studio(token, call, op, mime, bytes, chunk)
                }
                if (op == "stream") RigTaskReply() else RigTaskReply(bytes = data)
            }
            else -> throw RigTaskFailure("unsupported")
        }
    }

    // A focus change can be our own consent sheet. Only a real stop revokes running work.
    override fun onStop(owner: LifecycleOwner) {
        tasks?.close()
        tasks = null
    }

    override fun onDestroy(owner: LifecycleOwner) = close()

    fun close() {
        if (closed) return
        closed = true
        host.lifecycle.removeObserver(this)
        unwatch?.invoke()
        unwatch = null
        alert?.dismiss()
        alert = null
        tasks?.close()
        tasks = null
    }
}

/** Isolated, credential-free download of provider-issued signed R2 image URLs. */
internal object RigTaskDownload {
    private const val LIMIT = 12L * 1024 * 1024
    private val domain = Regex("[a-f0-9]{32}[.]r2[.]cloudflarestorage[.]com")
    private val http by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(40, TimeUnit.SECONDS)
            .readTimeout(40, TimeUnit.SECONDS).build()
    }

    fun allowed(raw: String): HttpUrl? {
        if (raw.length > 8192 || !raw.startsWith("https://", ignoreCase = true)) return null
        val url = raw.toHttpUrlOrNull() ?: return null
        return url.takeIf {
            it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
                it.fragment == null && domain.matches(it.host) && "X-Amz-Signature" in it.queryParameterNames
        }
    }

    fun get(raw: String, task: HostChatCall): ByteArray {
        val url = allowed(raw) ?: throw RigTaskFailure("image_origin")
        val call = http.hostCall(Request.Builder().url(url).get().build())
        task.attach(call)
        try {
            return call.execute().use { response ->
                if (response.code != 200) throw RigTaskFailure("image_http_" + response.code)
                val body = response.body ?: throw RigTaskFailure("image_download")
                val source = body.source()
                if (body.contentLength() > LIMIT || source.request(LIMIT + 1))
                    throw RigTaskFailure("too_large")
                source.readByteArray().also { if (it.size < 16) throw RigTaskFailure("invalid_image") }
            }
        } catch (e: java.io.IOException) {
            throw RigTaskFailure("image_download")
        } finally {
            task.detach(call)
        }
    }
}
