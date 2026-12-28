package com.mydeepdesign.phub

import android.app.Activity
import android.app.Application
import android.content.*
import android.graphics.Canvas
import android.graphics.Color
import android.os.*
import android.util.Log
import android.view.*
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.lifecycle.*
import io.flutter.embedding.android.*
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.util.UUID

private const val TAG = "PHOverlay"
private const val ACTION = "dev.phub.overlay.TEST"

// Only included in the isolated -PoverlayProbe build. No URLs, keys or bundles from intents.
class ProbeLauncher : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return finish()
        window.decorView.post {
            val target = intent.getStringExtra("runtime")
            if (target == "godot") {
                check(GodotTasks.openBundled(this, "pearl", HOST_GUEST))
                return@post
            }
            val web = target == "web"
            require(web || target == "lynx")
            val id = UUID.randomUUID().toString()
            val dir = File(cacheDir, "${DebugBundleVerifier.cacheDirectory(false)}/$id/$id/$id")
            check(dir.mkdirs())
            val spec = MiniGameSpec("index.html",1,"html","none",null,"web","portrait",emptySet(),true)
            if (web) {
                File(dir,"index.html").writeText("""<!doctype html><meta name="viewport" content="width=device-width">
                    <body style="background:#162332;color:white;font:24px sans-serif;touch-action:none">
                    <p>WebView · <span id="n">0</span></p><canvas width="640" height="720" style="width:100%"></canvas>
                    <script>
                    let touches=0; document.addEventListener('pointerdown',()=>document.getElementById('n').textContent=++touches);
                    const c=document.querySelector('canvas').getContext('2d');
                    function draw(t){c.clearRect(0,0,640,720);c.fillStyle='#85e5cf';
                    for(let i=0;i<90;i++){c.beginPath();c.arc(320+260*Math.sin(t/750+i),30+i*7,6,0,7);c.fill()}
                    requestAnimationFrame(draw)}requestAnimationFrame(draw)</script>""")
                File(dir,"game.json").writeText("""{"deviceOrientation":"portrait","showStatusBar":true}""")
                File(dir,"phub-game.json").writeText(spec.encode().toString())
            } else assets.open("example-miniapp/main.lynx.bundle").use { stream ->
                File(dir,"main.lynx.bundle").outputStream().use { stream.copyTo(it) }
            }
            val files = dir.listFiles()!!.map { MiniGameFile(it.name,it.length(),HostMediaFiles.checksum(it)) }
            val kind = if (web) HostAppKind.GAME else HostAppKind.APP
            val release = DebugBundleVerifier.VerifiedRelease(id,id,id,"Overlay",kind,dir,files.map { it.path },
                emptyList(),false,false,false,miniGame=if(web) MiniGamePackage(id,id,id,spec,files) else null)
            startActivity(HostMiniappActivity.launchIntent(this,"Overlay",kind,isolated=true) { reply ->
                reply(HostMiniappActivity.LaunchResult.Ready(release,HOST_GUEST,""))
            })
        }
    }
}

class ProbeApplication : SparklingApplication(), Application.ActivityLifecycleCallbacks {
    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(this)
    }
    override fun onActivityCreated(a: Activity, state: Bundle?) {
        if (a is MiniGameActivity || a is HostMiniappActivity) {
            (a as ComponentActivity).lifecycle.addObserver(Probe(a))
        }
    }
    override fun onActivityResumed(a: Activity) {}
    override fun onActivityPaused(a: Activity) {}
    override fun onActivityStarted(a: Activity) {}
    override fun onActivityStopped(a: Activity) {}
    override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
    override fun onActivityDestroyed(a: Activity) {}
}

