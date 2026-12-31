package __PACKAGE__

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager.LayoutParams
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import androidx.activity.addCallback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

// The pause acknowledgement and revision stay in the original host state
// for replay protection. The model receives only this turn's legal input.
internal fun godotDecisionInput(state: JSONObject): String {
    val actions = state.getJSONArray("actions")
    val choices = JSONArray()
    for (index in 0 until actions.length()) {
        val action = actions.getJSONObject(index)
        val id = action.getString("id")
        // Older packages only provided ids. Never forward arbitrary action fields.
        choices.put(JSONObject().put("id", id).put("label", action.optString("label", id)))
    }
    return JSONObject().put("observation", state.optString("observation").ifBlank { "请选择一个动作" })
        .put("actions", choices).toString()
}

internal fun godotDecisionFailure(result: JSONObject?): String {
    val error = result?.optJSONObject("error")
    return when (error?.optString("code")) {
        "budget_exceeded" -> "角色设定或本轮输入超过模型预算"
        "invalid_actions" -> "本轮观察或操作选项无效"
        "provider_unavailable" -> "模型服务暂时不可用，已停止帮玩"
        "rate_limited" -> "模型请求过于频繁，请稍后再试"
        "payment_required" -> "请检查模型账户额度"
        "network_error" -> "无法连接模型服务，请检查网络"
        "invalid_choice" -> "角色没有返回有效选项，已停止帮玩"
        "busy" -> "角色正忙，请稍后再试"
        else -> error?.optString("message")?.takeIf { it.isNotBlank() } ?: "本次未执行操作"
    }
}

// Godot receives the bar bounds through window_info_v1. Legacy Phaser canvases
// reserve their own control row and must keep their existing input coordinates.
internal fun View.positionGameControls(frame: FrameLayout, top: Int, fullScene: Boolean, left: Int = 0, right: Int = 0) {
    val params = layoutParams as FrameLayout.LayoutParams
    if (params.topMargin != top) {
        params.topMargin = top
        layoutParams = params
    }
    if (!fullScene) frame.setPadding(left, top, right, 0)
}

open class MiniGameActivity : FragmentActivity() {
    private data class PreparedGame(
        val session: MiniGameSession, val script: String, val showStatusBar: Boolean, val canvas: PhaserCanvas?,
    )

    private data class Launch(val game: MiniGamePackage, val user: String, val info: HostGameInfo,
        val storage: Boolean, val agentConfig: AgentConfig)

