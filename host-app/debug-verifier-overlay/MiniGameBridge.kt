package __PACKAGE__

import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import org.json.JSONObject

internal class MiniGameChannel(private val session: MiniGameSession, private val origin: String) {
    private var received = 0L
    private var sent = 0L

    fun accept(source: String, mainFrame: Boolean, raw: String): JSONObject? {
        if (!mainFrame || source != origin || raw.length > 132_000) return null
        val packet = try { JSONObject(raw) } catch (_: Exception) { return null }
        val seq = packet.opt("seq")
        if (seq !is Int && seq !is Long) return null
        if (packet.length() != 5 || packet.opt("v") != 1 ||
            !session.accepts(packet.opt("sessionId") as? String ?: return null) ||
            packet.getLong("seq") <= received || packet.optJSONObject("payload") == null ||
            packet.opt("type") !in setOf("ready", "error", "lifecycle", "storage", "flushed", "snapshot", "event", "avatar", "agentContext", "auth", "lan")) return null
        received = packet.getLong("seq")
        return packet
    }

    fun lifecycle(data: JSONObject): String = JSONObject().put("v", 1).put("sessionId", session.sessionId)
        .put("seq", ++sent).put("type", "lifecycle").put("payload", data).toString()
}

internal class MiniGameBridge(
    private val session: MiniGameSession,
    private val origin: String,
    private val ready: () -> Unit,
    private val fail: (String) -> Unit,
    private val snapshot: (JSONObject) -> Unit,
    private val avatar: (String,String) -> JSONObject?,
    private val agent: AgentContextBridge,
    private val preview: Boolean,
) {
    private val channel = MiniGameChannel(session, origin)
    private var reply: JavaScriptReplyProxy? = null
    private var visible = false
    private lateinit var port: MiniGameHostPort
    private lateinit var auth: HostAppAuth

    fun install(view: WebView) {
        port = MiniGameHostPort(session, 0, view.context, snapshot, agent, ::send)
        auth = HostAppAuth(view.context as ComponentActivity, session.userId, session.appId,
            session.releaseId, preview, HostGameAuthExchange(), { port.active }) { change ->
            send(JSONObject().put("type", "authState").put("change", change))
        }
        agent.installPull { id ->
            send(JSONObject().put("type", "agentContextPullV1").put("requestId", id))
        }
        WebViewCompat.addWebMessageListener(view, "phubGamePort", setOf(origin)) { _, message, source, main, proxy ->
            if (message.type != WebMessageCompat.TYPE_STRING) return@addWebMessageListener
            val raw = message.data ?: return@addWebMessageListener
            val packet = channel.accept(source.toString(), main, raw)
                ?: return@addWebMessageListener
            val payload = packet.getJSONObject("payload")
            when (packet.getString("type")) {
                "lifecycle" -> if (reply == null && payload.opt("type") == "attached") {
                    reply = proxy
                    visibility(visible)
                }
                "ready" -> if (payload.opt("orientation") == session.spec.deviceOrientation) ready()
                "error" -> fail(payload.optString("text").take(2000))
                "auth" -> {
                    val id = payload.opt("id") as? Int ?: return@addWebMessageListener
                    val request = payload.optJSONObject("request") ?: return@addWebMessageListener
                    if (id < 1 || payload.length() != 2 || raw.length > 1024) return@addWebMessageListener
                    auth.request(request.toString()) { result ->
                        if (session.accepts(session.sessionId)) send(JSONObject().put("type", "authResult")
                            .put("id", id).put("result", JSONObject(result)))
                    }
                }
                "avatar" -> {
                    val id = payload.opt("id") as? Int ?: return@addWebMessageListener
                    val method = payload.opt("method") as? String ?: return@addWebMessageListener
                    val name = payload.opt("name") as? String ?: return@addWebMessageListener
                    if (id < 1 || payload.length() != 3 || raw.length > 512) return@addWebMessageListener
                    val result = if (port.active) avatar(method,name) else null
                    send(JSONObject().put("type","avatarResult").put("id",id)
                        .put("result",result ?: avatarResult("unavailable")))
                }
                else -> {
                    val type = packet.getString("type")
                    if ((type == "snapshot" || type == "event" || type == "lan") && raw.length > 8192) return@addWebMessageListener
                    port.receive(packet.getString("sessionId"), 0, type, payload)?.let(::send)
                }
            }
        }
    }

    fun flush(done: () -> Unit) {
        if (reply == null) port.flush(done)
        else port.flush(done) { send(JSONObject().put("type", "flush")) }
    }

    fun visibility(show: Boolean) {
        visible = show
        send(JSONObject().put("type", if (show) "show" else "hide"))
        port.visibility(show)
    }

    fun send(data: JSONObject) {
        try { reply?.postMessage(channel.lifecycle(data)) } catch (_: IllegalStateException) { reply = null }
    }

    fun close(view: WebView) {
        auth.close()
        port.close()
        send(JSONObject().put("type", "destroy"))
        reply = null
        WebViewCompat.removeWebMessageListener(view, "phubGamePort")
    }
}
