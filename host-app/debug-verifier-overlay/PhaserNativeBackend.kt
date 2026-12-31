package __PACKAGE__

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.graphics.BitmapShader
import android.graphics.Matrix
import android.graphics.Shader
import android.graphics.drawable.ShapeDrawable
import android.os.Build
import android.view.PixelCopy
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.media.MediaDataSource
import org.json.JSONObject

// A single passing particle on a flat sky must not stretch into a vertical
// streak. Leave detailed edges (including gradients) intact.
internal fun Bitmap.smoothGameSkyline() {
    val row = IntArray(width)
    getPixels(row, 0, width, 0, 0, width, 1)
    row.sort()
    val dominant = row[width / 2]
    if (row.count { it == dominant } * 3 >= width * 2) {
        row.fill(dominant)
        setPixels(row, 0, width, 0, 0, width, 1)
    }
}

/** Activity, overlay and host port run on main. Only the game thread enters the VM. */
internal class PhaserNativeBackend(
    private val container: FrameLayout,
    private val generation: Int,
    private val barHeight: Int,
    private val boot: String,
    val canvas: PhaserCanvas,
    private val ready: () -> Unit,
    private val fail: (String) -> Unit,
    private val snapshot: (JSONObject) -> Unit,
    private val agent: AgentContextBridge?,
) : MiniGameBackend, PhaserJni.Host, Choreographer.FrameCallback {
    override val id = "native"
    override fun supports(spec: MiniGameSpec) = spec.isNativePhaser && spec.requires == spec.nativeCapabilities

    private val context = container.context
    private val stage = FrameLayout(context)
    private val background = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val view = PhaserSurfaceView(context, canvas.width, canvas.height, canvas.responsive, ::update)
    private val choreographer = Choreographer.getInstance()
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("phub-phaser")
    private lateinit var worker: Handler
    private lateinit var session: MiniGameSession
    private lateinit var port: MiniGameHostPort
    private val presentation = PhaserPresentation()
    private var shown = false
    private var inFlight = false
    private var messageType = ""
    private val deferred = ArrayDeque<Pair<String, JSONObject>>()
    @Volatile private var closed = false
    @Volatile private var handle = 0L
    private var sounds: PhaserSounds? = null

    // Responsive games can put buttons at y=0. Extend the rendered edges under
    // the controls and cutouts without scaling or translating the touch surface.
    private var edgeDirty = true
    private val refreshEdge = Runnable {
        val target = view.target
        if (!closed && presentation.running && target?.isValid == true) {
            val topOnly = Build.VERSION.SDK_INT >= 26 && container.paddingLeft == 0 && container.paddingRight == 0
            val sample = Bitmap.createBitmap(96, if (topOnly) 1 else 96, Bitmap.Config.ARGB_8888)
            val epoch = presentation.epoch
            val copied = PixelCopy.OnPixelCopyFinishedListener { result ->
                if (closed || presentation.epoch != epoch || view.target !== target) return@OnPixelCopyFinishedListener
                if (result == PixelCopy.SUCCESS) {
                    sample.smoothGameSkyline()
                    val shader = BitmapShader(sample, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                    shader.setLocalMatrix(Matrix().apply {
                        setScale(stage.width.toFloat() / sample.width, stage.height.toFloat() / sample.height)
                        postTranslate(stage.left.toFloat(), stage.top.toFloat())
                    })
                    container.background = ShapeDrawable().apply {
                        paint.isFilterBitmap = true
                        paint.shader = shader
                    }
                }
            }
            // Surface destruction can race the validity check.
            try {
                if (Build.VERSION.SDK_INT >= 26 && topOnly) {
                    PixelCopy.request(target, Rect(0, 0, canvas.width, 1), sample, copied, main)
                } else {
                    PixelCopy.request(target, sample, copied, main)
                }
            } catch (_: IllegalArgumentException) {
                // The next surface will request its own background.
            }
        }
    }

    private var gpuTarget = false // Only read and written on the game thread.

    override fun mount(session: MiniGameSession) {
        check(!closed && !::session.isInitialized && supports(session.spec))
        this.session = session
        if (session.spec.renderer == "webgl") view.contentDescription = "Phaser WebGL"
        thread.start()
        worker = Handler(thread.looper)
        port = MiniGameHostPort(session, generation, context, { state ->
            if (messageType == "snapshot") presentation.signalReady()
            PhaserNativeStats.onState?.invoke(messageType, state)
            snapshot(state)
        }, agent, ::send)
        stage.addView(background, FrameLayout.LayoutParams(-1, -1))
        stage.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            resize(right - left, bottom - top, 1f)
            edgeDirty = true
        }
        view.onGameKey = { code, event ->
            send(JSONObject().put("type", "key").put("keyCode", code)
                .put("down", event.action == android.view.KeyEvent.ACTION_DOWN)
                .put("shiftKey", event.isShiftPressed).put("ctrlKey", event.isCtrlPressed)
                .put("altKey", event.isAltPressed).put("metaKey", event.isMetaPressed))
        }
        stage.addView(view, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        // The parent GameViewport accounts for cutouts. The bar is outside the JS canvas.
        container.addView(stage, 0, FrameLayout.LayoutParams(-1, -1).apply {
            topMargin = barHeight
        })
    }

    override fun resize(width: Int, height: Int, pixelRatio: Float) {
        // The logical buffer is immutable. Pass the available physical rectangle
        // so CSS cover in the engine aligns with the clipped ImageView outside FIT.
        if (width > 0 && height > 0 && presentation.running) {
            send(JSONObject().put("type", "viewport").put("width", width).put("height", height))
        }
    }

    override fun onShow() { shown = true; update() }
    override fun onHide() { shown = false; update() }

    private fun update() {
        if (closed || !::port.isInitialized) return
        val surface = view.target
        // The consent dialog temporarily owns focus. A JS hide here would cancel the LAN request.
        val active = shown && (view.hasWindowFocus() || port.lanPrompting) && surface?.isValid == true
        if (active == presentation.running) return
        presentation.visibility(active)
        view.acceptInput(active)
        if (!active) {
            port.visibility(false)
            choreographer.removeFrameCallback(this)
            enqueue {
                sounds?.stop()
                if (handle != 0L) {
                    PhaserJni.visible(handle, false) // includes cancel for any delivered down
                    PhaserJni.surface(handle, null)
                }
            }
            return
        }
        val windowWidth = stage.width
        val windowHeight = stage.height
        enqueue {
            if (handle == 0L) {
                val options = JSONObject(boot).put("audioControl", true).put("renderer", session.spec.renderer)
                options.put("responsive", canvas.responsive).put("windowWidth", windowWidth).put("windowHeight", windowHeight)
                handle = PhaserJni.open(context.assets, this, canvas.width, canvas.height, options.toString())
                check(handle != 0L) { "原生 Phaser 启动失败" }
                PhaserNativeStats.opened.incrementAndGet()
            }
            if (surface?.isValid == true && !closed) {
                gpuTarget = PhaserJni.surface(handle, surface)
                PhaserJni.visible(handle, true)
            }
        }
        edgeDirty = true
        port.visibility(true) // Deliver any deferred LAN result after the VM receives onShow.
        resize(stage.width, stage.height, 1f)
        while (deferred.isNotEmpty()) {
            val (type, payload) = deferred.removeFirst()
            dispatch(type, payload)
        }
        if (!inFlight) choreographer.postFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (closed || !presentation.running || inFlight) return
        inFlight = true
        val epoch = presentation.epoch
        val events = view.drain()
        if (events.isNotEmpty()) edgeDirty = true
        enqueue {
            val frame = PhaserJni.step(handle, frameTimeNanos / 1000L, events)
            if (frame > 0) {
                if (gpuTarget) PhaserNativeStats.gpuFrames.incrementAndGet()
                PhaserNativeStats.framesPresented.incrementAndGet()
                PhaserNativeStats.onFrame?.invoke(SystemClock.elapsedRealtimeNanos())
            }
            main.post {
                inFlight = false
                if (closed || !presentation.running) return@post
                if (frame < 0 && presentation.epoch == epoch) {
                    fail("Phaser 画面提交失败")
                    return@post
                }
                if (frame > 0 && presentation.presented(epoch)) {
                    PhaserNativeStats.ready.incrementAndGet()
                    edgeDirty = true
                    ready()
                }
                // A heavy scene change may take several frames. Sample only after
                // submission and coalesce drag events instead of reading every frame.
                if (canvas.responsive && frame > 0 && edgeDirty) {
                    edgeDirty = false
                    main.removeCallbacks(refreshEdge)
                    main.postDelayed(refreshEdge, 100)
                }
                choreographer.postFrameCallback(this)
            }
        }
    }

    private fun enqueue(action: () -> Unit) {
        if (closed) return
        worker.post {
            if (!closed) runCatching(action).onFailure { error ->
                main.post { if (!closed) fail(error.message ?: "原生 Phaser 运行失败") }
            }
        }
    }

    override fun read(path: String): ByteArray? {
        if (closed) return null
        val bytes = session.read(path)
        if (path.endsWith(".wav", ignoreCase = true)) {
            val audio = sounds ?: PhaserSounds(context.applicationContext).also { sounds = it }
            audio.load(path, bytes)
        }
        return bytes
    }

    override fun audio(path: String, rate: Double) {
        if (!closed) sounds?.command(JSONObject().put("action", "play").put("id", 0)
            .put("path", path).put("rate", rate))
    }

    override fun emit(type: String, json: String) {
        if (closed || json.length > 132_000 ||
            ((type == "snapshot" || type == "event" || type == "lan") && json.length > 8192)) return
        val payload = JSONObject(json)
        if (type == "phaserAudio") {
            sounds?.command(payload)
            return
        }
        if (type == "backdrop") {
            val bytes = session.read(payload.getString("path"))
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            check(bounds.outWidth in 1..4096 && bounds.outHeight in 1..4096) { "原生游戏背景过大" }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            main.post { if (!closed) background.setImageBitmap(bitmap) }
            return
        }
        main.post {
            if (closed) return@post
            if (type == "ready") {
                if (payload.length() == 0 && session.accepts(session.sessionId)) presentation.signalReady()
                return@post
            }
            // A frame already being drawn when focus was lost may include the only
            // initial snapshot or a settlement. Deliver it once upon resumption.
            if (!presentation.running && (type == "snapshot" || type == "event")) {
                if (deferred.size < 16) deferred.addLast(type to payload)
            } else dispatch(type, payload)
        }
    }

    private fun dispatch(type: String, payload: JSONObject) {
        messageType = type
        port.receive(session.sessionId, generation, type, payload)?.let(::send)
    }

    private fun send(payload: JSONObject) {
        enqueue { PhaserJni.post(handle, payload.getString("type"), payload.toString()) }
    }

    override fun flush(done: () -> Unit) {
        if (closed) return done()
        // The worker barrier follows visible(false) and all its JS autosaves.
        val timeout = Runnable { if (!closed) fail("原生 Phaser 暂停超时") }
        main.postDelayed(timeout, 3000)
        enqueue {
            main.post {
                main.removeCallbacks(timeout)
                if (!closed) port.flush(done)
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        choreographer.removeFrameCallback(this)
        if (::port.isInitialized) port.close()
        main.removeCallbacks(refreshEdge)
        if (canvas.responsive) container.background = null
        container.removeView(stage)
        if (!::worker.isInitialized) return
        // Interrupt is the one cross-thread operation, serialized by JNI's registry.
        if (handle != 0L) PhaserJni.interrupt(handle)
        worker.post {
            try {
                runCatching { sounds?.close() }
                if (handle != 0L) {
                    PhaserJni.close(handle)
                    PhaserNativeStats.closed.incrementAndGet()
                    handle = 0L
                }
            } finally {
                session.close()
                thread.quitSafely()
            }
        }
    }
}

/** Game-thread media controls. Only files already read through the verified session can play. */
@Suppress("DEPRECATION")
internal class PhaserSounds(private val context: Context) {
    private val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val assets = mutableMapOf<String, ByteArray>()
    private val voices = linkedMapOf<Int, MediaPlayer>()
    internal fun isPlaying(id: Int) = voices[id]?.isPlaying == true
    private val handler = Handler(Looper.myLooper() ?: Looper.getMainLooper())
    private var focused = false
    private val listener = AudioManager.OnAudioFocusChangeListener { focus ->
        if (focus < 0) handler.post { stop() }
    }

    fun load(path: String, bytes: ByteArray) {
        if (path in assets || assets.size >= 16 || bytes.size !in 44..16_777_216 ||
            assets.values.sumOf { it.size } + bytes.size > 32 * 1024 * 1024) return
        assets[path] = bytes
    }

    private fun prepare(bytes: ByteArray): MediaPlayer {
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            player.setDataSource(object : MediaDataSource() {
                override fun getSize() = bytes.size.toLong()
                override fun close() = Unit
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                    if (position < 0L || position >= bytes.size) return -1
                    val start = position.toInt()
                    val count = minOf(size, bytes.size - start)
                    bytes.copyInto(buffer, offset, start, start + count)
                    return count
                }
            })
            player.prepare()
            return player
        } catch (error: Exception) {
            player.release()
            throw error
        }
    }

    private fun release(id: Int) {
        voices.remove(id)?.release()
        if (voices.isEmpty() && focused) {
            manager.abandonAudioFocus(listener)
            focused = false
        }
    }

    fun command(message: JSONObject) {
        val id = message.getInt("id")
        val action = message.getString("action")
        if (action == "pause") return release(id)
        val bytes = assets[message.getString("path")] ?: return
        val volume = message.optDouble("volume", 1.0).coerceIn(0.0, 1.0).toFloat()
        val rate = message.optDouble("rate", 1.0).coerceIn(0.5, 2.0).toFloat()
        val seconds = message.optDouble("seconds", 0.0).coerceAtLeast(0.0)
        try {
            if (action == "play") {
                release(id)
                if (voices.size >= 8) release(voices.keys.first())
                val player = prepare(bytes)
                voices[id] = player
                player.setOnErrorListener { failed, _, _ ->
                    if (voices[id] === failed) release(id)
                    true
                }
                if (id == 0) player.setOnCompletionListener { if (voices[id] === it) release(id) }
            }
            val player = voices[id] ?: return
            if (!focused && volume > 0f) {
                focused = manager.requestAudioFocus(listener, AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                if (!focused) return release(id)
            }
            player.setVolume(volume, volume)
            if (action == "seek" || (action == "play" && seconds > 0.0)) {
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    player.seekTo((seconds * 1000).toLong(), MediaPlayer.SEEK_CLOSEST)
                } else player.seekTo((seconds * 1000).toInt())
            }
            player.playbackParams = player.playbackParams.setSpeed(rate)
            if (action != "mix" && !player.isPlaying) player.start()
        } catch (error: Exception) {
            release(id)
            android.util.Log.w("PhaserAudio", "Media command failed", error)
        }
    }

    fun stop() {
        voices.keys.toList().forEach(::release)
    }

    fun close() {
        stop()
        assets.clear()
    }
}
