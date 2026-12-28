package __PACKAGE__

import android.content.Context
import android.widget.FrameLayout
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import org.json.JSONObject
import java.util.UUID

/** APK-bundled control plane, with the rendering surface supplied exclusively by the host. */
internal class HostAvatarService(
    private val surface: FrameLayout,
    private val scene: String,
    override val contract: ByteArray,
    private val binding: RoleAvatar = RoleAvatar(AvatarTexture.model(surface.context)),
) : NativeMiniService {
    companion object {
        const val ID = AVATAR_SERVICE_ID
        const val VERSION = "1.0.0"
    }
    override val serviceId = ID
    override val version = VERSION
    private var layer: AvatarLayer? = null

    override fun invoke(method: String, params: JSONObject): JSONObject {
        when (method) {
            "show" -> if (layer == null) {
                if (binding.manifest?.isFile != true)
                    throw HostServiceException("unavailable", "no local model")
                val view = AvatarLayer(surface.context,scene,binding.defaults.scale,binding)
                if(surface is AvatarMount) view.doubleTap = surface.onAvatarDoubleTap
                if (surface is AvatarMount && surface.gameOverlay) {
                    (surface.context as? android.app.Activity)?.let { RuntimeOverlay.find(it)?.attach(view.player) }
                }
                layer = view
                surface.addView(view,FrameLayout.LayoutParams(-1,-1))
                view.player.status = {
                    if (it == "ready" && layer === view) (surface as? AvatarMount)?.ready(view)
                    if (view.player.failure != null && layer === view) shutdown()
                }
            }
            "stop" -> shutdown()
            "reset" -> layer?.reset()
            "nod" -> layer?.player?.nod = true
            "playMotion", "setExpression" -> {
                val player = layer?.player ?: throw HostServiceException("unavailable","avatar hidden")
                val name = params.getString("name")
                if (method == "playMotion") {
                    if (name !in player.motionIndices) throw HostServiceException("invalid_params","unknown motion")
                    player.motion(name)
                } else {
                    player.expression = if (name == "neutral") -1 else player.faces[name]
                        ?: throw HostServiceException("invalid_params","unknown expression")
                }
                return JSONObject().put("accepted",true)
            }
            "getState" -> Unit
            else -> throw HostServiceException("invalid_params","unknown avatar command")
        }
        val player = layer?.player
        return JSONObject().put("visible",player != null).put("ready",(player?.frames ?: 0)>0)
            .put("scale",player?.scaleX ?: 0f)
    }

    override fun shutdown() {
        val view = layer ?: return
        layer = null
        view.player.stopExternal()
        view.player.running = false
        view.player.status = {}
        surface.removeView(view)
    }
}