    companion object {
        // Main thread only. An Intent carries neither a package nor an account credential.
        private val pending = mutableMapOf<String, Launch>()
        internal fun launch(activity: Activity, game: MiniGamePackage, user: String, info: HostGameInfo, storage: Boolean,
            agentConfig: AgentConfig = AgentConfig()) {
            if (game.spec.mode == "godot") {
                GodotTasks.open(activity, GodotRequest(GodotTasks.identity(activity, user, info),
                    game.appId, info, game, agentConfig))
                return
            }
            val ticket = UUID.randomUUID().toString()
            pending[ticket] = Launch(game, user, info, storage, agentConfig)
            Handler(Looper.getMainLooper()).postDelayed({ pending.remove(ticket) }, 60_000)
            val target = when (SlotProcess.index) {
                0 -> WebGameSlot0::class.java
                1 -> WebGameSlot1::class.java
                else -> MiniGameActivity::class.java
            }
            activity.startActivity(Intent(activity, target).putExtra("ticket", ticket).apply {
                if (SlotProcess.index != null) addFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT)
            })
        }
    }

    private var avatar: AvatarMount? = null
    internal fun companionPlayer(): View? = avatar?.player()
    private lateinit var frame: FrameLayout
    private lateinit var status: Button
    private lateinit var buddy: TextView
    protected lateinit var gameBarView: FrameLayout
        private set
    private lateinit var headline: TextView
    private lateinit var reply: CompanionReplySlot

    internal fun showCompanionReply(text: String) {
        reply.showReply(text)
        headline.visibility = if (text.isEmpty()) View.VISIBLE else View.INVISIBLE
    }

    private var companion: HostGameCompanion? = null
    private lateinit var companionRoute: CompanionRoute
    private var unwatchAccount: (() -> Unit)? = null
    private var visit: GameVisit? = null
    internal var agentContext: HostAgentContext? = null
        private set
    private var configuring = false
    private var localRestore: LocalCompanionRestore? = null
    private var leaving = false
    private val feedback = MiniGameFeedback(
        local = { headline.text = it.ifEmpty { gameName } },
        cloud = { text ->
            if (this !is GodotGameActivity && agentContext?.usesContextEvents != true)
                companion?.request("event", text) {}
        },
    )
    private var request: Launch? = null
    private var backend: MiniGameRuntime? = null
    private var lan: MiniGameLan? = null
    private var loading: Job? = null
    private var generation = 0
    private var readyGeneration = -1
    private var foreground = false
    internal lateinit var gameViewport: GameViewport
    private var menu: HostGameMenu? = null
    private var showStatusBar = false
    private val gameName get() = (this as? GodotGameActivity)?.gameTitle ?: request?.info?.name ?: tr(R.string.host_mini_app)
    private val timeout = Runnable { failure("小游戏加载超时") }
    internal var publicState: JSONObject? = null
        private set

    internal fun bindLan(session: MiniGameSession, send: (JSONObject) -> Unit): MiniGameLan? {
        if (!MiniGameLanJni.supported || request?.game?.appId != session.appId ||
            agentContext?.isCurrentPage() != true) return null
        val main = Handler(Looper.getMainLooper())
        return MiniGameLan(session, MiniGameLanJni(), ::askForLan,
            { tick -> main.postDelayed({ tick() }, 20) }, send).also { lan = it }
    }

    private fun askForLan(decide: (Boolean) -> Unit): () -> Unit {
        val sheet = HostSheet(this, HostTheme(this), tr(R.string.game_lan_title),
            tr(R.string.game_lan_request, gameName))
        var allowed = false
        sheet.action(tr(R.string.host_cancel)) { sheet.dismiss() }
        sheet.action(tr(R.string.game_lan_allow), primary = true) {
            allowed = foreground && !leaving && !isFinishing && !isDestroyed &&
                agentContext?.isCurrentPage() == true
            sheet.dismiss()
        }
        sheet.onClosed = { decide(allowed) }
        sheet.show()
        return sheet::dismiss
    }

    override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
        if (SlotProcess.index != null && sharedNamespace(name)) applicationContext.getSharedPreferences(name,mode)
        else super.getSharedPreferences(name,mode)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(HostEnvironment.themedContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        val chromeColor = 0xff12152b.toInt()
        val root = FrameLayout(this).apply { setBackgroundColor(chromeColor) }
        frame = FrameLayout(this)
        root.addView(frame, FrameLayout.LayoutParams(-1, -1))
        val theme = HostTheme(this)
        buddy = companionButton {
            if (menu == null && !configuring && !leaving && backend != null) {
                interruptMove()
                pause()
                configureCompanion()
            }
        }
        headline = TextView(this).apply {
            textSize = 12f
            text = gameName
            setTextColor(0xffe2e7ff.toInt())
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxLines = 2
        }
        gameBarView = gameBar(theme, ::showMenu, { leave() }, background = chromeColor) {
            addView(buddy, FrameLayout.LayoutParams(theme.dp(COMPANION_WIDTH_DP), -1, Gravity.START).apply {
                marginStart = theme.dp(8)
            })
            addView(headline, companionSlot(theme))
            reply = CompanionReplySlot(this@MiniGameActivity)
            addView(reply, companionSlot(theme))
        }
        root.addView(gameBarView, FrameLayout.LayoutParams(-1, theme.dp(GAME_BAR_DP)))
        status = Button(this).apply {
            setOnClickListener {
                if (this@MiniGameActivity is GodotGameActivity) leave(true) else {
                    SlotProcess.retry(this@MiniGameActivity)
                    start(null)
                }
            }
        }
        frame.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        // Keep the cutout and IME clear, but draw through the system gesture area.
        gameViewport = installGameViewport(root)
        if (this is GodotGameActivity) enableImmersiveBar()
        request = pending.remove(intent.getStringExtra("ticket"))
        if (SlotProcess.index != null) {
            // The task owner must reverify a lost launch, never resurrect a stale WebView.
            val launch = request ?: return finish()
            applyMiniTaskLabel(launch.info.name)
            setResult(RESULT_OK)
        }
        onBackPressedDispatcher.addCallback(this) { leave() }
        if (this is GodotGameActivity) receiveLaunch { start(null) } else start(savedInstanceState)
    }

    private fun enableImmersiveBar() {
        val bar = gameBarView
        if (bar.background == null) return // A native retry reuses the same bar.
        bar.background = null
        val theme = HostTheme(this)
        headline.apply {
            setPadding(theme.dp(10), 0, theme.dp(10), 0)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0x73000000)
                cornerRadius = theme.dp(16).toFloat()
            }
            layoutParams = companionSlot(theme).apply {
                width = FrameLayout.LayoutParams.WRAP_CONTENT
                height = theme.dp(32)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced = false
        // A fullscreen window using the default cutout policy can be letterboxed
        // before the game ever receives its insets. Allow the scene to reach the edge.
        if (android.os.Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (android.os.Build.VERSION.SDK_INT >= 30)
                LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val minBarWidth = theme.dp(256) // companion, title and actions
        ViewCompat.setOnApplyWindowInsetsListener(gameViewport) { view, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            val left = maxOf(bars.left, cutout.left)
            val right = maxOf(bars.right, cutout.right)
            var top = maxOf(bars.top, cutout.top)
            var start = 0
            var end = 0
            // Share the row with a corner camera when the controls fit beside it.
            // Wide notches keep the full safe inset. Keep the actions clear of both.
            val hole = insets.displayCutout?.boundingRects?.singleOrNull { it.top < cutout.top }
            if (hole != null && bars.top < cutout.top) {
                when {
                    view.width - right - hole.right >= minBarWidth -> start = (hole.right - left).coerceAtLeast(0)
                    hole.left - left >= minBarWidth -> end = (view.width - right - hole.left).coerceAtLeast(0)
                }
                if (start > 0 || end > 0) top = maxOf(bars.top, cutout.top - bar.layoutParams.height)
            }
            bar.setPadding(left + start, 0, right + end, 0)
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(0, 0, 0, maxOf(ime.bottom, cutout.bottom))
            bar.positionGameControls(frame, top, this is GodotGameActivity, left, right)
            insets
        }
        ViewCompat.requestApplyInsets(gameViewport)
        gameViewport.addOnLayoutChangeListener { view, l, _, r, _, oldL, _, oldR, _ ->
            if (r - l != oldR - oldL) ViewCompat.requestApplyInsets(view)
        }
    }

    private fun leave(reload: Boolean = false) {
        if (leaving) return
        leaving = true
        setHelping(false)
        pause()
        val number = generation
        val done = {
            if (number == generation && !isDestroyed) {
                leaving = false
                if (this is GodotGameActivity) {
                    setResult(if (reload) RESULT_OK else RESULT_CANCELED)
                    finish()
                } else if (reload) start(null) else finish()
            }
        }
        backend?.flush(done) ?: done()
    }

    private fun pause() {
        if (!foreground || leaving) avatar?.activate(false)
        agentContext?.setForeground(false)
        backend?.onHide()
        lan?.background()
        companion?.cancelLocalPrompt()
    }

    private fun resumeGame() {
        if (!foreground || leaving || isFinishing) return
        avatar?.activate(agentContext?.boundCharacter != null && agentContext?.isCurrentPage() == true)
        if (menu == null && !configuring) {
            agentContext?.setForeground(true)
            backend?.onShow()
            moveScheduled = false
            frame.removeCallbacks(nextMove)
            if (canHelp() && canChooseStep) scheduleMove()
            restoreLocalCompanion()
        }
    }

    private fun restoreLocalCompanion() {
        val restore = localRestore ?: return
        fun visible() = foreground && !leaving && !isFinishing && menu == null && !configuring &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && agentContext?.isCurrentPage() == true
        // Activity.onResume can run before AndroidX publishes RESUMED.
        frame.post {
            if (localRestore !== restore || !restore.begin(visible())) return@post
            gameCompanion().request("restore", "") { args ->
                if (localRestore === restore) {
                    val reply = runCatching { JSONObject(args.firstOrNull() as String) }.getOrNull()
                    val active = restore.complete(visible(), reply)
                    if (active != null) {
                        localRestore = null
                        feedback.enabled = active
                        updateBuddy()
                    } else if (visible() && reply?.optJSONObject("error")?.optString("code") in listOf("busy", "cancelled")) {
                        frame.postDelayed({ if (localRestore === restore) restoreLocalCompanion() }, 250L)
                    }
                }
            }
        }
    }

    private fun updateBuddy() {
        if (!::buddy.isInitialized) return
        buddy.showCompanionState(feedback.enabled,configuring,backend != null)
        if (autoPlay && !configuring) {
            buddy.text = "帮玩"
            buddy.contentDescription = "角色正在帮玩，点击设置"
        }
    }

    private fun createAgentContext(owner: String, staticConfig: AgentConfig, info: HostGameInfo) {
        val store = HostSessionStore(this)
        val native = this as? GodotGameActivity
        val runtime = if (native != null) CompanionRuntime.GODOT else CompanionRuntime.WEBVIEW
        val current = if (native == null) store.load() else null
        val reviewed = PhaserNativeGate.reviewedHost && request?.game?.spec?.isNativePhaser == true
        if (reviewed) require(current != null && current.userId == owner)
        val signedIn = if (native == null) current?.userId else native.companionAccount
        companionRoute = CompanionRoute(runtime, owner, signedIn,
            { DirectGameInference(::dialogueLocalModel) }, native?.inference,
            selection = native?.gameSelection ?: gameSelection(signedIn))
        val page = companionRoute.page(staticConfig, { if (native == null) store.load()?.userId else signedIn },
            SystemClock::elapsedRealtime)
        agentContext = page
        val recorder = GameVisit()
        visit = recorder
        page.onProgress = recorder::context
        if (!info.development && !info.bundled) page.onRecentProgress = recorder::report
        page.setForeground(foreground && menu == null && !leaving && !configuring)
        fun changed() {
            if (agentContext !== page) return
            lan?.close()
            page.destroy()
            avatar?.activate(false)
            feedback.enabled = false
            updateBuddy()
            if (request?.game?.spec?.isNativePhaser == true) leave()
        }
        if (native == null) unwatchAccount = store.watchLogin(signedIn, current?.loginId, ::changed)
        else native.watchAccount(::changed)
    }

    internal fun gameCompanion(): HostGameCompanion {
        companion?.let { return it }
        val id = (this as? GodotGameActivity)?.gameKey ?: requireNotNull(request).game.appId
        val scope = UUID.randomUUID().toString()
        return HostGameCompanion(this, companionRoute, id, gameName, scope).also {
            it.avatar = { avatar }
            it.avatarRelease = request?.game?.releaseId ?: scope
            it.onActiveChanged = {
                feedback.enabled = agentContext?.boundCharacter != null
                updateBuddy()
            }
            companion = it
        }
    }

    internal val canChooseStep get() = this is GodotGameActivity &&
        (publicState?.optJSONArray("actions")?.length() ?: 0) > 0

    internal var autoPlay = false
        private set
    private var expectedMove: Long? = null
    private var moveScheduled = false
    private fun scheduleMove() {
        if (moveScheduled) return
        moveScheduled = true
        frame.postDelayed(nextMove, (this as GodotGameActivity).turn.delayMs)
    }
    private val nextMove = Runnable {
        moveScheduled = false
        val game = this as? GodotGameActivity ?: return@Runnable
        if (!canHelp()) return@Runnable
        expectedMove = game.turn.arm(true) ?: return@Runnable
        frame.postDelayed(moveTimeout, game.turn.timeoutMs)
        pause()
    }
    private val moveTimeout = object : Runnable {
        override fun run() {
            if (expectedMove == null) return
            val remaining = (this@MiniGameActivity as GodotGameActivity).turn.remaining(canHelp())
            if (remaining > 0) {
                frame.postDelayed(this, remaining)
                return
            }
            setHelping(false)
            headline.text = "操作超时，已停止帮玩"
            resumeGame()
        }
    }

    internal fun canHelp() = autoPlay && foreground && !leaving && !isFinishing &&
        !configuring && menu == null && feedback.enabled && backend != null &&
        agentContext?.isCurrentPage() == true

    private fun interruptMove(enabled: Boolean = autoPlay) {
        moveScheduled = false
        frame.removeCallbacks(nextMove)
        frame.removeCallbacks(moveTimeout)
        autoPlay = enabled
        if (expectedMove != null) {
            expectedMove = null
            (this as? GodotGameActivity)?.turn?.resume()
            companion?.cancelLocalPrompt()
        }
    }

    internal fun setHelping(enabled: Boolean) {
        if (enabled && this !is GodotGameActivity) return
        interruptMove(enabled)
        updateBuddy()
        if (!enabled && ::headline.isInitialized && feedback.enabled) headline.text = gameName
    }

    private fun onHelpSnapshot(state: JSONObject) {
        if (!canHelp()) return
        if (state.optString("phase") == "end") {
            val pausedByHost = expectedMove != null
            setHelping(false)
            if (pausedByHost) resumeGame()
            return
        }
        val game = this as? GodotGameActivity ?: return
        val revision = expectedMove
        if (revision == null) {
            if (!state.optBoolean("paused") && canChooseStep) scheduleMove()
            return
        }
        frame.removeCallbacks(moveTimeout)
        if (!game.turn.decision) {
            interruptMove()
            headline.text = "等待可选动作"
            resumeGame()
            return
        }
        headline.text = "角色正在选择…"
        frame.postDelayed(moveTimeout, game.turn.timeoutMs)
        gameCompanion().help(state) { args ->
            if (expectedMove != revision || publicState !== state) return@help
            expectedMove = null
            frame.removeCallbacks(moveTimeout)
            val result = runCatching { JSONObject(args.firstOrNull() as String) }.getOrNull()
            val label = if (result?.optBoolean("ok") == true)
                game.applyAction(revision, result.optString("actionId")) else null
            if (label != null) {
                headline.text = "帮玩中 · $label"
                companion?.recordAction(label)
            } else {
                setHelping(false)
                headline.text = godotDecisionFailure(result)
            }
            resumeGame()
        }
    }

    private fun configureCompanion() {
        if (configuring || leaving || backend == null) return
        interruptMove()
        val number = generation
        configuring = true
        updateBuddy()
        fun complete(active: Boolean, failed: Boolean) {
            if (number != generation) return
            configuring = false
            if (!failed) {
                localRestore = null
                feedback.enabled = active
            }
            if (failed || !active) setHelping(false)
            updateBuddy()
            if (failed) headline.text = "陪玩暂不可用，可继续游戏"
            resumeGame()
        }
        runCatching {
            gameCompanion().request("start", "") { args ->
                val result = runCatching { JSONObject(args.firstOrNull() as String) }.getOrNull()
                val ok = result?.optBoolean("ok") == true
                complete(ok && result.optBoolean("active"), !ok)
            }
        }.onFailure { complete(false, true) }
    }

    private fun showMenu() {
        if (menu != null || configuring || leaving) return
        val native = this as? GodotGameActivity
        if (native != null && !native.authorized) return
        val info = native?.gameInfo ?: request?.info ?: return
        val notes = buildList {
            if (native != null) {
                if (!info.bundled) {
                    add(tr(R.string.host_godot_risk))
                    add(tr(R.string.host_godot_trust))
                }
                add(tr(R.string.game_native_access))
            }
            else {
                if (request?.storage == true) add(tr(R.string.device_local_storage))
                if (lan != null) add(tr(R.string.game_lan_note))
                if (isEmpty()) add(tr(R.string.device_this_mini_app_has_no_native_capabilities))
            }
        }
        val actions = buildList<Pair<String, () -> Unit>> {
            add(tr(R.string.host_reload) to { leave(true) })
            add(tr(R.string.host_close_app, HostAppKind.GAME.label) to { leave() })
        }
        interruptMove()
        pause()
        menu = HostGameMenu(this, info, avatar, capabilityNotes = notes,
            companionSettings = if (backend != null) ::configureCompanion else null, controls = actions) {
            menu = null
            resumeGame()
        }.also { it.show() }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::frame.isInitialized) gameSystemBars(frame, showStatusBar)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        request?.takeUnless { it.info.development }?.let {
            outState.putString("user", it.user)
            outState.putString("app", it.game.appId)
            outState.putString("build", it.game.buildId)
            outState.putString("release", it.game.releaseId)
        }
    }

    // After process death only the current account's reverified public snapshot may cold-start.
    private fun restore(state: Bundle?): Launch? {
        val app = state?.getString("app") ?: return null
        val store = HostSessionStore(this)
        val user = store.activeLocalAccountId(store.load()?.userId)
        if (user != state.getString("user")) return null
        val url = hostClientConfig.releaseOrigin?.resolve("/distribution/v1/apps/$app/manifest") ?: return null
        val release = DebugBundleVerifier.cachedPublicRelease(this, url, user) ?: return null
        if (release.buildId != state.getString("build") || release.releaseId != state.getString("release")) return null
        return Launch(release.miniGame ?: return null, user,
            HostGameInfo(release.name, release.appId, release.releaseId, release.buildId,
                release.versionName, release.builtAt, release.publishedAt, false), release.storage, release.agentConfig)
    }

    private fun start(state: Bundle?) {
        stopGame()
        status.apply { text = "正在加载…"; visibility = View.VISIBLE; isEnabled = false }
        val number = generation
        loading = lifecycleScope.launch {
            try {
                if (this@MiniGameActivity is GodotGameActivity) {
                    val host = this@MiniGameActivity
                    withContext(Dispatchers.IO) { host.prepare() }
                    if (number != generation || isFinishing) return@launch
                    val staticConfig = if (host.gameInfo.bundled) {
                        AgentConfig.readGodotAsset(assets, host.gameKey.removePrefix("godot-"))
                    } else host.agentConfiguration?.let {
                        runCatching { AgentConfig.parse(JSONObject(it)) }.getOrDefault(AgentConfig())
                    } ?: AgentConfig()
                    createAgentContext(host.owner, staticConfig, host.gameInfo)
                    gameSystemBars(frame)
                    backend = host.runtime
                    mountOverlay(host.gameKey, host.runtime)
                    host.mount(frame, ready = {
                        gameReady(number, host.owner, host.gameInfo)
                        if (number == generation && readyGeneration == number) host.gameReady()
                    }, snapshot = {
                        if (number == generation) {
                            publicState = it
                            onHelpSnapshot(it)
                            // The legacy packet still updates progress. Only SDK events can request a reply.
                            if (!it.has("publicStateVersion")) {
                                visit?.game(it)
                                if (!it.optBoolean("paused") && foreground && !leaving && menu == null && !configuring)
                                    feedback.showProgress(it)
                            }
                        }
                    })
                    return@launch
                }
                val launch = request ?: withContext(Dispatchers.IO) { restore(state) }
                if (launch == null) {
                    status.text = "请退出并从工作台重新打开"
                    return@launch
                }
                request = launch
                headline.text = gameName
                val game = launch.game
                val native = game.spec.isNativePhaser
                val (session, script, showStatusBar, canvas) = withContext(Dispatchers.IO) {
                    val root = File(cacheDir, DebugBundleVerifier.cacheDirectory(launch.info.development))
                    val current = MiniGameSession(root, launch.user, game.appId, game.releaseId, game.buildId, game, launch.storage)
                    val canvas = if (native) {
                        val reviewed = PhaserNativeGate.reviewedHost
                        if (!launch.info.development) {
                            val session = requireNotNull(HostSessionStore(this@MiniGameActivity).load())
                            require(session.userId == launch.user && (!reviewed || session.accessToken.isNotBlank()))
                        }
                        PhaserNativeGate.host().verifyCache(root, game, current,
                            privateRelease = !launch.info.development && !reviewed,
                            reviewedRelease = !launch.info.development && reviewed)
                    } else null
                    val saved = if (launch.storage) MiniGameStorage.read {
                        getSharedPreferences("miniGame", MODE_PRIVATE).getString(current.storageKey, null)
                    } else null
                    val config = JSONObject().put("storage", JSONObject(saved ?: "{}"))
                        .put("lanV1", MiniGameLanJni.supported)
                    val script = if (native) {
                        config.put("storageGranted", current.storage).put("safeTop", 0).toString()
                    } else {
                        config.put("authV1", true).put("agentContext", true).put("agentContextPullV1", BuildConfig.DEBUG)
                            .put("spec", game.spec.encode()).put("sessionId", current.sessionId).put("safeTop", GAME_BAR_DP)
                        val sdk = assets.open("minigame.js").bufferedReader().use { it.readText() }
                        "(()=>{const boot=JSON.parse(${JSONObject.quote(config.toString())});\n$sdk\n})();"
                    }
                    val showBars = JSONObject(current.read("game.json").decodeToString()).opt("showStatusBar") == true
                    PreparedGame(current, script, showBars, canvas)
                }
                if (number != generation || isFinishing) {
                    session.close()
                    return@launch
                }
                requestedOrientation = when {
                    canvas?.responsive == true -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    game.spec.deviceOrientation == "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                }
                createAgentContext(launch.user, launch.agentConfig, launch.info)
                if (canvas?.responsive == true) enableImmersiveBar()
                this@MiniGameActivity.showStatusBar = showStatusBar
                gameSystemBars(frame, showStatusBar)
                val ready = { gameReady(number, launch.user, launch.info) }
                val fail: (String) -> Unit = { error -> status.post { if (number == generation) failure(error) } }
                val snapshot: (JSONObject) -> Unit = {
                    if (number == generation) {
                        publicState = it
                        visit?.game(it)
                        feedback.accept(it)
                    }
                }
                val selected = createGameBackend(session.spec, nativeVerified = native,
                    native = {
                        val page = agentContext?.takeIf { it.isCurrentPage() }
                        val boot = JSONObject(script).put("agentContext", page != null).toString()
                        PhaserNativeBackend(frame, number, HostTheme(this@MiniGameActivity).dp(GAME_BAR_DP), boot, requireNotNull(canvas),
                            ready, fail, snapshot, page?.let { AgentContextBridge(it) })
                    },
                    web = {
                        MiniGameWebBackend(frame, script, ready, fail, snapshot, launch.info.development,
                            avatar = { method, name ->
                                if (number == generation && foreground && !leaving) avatar?.sdk(method,name) else null
                            }, agent = AgentContextBridge(agentContext))
                    })
                backend = selected
                selected.mount(session)
                mountOverlay(game.appId, selected)
            } catch (error: Exception) {
                if (number == generation) failure(error.message ?: if (this@MiniGameActivity is GodotGameActivity ||
                    request?.game?.spec?.isNativePhaser == true) "游戏加载失败" else "请更新系统 WebView")
            }
        }
    }

    // The forwarding Lynx activity exits before these runtimes load. Record only
    // a successful launch, once, under the same owner and app ID as the download.
    private fun gameReady(number: Int, owner: String, info: HostGameInfo) {
        if (number != generation || number == readyGeneration || leaving || isFinishing || isDestroyed) return
        readyGeneration = number
        SlotProcess.ready(this, info.appId, (backend as? MiniGameBackend)?.id ?: "godot")
        status.removeCallbacks(timeout)
        status.visibility = View.GONE
        updateBuddy()
        if (info.development || info.bundled) return
        visit?.start(HostAgentStore(applicationContext, owner, info.appId, info.releaseId.orEmpty()))
    }

    private fun mountOverlay(id: String, selected: MiniGameRuntime) {
        avatar = companionRoute.avatarOwner(requireNotNull(agentContext))?.let { user ->
            mountGameAvatar(frame, "game:$user:$id", user, topInset = HostTheme(this).dp(GAME_BAR_DP))
        }
        if (selected is PhaserNativeBackend && !selected.canvas.responsive) avatar?.let { mount ->
            fun dock() {
                val layer = mount.player()?.parent as? AvatarLayer ?: return
                val (x, y) = phaserCompanionMargins(mount.width, mount.height,
                    selected.canvas.width, selected.canvas.height, HostTheme(this).dp(48))
                layer.setDockingAreas(when {
                    y > 0 -> listOf(android.graphics.RectF(0f,0f,1f,y), android.graphics.RectF(0f,1f-y,1f,1f))
                    x > 0 -> listOf(android.graphics.RectF(0f,0f,x,1f), android.graphics.RectF(1f-x,0f,1f,1f))
                    else -> emptyList()
                })
            }
            mount.onAvatarReady = ::dock
            mount.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> dock() }
        }
        status.bringToFront()
        status.postDelayed(timeout, 30_000)
        localRestore = LocalCompanionRestore()
        if (foreground && menu == null && !leaving && !configuring) {
            selected.onShow()
            restoreLocalCompanion()
        } else selected.onHide()
    }

    private fun failure(message: String) {
        SlotProcess.failed(this)
        if (this is GodotGameActivity) gameFailed()
        stopGame()
        status.apply { text = message.take(500) + "\n点击重试"; visibility = View.VISIBLE; isEnabled = true }
    }

    private fun stopGame() {
        if (::frame.isInitialized) setHelping(false)
        avatar?.let { frame.removeView(it) }
        avatar = null
        generation++
        localRestore = null
        configuring = false
        leaving = false
        feedback.enabled = false
        feedback.accept(JSONObject().put("phase", "menu"))
        unwatchAccount?.invoke()
        unwatchAccount = null
        visit?.flush()
        visit = null
        agentContext?.destroy()
        agentContext = null
        companion?.stop()
        companion = null
        status.removeCallbacks(timeout)
        loading?.cancel()
        backend?.close()
        backend = null
        lan?.close()
        lan = null
        if (::buddy.isInitialized) updateBuddy()
        publicState = null
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        resumeGame()
    }

    override fun onPause() {
        visit?.flush()
        foreground = false
        if (::frame.isInitialized) setHelping(false)
        pause()
        super.onPause()
    }

    override fun onDestroy() {
        menu?.dismiss()
        stopGame()
        super.onDestroy()
    }
}