private class Gate(a: Activity) : FrameLayout(a) {
    var regions = emptyList<Number>()
    var modal = false
    var mask = byteArrayOf()
    var columns = 0
    private fun hit(x: Float, y: Float): Boolean {
        if (modal) return true
        for (i in regions.indices step 4) {
            val dx = (x - regions[i].toFloat()) / regions[i+2].toFloat()
            val dy = (y - regions[i+1].toFloat()) / regions[i+3].toFloat()
            if (dx < 0 || dy < 0 || dx >= 1 || dy >= 1) continue
            if (i < 8) return true
            if (columns > 0 && mask.isNotEmpty()) {
                val index = (dy * (mask.size / columns)).toInt()*columns + (dx*columns).toInt()
                return (mask.getOrNull(index)?.toInt()?.and(255) ?: 0) > 24
            }
        }
        return false
    }
    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            val owned = hit(e.x,e.y)
            Log.i(TAG,"DOWN ${e.x},${e.y} flutter=$owned")
            if (!owned) return false
        }
        super.dispatchTouchEvent(e)
        return true
    }
}

private class Probe(val a: ComponentActivity) : DefaultLifecycleObserver {
    private val root by lazy { a.findViewById<FrameLayout>(android.R.id.content) }
    private var engine: FlutterEngine? = null
    private var flutter: FlutterView? = null
    private var channel: MethodChannel? = null
    private val gate = Gate(a)
    private var split = false
    private var start = 0L
    private var native: AvatarLayer? = null
    private var generation = 0
    private val metrics = Meter(a, { native?.player?.frames }, { channel?.invokeMethod("sample", it) })

    // Use the production renderer and its actual texture resolution. Only change
    // the on-screen transform so the model occupies the same box as AvatarView.
    private fun mountNative() {
        if (native != null) return
        val request = ++generation
        val began = SystemClock.elapsedRealtime()
        val context = a.applicationContext
        Thread({
            val binding = runCatching { BuiltinRole.avatar(context, RoleLibrary(context, HOST_GUEST)) }
            a.runOnUiThread {
                if (request != generation || a.isDestroyed) return@runOnUiThread
                val model = binding.getOrElse {
                    Log.e(TAG, "Native model unavailable", it)
                    return@runOnUiThread
                }
                val base = minOf(272 * a.resources.displayMetrics.density, root.width * .60f, root.height * .40f)
                val scale = minOf(root.width, root.height) * .34f / base
                val pose = AvatarDefaults(scale, 1f, .76f, .55f)
                val layer = AvatarLayer(a, "overlay-probe", scale, model.copy(defaults = pose))
                layer.reset()
                layer.player.status = { value ->
                    if (value == "ready" || layer.player.failure != null) {
                        Log.i(TAG, "native=$value ms=${SystemClock.elapsedRealtime()-began} " +
                            "width=${layer.player.width * layer.player.scaleX} x=${layer.player.x} y=${layer.player.y}")
                    }
                }
                if (BuildConfig.RUNTIME_OVERLAY) RuntimeOverlay.find(a)?.attach(layer.player)
                native = layer
                val above = RuntimeOverlay.find(a) ?: gate
                root.addView(layer, if (above.parent === root) root.indexOfChild(above) else -1,
                    FrameLayout.LayoutParams(-1, -1))
            }
        }, "probe-avatar").start()
    }

