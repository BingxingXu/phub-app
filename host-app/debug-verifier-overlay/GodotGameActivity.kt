package __PACKAGE__

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.graphics.RectF
import android.view.ViewTreeObserver
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.view.View
import android.view.WindowManager.LayoutParams
import android.widget.FrameLayout
import androidx.fragment.app.FragmentContainerView
import java.io.File
import org.godotengine.godot.Godot
import org.godotengine.godot.GodotFragment
import org.godotengine.godot.GodotHost
import org.godotengine.godot.plugin.*
import org.json.JSONObject

class GodotGameActivity : MiniGameActivity(), GodotHost {
    private var rigBridge: RigAgentBridge? = null
    private val studio = ImageStudioLauncher(this)
    private val main = Handler(Looper.getMainLooper())
    private val died = IBinder.DeathRecipient { main.post { finish() } }
    private var bound = false
    private val connection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName, service: IBinder) = Unit
        override fun onServiceDisconnected(name: android.content.ComponentName) { finish() }
    }
    private var endpoint: Messenger? = null
    private var restored = false
    private var presented = false
    private lateinit var launch: Bundle
    internal val authorized get() = ::launch.isInitialized
    internal val gameTitle get() = if (authorized) gameInfo.name else intent.getStringExtra("name").orEmpty()
    internal val companionAccount get() = launch.getString("companionAccount")
    internal val gameSelection get() = GameModelSelection(requireNotNull(launch.getString("engine")),
        launch.getString("cloudModel"))
    internal val agentConfiguration get() = launch.getString("agentConfig")
    private val game by lazy { requireNotNull(launch.getString("game")) }
    private val download by lazy {
        launch.getString("download")?.let { raw ->
            MiniGamePackage.decode(raw).also { require(it.appId == game && it.spec.mode == "godot") }
        }
    }
    internal val gameInfo by lazy {
        download?.let {
            HostGameInfo(requireNotNull(launch.getString("title")), game, it.releaseId, it.buildId,
                launch.getString("version"), launch.getString("built"), launch.getString("published"),
                launch.getBoolean("development"))
        } ?: godotListing(game).let {
            HostGameInfo(it.name, gameKey, null, it.build, it.version, null, null, false, bundled = true)
        }
    }
    internal val gameKey get() = download?.appId ?: "godot-$game"
    internal val owner by lazy { requireNotNull(launch.getString("owner")) }
    internal lateinit var inference: RigGamePipe
        private set

    internal fun watchAccount(changed: () -> Unit) {
        runCatching {
            requireNotNull(endpoint).send(Message.obtain(null, WATCH_ACCOUNT).apply {
                replyTo = Messenger(Handler(mainLooper) {
                    if (it.what == ACCOUNT_CHANGED && it.sendingUid == Process.myUid()) {
                        rigBridge?.close()
                        changed()
                    }
                    true
                })
            })
        }.onFailure { changed() }
    }

    private var gameSurface: View? = null
    private var directory: File? = null
    private var fragment: GodotFragment? = null
    private var bridge: GamePlugin? = null
    private var agentBridge: GodotAgentBridge? = null
    private var ready: (() -> Unit)? = null
    private var snapshot: ((JSONObject) -> Unit)? = null
    private var visible = false
    private var connected = false
    internal val turn = GodotTurn()

    internal val runtime = object : MiniGameRuntime {
        override fun onShow() { turn.resume(); visible = true; syncVisibility() }
        override fun onHide() { visible = false; syncVisibility() }
        override fun close() {
            connected = false
            ready = null
            snapshot = null
            agentBridge?.close()
            agentBridge = null
            gameSurface?.removeCallbacks(drainRig)
            bridge?.stopWindowUpdates()
            gameSurface = null
            bridge = null
            turn.resume()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Never restore a GodotFragment or an authority from saved Activity state.
        restored = savedInstanceState != null
        super.onCreate(null)
    }

    internal fun configureGodotCutout(bar: View, chromeColor: Int) {
        if (android.os.Build.VERSION.SDK_INT < 28) return
        // A fullscreen window using the default cutout policy can be letterboxed
        // before the game ever receives its insets. Paint the chrome to the edge.
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (android.os.Build.VERSION.SDK_INT >= 30)
                LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        gameViewport.setBackgroundColor(chromeColor)
        val minBarWidth = HostTheme(this).dp(256) // companion, title and actions
        ViewCompat.setOnApplyWindowInsetsListener(gameViewport) { view, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            val left = maxOf(bars.left, cutout.left)
            val right = maxOf(bars.right, cutout.right)
            var top = maxOf(bars.top, cutout.top)
            var start = 0
            var end = 0
            // Share the row with a corner camera when the controls fit beside it.
            // Wide notches keep the full safe inset. The game always starts below both.
            val hole = insets.displayCutout?.boundingRects?.singleOrNull { it.top < cutout.top }
            if (hole != null && bars.top < cutout.top) {
                when {
                    view.width - right - hole.right >= minBarWidth -> start = (hole.right - left).coerceAtLeast(0)
                    hole.left - left >= minBarWidth -> end = (view.width - right - hole.left).coerceAtLeast(0)
                }
                if (start > 0 || end > 0) top = maxOf(bars.top, cutout.top - bar.layoutParams.height)
            }
            bar.setPadding(start, 0, end, 0)
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(left, top, right, maxOf(ime.bottom, cutout.bottom))
            insets
        }
        gameViewport.addOnLayoutChangeListener { view, l, _, r, _, oldL, _, oldR, _ ->
            if (r - l != oldR - oldL) ViewCompat.requestApplyInsets(view)
        }
    }

    @Suppress("DEPRECATION")
    internal fun receiveLaunch(start: () -> Unit) {
        if (restored) return finish()
        val broker = intent.getParcelableExtra<Messenger>("broker") ?: return finish()
        val ticket = intent.getStringExtra("id") ?: return finish()
        val timeout = Runnable { if (!authorized) finish() }
        main.postDelayed(timeout, 10_000L)
        val replies = Messenger(Handler(mainLooper) { msg ->
            if (msg.what != GODOT_GRANTED || msg.sendingUid != Process.myUid() || authorized ||
                isDestroyed || isFinishing) return@Handler true
            main.removeCallbacks(timeout)
            runCatching {
                val host = requireNotNull(msg.replyTo)
                host.binder.linkToDeath(died, 0)
                endpoint = host
                val socket = msg.data.getParcelable<ParcelFileDescriptor>("rigPipe")
                try {
                    launch = msg.data.unpack()
                    val model = launch.getString("model")
                    check((socket != null) == (model != null || gameSelection.engine != "local"))
                    inference = RigGamePipe.client(socket, model)
                } catch (failure: Throwable) {
                    socket?.close()
                    throw failure
                }
                // Bundled previews may declare the same orientation as a market package.
                val orientation = download?.spec?.deviceOrientation ?: godotListing(game).deviceOrientation
                orientation?.let {
                    requestedOrientation = if (it == "landscape")
                        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                }
                if (launch.getString("model") != null || gameSelection.engine != "local") {
                    bound = bindService(android.content.Intent(this, GodotInferenceService::class.java),
                        connection, android.content.Context.BIND_AUTO_CREATE)
                }
                applyMiniTaskLabel(gameInfo.name)
                start()
            }.onFailure { finish() }
            true
        })
        runCatching {
            broker.send(Message.obtain(null, GODOT_CLAIM).apply {
                data = Bundle().apply { putString("id", ticket) }
                replyTo = replies
            })
        }.onFailure { finish() }
    }

    private fun report(what: Int) {
        runCatching { endpoint?.send(Message.obtain(null, what)) }.onFailure { finish() }
    }

    internal fun gameReady() {
        if (presented || isFinishing || isDestroyed) return
        presented = true
        report(GODOT_READY)
        if (!visible) report(GODOT_HIDDEN)
    }

    internal fun gameFailed() { presented = false; report(GODOT_FAILED) }

    override fun onPause() {
        if (presented) report(GODOT_HIDDEN)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (presented) report(GODOT_READY)
    }

    private var descriptor: File? = null

    override fun getFilesDir(): File = directory ?: super.getFilesDir()

    internal fun prepare() {
        require(owner.isNotBlank() && endpoint?.binder?.isBinderAlive == true)
        val pack = download?.let {
            val cache = File(cacheDir, DebugBundleVerifier.cacheDirectory(gameInfo.development))
            MiniGameSession(cache, owner, game, it.releaseId, it.buildId, it, false).use { session ->
                check(it.spec.matchesMetadata(JSONObject(session.read("phub-game.json").decodeToString()),
                    JSONObject(session.read("game.json").decodeToString()))) { "Godot 游戏配置与清单不符" }
                session.read("game.pck")
            }
        }
        require(pack != null || game in godotGames(this))
        val root = File(super.getFilesDir(), "godot/${HostServicePolicy.sha256Hex(owner.toByteArray())}/$game")
        check(root.mkdirs() || root.isDirectory)
        directory = root
        // Replace the previous session pack only after verifying the complete download.
        val temp = File(root, "game.tmp")
        if (pack != null) temp.writeBytes(pack) else assets.open("godot/$game.pck").use { input -> temp.outputStream().use { input.copyTo(it) } }
        check(temp.renameTo(File(root, "game.pck")))
        // With --main-pack the Android filesystem backend can open the same
        // absolute app-private paths as the PCK. Never resolve from res:// or
        // use a relative library name next to a writable save.
        val library = File(applicationInfo.nativeLibraryDir, "libphub_rig_runtime.so")
        val config = assets.open("phub-rig.gdextension").bufferedReader().use { it.readText() }
        descriptor = File.createTempFile("host-", ".gdextension", root).apply {
            writeText(config.replace("libphub_rig_runtime.so", library.absolutePath))
        }
        if (BuildConfig.DEBUG && packageName.endsWith(".minigametest")) probe.delete()
    }

    internal fun mount(frame: FrameLayout, ready: () -> Unit, snapshot: (JSONObject) -> Unit) {
        // Install the page bridge before the engine can run its Autoload _ready callbacks.
        agentBridge = GodotAgentBridge(requireNotNull(agentContext))
        agentContext?.installPull { id -> send("agentContextPullV1", id) }
        this.ready = ready
        this.snapshot = snapshot
        val surface = FragmentContainerView(this).apply { id = View.generateViewId() }
        gameSurface = surface
        frame.addView(surface, 0, FrameLayout.LayoutParams(-1,-1).apply {
            topMargin = HostTheme(this@GodotGameActivity).dp(GAME_BAR_DP)
        })
        val engine = GodotFragment()
        fragment = engine
        supportFragmentManager.beginTransaction().add(surface.id, engine).commitNow()
    }

    override fun getActivity(): Activity = this
    override fun getGodot(): Godot? = fragment?.godot
    override fun getCommandLine() = listOf("--main-pack", File(filesDir, "game.pck").absolutePath)
    override fun getHostPlugins(godot: Godot): Set<GodotPlugin> = setOf(GamePlugin(godot).also { bridge = it })
    override fun onGodotMainLoopStarted() = runOnUiThread {
        fragment?.godot?.enableImmersiveMode(true, true)
        gameSystemBars(window.decorView)
        gameSurface?.postOnAnimation(drainRig)
        ready?.invoke()
    }
    override fun onGodotForceQuit(instance: Godot) = runOnUiThread { finish() }
    override fun onGodotRestartRequested(instance: Godot) = runOnUiThread { setResult(RESULT_OK); finish() }
    override fun onNewGodotInstanceRequested(args: Array<String>): Int = -1

    // Debug evidence contains only fixed event names, never a page payload or a model reply.
    private val probe by lazy { File(cacheDir, "rig-engine-" + Process.myPid()) }
    private val observed = mutableSetOf<String>()
    private fun markExtension(event: String) {
        if (BuildConfig.DEBUG && packageName.endsWith(".minigametest") && observed.add(event)) {
            probe.writeText(observed.joinToString("\n"))
        }
    }

    // The extension owns the event queue. Limit UI work per frame even under a noisy publisher.
    private val drainRig = object : Runnable {
        override fun run() {
            val plugin = bridge ?: return
            val surface = gameSurface ?: return
            if (isDestroyed || isFinishing) return
            for (index in 0 until 64) {
                val packet = inference.poll()?.decodeToString() ?: break
                when {
                    packet.startsWith("PHUB_PUBLISH ") ->
                        receivePublicState(packet.removePrefix("PHUB_PUBLISH "))
                    packet.startsWith("PHUB_AGENT ") ->
                        receiveContext(packet.removePrefix("PHUB_AGENT "))
                    packet.startsWith("PHUB_RIG ") -> receiveRig(packet.removePrefix("PHUB_RIG "))
                    packet == "PHUB_ENGINE $GODOT_VERSION" -> markExtension(GODOT_VERSION)
                }
            }
            if (bridge === plugin) surface.postOnAnimation(this)
        }
    }

    // Only PhubRig receives gameplay commands and agent replies. The Android singleton
    // sends window and image-studio events separately.
    private fun command(frame: ByteArray) {
        if (bridge != null && !inference.command(frame)) finish()
    }

    private fun send(type: String, version: Long = 0, id: String = "") {
        command(JSONObject().put("type", type).put("seq", version).put("id", id).toString().toByteArray())
    }

    private fun syncVisibility() {
        if (connected) send(if (visible) "resume" else "pause")
    }

    private fun connect() {
        if (!connected) {
            connected = true
            syncVisibility()
        }
    }

    internal fun applyAction(version: Long, id: String): String? {
        val active = bridge != null && connected && !visible && canHelp() && !isDestroyed &&
            lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
        val result = turn.commit(version, id, active) ?: return null
        command(result.getJSONObject("command").toString().toByteArray())
        return result.getString("label")
    }

    private fun receiveRig(packet: String) {
        val page = bridge ?: return
        if (!authorized) return
        val request = runCatching { JSONObject(packet) }.getOrNull() ?: return
        val id = request.opt("id") as? String ?: return
        val raw = request.opt("raw") as? String ?: return
        val client = rigBridge ?: RigAgentBridge(this, gameKey).also { rigBridge = it }
        client.request(raw) { value ->
            if (bridge !== page) return@request
            val response = JSONObject().put("type", "rig_v3").put("id", id)
            val bytes = response.put("result", JSONObject(value)).toString().toByteArray()
            // The command queue reserves one byte for the frame delimiter.
            command(if (bytes.size < 65536) bytes else
                response.put("result", rigTaskError("too_large")).toString().toByteArray())
        }
    }

    private fun receivePublicState(raw: String) {
        if (snapshot == null || raw.length > 16384) return
        val state = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (!turn.accept(state)) return
        connect()
        snapshot?.invoke(state)
        if (BuildConfig.DEBUG) {
            markExtension("publish")
            if (game == "rig-test" && state.opt("rigProof") == "task_denied") markExtension("task_denied")
            if (game == "rig-test" && state.opt("rigProof") == "move_left") markExtension("move_left")
        }
    }

    private fun receiveContext(raw: String) {
        val agent = agentBridge ?: return
        connect()
        val receipt = agent.handle(raw) ?: return
        command(receipt.toString().toByteArray())
        if (BuildConfig.DEBUG && receipt.opt("status") == "ok") markExtension("agent")
    }

    inner class GamePlugin(engine: Godot) : GodotPlugin(engine) {
        override fun getPluginName() = "PhubGame"
        override fun getPluginGDExtensionLibrariesPaths() = setOf(requireNotNull(descriptor).absolutePath)
        // Register versioned capability markers as signals so Godot 4.4 Android scripts
        // can detect dynamically registered JNI methods without relying on has_method.
        override fun getPluginSignals() = buildSet {
            add(SignalInfo("host_event", String::class.java))
            add(SignalInfo("image_studio_v1"))
            add(SignalInfo("rig_v1"))
            add(SignalInfo("window_info_v1"))
            add(SignalInfo("companion_areas_v1"))
            if (BuildConfig.DEBUG) add(SignalInfo("agent_context_pull_v1_ready"))
        }
        private fun studioStatus(type: String, id: String) {
            emitSignal("host_event", JSONObject().put("type", type).put("seq", 0).put("id", id).toString())
        }

        // Only games that opt in receive geometry. Rects are relative to the
        // game surface, which already starts below the PHub control bar.
        private val bounds = Rect()
        private val playerRect = Rect()
        private val safe = Rect()
        private val previous = Rect()
        private val previousSafe = Rect()
        private val previousPlayer = Rect()
        private var density = 0f
        private var watching = false
        private var docking = emptyList<RectF>()

        @UsedByGodot fun set_companion_areas(raw: String) {
            if (raw.length > 2048) return
            val zones = runCatching {
                val list = org.json.JSONArray(raw)
                require(list.length() <= 8)
                List(list.length()) { i ->
                    val v = list.getJSONArray(i)
                    require(v.length() == 4)
                    fun value(n: Int) = v.getDouble(n).toFloat().also { require(it in 0f..1f) }
                    RectF(value(0),value(1),value(2),value(3)).also { require(!it.isEmpty) }
                }
            }.getOrNull() ?: return
            runOnUiThread {
                if (bridge === this) {
                    docking = zones
                    (companionPlayer()?.parent as? AvatarLayer)?.setDockingAreas(zones)
                }
            }
        }
        private val windowListener = ViewTreeObserver.OnPreDrawListener {
            updateWindow()
            true
        }

        @UsedByGodot fun observe_window(autoRotate: Boolean) {
            runOnUiThread {
                if (bridge !== this) return@runOnUiThread
                val view = gameSurface ?: return@runOnUiThread
                if (autoRotate) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                if (!watching) {
                    view.viewTreeObserver.addOnPreDrawListener(windowListener)
                    watching = true
                }
                updateWindow()
            }
        }

        fun stopWindowUpdates() {
            if (watching) gameSurface?.viewTreeObserver?.takeIf { it.isAlive }
                ?.removeOnPreDrawListener(windowListener)
            watching = false
        }

        private fun updateWindow() {
            val view = gameSurface ?: return
            if (bridge !== this || !view.getGlobalVisibleRect(bounds) || bounds.isEmpty) return
            val decor = view.rootView
            val inset = ViewCompat.getRootWindowInsets(view)?.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            safe.set(0, 0, decor.width, decor.height)
            if (inset != null) safe.set(inset.left, inset.top, decor.width - inset.right, decor.height - inset.bottom)
            if (!safe.intersect(bounds)) return
            val player = companionPlayer()
            (player?.parent as? AvatarLayer)?.setDockingAreas(docking)
            if (player == null || (!player.isShown && (player as? AvatarTexture)?.external != true) || player.alpha <= 0 ||
                !player.getGlobalVisibleRect(playerRect) || !playerRect.intersect(bounds)) playerRect.setEmpty()
            val scale = resources.displayMetrics.density
            if (previous == bounds && previousSafe == safe && previousPlayer == playerRect && density == scale) return
            previous.set(bounds)
            previousSafe.set(safe)
            previousPlayer.set(playerRect)
            density = scale
            fun relative(rect: Rect): org.json.JSONArray {
                if (rect.isEmpty) return org.json.JSONArray()
                return org.json.JSONArray(listOf((rect.left-bounds.left).toDouble()/bounds.width(),
                    (rect.top-bounds.top).toDouble()/bounds.height(), rect.width().toDouble()/bounds.width(),
                    rect.height().toDouble()/bounds.height()))
            }
            emitSignal("host_event", JSONObject().put("type","window_info_v1")
                .put("pixel_ratio",scale.toDouble())
                .put("device_type",if (resources.configuration.smallestScreenWidthDp >= 600) "tablet" else "phone")
                .put("safe",relative(safe)).put("companion",relative(playerRect)).toString())
        }

        @UsedByGodot fun rig(raw: String) {
            runOnUiThread {
                if (bridge !== this || !authorized) return@runOnUiThread
                val started = studio.rig(this, raw, gameTitle) { ok ->
                    val status = if (raw == "authorize") {
                        if (ok) "granted" else "denied"
                    } else if (ok) "completed" else "cancelled"
                    if (bridge === this) studioStatus("rig_v1", status)
                }
                if (!started) studioStatus("rig_v1", "unavailable")
            }
        }

        @UsedByGodot fun open_image_studio(raw: String) {
            runOnUiThread {
                if (bridge !== this || !authorized) return@runOnUiThread
                val started = studio.open(raw, gameTitle, { completed ->
                    if (bridge === this) studioStatus("image_studio_v1", if (completed) "completed" else "cancelled")
                })
                if (!started) studioStatus("image_studio_v1", "unavailable")
            }
        }
    }

    override fun onDestroy() {
        rigBridge?.close()
        gameSurface?.removeCallbacks(drainRig)
        if (::inference.isInitialized) inference.close()
        if (BuildConfig.DEBUG && packageName.endsWith(".minigametest")) probe.delete()
        // Leave user saves intact. The verified download cache owns the persistent pack.
        main.removeCallbacksAndMessages(null)
        endpoint?.let { runCatching { it.binder.unlinkToDeath(died, 0) } }
        if (bound) unbindService(connection)
        endpoint = null
        descriptor?.delete()
        directory?.let { File(it, "game.pck").delete() }
        super.onDestroy()
        // Only this private process owns the engine. Never terminate the host.
        val proc = android.os.Process.myPid()
        val manager = getSystemService(android.app.ActivityManager::class.java)
        if (manager.runningAppProcesses.orEmpty().any { it.pid == proc && it.processName == "$packageName:godot" })
            android.os.Process.killProcess(proc)
    }
}
