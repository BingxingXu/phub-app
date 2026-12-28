package __PACKAGE__

import androidx.activity.ComponentActivity
import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.TextureView
import android.graphics.SurfaceTexture
import android.widget.*
import com.lynx.jsbridge.LynxMethod
import com.lynx.jsbridge.LynxModule
import com.lynx.react.bridge.Callback
import com.lynx.react.bridge.JavaOnlyArray
import com.lynx.tasm.LynxView
import com.lynx.tasm.LynxViewBuilder
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

private const val origin = "http://127.0.0.1:43871"
private fun media(id: String) = "$origin/media/${Uri.encode(id)}"

class MediaSessionModule(context: Context, param: Any?) : LynxModule(context, param) {
    private val game = param as HostMediaSessionActivity
    @LynxMethod fun call(action: String, value: String, callback: Callback) {
        game.runOnUiThread { game.action(action, value) }
        callback.invoke("")
    }
}

/** Register only this method under MiniAppHost, never the full miniapp permission surface. */
class RecentProgressModule(context: Context, param: Any?) : LynxModule(context, param) {
    private val port = param as RecentProgressPort
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    @LynxMethod fun recentProgress(frame: String, callback: Callback) {
        main.post {
            val reply = port.receive(frame)
            runCatching { callback.invoke(reply) }
        }
    }
}

// Only an APK asset or a verified media player receives this bridge.
class HostMediaSessionActivity : ComponentActivity() {
    private var avatar: AvatarMount? = null
    private var visit: GameVisit? = null
    private var unwatch: (() -> Unit)? = null
    private val progress = RecentProgressPort {
        visit?.takeIf { playing && !isDestroyed && !isFinishing }
    }

    private fun closeVisit() {
        visit?.flush()
        visit = null
    }

    private val remote by lazy {
        if (intent.hasExtra("playerDigest")) runCatching { HostMediaSession(this) }.getOrNull() else null
    }
    private lateinit var view: LynxView
    private var movie: MediaPlayer? = null
    private var movieReady = false
    private var menu: HostGameMenu? = null
    private val playing get() = active && menu == null
    private var standby: MediaPlayer? = null
    private var standbyDigest: String? = null
    private var standbyReady = false

    private fun discardStandby() {
        standby?.release()
        standby = null
        standbyDigest = null
        standbyReady = false
    }

    // Prepare a single local file without a surface or playback. Never attach
    // it until the current frame's authorized, verified source matches.
    private fun prepareStandby(digest: String, file: java.io.File) {
        if (digest == standbyDigest) return
        discardStandby()
        runCatching {
            val player = MediaPlayer()
            standby = player
            standbyDigest = digest
            player.setOnPreparedListener { if (it === standby) standbyReady = true }
            player.setOnErrorListener { p, _, _ ->
                if (p === standby) discardStandby()
                true
            }
            player.setDataSource(file.absolutePath)
            player.prepareAsync()
        }.onFailure { discardStandby() }
    }