    private fun removeNative() {
        generation++
        native?.let {
            it.player.stopExternal()
            it.player.running = false
            it.player.status = {}
            root.removeView(it)
        }
        native = null
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!a.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
            if (BuildConfig.RUNTIME_OVERLAY && intent.getStringExtra("mode") !in listOf("native","measure","off","touch")) return
            when (val mode = intent.getStringExtra("mode")) {
                "native", "hybrid" -> {
                    if (mode == "native") detach()
                    else if (engine == null) attach("static") else channel?.invokeMethod("mode", "static")
                    mountNative()
                }
                "static","avatar" -> {
                    removeNative()
                    if (engine == null) attach(mode) else channel?.invokeMethod("mode",mode)
                }
                "off" -> { removeNative(); detach() }
                "measure" -> metrics.run()
                "touch" -> simulate(root)
            }
        }
    }
    override fun onCreate(owner: LifecycleOwner) {
        androidx.core.content.ContextCompat.registerReceiver(a, receiver, IntentFilter(ACTION),
            "android.permission.DUMP", null, androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        Log.i(TAG,"created ${a.javaClass.simpleName}")
    }
    private fun attach(mode: String) {
        start = SystemClock.elapsedRealtime()
        val e = FlutterEngine(a, null as Array<String>?, false)
        engine = e
        val view = FlutterView(a, FlutterTextureView(a).apply { isOpaque = false })
        flutter = view
        view.setBackgroundColor(Color.TRANSPARENT)
        split = root.isMotionEventSplittingEnabled
        root.isMotionEventSplittingEnabled = false
        gate.addView(view, -1,-1)
        root.addView(gate, -1,-1)
        view.addOnFirstFrameRenderedListener(object : io.flutter.embedding.engine.renderer.FlutterUiDisplayListener {
            override fun onFlutterUiDisplayed() {
                Log.i(TAG,"firstFrame ms=${SystemClock.elapsedRealtime()-start}")
            }
            override fun onFlutterUiNoLongerDisplayed() {}
        })
        view.attachToFlutterEngine(e)
        channel = MethodChannel(e.dartExecutor.binaryMessenger, "phub/overlay").apply {
            setMethodCallHandler { call, result ->
                when (call.method) {
                    "ready" -> {
                        Log.i(TAG,"ready ms=${SystemClock.elapsedRealtime()-start} size=${root.width}x${root.height}")
                        result.success(mode)
                    }
                    "layout" -> {
                        gate.regions = call.argument<List<Number>>("boxes")!!
                        gate.modal = call.argument<Boolean>("modal")!!
                        Log.i(TAG,"layout ${gate.regions} modal=${gate.modal}")
                        result.success(null)
                    }
                    "asset" -> result.success(a.assets.open("companion/avatar.zip").use { it.readBytes() })
                    "mask" -> {
                        gate.mask = call.argument<ByteArray>("alpha")!!
                        gate.columns = call.argument<Int>("width")!!
                        result.success(null)
                    }
                    "event" -> { Log.i(TAG,"dart ${call.arguments}"); result.success(null) }
                    else -> result.notImplemented()
                }
            }
        }
        e.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint.createDefault())
        e.lifecycleChannel.appIsResumed()
    }
    private fun detach() {
        if (engine == null) return
        root.isMotionEventSplittingEnabled = split
        gate.mask = byteArrayOf()
        gate.regions = emptyList()
        gate.modal = false
        channel?.setMethodCallHandler(null)
        channel = null
        flutter?.detachFromFlutterEngine()
        flutter = null
        gate.removeAllViews()
        root.removeView(gate)
        engine?.destroy()
        engine = null
    }
    override fun onPause(owner: LifecycleOwner) { engine?.lifecycleChannel?.appIsInactive() }
    override fun onStop(owner: LifecycleOwner) {
        native?.player?.running = false
        engine?.lifecycleChannel?.appIsPaused()
    }
    override fun onResume(owner: LifecycleOwner) {
        native?.player?.running = true
        engine?.lifecycleChannel?.appIsResumed()
    }
    override fun onDestroy(owner: LifecycleOwner) {
        metrics.stop()
        a.unregisterReceiver(receiver)
        removeNative()
        detach()
    }
}

