package __PACKAGE__

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/** Animation is clocked by media time so pause, seek and playback rate stay in sync. */
internal class WatchOverlay(context:Context, private val position:()->Long) : View(context) {
    private data class Line(val text:String,val at:Long,val lane:Int,val role:Boolean)
    private val lines=mutableListOf<Line>()
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize=16*resources.displayMetrics.scaledDensity
        color=android.graphics.Color.WHITE
        setShadowLayer(4f,1f,2f,android.graphics.Color.BLACK)
    }
    fun clear() { lines.clear(); invalidate() }
    fun clearRole() { lines.removeAll { it.role }; invalidate() }
    fun send(text:String,role:Boolean=false) {
        if(visibility!=VISIBLE) return
        val at=position()
        val lanes=(height/(paint.textSize*2.7f)).toInt().coerceIn(1,6)
        val lane=(0 until lanes).minByOrNull { n -> lines.lastOrNull { it.lane==n }?.at ?: -1 } ?: 0
        lines.removeAll { it.lane==lane && at-it.at<3600 }
        lines.add(Line(text,at,lane,role))
        invalidate()
    }
    override fun onDraw(canvas:Canvas) {
        val now=position()
        lines.removeAll { now-it.at !in 0..8000L }
        for(line in lines) {
            val x=width-(width+paint.measureText(line.text))*(now-line.at)/8000f
            canvas.drawText(line.text,x,paint.textSize*1.4f*(line.lane+1),paint)
        }
        if(lines.isNotEmpty()) postInvalidateOnAnimation()
    }
}
