package __PACKAGE__

import android.Manifest
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import org.json.JSONArray
import org.json.JSONObject

internal fun publicSnapshot(value: JSONObject): String {
    require(value.keys().asSequence().all { it in setOf("state","event","announce") })
    require(value.opt("state") is JSONObject)
    if (value.has("event")) require((value.opt("event") as? String)?.let { it.isNotBlank() && it.length<=80 } == true)
    if (value.has("announce")) require(value.opt("announce") is Boolean && (!value.getBoolean("announce") || value.has("event")))
    return value.toString().also { require(it.toByteArray().size<=1024) }
}

// Only the newest complete snapshot survives a burst. Never queue delayed speech.
internal class LiveFeed(initial: JSONObject, private val role: PromptRole? = null, private val app: AgentConfig? = null) {
    private val first = publicSnapshot(initial)
    private var last = first
    private var seq = 0
    private var pending: String? = null
    private var state: JSONObject? = null
    private var ready = false

    // Called only by the WebSocket listener and recorder threads. No model,
    // network or game callbacks are permitted during a policy transition.
    private fun decide(op: String, now: Long, fields: JSONObject): JSONObject {
        val input = fields.put("mode", "coach").put("op", op).put("now", now).put("state", state)
        val reply = RigTurn { error("Unexpected coach callback") }.invoke(input)
        state = reply.getJSONObject("state")
        return reply
    }

    @Synchronized fun config(background: String = ""): JSONObject {
        check(state == null)
        val config = decide("config", 0, JSONObject().put("snapshot", first).put("webContext", background)).getJSONObject("config")
        return config.put("instructions", HostPromptComposer.live(role, app, config.getString("instructions")))
    }

    @Synchronized fun offer(number: Int, snapshot: JSONObject) {
        val text = publicSnapshot(snapshot)
        agentCheck(number>seq, "stale_turn")
        seq = number
        pending = text.takeUnless { it == last }
    }

    @Synchronized fun event(event: JSONObject, now: Long): JSONObject {
        check(state != null)
        if (event.getString("type") == "session.updated") {
            check(!ready)
            ready = true
            return JSONObject()
        }
        check(ready)
        return decide("event", now, JSONObject().put("event", event))
    }

    data class Delivery(val text: String, val speak: Boolean)
    @Synchronized fun poll(now: Long, playing: Boolean): Delivery? {
        val text = pending ?: return null
        if (!ready) return null
        val result = decide("poll", now, JSONObject().put("snapshot", text).put("playing", playing))
        if (!result.has("text")) return null
        pending = null
        last = text
        return Delivery(result.getString("text"), result.optBoolean("speak"))
    }
}

/** Consent and hang-up stay native. The game resumes touch input after consent. */
internal class LiveCoachPanel(private val activity: HostMiniappActivity, private val account: String, private val title: String = "") {
    private val main = Handler(Looper.getMainLooper())
    private var panel: HostSheet? = null
    private var link: LiveConnection? = null
    private var feed: LiveFeed? = null
    private var stream: String? = null
    private var button: Button? = null
    private val expire = Runnable { close() }
    private val authStore = HostSessionStore(activity)
    // Avoid decrypting the session on the UI thread for every game tick.
    private val checkAccount = object : Runnable {
        override fun run() {
            if (link==null) return
            if (authStore.load()?.userId!=account) close()
            else main.postDelayed(this,2000)
        }
    }
    val active get() = panel!=null || link!=null

    fun close() {
        main.removeCallbacks(expire)
        main.removeCallbacks(checkAccount)
        stream?.let { activity.agentEvent("hostLiveEnded",it) }
        stream = null
        feed = null
        link?.cancel()
        link = null
        button?.let { (it.parent as? ViewGroup)?.removeView(it) }
        button = null
        panel?.dismiss()
        panel = null
    }

    fun control(op: String, request: JSONObject): JSONObject {
        val id = request.getString("stream")
        if (op=="stopLiveCoach") {
            if (stream==id) close()
        } else {
            agentCheck(stream==id && feed!=null, "closed")
            feed!!.offer(request.agentInt("seq"),request.getJSONObject("snapshot"))
        }
        return JSONObject()
    }

    fun open(initial: JSONObject, until: Long, complete: (Result<JSONObject>)->Unit) {
        val first = publicSnapshot(initial)
        val dialog = HostSheet(activity,HostTheme(activity),"实时语音陪玩","试用不扣积分 · 最多 2 分钟、10 次回复")
        dialog.note("通话期间将持续发送麦克风声音和游戏提供的公开状态给千问。关键事件可触发语音提醒，陪玩不会操作游戏。")
        val note = dialog.note("开始后点屏幕上的挂断按钮可随时结束。")
        panel = dialog
        var accepted = false
        dialog.onClosed = {
            if (panel===dialog) panel=null
            if (!accepted) complete(Result.failure(HostChatCancelledException()))
        }
        dialog.action("取消") { dialog.dismiss() }
        dialog.action("开启语音陪玩",primary=true) {
            if (accepted || panel!==dialog) return@action
            if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED) {
                note.text="授权后请重新开启陪玩"
                activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO),7241)
                return@action
            }
            val auth = authStore.load()
            val now = System.currentTimeMillis()
            if (auth?.userId!=account || auth.expiresAtEpochSeconds<=now/1000 || until<=now ||
                !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                dialog.dismiss()
                return@action
            }
            val page = activity.agentContext
            val role = page?.boundCharacter?.let { PromptRole.load(activity, account, it) }
            val queue = LiveFeed(JSONObject(first), role, page?.freeze()?.config)
            val id = agentId()
            val root = activity.findViewById<FrameLayout>(android.R.id.content)
            val control = Button(activity).apply {
                text="连接中 · 挂断"
                setOnClickListener { close() }
            }
            val next = LiveConnection(auth.accessToken,JSONObject(),true,false,"",
                { line -> main.post {
                    if (stream==id) {
                        control.text="录音中 · 挂断"
                        activity.agentEvent("hostLiveCaption",id+"|"+line)
                    }
                } },
                { main.post { if (stream==id) close() } },queue)
            stream=id
            feed=queue
            link=next
            button=control
            accepted=true
            dialog.dismiss()
            val wrap=ViewGroup.LayoutParams.WRAP_CONTENT
            runCatching {
                root.addView(control,FrameLayout.LayoutParams(wrap,wrap,Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                    topMargin=(8 * activity.resources.displayMetrics.density).toInt()
                })
                main.postDelayed(expire,minOf(until-now,auth.expiresAtEpochSeconds*1000-now,120000L))
                main.postDelayed(checkAccount,2000)
                next.startWithBackground(RigSearch(activity, account), title)
                JSONObject().put("stream",id)
            }.onFailure { close() }.also(complete)
        }
        dialog.show()
    }
}
