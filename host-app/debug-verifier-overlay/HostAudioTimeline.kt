package __PACKAGE__

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.*

internal data class HostAudioFrame(val start: Long,val end: Long,val db: Double,val scores: FloatArray) {
    val center = (start+end)/2
    fun json(): JSONObject {
        val values = JSONObject()
        listOf("wailMoan","groan","whimper","whispering","speech","breathing","snoring")
            .forEachIndexed { index,name -> values.put(name,scores[index].toDouble()) }
        return JSONObject().put("startMs",start).put("endMs",end).put("centerMs",center)
            .put("rmsDbfs",db).put("scores",values)
    }
}

internal class HostAudioTimeline {
    val features=HostAudioFeatures()
    @Volatile var offset=0L
    val id = UUID.randomUUID().toString()
    @Volatile var state="analyzing"
    @Volatile var duration=0L
    @Volatile var error:String?=null
    private val frames=ArrayList<HostAudioFrame>()
    private var peaks=FloatArray(2048)
    private var size=0
    fun checkActive() { if(state!="analyzing" || Thread.currentThread().isInterrupted) throw InterruptedException() }
    var onFrame: ((HostAudioFrame) -> Unit)? = null
    @Synchronized fun append(frame:HostAudioFrame) { frames.add(frame); onFrame?.invoke(frame) }
    @Synchronized fun addPeak(peak:Float) {
        if(size>=1728000) error("duration_limit")
        if(size==peaks.size) peaks=peaks.copyOf(size*2)
        peaks[size++]=peak
    }
    @Synchronized fun at(ms:Long):HostAudioFrame? {
        if(frames.isEmpty() || ms<frames.first().start || ms>frames.last().end) return null
        val index=frames.binarySearchBy(ms){it.center}
        if(index>=0) return frames[index]
        val right=index.inv()
        val left=frames.getOrNull(right-1) ?: return frames.first()
        val next=frames.getOrNull(right) ?: return left
        return if(ms-left.center<=next.center-ms) left else next
    }
    @Synchronized fun availableUntil() = frames.lastOrNull()?.end ?: 0L
    @Synchronized fun status():JSONObject {
        val ranges=JSONArray()
        if(frames.isNotEmpty()) ranges.put(JSONObject().put("startMs",frames.first().start).put("endMs",frames.last().end))
        return JSONObject().put("state",state).put("durationMs",duration).put("availableRanges",ranges).put("errorCode",error)
    }
    @Synchronized fun page(start:Long,end:Long):JSONObject {
        require(start>=0 && end>start)
        val items=JSONArray()
        val result=JSONObject().put("frames",items).put("complete",state=="ready" || (frames.lastOrNull()?.end ?: 0)>=end)
        val index=frames.binarySearchBy(start){it.center}
        for(i in (if(index<0) index.inv() else index) until frames.size) {
            val f=frames[i]
            if(f.center>=end) break
            if(items.length()==256) return result.put("nextCursor",f.center.toString())
            items.put(f.json())
        }
        return result
    }
    @Synchronized fun waveform(start:Long,end:Long,bins:Int):FloatArray {
        require(start>=0 && end>start && end<=172800000 && bins in 1..4096)
        return FloatArray(bins) { i ->
            val a=start+(end-start)*i/bins-offset
            val b=start+(end-start)*(i+1)/bins-offset
            var peak=-1f
            if(b>0) for(j in max(0,a/50).toInt() until min(size.toLong(),(b+49)/50).toInt()) peak=max(peak,peaks[j])
            peak
        }
    }
}
