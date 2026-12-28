package __PACKAGE__

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View

internal class HostWaveformView(context: Context, val seek:(Long)->Unit): View(context) {
    var timeline: HostAudioTimeline? = null
        set(value) { field=value; cachedUntil=-1; invalidate() }
    var position=0L
    var duration=0L
    private val paint=Paint()
    private var cachedUntil=-1L
    private var cachedDuration=0L
    private var peaks=FloatArray(0)
    private var colors=IntArray(0)
    private var tap=0f

    init {
        setBackgroundColor(0x99000000.toInt())
        contentDescription="音轨波形，点按跳转"
        visibility=GONE
    }

    override fun onTouchEvent(event:MotionEvent):Boolean {
        if(event.actionMasked==MotionEvent.ACTION_UP) {
            tap=event.x
            performClick()
        }
        return true
    }
    override fun performClick():Boolean {
        super.performClick()
        if(duration>0 && width>0) seek((tap/width*duration).toLong().coerceIn(0,duration))
        return true
    }

    override fun onDraw(canvas:Canvas) {
        val data=timeline ?: return
        val end=duration.takeIf { it>0 } ?: data.duration
        if(end !in 1..172800000L || width==0) return
        val count=(width/(2*resources.displayMetrics.density)).toInt().coerceIn(1,1024)
        val until=data.availableUntil()
        if(cachedUntil!=until || peaks.size!=count || cachedDuration!=end) {
            peaks=data.waveform(0,end,count)
            colors=IntArray(count) { i ->
                val s=data.at((i*2+1)*end/(count*2))?.scores
                when {
                    s==null -> 0x55ffffff
                    s[0]>=0.10 || s[1]>=0.10 -> 0xffffbc70.toInt()
                    s[2]>=0.35 -> 0xff78e6cf.toInt()
                    else -> 0xffbdcbd7.toInt()
                }
            }
            cachedUntil=until
            cachedDuration=end
        }
        val step=width.toFloat()/count
        val mid=height/2f
        paint.strokeWidth=step*.72f
        for(i in peaks.indices) if(peaks[i]>=0) {
            paint.color=colors[i]
            val h=(peaks[i]*mid).coerceIn(1f,mid.coerceAtLeast(1f))
            canvas.drawLine((i+.5f)*step,mid-h,(i+.5f)*step,mid+h,paint)
        }
        paint.color=-1
        val x=width*position.toFloat()/end
        canvas.drawLine(x,0f,x,height.toFloat(),paint)
        if(data.state=="analyzing") postInvalidateDelayed(500)
    }
}
