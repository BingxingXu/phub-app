package __PACKAGE__

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import android.view.animation.AnimationUtils
import org.json.JSONArray
import kotlin.math.abs

internal data class BulletCue(val at: Long, val text: String) {
    companion object {
        fun parse(raw: String?): List<BulletCue> {
            if (raw.isNullOrEmpty() || raw.length > 32768 || raw.toByteArray().size > 32768) return emptyList()
            return runCatching {
                val array = JSONArray(raw)
                require(array.length() <= 64)
                var last = 0L
                List(array.length()) { i ->
                    val row = array.getJSONObject(i)
                    val rawTime = row.get("atMs")
                    require(rawTime is Int || rawTime is Long)
                    val time = (rawTime as Number).toLong()
                    val text = row.get("text") as String
                    require(time in last..86400000L && text.isNotBlank() && text.length <= 100 &&
                        text.none { it.isISOControl() })
                    last = time
                    BulletCue(time,text)
                }.distinct()
            }.getOrDefault(emptyList())
        }
    }
}

/** Media clocks can publish identical values across several vsyncs. Integrate display
 * time at playback rate, gradually correct drift, and snap on discontinuities. */
internal class BulletClock {
    private var last = -1L
    private var previousRate = 0f
    private var previousMedia = -1L
    var cursor = 0.0
        private set
    fun reset() { last = -1L }
    fun time(frame: Long, media: Long, rate: Float): Double {
        val advance = (frame-last)*rate.toDouble()
        val predicted = cursor + advance
        val error = media - predicted
        cursor = if (last < 0 || rate != previousRate || rate <= 0 || !rate.isFinite() ||
            frame-last !in 0L..250L || abs(error) > 240) media.toDouble()
        else if (media == previousMedia) predicted
        else predicted + error.coerceIn(-advance*.08, advance*.08)
        last = frame
        previousMedia = media
        previousRate = rate
        return cursor
    }
}

internal class WatchOverlay(context:Context, private val rate:()->Float = { Float.NaN },
                            private val position:()->Long) : View(context) {
    private data class Line(val cue: BulletCue, val width:Float, val lane:Int, val role:Boolean)
    private val live = ArrayList<Line>()
    private var timed = emptyList<Line>()
    private var cues = emptyList<BulletCue>()
    val clock = BulletClock()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textSize = 16*resources.displayMetrics.scaledDensity
        color = android.graphics.Color.WHITE
        setShadowLayer(2f,1f,1f,android.graphics.Color.BLACK)
    }
    private val lanes get() = (height/(paint.textSize*2.7f)).toInt().coerceIn(1,6)
    private val wake = Runnable { invalidate() }
    private val flight = 8000L

    fun resync() {
        clock.reset()
        removeCallbacks(wake)
        invalidate()
    }
    fun clear() { live.clear(); resync() }
    fun clearRole() { live.removeAll { it.role }; invalidate() }
    fun replace(next: List<BulletCue>) {
        if (cues == next) return
        cues = next
        layoutCues()
    }
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {
        super.onSizeChanged(w,h,oldw,oldh)
        layoutCues()
    }
    private fun layoutCues() {
        // Measure once per incoming window. Preserve a retained cue's lane when
        // its neighbors leave the window, even if the list gets shorter.
        val previous = timed.associate { it.cue to it.lane }
        val end = LongArray(lanes)
        timed = buildList {
            for (cue in cues) {
                val length = paint.measureText(cue.text)
                val lane = previous[cue]?.takeIf { it < end.size && end[it] <= cue.at }
                    ?: end.indices.minByOrNull { end[it] } ?: continue
                if (end[lane] > cue.at) continue
                val delay = (flight * (length + paint.textSize) / (width.coerceAtLeast(1) + length)).toLong()
                end[lane] = cue.at + delay.coerceIn(1200L,flight)
                add(Line(cue,length,lane,false))
            }
        }
        removeCallbacks(wake)
        invalidate()
    }
    fun send(text:String,role:Boolean=false) {
        if (visibility!=VISIBLE || text.isBlank()) return
        val at = position()
        val lane = (0 until lanes).minByOrNull { n -> live.lastOrNull { it.lane==n }?.cue?.at ?: -1 } ?: 0
        live.removeAll { it.lane == lane && at-it.cue.at < 3600 }
        live.add(Line(BulletCue(at,text),paint.measureText(text),lane,role))
        invalidate()
    }
    override fun onDetachedFromWindow() {
        removeCallbacks(wake)
        clock.reset()
        super.onDetachedFromWindow()
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); resync() }
    private fun drawLine(canvas:Canvas, line:Line, elapsed:Double) {
        // Avoid per-glyph pixel snapping on slow pans. Reserve a separate band
        // beneath the public comments for a live companion response.
        val lane = if (timed.isNotEmpty() && line.role) lanes else line.lane
        val x = width - (width+line.width)*(elapsed/flight).toFloat()
        canvas.drawText(line.cue.text,x,paint.textSize*1.4f*(lane+1),paint)
    }
    override fun onDraw(canvas:Canvas) {
        if (live.isEmpty() && timed.isEmpty()) return
        val speed = rate()
        val media = position()
        val now = clock.time(AnimationUtils.currentAnimationTimeMillis(),media,speed)
        var active = false
        var next = Long.MAX_VALUE
        for (i in live.lastIndex downTo 0) {
            val line = live[i]
            if (media - line.cue.at !in 0..flight) { live.removeAt(i); continue }
            active = true
            drawLine(canvas,line,(now-line.cue.at).coerceAtLeast(0.0))
        }
        for (i in timed.indices) {
            val line = timed[i]
            val elapsed = now - line.cue.at
            if (elapsed < 0) { next = line.cue.at; break }
            if (elapsed >= flight) continue
            active = true
            drawLine(canvas,line,elapsed)
        }
        if (speed == 0f) return
        if (active) postInvalidateOnAnimation()
        else if (next != Long.MAX_VALUE && speed > 0) {
            removeCallbacks(wake)
            postDelayed(wake,((next-now)/speed).toLong().coerceIn(1,1000))
        }
    }
}
