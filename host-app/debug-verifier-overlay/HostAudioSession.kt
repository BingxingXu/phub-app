package __PACKAGE__

import android.content.Context
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Never give the platform extractor a URL that bypasses host policy or cache. */
internal class HostAudioSource(private val factory:DataSource.Factory, private val uri:Uri,
                              private val timeline:HostAudioTimeline):MediaDataSource() {
    private var source:DataSource?=null
    private var next=0L
    private var length=-1L

    // MP4 probing rereads headers and skips interleaved video packets. Keep nearby
    // reads on one connection even when the response forbids disk caching.
    private val window=ByteArray(512*1024)
    private var first=0L
    private var retries=2

    private fun <T> retryTimeout(block:()->T):T {
        while(true) {
            timeline.checkActive()
            try { return block() } catch (e:java.io.IOException) {
                if(retries<=0 || generateSequence<Throwable>(e) { it.cause }
                    .none { it is java.net.SocketTimeoutException }) throw e
                retries--
                close()
            }
        }
    }

    private fun open(offset:Long) {
        close()
        val stream=factory.createDataSource()
        source=stream
        val remaining=stream.open(DataSpec.Builder().setUri(uri).setPosition(offset).build())
        if(remaining>=0) length=offset+remaining
        first=offset
        next=offset
    }
    @Synchronized override fun getSize():Long = retryTimeout {
        if(source==null) open(0)
        length
    }
    @Synchronized override fun readAt(position:Long,buffer:ByteArray,offset:Int,size:Int):Int = retryTimeout {
        if(size==0) return@retryTimeout 0
        if(length>=0 && position>=length) return@retryTimeout -1
        if(source==null || position<first || position-next>window.size) open(position)
        while(position>=next) {
            timeline.checkActive()
            val index=(next%window.size).toInt()
            val n=source!!.read(window,index,minOf(window.size-index,65536))
            if(n<=0) return@retryTimeout -1
            next+=n
            first=maxOf(first,next-window.size)
        }
        val index=(position%window.size).toInt()
        val count=minOf(size,window.size-index,(next-position).toInt())
        window.copyInto(buffer,offset,index,index+count)
        count
    }
    @Synchronized override fun close() { source?.close(); source=null }
}

internal class HostAudioSession(private val context:Context, private val host:HostCapabilitySession,
                                private val controls:HostVideoControls? = null) {
    companion object {
        private val worker=Executors.newSingleThreadExecutor { r -> Thread(r,"phub-audio") }
    }
    private val main=Handler(Looper.getMainLooper())
    private var task:Future<*>?=null
    private var current:HostAudioTimeline?=null
    private var src:String?=null
    private var auto=false
    private var sequence=0L
    var epoch=0L
    fun watchFeatures(position:Long) = current?.let { it.features.at(position,it.offset) }
    fun source(value:String?) {
        reset()
        src=value
        resume()
    }
    fun resume() { if(auto && current==null && !src.isNullOrBlank()) start() }
    fun enable(value:Boolean) {
        auto=value
        if(!value) reset() else resume()
    }
    private fun cancel() {
        current?.let { if(it.state=="analyzing") it.state="cancelled" }
        task?.cancel(true)
        task=null
    }
    fun reset() {
        cancel()
        current=null
        controls?.bindWave(null)
        epoch++
    }
    private fun start():HostAudioTimeline {
        val url=src ?: error("unavailable")
        val data=HostAudioTimeline()
        current=data
        controls?.bindWave(data)
        task=worker.submit {
            var failure:String?=null
            try {
                data.checkActive()
                val uri=Uri.parse(url)
                if(uri.path?.endsWith(".m3u8",true)==true) error("unsupported_source")
                host.requireMediaPlayback()
                host.validateMediaUrl(url)
                HostAudioSource(host.playbackFactory(),uri,data).use { stream ->
                    val ex=MediaExtractor()
                    try {
                        ex.setDataSource(stream)
                        HostAudioAnalyzer.scan(context,ex,data)
                    } finally { ex.release() }
                }
            } catch(e:Exception) {
                failure=when(e.message) {
                    "no_audio","unsupported_source","duration_limit","decoder_timeout" -> e.message
                    else -> "analysis_failed"
                }
            } catch(e:LinkageError) { failure="unavailable" }
            main.post {
                if(current===data && data.state=="analyzing") {
                    data.error=failure
                    data.state=if(failure==null) "ready" else "failed"
                    controls?.bindWave(data)
                }
            }
        }
        return data
    }

    fun command(p:JSONObject, position:Long, rate:Float, state:String):JSONObject {
        val op=p.getString("op")
        val result=JSONObject()
        if(op=="open") {
            host.requireMediaPlayback()
            host.validateMediaUrl(src ?: error("unavailable"))
            if(current?.state in listOf("failed","cancelled")) reset()
            val data=current ?: start()
            overlay(p)
            return result.put("sourceId",data.id)
        }
        val data=current?.takeIf { it.id==p.getString("sourceId") } ?: error("closed")
        val start=p.optLong("startMs",-1)
        val end=p.optLong("endMs",-1)
        when(op) {
            "close" -> reset()
            "cancel" -> cancel()
            "overlay" -> overlay(p)
            "status" -> return data.status()
            "features" -> result.put("features",data.features.at(p.getLong("positionMs"),data.offset) ?: JSONObject.NULL)
            "at" -> result.put("frame",data.at(p.getLong("positionMs"))?.json() ?: JSONObject.NULL)
            "frames" -> return data.page(p.optLong("cursor",start),end)
            "wave" -> {
                val peaks=JSONArray()
                data.waveform(start,end,p.getInt("bins")).forEach { if(it<0) peaks.put(JSONObject.NULL) else peaks.put(it.toDouble()) }
                result.put("peaks",peaks).put("complete",data.state=="ready" || data.availableUntil()>=end)
            }
            "snapshot" -> {
                val frame=data.at(position)
                result.put("features",data.features.at(position,data.offset) ?: JSONObject.NULL)
                result.put("status",data.status()).put("sourceId",data.id).put("positionMs",position)
                    .put("state",state).put("epoch",epoch).put("sequence",++sequence).put("playbackRate",rate.toDouble())
                    .put("frame",frame?.json() ?: JSONObject.NULL)
                if(frame==null) result.put("reason",when(data.state) {
                    "analyzing" -> "pending"
                    "failed" -> "failed"
                    else -> "gap"
                })
            }
            else -> error("invalid_value")
        }
        return result
    }
    private fun overlay(p:JSONObject) {
        val value=p.getString("overlay")
        require(value in listOf("pinned","off","controls"))
        controls?.setWaveMode(value)
    }
}
