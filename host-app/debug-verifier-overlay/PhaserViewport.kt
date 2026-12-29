package __PACKAGE__

/** Logical pixels from the reviewed index. Physical sizing remains device-specific. */
internal class PhaserCanvas private constructor(val width: Int, val height: Int, val responsive: Boolean = false) {
    companion object {
        const val PATH = "phub-viewport.json"
        const val MAX_BYTES = 256
        val LEGACY = PhaserCanvas(1080, 540)

        // Reject duplicate keys, trailing data, coercion and Android JSONTokener extensions.
        private const val WS = "[ \\t\\r\\n]*"
        private val dimension = Regex("\"(width|height)\"$WS:$WS([1-9][0-9]{0,3})")
        private val responsive = Regex("\"responsive\"$WS:${WS}true")

        fun parse(text: String): PhaserCanvas {
            fun trimField(s: String) = s.trim(' ', '\t', '\n', '\r')
            val obj = trimField(text)
            require(obj.startsWith("{") && obj.endsWith("}")) { "原生画布配置无效" }
            val dimensions = mutableMapOf<String, Int>()
            var fill = false
            for (part in obj.substring(1, obj.length - 1).split(',')) {
                val field = trimField(part)
                if (responsive.matches(field)) {
                    require(!fill)
                    fill = true
                } else {
                    val match = requireNotNull(dimension.matchEntire(field)) { "原生画布配置无效" }
                    val (name, value) = match.destructured
                    require(value.toInt() <= 4096 && dimensions.put(name, value.toInt()) == null)
                }
            }
            return PhaserCanvas(requireNotNull(dimensions["width"]), requireNotNull(dimensions["height"]), fill)
        }
    }
}

internal data class GamePoint(val x: Float, val y: Float)

/** All Android coordinates are pixels. The outer GameViewport already excludes system insets. */
internal class PhaserViewport(
    left: Int, top: Int, width: Int, height: Int,
    val canvasWidth: Int, val canvasHeight: Int, responsive: Boolean = false,
) {
    init { require(width >= 0 && height >= 0 && canvasWidth > 0 && canvasHeight > 0) }

    val scale = minOf(width.toFloat() / canvasWidth, height.toFloat() / canvasHeight)
    private val sx = if (responsive) width.toFloat() / canvasWidth else scale
    private val sy = if (responsive) height.toFloat() / canvasHeight else scale
    val ox = left + (width - canvasWidth * sx) / 2f
    val oy = top + (height - canvasHeight * sy) / 2f

    fun map(xPx: Float, yPx: Float): GamePoint? {
        if (!xPx.isFinite() || !yPx.isFinite() || scale <= 0f ||
            xPx < ox || yPx < oy || xPx >= ox + canvasWidth * sx || yPx >= oy + canvasHeight * sy) return null
        return GamePoint((xPx - ox) / sx, (yPx - oy) / sy)
    }

    fun drag(xPx: Float, yPx: Float) = GamePoint(
        ((xPx - ox) / sx).coerceIn(0f, canvasWidth.toFloat()),
        ((yPx - oy) / sy).coerceIn(0f, canvasHeight.toFloat()))
}

/** Match SurfaceView FIT. Leave a pixel for rounding, and never force a tiny drag target. */
internal fun phaserCompanionMargins(w: Int, h: Int, cw: Int, ch: Int, minimum: Int): GamePoint {
    if (w <= 0 || h <= 0) return GamePoint(0f, 0f)
    val fit = PhaserViewport(0, 0, w, h, cw, ch)
    fun margin(gap: Float, extent: Int) = if (gap - 1 >= minimum) (gap - 1) / extent else 0f
    return GamePoint(margin(fit.ox, w), margin(fit.oy, h))
}

/** SDK readiness and presentation are independent. A stale Surface cannot complete a new launch. */
internal class PhaserPresentation {
    private var signalled = false
    private var ready = false
    private var presented = false
    var epoch = 0
        private set
    var running = false
        private set

    fun visibility(active: Boolean) {
        if (running == active) return
        running = active
        presented = false
        epoch++
    }

    fun signalReady() { signalled = true }

    fun presented(frameEpoch: Int): Boolean {
        if (frameEpoch == epoch && running) presented = true
        if (!presented || !signalled || ready) return false
        ready = true
        return true
    }
}
