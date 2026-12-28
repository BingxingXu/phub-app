package __PACKAGE__

import org.json.JSONObject
import kotlin.math.*

/** 50 ms acoustic descriptors. Pitch is a periodicity estimate, never a speaker label. */
internal class HostAudioFeatures {
    private val samples=FloatArray(200)
    private val blocks=ArrayList<FloatArray>()
    private var count=0
    private var previous=-120f

    fun append(pcm:FloatArray, start:Int, length:Int) {
        var energy=0.0
        var peak=0f
        val n=length/4
        for(i in 0 until length) {
            val v=pcm[start+i]
            peak=max(peak,abs(v))
            energy+=v*v
            if(i%4==3) samples[i/4]=(v+pcm[start+i-1]+pcm[start+i-2]+pcm[start+i-3])/4
        }
        val db=(10*log10(max(energy/length,1e-12))).toFloat()
        var best=0.0
        var lag=0
        if(db > -75 && n>=160) {
            var mean=0f
            for(i in 0 until n) mean+=samples[i]
            for(i in 0 until n) samples[i]-=mean/n
            for(k in 5..57) {
                var cross=0.0
                var power=0.0
                for(i in k until n) {
                    val a=samples[i]
                    val b=samples[i-k]
                    cross+=a*b
                    power+=a*a+b*b
                }
                val similarity=2*cross/(power+1e-12)
                if(similarity>best) { best=similarity; lag=k }
            }
        }
        synchronized(this) {
            if(count%1024==0) blocks.add(FloatArray(1024*5))
            val row=blocks.last()
            val index=count%1024*5
            row[index]=peak
            row[index+1]=db
            row[index+2]=if(count==0) 0f else db-previous
            row[index+3]=if(best>=0.65) 4000f/lag else 0f
            row[index+4]=best.toFloat()
            previous=db
            count++
        }
    }

    @Synchronized fun at(ms:Long,offset:Long):JSONObject? {
        if(ms<offset || ms-offset>=count*50L) return null
        val index=((ms-offset)/50).toInt()
        val row=blocks[index/1024]
        val i=index%1024*5
        return JSONObject().put("startMs",offset+index*50L).put("peak",row[i].toDouble())
            .put("rmsDbfs",row[i+1].toDouble()).put("energyDelta",row[i+2].toDouble())
            .put("pitchHz",if(row[i+3]>0) row[i+3].toDouble() else JSONObject.NULL)
            .put("voicing",row[i+4].toDouble())
    }
}
