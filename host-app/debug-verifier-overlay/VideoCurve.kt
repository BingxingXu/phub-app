package __PACKAGE__

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.widget.Toast

internal class VideoCurve(context: Context) : View(context) {
    private var tracks = emptyList<VideoTrack>()
    private var selected = 0
    private var fraction = 0f
    private val caption = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11 * resources.displayMetrics.scaledDensity
        setShadowLayer(3f,0f,1f,Color.BLACK)
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    init {
        visibility = GONE
        setOnClickListener {
            if (tracks.isNotEmpty()) {
                selected = (selected+1) % tracks.size
                describe()
                Toast.makeText(context,tracks[selected].name,Toast.LENGTH_SHORT).show()
                invalidate()
            }
        }
    }
    private fun describe() { contentDescription = tracks.getOrNull(selected)?.let { it.name+"，点击切换曲线" } }
    fun bind(data: List<VideoTrack>) {
        selected = 0
        tracks = data
        visibility = if (data.isEmpty()) GONE else VISIBLE
        describe()
        invalidate()
    }
    fun position(ms: Long, duration: Long) {
        fraction = if (duration > 0) (ms.toFloat()/duration).coerceIn(0f,1f) else 0f
        if (visibility == VISIBLE) invalidate()
    }
    override fun onDraw(canvas: Canvas) {
        val track = tracks.getOrNull(selected) ?: return
        val data = track.values
        if (data.isEmpty()) return
        paint.strokeWidth = 2f
        for (x in 0 until width step 2) {
            val i = (x.toLong()*data.size/width).toInt()
            val end = ((x+2L)*data.size/width).toInt().coerceIn(i+1,data.size)
            var peak = data[i]
            for (j in i+1 until end) peak = maxOf(peak,data[j])
            paint.color = Color.rgb((90+165*peak).toInt(), (200-105*peak).toInt(), (255-150*peak).toInt())
            paint.alpha = if (x < fraction*width) 255 else 155
            canvas.drawLine(x.toFloat(),height.toFloat(),x.toFloat(),(height-2)*(1-peak),paint)
        }
        paint.color = Color.WHITE
        canvas.drawLine(fraction*width,0f,fraction*width,height.toFloat(),paint)
        val note = track.labels[(fraction*data.size).toInt().coerceAtMost(data.lastIndex)]
        canvas.drawText(if (note == null) track.name else track.name+" · "+note, 0f, caption.textSize, caption)
    }
}
