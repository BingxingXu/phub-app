package __PACKAGE__

import org.json.JSONObject
import kotlin.math.*

/** Bounded, declarative background processing. No page code runs in the service. */
internal data class HostAudioRule(
    val signal:String, val threshold:Int, val intensity:Int, val duration:Int, val interval:Int,
    val vibrate:Boolean, val source:String
) {
    init {
        require(signal in listOf("energy","voice","speech"))
        require(threshold in 1..100 && intensity in 1..100 && duration in 10..250)
        require(interval in 300..5000 && source in listOf("system","self"))
    }
    fun level(db:Double, scores:FloatArray?):Double {
        if (!db.isFinite() || db <= -70) return 0.0
        val value=when {
            signal=="energy" -> (db+60)/60
            scores==null -> 0.0
            signal=="speech" -> scores[4].toDouble()
            else -> maxOf(scores[0],scores[1],scores[2],scores[3]).toDouble()
        }
        return if(value.isFinite()) value.coerceIn(0.0,1.0) else 0.0
    }
    fun amplitude(level:Double, elapsed:Long):Int {
        if(!vibrate || !level.isFinite() || level*100<threshold || elapsed<interval) return 0
        return (255*level*intensity/100).roundToInt().coerceIn(1,255)
    }
    companion object {
        fun parse(o:JSONObject)=HostAudioRule(o.getString("signal"),o.getInt("threshold"),
            o.getInt("intensity"),o.getInt("duration"),o.getInt("interval"),o.getBoolean("vibrate"),o.getString("source"))
    }
}
