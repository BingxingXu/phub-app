package com.mydeepdesign.phub

import android.app.Activity
import android.graphics.Color
import android.graphics.Rect
import android.view.*
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import io.flutter.FlutterInjector
import io.flutter.embedding.android.FlutterTextureView
import io.flutter.embedding.android.FlutterView
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.MethodChannel

internal fun Activity.registerHostTheme(engine: FlutterEngine) {
    MethodChannel(engine.dartExecutor.binaryMessenger, "phub/theme").setMethodCallHandler { call, result ->
        if (call.method != "read") return@setMethodCallHandler result.notImplemented()
        val colors = mutableMapOf<String, Any>("appearance" to HostEnvironment.appearance(this))
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            colors["light"] = getColor(android.R.color.system_accent1_600)
            colors["dark"] = getColor(android.R.color.system_accent1_200)
        }
        result.success(colors)
    }
}

/** One engine per foreground runtime page. No plugins or access to the business channel. */
internal class RuntimeOverlay private constructor(private val host: ComponentActivity) :
    FrameLayout(host), DefaultLifecycleObserver, ViewTreeObserver.OnPreDrawListener {
    companion object {
        private fun root(a: Activity) = a.findViewById<FrameLayout>(android.R.id.content)
        fun find(a: Activity): RuntimeOverlay? {
            val root = root(a) ?: return null
            for (i in 0 until root.childCount) (root.getChildAt(i) as? RuntimeOverlay)?.let { return it }
            return null
        }
        fun install(a: ComponentActivity) {
            if (!BuildConfig.RUNTIME_OVERLAY || find(a) != null) return
            val parent = root(a)
            val overlay = RuntimeOverlay(a)
            parent.isMotionEventSplittingEnabled = false
            parent.addView(overlay, LayoutParams(-1, -1))
            overlay.start()
        }
    }

    private val engine = FlutterEngine(host, null as Array<String>?, false)
    private val flutter = FlutterView(host, FlutterTextureView(host).apply { isOpaque = false })
    private val channel = MethodChannel(engine.dartExecutor.binaryMessenger, "phub/runtime-overlay")
    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() { sheet?.dismiss() }
    }
    private var ready = false
    private var previous: Map<String, Any?>? = null
    private var controls: View? = null
    private var buddy: TextView? = null
    private var more: (() -> Unit)? = null
    private var close: (() -> Unit)? = null
    private var sheet: HostSheet? = null
    private var player: AvatarTexture? = null
    private var texture: Long? = null
    private val capsuleBounds = Rect()
    private val replyBounds = Rect()
    private var reply: CompanionReplySlot? = null


    private fun start() {
        host.registerHostTheme(engine)
        flutter.setBackgroundColor(Color.TRANSPARENT)
        addView(flutter, LayoutParams(-1,-1))
        flutter.attachToFlutterEngine(engine)
        host.onBackPressedDispatcher.addCallback(host, back)
        channel.setMethodCallHandler { call, result ->
            when (call.method) {
                "ready" -> { ready = true; invalidate() }
                "more" -> if (sheet == null && controls?.isAttachedToWindow == true) more?.invoke()
                "close" -> if (sheet == null && controls?.isAttachedToWindow == true) close?.invoke()
                "buddy" -> if (sheet == null) buddy?.takeIf { it.isAttachedToWindow && it.isEnabled }?.performClick()
                "dismiss" -> if (sheet?.overlayId == call.arguments) sheet?.dismiss()
                "select" -> if (sheet?.overlayId == call.argument<Int>("sheet")) {
                    call.argument<Int>("id")?.let { sheet?.selectOverlay(it) }
                    invalidate()
                }
                else -> { result.notImplemented(); return@setMethodCallHandler }
            }
            result.success(null)
        }
        val bundle = FlutterInjector.instance().flutterLoader().findAppBundlePath()
        engine.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint(bundle, "runtimeOverlayMain"))
        host.lifecycle.addObserver(this)
        viewTreeObserver.addOnPreDrawListener(this)
    }

    fun buttons(view: View, menu: () -> Unit, exit: () -> Unit) {
        controls = view
        more = menu
        close = exit
    }
    fun companion(view: TextView) { buddy = view }

    fun bindReply(slot: CompanionReplySlot) {
        reply = slot
        invalidate()
    }

    fun unbindReply(slot: CompanionReplySlot) {
        if (reply === slot) {
            reply = null
            invalidate()
        }
    }

    fun present(next: HostSheet): Boolean {
        if (!ready) return false
        val old = sheet
        sheet = next
        back.isEnabled = true
        if (old !== next) old?.dismiss()
        invalidate()
        return true
    }
    fun hide(current: HostSheet) {
        if (sheet !== current) return
        sheet = null
        back.isEnabled = false
        invalidate()
    }

    // Flutter composites the same GL producer that drives speech, expressions and SDK actions.
    // The invisible native view keeps the original layout and alpha-aware gesture arbitration.
    fun attach(view: AvatarTexture) {
        val entry = engine.renderer.createSurfaceTexture()
        player = view
        texture = entry.id()
        view.renderInto(entry.surfaceTexture()) {
            if (player === view) { player = null; texture = null; invalidate() }
            entry.release()
        }
    }

    private val windowOrigin = IntArray(2)
    private val anchor = IntArray(2)
    private fun box(v: View?, bounds: Rect): List<Int>? {
        bounds.setEmpty()
        if (v == null || !v.isAttachedToWindow || v.width == 0 || v.height == 0) return null
        v.getLocationInWindow(anchor)
        bounds.set(0, 0, v.width, v.height)
        bounds.offset(anchor[0] - windowOrigin[0], anchor[1] - windowOrigin[1])
        // INVISIBLE prevents the original touch targets and accessibility nodes from duplicating.
        v.visibility = INVISIBLE
        return listOf(bounds.left, bounds.top, bounds.width(), bounds.height())
    }

    override fun onPreDraw(): Boolean {
        if (!ready || !isAttachedToWindow) return true
        getLocationInWindow(windowOrigin)
        val anchorBox = box(controls, capsuleBounds)
        val companion = buddy?.takeIf { it.isAttachedToWindow && it.width > 0 }
        if (companion != null && anchorBox != null) {
            companion.visibility = INVISIBLE
            capsuleBounds.left -= capsuleBounds.width() / 2
        }
        val state = mapOf(
            "buttons" to anchorBox?.let { listOf(capsuleBounds.left, capsuleBounds.top, capsuleBounds.width(), capsuleBounds.height()) },
            "reply" to reply?.takeIf { it.message.isNotEmpty() }?.let { slot ->
                box(slot, replyBounds)?.let { bounds ->
                    mapOf("text" to slot.message, "bounds" to bounds)
                }
            },
            "buddy" to companion?.let { true },
            "enabled" to buddy?.isEnabled,
            "active" to buddy?.isActivated,
            "sheet" to sheet?.overlayData(),
            "avatar" to player?.takeIf { it.isAttachedToWindow && it.width > 0 }?.let {
                val parent = it.parent as View
                parent.getLocationInWindow(anchor)
                val values = FloatArray(9)
                it.matrix.getValues(values)
                mapOf("texture" to texture, "width" to it.width, "height" to it.height,
                    "x" to anchor[0] - windowOrigin[0], "y" to anchor[1] - windowOrigin[1],
                    "matrix" to values.toList(), "alpha" to it.alpha)
            }
        )
        if (previous != state) {
            previous = state
            channel.invokeMethod("state",state)
        }
        return true
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN && sheet == null &&
            !capsuleBounds.contains(e.x.toInt(),e.y.toInt())) return false
        super.dispatchTouchEvent(e)
        return true
    }

    override fun onResume(owner: LifecycleOwner) { engine.lifecycleChannel.appIsResumed() }
    override fun onPause(owner: LifecycleOwner) { engine.lifecycleChannel.appIsInactive() }
    override fun onStop(owner: LifecycleOwner) { engine.lifecycleChannel.appIsPaused() }
    override fun onDestroy(owner: LifecycleOwner) {
        ready = false
        if (viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(this)
        sheet?.dismiss()
        player?.stopExternal()
        channel.setMethodCallHandler(null)
        flutter.detachFromFlutterEngine()
        engine.destroy()
    }
}
