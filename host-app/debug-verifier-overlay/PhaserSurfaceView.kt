package __PACKAGE__

import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.math.roundToInt

/** Fixed games use FIT. Responsive games lay out the entire stage in the available window. */
internal class PhaserSurfaceView(
    context: Context,
    private val logicalWidth: Int,
    private val logicalHeight: Int,
    private val responsive: Boolean = false,
    private val changed: () -> Unit,
) : SurfaceView(context), SurfaceHolder.Callback {
    var target: Surface? = null
        private set
    private var accepting = false
    private val pointers = mutableSetOf<Int>()
    var onGameKey: ((Int, KeyEvent) -> Unit)? = null
    private val pending = FloatArray(256 * 4)
    private var count = 0

    init {
        contentDescription = "Phaser Canvas"
        isFocusableInTouchMode = true
        holder.setFixedSize(logicalWidth, logicalHeight)
        holder.addCallback(this)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (responsive) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
            return
        }
        val fit = PhaserViewport(0, 0, MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec),
            logicalWidth, logicalHeight)
        setMeasuredDimension((logicalWidth * fit.scale).roundToInt(), (logicalHeight * fit.scale).roundToInt())
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        target = holder.surface
        changed()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        target = null
        changed()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        changed()
    }

    fun acceptInput(active: Boolean) {
        accepting = active
        if (active) requestFocus() else {
            // ph_visible(false) cancels any pointer already delivered to the engine.
            pointers.clear()
            count = 0
        }
    }

    fun drain(): FloatArray = pending.copyOf(count).also { count = 0 }

    private fun enqueue(action: Int, pointer: Int, point: GamePoint) {
        if (action == 2) {
            // Coalesce only moves for the same pointer between edges.
            var i = count - 4
            while (i >= 0 && pending[i] == 2f) {
                if (pending[i + 1] == pointer.toFloat()) {
                    pending[i + 2] = point.x
                    pending[i + 3] = point.y
                    return
                }
                i -= 4
            }
            if (count + 4 * (1 + pointers.size) > pending.size) return
        }
        pending[count++] = action.toFloat()
        pending[count++] = pointer.toFloat()
        pending[count++] = point.x
        pending[count++] = point.y
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!accepting || width <= 0 || height <= 0) return false
        val fit = PhaserViewport(0, 0, width, height, logicalWidth, logicalHeight, responsive)
        val index = event.actionIndex
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                // Reserve one eventual up per accepted contact, even in a full batch.
                if (count + 4 * (2 + pointers.size) > pending.size) return pointers.isNotEmpty()
                val point = fit.map(event.getX(index), event.getY(index)) ?: return pointers.isNotEmpty()
                val id = event.getPointerId(index)
                if (pointers.add(id)) {
                    enqueue(1, id, point)
                    PhaserNativeStats.pointers.incrementAndGet()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_MOVE -> {
                val move = event.actionMasked == MotionEvent.ACTION_MOVE
                for (id in pointers.toList()) {
                    val i = event.findPointerIndex(id)
                    if (i < 0 || !event.getX(i).isFinite() || !event.getY(i).isFinite()) {
                        cancelTouches()
                        break
                    }
                    if (!move && i != index) continue
                    enqueue(if (move) 2 else 3, id, fit.drag(event.getX(i), event.getY(i)))
                    if (!move) pointers.remove(id)
                }
            }
            MotionEvent.ACTION_CANCEL -> cancelTouches()
            else -> return false
        }
        return true
    }

    private fun cancelTouches() {
        if (pointers.isNotEmpty()) enqueue(4, 0, GamePoint(0f, 0f))
        pointers.clear()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val send = onGameKey
        if (!accepting || send == null || event.action !in KeyEvent.ACTION_DOWN..KeyEvent.ACTION_UP)
            return super.dispatchKeyEvent(event)
        val code = when (val key = event.keyCode) {
            in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> 65 + key - KeyEvent.KEYCODE_A
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> 48 + key - KeyEvent.KEYCODE_0
            in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> 112 + key - KeyEvent.KEYCODE_F1
            KeyEvent.KEYCODE_DPAD_LEFT -> 37
            KeyEvent.KEYCODE_DPAD_UP -> 38
            KeyEvent.KEYCODE_DPAD_RIGHT -> 39
            KeyEvent.KEYCODE_DPAD_DOWN -> 40
            KeyEvent.KEYCODE_SPACE -> 32
            KeyEvent.KEYCODE_ENTER -> 13
            KeyEvent.KEYCODE_ESCAPE -> 27
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> 16
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> 17
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> 18
            else -> return super.dispatchKeyEvent(event)
        }
        send(code, event)
        return true
    }
}