// Draw an identical, tiny heartbeat in both modes so a static page also yields
// comparable Window frame deadlines. This is not the game surface's own FPS.
private class Meter(
    val a: Activity,
    val nativeFrames: () -> Int?,
    val sampleFlutter: (Boolean) -> Unit,
) : View(a), Window.OnFrameMetricsAvailableListener {
    private var initialFrames: Int? = null
    private var active = false
    private val timings = mutableListOf<Long>()
    private var lost = 0
    private var began = 0L
    private var cpu = 0L
    private var beats = 0
    private val finish = Runnable { stop() }
    fun run() {
        if (active) return
        a.addContentView(this,FrameLayout.LayoutParams(3,3))
        timings.clear()
        lost = 0
        beats = 0
        a.window.addOnFrameMetricsAvailableListener(this,Handler(Looper.getMainLooper()))
        initialFrames = nativeFrames()
        sampleFlutter(true)
        active = true
        began = SystemClock.elapsedRealtime()
        cpu = Process.getElapsedCpuTime()
        postDelayed(finish,6000)
        invalidate()
    }
    override fun onDraw(c: Canvas) {
        c.drawColor(if (++beats%2==0) Color.GRAY else Color.BLACK)
        if (active) postInvalidateOnAnimation()
    }
    override fun onFrameMetricsAvailable(w: Window, m: FrameMetrics, dropped: Int) {
        if (active) {
            timings.add(m.getMetric(FrameMetrics.TOTAL_DURATION))
            lost += dropped
        }
    }
    fun stop() {
        if (!active) return
        val elapsed = SystemClock.elapsedRealtime()-began
        val used = Process.getElapsedCpuTime()-cpu
        sampleFlutter(false)
        initialFrames?.let { first ->
            Log.i(TAG, "nativeFrames=${(nativeFrames() ?: first) - first} elapsed=$elapsed")
        }
        active = false
        removeCallbacks(finish)
        a.window.removeOnFrameMetricsAvailableListener(this)
        (parent as? ViewGroup)?.removeView(this)
        timings.sort()
        val hz = displayHz()
        val slow = timings.count { it > 1e9/hz }
        Log.i(TAG, "meter ms=$elapsed cpu=$used hz=$hz frames=$beats n=${timings.size} lost=$lost slow=$slow p95us=${(timings.getOrNull(timings.size*95/100) ?: 0)/1000}")
    }
    @Suppress("DEPRECATION")
    private fun displayHz() = a.windowManager.defaultDisplay.refreshRate
}

private fun simulate(root: FrameLayout) {
    fun find(v: View): View? {
        if (v is Gate) return null
        if (v is android.webkit.WebView || v is android.view.SurfaceView || v is com.lynx.tasm.LynxView) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
        return null
    }
    val surface = find(root) ?: return Log.i(TAG,"missing runtime").let {}
    Log.i(TAG,"target ${surface.javaClass.simpleName}")
    val actions = mutableListOf<Int>()
    surface.setOnTouchListener { _, e -> actions.add(e.actionMasked); false }
    val down = SystemClock.uptimeMillis()
    fun dispatch(action: Int, two: Boolean = false) {
        val n = if (two) 2 else 1
        val e = MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,n,
            Array(n) { MotionEvent.PointerProperties().apply { id=it; toolType=MotionEvent.TOOL_TYPE_FINGER } },
            Array(n) { MotionEvent.PointerCoords().apply {
                x=root.width*(.31f+it*.15f); y=root.height*.45f; pressure=1f; size=.1f
                if (action == MotionEvent.ACTION_MOVE) { x=root.width*.1f; y=root.height*.12f }
            } },0,0,1f,1f,0,0,InputDevice.SOURCE_TOUCHSCREEN,0)
        root.dispatchTouchEvent(e)
        e.recycle()
    }
    try {
        dispatch(MotionEvent.ACTION_DOWN)
        dispatch(MotionEvent.ACTION_POINTER_DOWN or (1 shl 8),true)
        dispatch(MotionEvent.ACTION_MOVE,true)
        dispatch(MotionEvent.ACTION_POINTER_UP or (1 shl 8),true)
        dispatch(MotionEvent.ACTION_UP)
    } finally {
        surface.setOnTouchListener(null)
        Log.i(TAG,"touch $actions")
    }
}