    private fun takeStandby(media: HostMediaSession.Source): MediaPlayer? {
        if (!standbyReady || media.digest != standbyDigest) return null
        val player = standby
        standby = null
        discardStandby()
        return player
    }
    private val layers = mutableMapOf<String, ImageView>()
    private val audio = mutableMapOf<String, MediaPlayer>()
    private val io = Executors.newFixedThreadPool(3)
    // A cutscene must not queue behind the three audio buses or stale background artwork.
    private val movieIo = Executors.newSingleThreadExecutor()
    private var movieRequest: java.util.concurrent.Future<*>? = null
    private val warmer = Executors.newSingleThreadScheduledExecutor()
    private var preload: java.util.concurrent.Future<*>? = null
    private fun schedulePreload() {
        preload?.cancel(true)
        val client = remote ?: return
        if (client.offline || !active || busy || client.capacity == 0 || frame.optString("status") !in listOf("text","video","wait")) return
        // Don't evict the incoming clip while its HEAD check is still in flight.
        if ((frame.optJSONObject("video") != null && movie == null) ||
            (backgroundId.isNotEmpty() && loopPlayer == null)) return
        val current = frame
        preload = warmer.schedule({
            runCatching {
                client.preload { digest, file ->
                    runOnUiThread {
                        if (active && !isDestroyed && !isFinishing && current === frame && client.capacity > 0)
                            prepareStandby(digest, file)
                    }
                }
            }
        }, 80, java.util.concurrent.TimeUnit.MILLISECONDS)
    }
    private fun preloadSettings() {
        val client = remote ?: return
        io.execute {
            val used = client.usage()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                val capacities = client.capacities
                fun setCapacity(capacity: Int) {
                    preload?.cancel(true)
                    discardStandby()
                    warmer.execute {
                        val ok = runCatching { client.setCapacity(capacity) }.isSuccess
                        runOnUiThread {
                            if (!isDestroyed && !isFinishing) {
                                if (!ok) Toast.makeText(this,"预下载空间调整失败",Toast.LENGTH_SHORT).show()
                                schedulePreload()
                            }
                        }
                    }
                }
                if (appStorage) {
                    val info = JSONObject().put("used",used).put("capacity",client.capacity)
                        .put("options",org.json.JSONArray(capacities))
                    offerCache("preload",info) { name, value ->
                        if (name == "setPreload") value.toIntOrNull()?.takeIf { it in capacities }?.let(::setCapacity)
                    }
                    return@runOnUiThread
                }
            }
        }
    }
    private var offlineDialog: HostPrompt? = null
    private var groupDialog: HostPrompt? = null
    private fun groupMenu() {
        val client = remote ?: return
        val current = frame
        preload?.cancel(true)
        warmer.execute {
            val usage = client.groupUsage()
            val plan = runCatching { client.groupPlan() }.getOrNull()
            runOnUiThread {
                if (!active || isDestroyed || current !== frame) return@runOnUiThread
                val total = plan?.items?.sumOf { it.bytes } ?: 0L
                fun clear() {
                    warmer.execute {
                        val ok = runCatching { client.clearGroups() }.isSuccess
                        runOnUiThread {
                            if (!isDestroyed) Toast.makeText(this,if (ok) "已清理缓存" else "清理失败",Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                fun download(plan: HostMediaGroup.Plan) {
                    val dialog = HostPrompt(this).setTitle("正在下载媒体")
                        .setMessage("0%").setNegativeButton("取消",null).show()
                    groupDialog = dialog
                    val job = warmer.submit {
                        val ok = runCatching { client.download(plan) { percent ->
                            runOnUiThread { if (dialog.isShowing) dialog.setMessage("$percent%") }
                        } }.isSuccess
                        runOnUiThread {
                            if (!isDestroyed && dialog.isShowing) {
                                dialog.dismiss()
                                Toast.makeText(this,if (ok) "已下载" else "下载中断，请检查 Wi-Fi 和可用空间后继续",Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    dialog.setOnDismissListener {
                        job.cancel(true)
                        if (groupDialog === dialog) groupDialog = null
                    }
                }
                if (appStorage) {
                    val info = JSONObject().put("used",usage).put("limit",HostMediaGroup.LIMIT)
                    if (plan != null) info.put("id",plan.group).put("total",total).put("missing",plan.missing)
                    offerCache("group",info) { name, _ ->
                        if (name == "clearGroups" && usage > 0) clear()
                        if (name == "downloadGroup" && plan != null && plan.missing > 0 &&
                            total <= HostMediaGroup.LIMIT && groupDialog == null) download(plan)
                    }
                    return@runOnUiThread
                }
            }
        }
    }

    private var frame = JSONObject()
    private var busy = false
    private var active = false
    private val resumeAudio = mutableSetOf<MediaPlayer>()

    @Suppress("DEPRECATION")
    override fun finish() {
        super.finish()
        val animate = android.os.Build.VERSION.SDK_INT < 26 || android.animation.ValueAnimator.areAnimatorsEnabled()
        overridePendingTransition(if (animate) R.anim.host_miniapp_hold else 0,
            if (animate) R.anim.host_miniapp_exit else 0)
    }

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        actionBar?.hide()
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        immersive()
        val root = FrameLayout(this)
        root.setBackgroundColor(0xff141310.toInt())
        for ((slot, gravity) in mapOf("background" to Gravity.CENTER, "left" to Gravity.START, "center" to Gravity.CENTER, "right" to Gravity.END)) {
            val image = ImageView(this)
            image.scaleType = if (slot == "background") ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.FIT_END
            layers[slot] = image
            root.addView(image, FrameLayout.LayoutParams(if(slot == "background") -1 else -2,-1,gravity))
            if (slot == "background") installBackdrop(root)
        }
        val published = intent.hasExtra("playerDigest") && !intent.getBooleanExtra("development", false)
        val sessions = if (published) HostSessionStore(this) else null
        val login = sessions?.load()?.takeIf { it.userId == intent.getStringExtra("user") }
        view = LynxViewBuilder().apply {
            val wire = MediaSessionWire
            registerModule(wire.module, MediaSessionModule::class.java, this@HostMediaSessionActivity)
            if (login != null) registerModule("MiniAppHost", RecentProgressModule::class.java, progress)
        }.build(this)
        // The scene stays full bleed, while interactive Lynx controls avoid the cutout and IME.
        gameRoot = FrameLayout(this)
        window.protectHostContent(gameRoot)
        gameRoot.addView(view, FrameLayout.LayoutParams(-1, -1))
        root.addView(gameRoot, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        status = TextView(this).apply {
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(0xcc141310.toInt())
            setTextColor(android.graphics.Color.WHITE)
            gravity = Gravity.CENTER
        }
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        showStatus("正在加载…")
        if (intent.hasExtra("playerDigest")) {
            io.execute {
                val player = runCatching { requireNotNull(remote).player() }.getOrNull()
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    if (player == null) {
                        Toast.makeText(this,"播放器校验失败，请重新打开应用",Toast.LENGTH_LONG).show()
                        finish()
                    } else if (!isFinishing) {
                        // Start only after the cached player passed its release digest check.
                        if (login != null && sessions != null) {
                            val recorder = GameVisit()
                            visit = recorder
                            unwatch = sessions.watchLogin(login.userId, login.loginId, ::closeVisit)
                            visit?.start(HostAgentStore(applicationContext, login.userId,
                                requireNotNull(intent.getStringExtra("app")), requireNotNull(intent.getStringExtra("release"))))
                        }
                        view.renderTemplate(player, emptyMap<String,Any>())
                    }
                }
            }
        } else {
            val preview = runCatching { assets.open("media-session.lynx.bundle").use { it.readBytes() } }.getOrNull()
            if (preview == null) {
                Toast.makeText(this,"此版本未启用本地预览",Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            view.renderTemplate(preview,emptyMap<String,Any>())
        }
        val owner = intent.getStringExtra("localOwner") ?: intent.getStringExtra("user")
        val app = intent.getStringExtra("app") ?: MediaStorageKeys.PREVIEW
        if (owner != null) {
            avatar = AvatarMount(this,MediaStorageKeys.avatar(owner,app),RoleLibrary(this,owner).active()).also {
                gameRoot.addView(it,FrameLayout.LayoutParams(-1,-1))
            }
        }
        val theme = HostTheme(this)
        val info = HostGameInfo(intent.getStringExtra("name") ?: "媒体播放器", app,
            intent.getStringExtra("release"), intent.getStringExtra("build") ?: "local",
            intent.getStringExtra("version"), intent.getStringExtra("builtAt"),
            intent.getStringExtra("publishedAt"), intent.getBooleanExtra("development", remote == null))
        val bar = gameBar(theme, more = {
            val controls = if (remote != null && !busy && frame.has("stage") && !frame.has("video"))
                listOf((if (remote?.offline == true) "联网同步进度" else "存档与缓存") to { action("openStorage") })
                else emptyList()
            pausePlayback()
            menu = HostGameMenu(this, info, avatar, capabilityNotes = listOf("由宿主管理媒体播放、会话和本机缓存。"),
                controls = controls) {
                menu = null
                if (active && !isFinishing && !isDestroyed) resumePlayback()
            }
            menu?.show()
        }, close = ::finish)
        (view.layoutParams as FrameLayout.LayoutParams).topMargin = theme.dp(GAME_BAR_DP)
        gameRoot.addView(bar, FrameLayout.LayoutParams(-1, theme.dp(GAME_BAR_DP), Gravity.TOP))
    }

    @Suppress("DEPRECATION")
    private fun immersive() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    private fun emit() {
        frame.put("wide", resources.configuration.screenWidthDp >= 760).put("busy",busy)
        frame.put("journalUI",true)
        frame.put("storageMenu",remote != null)
        remote?.let { client ->
            val caps = JSONObject().put("released",client.released)
            avatar?.takeIf { it.available }?.let {
                caps.put("avatar", JSONObject()
                    .put("toggle",getString(if (it.enabledByUser) R.string.avatar_hide else R.string.avatar_show))
                    .put("reset",getString(R.string.avatar_reset)))
            }
            cacheOffer?.takeIf { it.frame === frame }?.let { caps.put(it.page,it.info) }
            frame.put("storageUI",caps)
        }
        frame.put("offline",remote?.offline == true)
        view.sendGlobalEvent("frame",JavaOnlyArray.of(frame.toString()))
    }
    private lateinit var status: TextView

    private fun showStatus(message: String = "", retry: (() -> Unit)? = null) {
        status.text = message
        status.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
        status.setOnClickListener(if (retry == null) null else View.OnClickListener { retry() })
        status.isClickable = retry != null
    }

    private fun sceneStatus() {
        if (!frame.has("stage") || frame.optJSONObject("video") != null) return
        val background = layers.getValue("background")
        when {
            backdrop.alpha > 0f || background.drawable != null ||
                frame.getJSONObject("stage").optString("background").isBlank() -> showStatus()
            background.tag == null -> showStatus("背景加载失败，点击重试") {
                loadLayer("background", background, frame.getJSONObject("stage").optString("background"))
                sceneStatus()
            }
            else -> showStatus("正在加载画面…")
        }
    }

    private lateinit var gameRoot: FrameLayout
    private var playerCapability = ""
    private val appStorage get() = remote != null

    // Only send aggregate sizes to the player. Keep the plan, permissions and
    // session on this side and consume each offer at most once on its frame.
    private class CacheOffer(val frame: JSONObject, val page: String, val info: JSONObject,
                             val accept: (String,String) -> Unit)
    private var cacheOffer: CacheOffer? = null

    private fun offerCache(page: String, info: JSONObject, accept: (String,String) -> Unit) {
        if (!active || busy || remote?.offline != false || !frame.has("stage")) return
        cacheOffer = CacheOffer(frame,page,info,accept)
        showStorage(page)
    }

    private fun showStorage(event: String, slot: String? = null): Boolean {
        if (!appStorage || remote == null) return false
        // A pending offline commit can conflict before the first frame arrives.
        if (!frame.has("stage")) {
            frame.put("choices",org.json.JSONArray()).put("pendingResume",true)
            showStatus()
        }
        emit()
        view.sendGlobalEvent("storage",JavaOnlyArray.of(event,slot.orEmpty()))
        return true
    }

    private fun saveMenu() {
        if (remote?.offline == true) {
            offlineSync()
            return
        }
        showStorage("home")
    }

    private fun composeLine() {
        val theme = HostTheme(this)
        val dialog = HostSheet(this, theme, "输入消息")
        val input = theme.input("请输入内容", android.text.InputType.TYPE_CLASS_TEXT).apply {
            setSingleLine(true)
            filters = arrayOf(android.text.InputFilter.LengthFilter(1000))
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND or
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
        }
        fun submit() {
            val line = input.text.toString().trim()
            if(line.isEmpty()) return
            dialog.dismiss()
            action("ask",line)
        }
        input.setOnEditorActionListener { _,id,_ ->
            if(id == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) { submit(); true } else false
        }
        theme.addRow(dialog.body, input)
        dialog.action("取消") { dialog.dismiss() }
        dialog.action("发送", primary = true) { submit() }
        dialog.show()
        input.requestFocus()
        input.post { getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.showSoftInput(input, 0) }
    }

    private fun offlineSync(conflict: Boolean = false) {
        showStorage(if (conflict) "syncConflict" else "syncRequired")
    }

    fun action(name: String, value: String = "") {
        if (name == "storageReady") {
            return
        }
        if (busy || isDestroyed) return
        val offer = cacheOffer
        cacheOffer = null
        if (name == "closeStorage" && frame.optBoolean("pendingResume")) {
            finish()
            return
        }
        if (name in listOf("downloadGroup","clearGroups","setPreload","closeStorage")) {
            if (name != "closeStorage" && active && appStorage && remote?.offline == false && offer?.frame === frame)
                offer?.accept?.invoke(name,value)
            return
        }
        if (appStorage && remote?.offline == false && frame.has("stage")) {
            when (name) {
                "preloadSettings" -> { preloadSettings(); return }
                "groupMenu" -> {
                    if (frame.optString("status") in listOf("video","wait"))
                        Toast.makeText(this,"请在播放结束后再下载",Toast.LENGTH_SHORT).show()
                    else groupMenu()
                    return
                }
                "toggleAvatar" -> { avatar?.takeIf { it.available }?.let { it.enabledByUser = !it.enabledByUser }; return }
                "resetAvatar" -> { avatar?.takeIf { it.available }?.command("reset"); return }
            }
        }
        if (name == "openStorage") {
            if (remote != null && frame.has("stage")) saveMenu()
            return
        }
        if (name == "ready") playerCapability = value
        if (name == "ask" && value.isBlank()) {
            composeLine()
            return
        }
        // Let an already authorized transfer finish during the action request.
        if (name != "next" && name != "ended") {
            preload?.cancel(true)
            discardStandby()
        }
        busy = true
        if (name=="offline") {
            offlineDialog = HostPrompt(this).setTitle("下载离线内容")
                .setMessage("正在准备…").setCancelable(false)
                .setNegativeButton("取消"){ remote?.cancelOffline() }.show()
        }
        val pending = Runnable { if (busy && !isDestroyed) emit() }
        if (name == "ask") view.postDelayed(pending, 450)
        val request = JSONObject().put("action",name).put("value",value).put("token",frame.optString("token")).toString()
        io.execute {
            val result = runCatching {
                remote?.let { client ->
                    if (name=="offline") return@runCatching client.prepare { percent ->
                        runOnUiThread { offlineDialog?.setMessage("正在下载 $percent%") }
                    }
                    return@runCatching client.act(name,value)
                }
                val c = URL("$origin/act").openConnection() as HttpURLConnection
                try {
                    c.connectTimeout = 5000
                    c.readTimeout = 40000
                    c.instanceFollowRedirects = false
                    c.setRequestProperty("Origin",origin)
                    c.doOutput = true
                    c.outputStream.use { it.write(request.toByteArray()) }
                    JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                } finally { c.disconnect() }
            }
            runOnUiThread {
                if(isDestroyed || isFinishing) return@runOnUiThread
                offlineDialog?.dismiss()
                offlineDialog = null
                view.removeCallbacks(pending)
                busy = false
                result.onSuccess {
                    if (name == "offline") Toast.makeText(this,"已进入离线模式",Toast.LENGTH_SHORT).show()
                    if (it.optBoolean("saved")) Toast.makeText(this,"进度已保存",Toast.LENGTH_SHORT).show()
                    else { frame = it; render() }
                    schedulePreload()
                }.onFailure {
                    if (it is java.io.InterruptedIOException && it !is java.net.SocketTimeoutException && name=="offline") {
                        schedulePreload()
                        return@onFailure
                    }
                    if (it is HostMediaSession.OfflineBoundary || it is HostMediaSession.OfflineConflict) {
                        offlineSync(it is HostMediaSession.OfflineConflict)
                        return@onFailure
                    }
                    if (it is HostMediaSession.SlotConflict) {
                        val slot = it.slot
                        showStorage("slotConflict",slot)
                        return@onFailure
                    }
                    if (remote != null) {
                        val message = when(name) {
                            "offline" -> "下载未完成，请检查权限、可用空间和网络。"
                            "sync", "discard" -> "无法连接云端，离线进度仍保留。"
                            "load" -> "没有可读取的存档，或网络不可用。"
                            "save" -> "当前进度未保存，请稍后重试。"
                            else -> "暂时无法同步，请检查网络或重新打开应用。"
                        }
                        HostPrompt(this).setMessage(message)
                            .setPositiveButton("重试") { action(if (name in listOf("offline","sync","discard")) name else "retry") }
                            .setNegativeButton(if (frame.has("stage")) "取消" else "退出"){
                                if (!frame.has("stage")) finish() else emit()
                            }.show()
                        return@onFailure
                    }
                    HostPrompt(this).setMessage("无法连接本地预览服务，请检查 USB 连接和预览包。")
                        .setPositiveButton("重试") { action("ready", playerCapability) }.setNegativeButton("退出"){ finish() }.show()
                }
            }
        }
    }

    private val mediaFiles by lazy {
        HostMediaCache.get(this).files(MediaStorageKeys.preview(HostSessionStore(this).lastLocalAccountId()))
    }

    // Local game IDs can be reused by another package on the same USB port.
    // Prefer the content digest, with a short reuse window for older game servers.
    private fun localMedia(id: String): Uri {
        val remote = Uri.parse(media(id))
        fun open(method: String) = (URL(remote.toString()).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = 4000
            readTimeout = 15000
        }
        return try {
            val head = open("HEAD")
            val size: Long
            val tag: String?
            try {
                if (head.responseCode != 200 || head.getHeaderField("Cache-Control").orEmpty().contains("no-store", true)) return remote
                size = head.contentLengthLong
                tag = head.getHeaderField("ETag")
            } finally { head.disconnect() }
            // Large movies continue to stream without waiting for a full download.
            if (size !in 1..(32L * 1024 * 1024)) return remote
            val key = "$id:$size:${tag ?: System.currentTimeMillis() / 600000L}"
            val file = mediaFiles.find(key) ?: mediaFiles.store(key, size) { target ->
                val get = open("GET")
                try {
                    check(get.responseCode == 200 && get.getHeaderField("ETag") == tag)
                    check(!get.getHeaderField("Cache-Control").orEmpty().contains("no-store", true))
                    get.inputStream.use { input ->
                        target.outputStream().use { output ->
                            HostNativeImagePolicy.copyBounded(input, output, size) {
                                if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                            }
                        }
                    }
                } finally { get.disconnect() }
            }
            if (file != null) Uri.fromFile(file) else remote
        } catch (_: Exception) { remote }
    }

    private fun source(id: String) = runCatching {
        remote?.media(id) ?: HostMediaSession.Source(localMedia(id))
    }.getOrNull()

    private fun sound(bus: String, id: String, loop: Boolean = false) {
        audio.remove(bus)?.release()
        if(id.isBlank()) return
        val player = MediaPlayer()
        audio[bus] = player
        player.isLooping = loop
        if(bus=="bgm") player.setVolume(.22f,.22f)
        player.setOnPreparedListener { if(playing) it.start() else resumeAudio.add(it) }
        player.setOnErrorListener { _,_,_ -> true }
        io.execute {
            val media = source(id) ?: return@execute
            runOnUiThread {
                if (!isDestroyed && audio[bus] === player) runCatching {
                    player.setDataSource(this, media.uri, media.headers)
                    player.prepareAsync()
                }.onFailure { audio.remove(bus)?.release() }
            }
        }
    }

    // A separate texture stays above the still and below transparent sprites.
    // A failed or buffering loop never consumes a story action.
    private lateinit var backdrop: TextureView
    private var backgroundId = ""
    private var loopPlayer: MediaPlayer? = null
    private var loopReady = false
    private fun releaseLoop() {
        loopPlayer?.release()
        loopPlayer = null
        loopReady = false
        setLoopVisible(false)
    }

    private fun setLoopVisible(visible: Boolean) {
        backdrop.alpha = if (visible) 1f else 0f
        // A differently shaped poster must not show through the video margins.
        layers.getValue("background").alpha = if (visible) 0f else 1f
    }

    private fun resizeVideo(player: MediaPlayer) {
        val w = backdrop.width
        val h = backdrop.height
        if (w <= 0 || h <= 0 || player.videoWidth <= 0 || player.videoHeight <= 0) return
        // Match FIT_CENTER by shrinking the texture along one axis.
        val ratio = player.videoWidth.toFloat() * h / (player.videoHeight.toFloat() * w)
        backdrop.setTransform(android.graphics.Matrix().apply {
            setScale(minOf(1f, ratio), minOf(1f, 1f / ratio), w / 2f, h / 2f)
        })
    }

    private fun attachVideo(player: MediaPlayer) {
        val texture = backdrop.surfaceTexture ?: return
        val surface = android.view.Surface(texture)
        try { player.setSurface(surface) } finally { surface.release() }
    }

    private fun updateLoop(id: String) {
        if (backgroundId != id) {
            releaseLoop()
            backgroundId = id
        }
        if (!backdrop.isAvailable || id.isBlank() || !active || isDestroyed || loopPlayer != null) return
        val request = ++loopRequest
        io.execute {
            val clip = source(id) ?: return@execute
            runOnUiThread {
                if (!active || isDestroyed || request != loopRequest || backgroundId != id ||
                    loopPlayer != null || !backdrop.isAvailable) return@runOnUiThread
                playLoop(clip, takeStandby(clip))
                schedulePreload()
            }
        }
    }

    private var loopRequest = 0
    private fun playLoop(clip: HostMediaSession.Source, prepared: MediaPlayer?) {
        val player = prepared ?: MediaPlayer()
        loopPlayer = player
        fun failed() {
            if (loopPlayer !== player) return
            releaseLoop()
            if (prepared != null && active) playLoop(clip, null)
        }
        player.setOnErrorListener { _, _, _ -> failed(); true }
        player.setOnVideoSizeChangedListener { p, _, _ -> if (loopPlayer === p) resizeVideo(p) }
        player.setOnInfoListener { p, what, _ ->
            if (loopPlayer === p && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                setLoopVisible(true)
                sceneStatus()
                reportFrame()
            }
            false
        }
        fun ready() {
            if (loopPlayer !== player) return
            loopReady = true
            resizeVideo(player)
            if (playing) player.start()
        }
        runCatching {
            attachVideo(player)
            player.setVolume(0f,0f)
            player.isLooping = true
            if (prepared != null) ready() else {
                player.setOnPreparedListener { ready() }
                player.setDataSource(this,clip.uri,clip.headers)
                player.prepareAsync()
            }
        }.onFailure { failed() }
    }

    private fun installBackdrop(root: FrameLayout) {
        backdrop = TextureView(this).apply { isOpaque = false }
        backdrop.alpha = 0f
        backdrop.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                movie?.let {
                    attachVideo(it)
                    if (movieReady) {
                        resizeVideo(it)
                        if (playing) it.start()
                    }
                } ?: updateLoop(backgroundId)
            }
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                if (loopReady) loopPlayer?.let { resizeVideo(it) }
                if (movieReady) movie?.let { resizeVideo(it) }
            }
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                if (movieReady) movie?.pause()
                movie?.setSurface(null)
                releaseLoop()
                return true
            }
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }
        root.addView(backdrop, FrameLayout.LayoutParams(-1,-1))
    }

    private var music = ""
    private var frameReported = false
    private fun reportFrame() {
        if (frameReported || isDestroyed || !active) return
        val client = remote ?: return
        val start = intent.getLongExtra("playerStarted", 0L)
        if (start <= 0L) return
        frameReported = true
        val elapsed = android.os.SystemClock.elapsedRealtime() - start
        io.execute { runCatching { client.firstFrame(elapsed) } }
    }

    private fun loadLayer(slot: String, image: ImageView, id: String) {
        if (id == image.tag) return
        image.tag = id
        image.setImageDrawable(null)
        if(id.isNotBlank()) io.execute {
            val bitmap = runCatching { val uri = requireNotNull(source(id)).uri
                if (uri.scheme == "file") BitmapFactory.decodeFile(uri.path)
                else if (remote != null) null else URL(media(id)).openStream().use { BitmapFactory.decodeStream(it) } }.getOrNull()
            runOnUiThread { if(!isDestroyed && id == image.tag) {
                // setImageBitmap(null) can leave an empty BitmapDrawable, which
                // would hide the retry prompt even though no pixels arrived.
                if (bitmap == null) image.tag = null else image.setImageBitmap(bitmap)
                if (slot == "background") sceneStatus()
                if (bitmap != null && slot == "background") image.postOnAnimation {
                    if (id == image.tag && !frame.has("video")) reportFrame()
                }
            } }
        }
    }

    private fun render() {
        val stage = frame.getJSONObject("stage")
        val film = frame.optJSONObject("video")
        for((slot,image) in layers){
            image.visibility = if (film == null) View.VISIBLE else View.INVISIBLE
            if (film != null) continue
            val id = if(slot=="background") stage.optString(slot) else stage.getJSONObject("sprites").optString(slot)
            loadLayer(slot, image, id)
        }
        movieRequest?.cancel(true)
        movie?.release()
        movie = null
        movieReady = false
        if (film != null || backgroundId.isBlank()) setLoopVisible(false)
        // Queue the still before the optional, larger animated backdrop.
        updateLoop(if (film == null) frame.optString("backgroundLoop") else "")
        if (film == null) sceneStatus() else showStatus()
        for(bus in listOf("bgm","voice","sfx")){
            val clip = frame.optJSONObject(bus)
            val id = clip?.optString("assetId").orEmpty()
            if(bus=="bgm" && music==id) continue
            if(bus=="bgm") music=id
            sound(bus,id,clip?.optBoolean("loop")==true)
        }
        val current = frame
        emit()
        if (film == null && stage.optString("background").isBlank()) {
            view.postOnAnimation { if (current === frame) reportFrame() }
        }
        if(film!=null){
            view.postDelayed({
                if (!isDestroyed && current === frame && backdrop.alpha == 0f && status.visibility != View.VISIBLE)
                    showStatus("正在加载视频…")
            }, 180)
            movieRequest = movieIo.submit {
                val media = source(film.getString("assetId"))
                runOnUiThread {
                    if (!isDestroyed && current === frame) {
                        if (media != null) {
                            playMovie(current, film, media, takeStandby(media))
                            schedulePreload()
                        } else showStatus("视频加载失败，点击重试") { action("ready", playerCapability) }
                    }
                }
            }
        }
        if(frame.has("wait")) view.postDelayed({ if(current===frame) action("ended") },frame.getLong("wait"))
    }

    private fun playMovie(current: JSONObject, film: JSONObject, media: HostMediaSession.Source, prepared: MediaPlayer?) {
        val player = prepared ?: MediaPlayer()
        movie = player
        fun failed() {
            if (movie !== player) return
            player.release()
            movie = null
            movieReady = false
            if (prepared != null) playMovie(current, film, media, null)
            else showStatus("视频加载失败，点击重试") { action("ready", playerCapability) }
        }
        player.setOnErrorListener { _, _, _ -> failed(); true }
        player.setOnVideoSizeChangedListener { p, _, _ -> if (movie === p) resizeVideo(p) }
        player.setOnCompletionListener { if (movie === it && current === frame) {
            movieReady = false
            action("ended")
        } }
        player.setOnInfoListener { p, what, _ ->
            if (movie === p && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                setLoopVisible(true)
                showStatus()
                reportFrame()
            }
            false
        }
        fun ready() {
            if (movie !== player) return
            movieReady = true
            resizeVideo(player)
            if (playing && backdrop.isAvailable) player.start()
            tick(current,film,-1,player)
        }
        runCatching {
            attachVideo(player)
            if (film.optBoolean("mute")) player.setVolume(0f,0f)
            if (prepared != null) ready() else {
                player.setOnPreparedListener { ready() }
                player.setDataSource(this,media.uri,media.headers)
                player.prepareAsync()
            }
        }.onFailure { failed() }
    }

    private fun tick(current: JSONObject, film: JSONObject, last: Int, player: MediaPlayer) {
        if(isDestroyed || current!==frame) return
        val cues = film.optJSONArray("cues") ?: return
        if (movie !== player) return
        val time = player.currentPosition
        val index = (0 until cues.length()).firstOrNull {
            val cue = cues.getJSONObject(it)
            time in cue.getInt("start") until cue.getInt("end")
        } ?: -1
        if(index!=last) {
            val cue = cues.optJSONObject(index)
            frame.put("line",cue?.optString("line").orEmpty())
            sound("voice",cue?.optString("voice").orEmpty())
            emit()
        }
        view.postDelayed({ tick(current,film,index,player) },100)
    }

    override fun onPause(){
        active=false
        visit?.flush()
        groupDialog?.dismiss()
        offlineDialog?.dismiss()
        if (offlineDialog!=null) remote?.cancelOffline()
        preload?.cancel(true)
        discardStandby()
        pausePlayback()
        super.onPause()
    }
    private fun pausePlayback() {
        if (loopReady) loopPlayer?.pause()
        if (movieReady) movie?.pause()
        audio.values.filter { it.isPlaying }.forEach { it.pause(); resumeAudio.add(it) }
    }
    override fun onResume(){
        super.onResume()
        active=true
        schedulePreload()
        if (playing) resumePlayback()
    }
    private fun resumePlayback() {
        if (loopReady) loopPlayer?.start() else updateLoop(backgroundId)
        if (movieReady && backdrop.isAvailable) movie?.start()
        resumeAudio.filter { it in audio.values }.forEach { it.start() }
        resumeAudio.clear()
    }
    override fun onDestroy(){
        unwatch?.invoke()
        unwatch = null
        closeVisit()
        menu?.dismiss()
        remote?.releaseMedia()
        releaseLoop()
        movieIo.shutdownNow()
        warmer.shutdownNow()
        io.shutdownNow()
        audio.values.forEach { it.release() }
        discardStandby()
        movie?.release()
        movie = null
        view.destroy()
        super.onDestroy()
    }
}