/** One attachment per page. Preferences survive page replacement, handles and GL resources do not. */
internal class AvatarMount(context: Context, private val scene: String,
    initial: RoleAvatar = RoleAvatar(AvatarTexture.model(context))) : FrameLayout(context), DefaultLifecycleObserver {
    val gameOverlay = scene.startsWith("lynx:") || context is MiniGameActivity
    var onAvatarDoubleTap: (() -> Boolean)? = null
        set(value) {
            field=value
            (getChildAt(0) as? AvatarLayer)?.doubleTap=value
        }
    var onAvatarReady: (() -> Unit)? = null
    private var binding = initial
    private val visibilityKey = HostServicePolicy.sha256Hex(scene.toByteArray())
    private val key get() = visibilityKey + binding.revision
    fun bindRole(value: RoleAvatar) {
        if (value == binding) return
        release()
        binding = value
        refresh()
    }
    private val preferences = context.getSharedPreferences("avatar-layout",Context.MODE_PRIVATE)
    private var lifecycleOwner: LifecycleOwner? = null
    private var scope = HostServicePageScope()
    private var page: NativeServicePage? = null
    private var sessionId: String? = null
    private var priority = AvatarPriority()
    private var lastCue = mutableMapOf<String,Long>()
    private var clearFace: Runnable? = null
    private var resumed = false
    private var active = true
    val isActive get() = active
    val available get() = binding.manifest?.isFile == true
    var enabledByUser: Boolean
        get() = preferences.getBoolean("$visibilityKey.enabled",true)
        set(value) {
            preferences.edit().putBoolean("$visibilityKey.enabled",value).apply()
            refresh()
        }

    init { isMotionEventSplittingEnabled = false }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lifecycleOwner = findViewTreeLifecycleOwner()
        lifecycleOwner?.lifecycle?.addObserver(this)
    }
    override fun onDetachedFromWindow() {
        lifecycleOwner?.lifecycle?.removeObserver(this)
        lifecycleOwner = null
        resumed = false
        release()
        super.onDetachedFromWindow()
    }
    override fun onResume(owner: LifecycleOwner) { resumed = true; refresh() }
    override fun onPause(owner: LifecycleOwner) { resumed = false; release() }
    override fun onDestroy(owner: LifecycleOwner) { release() }

    fun activate(value: Boolean) {
        active = value
        refresh()
    }

    private fun refresh() {
        if (!resumed || !active || !enabledByUser || !isAttachedToWindow || !available) {
            release()
            return
        }
        if (page != null) return
        scope = HostServicePageScope()
        val bridge = HostServiceBroker.get(context).nativePage(scope,HostAvatarService.ID,this,key,binding)
        page = bridge
        bridge.dispatch(scope.id,"openSession",JSONObject().put("serviceId",HostAvatarService.ID)
            .put("apiVersion",1).put("versionRange","^1.0.0")) { reply ->
            sessionId = ((reply as? ServiceBridgeReply.Success)?.result as? JSONObject)?.getString("sessionId")
            if (sessionId == null) release() else command("show")
        }
    }

    fun command(method: String) {
        if (method == "reset" && sessionId == null) {
            preferences.edit().remove("$key.x").remove("$key.y").remove("$key.size").remove("$key.free").apply()
        }
        val id = sessionId ?: return
        page?.dispatch(scope.id,"invoke",JSONObject().put("sessionId",id)
            .put("requestId",UUID.randomUUID().toString()).put("method",method).put("params",JSONObject())) {
            if (it is ServiceBridgeReply.Failure) release()
        }
    }

    private var entered = false
    private var queuedEvent: String? = null
    private val chat = scene.startsWith("chat:")

    internal fun ready(layer: AvatarLayer) {
        if (!active || !resumed || layer !== getChildAt(0)) return
        onAvatarReady?.invoke()
        val queued = queuedEvent
        queuedEvent = null
        if (queued != null) layer.event(queued)
        else if (!entered) {
            val event = if (chat) "chat.enter" else "game.enter"
            val rule = layer.player.actions.rule(event)
            val key = "enter:$visibilityKey"
            val now = System.currentTimeMillis()
            val elapsed = now - preferences.getLong(key,0)
            if (rule != null && elapsed !in 0L until rule.cooldown.toLong() && layer.event(event))
                preferences.edit().putLong(key,now).apply()
        }
        entered = true
    }

    fun reaction(event: String, text: String = ""): Boolean {
        val layer = getChildAt(0) as? AvatarLayer
        if (layer == null || layer.player.frames == 0) {
            if (event == "companion.start" || event == "chat.wait") queuedEvent = event
            else queuedEvent = null
            return false
        }
        if (event == "chat.wait" || event == "chat.interrupt" || event == "chat.error" ||
            event == "chat.first" || event == "companion.stop") layer.cancelAction()
        if (event.startsWith("companion.") || event.startsWith("game.")) {
            if (priority.blocked("playMotion",priority.snapshot(),android.os.SystemClock.elapsedRealtime())) return true
        }
        return layer.event(event,text)
    }

    internal fun player() = (getChildAt(0) as? AvatarLayer)?.player
    private fun options(method: String): List<String> = when (method) {
        "playMotion" -> player()?.motionIndices?.keys?.toList() ?: avatarMotions.keys.toList()
        "setExpression" -> listOf("neutral") + player()?.faces.orEmpty().keys
        else -> emptyList()
    }

    fun followSpeech(voice: HostVoicePlayer) {
        player()?.speechPose = voice.speechPose()
    }

    fun sdk(method: String, name: String) = cue(method,name,null)

    fun agentTurn(account: String, release: String, event: Long, deadline: Long): AvatarAgentTurn? {
        val id = sessionId ?: return null
        if ((player()?.frames ?: 0) == 0) return null
        val captured = priority.snapshot()
        val principal = ToolPrincipal(account,release,scope.id,id,UUID.randomUUID().toString())
        return AvatarAgentTurn(principal,event,deadline,HostServiceBroker.get(context).avatarContract,
            options("playMotion"),options("setExpression"),{ sessionId == id && resumed && active }) { op, arg ->
            cue(op,arg,captured).getString("status")
        }
    }

    private fun cue(method: String, name: String, turn: Long?): JSONObject {
        val id = sessionId ?: return avatarResult("unavailable")
        val view = player() ?: return avatarResult("unavailable")
        if (method == "getState" && name.isEmpty()) {
            if (view.frames == 0) return avatarResult("loading")
            return avatarResult("ok",options("playMotion"),options("setExpression"))
        }
        if (method !in setOf("playMotion","setExpression") || name.length !in 1..40)
            return avatarResult("invalid")
        if (view.frames == 0 && method == "setExpression") return avatarResult("loading")
        if (name !in options(method)) return avatarResult("unsupported")
        val now = android.os.SystemClock.elapsedRealtime()
        if (turn != null && priority.blocked(method,turn,now)) return avatarResult("busy")
        if (turn == null && now - (lastCue[method] ?: -1000L) < 100L) return avatarResult("busy")
        var accepted = false
        page?.dispatch(scope.id,"invoke",JSONObject().put("sessionId",id)
            .put("requestId",UUID.randomUUID().toString()).put("method",method)
            .put("params",JSONObject().put("name",name))) { reply ->
            accepted = ((reply as? ServiceBridgeReply.Success)?.result as? JSONObject)?.optBoolean("accepted") == true
        }
        if (!accepted) return avatarResult("unavailable")
        if (turn == null) {
            priority.reserve(method,now)
            lastCue[method] = now
        }
        if (method == "setExpression") {
            clearFace?.let { removeCallbacks(it) }
            clearFace = null
            if (name != "neutral") {
                clearFace = Runnable { if (sessionId == id) view.expression = -1 }
                postDelayed(checkNotNull(clearFace),2500)
            }
        }
        return avatarResult("ok",options("playMotion"),options("setExpression"))
    }

    private fun release() {
        queuedEvent = null
        clearFace?.let { removeCallbacks(it) }
        clearFace = null
        priority = AvatarPriority()
        lastCue.clear()
        page?.closeScope(scope.id)
        page = null
        sessionId = null
    }

    fun controls(sheet: HostSheet) {
        if (!available) return
        sheet.toggle(context.getString(R.string.avatar_show),context.getString(R.string.avatar_hint),
            enabledByUser) { enabledByUser = it }
        sheet.row(context.getString(R.string.avatar_reset), "") { command("reset"); sheet.dismiss() }
    }
}

internal fun avatarResult(status: String, motions: Collection<String> = emptyList(),
                          expressions: Collection<String> = emptyList()) =
    JSONObject().put("status",status).put("motions",org.json.JSONArray(motions))
        .put("expressions",org.json.JSONArray(expressions))

/** Main-thread arbitration. New game cues can replace old ones; cloud replies cannot. */
internal class AvatarPriority {
    private val until = mutableMapOf<String, Long>()
    private val revision = mutableMapOf<String, Long>()
    private var sequence = 0L
    fun snapshot() = sequence
    fun blocked(method: String, turn: Long, now: Long) =
        (revision[method] ?: 0) > turn || now < (until[method] ?: 0)
    fun reserve(method: String, now: Long) {
        revision[method] = ++sequence
        until[method] = now + if (method == "playMotion") AVATAR_CLIP_MS else 2500L
    }
}
