package __PACKAGE__

import android.app.*
import android.content.Intent
import android.media.*
import android.media.projection.*
import android.os.*
import org.json.JSONObject
import org.json.JSONArray
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal class CaptureState(val name:String,val rule:HostAudioRule) {
    companion object { @Volatile var active:CaptureState?=null }
    val id=UUID.randomUUID().toString()
    var onStarted:((String?)->Unit)?=null
    var shutdown:(()->Unit)?=null
    @Volatile var state="starting"
    @Volatile var generation=0L
    @Volatile var error:String?=null
    @Volatile var latest=JSONObject()
    var haptics:HostHaptics?=null

    @Synchronized fun pause(value:Boolean) {
        if(state!="running" && state!="paused") return
        generation++
        latest=JSONObject()
        state=if(value) "paused" else "running"
        haptics?.stop()
    }
    @Synchronized fun stop(reason:String?=null) {
        if(state=="stopped") return
        state="stopped"
        generation++
        error=reason
        latest=JSONObject()
        if(active===this) active=null
        haptics?.stop()
        haptics=null
        shutdown?.invoke()
        shutdown=null
        val notify=onStarted
        onStarted=null
        notify?.invoke(reason ?: tr(R.string.host_analysis_finished))
    }
    @Synchronized fun status()=JSONObject().put("state",state).put("sample",latest).put("error",error)
}

open class HostAudioCaptureService:Service() {
    private var session:CaptureState?=null
    private var projection:MediaProjection?=null
    private val main=Handler(Looper.getMainLooper())
    override fun onBind(i:Intent?)=null
    override fun onStartCommand(intent:Intent?, flags:Int, startId:Int):Int {
        if(intent?.action=="stop") {
            if(session?.id==intent.getStringExtra("id")) session?.stop()
            return START_NOT_STICKY
        }
        val s=CaptureState.active
        if(s==null || intent==null || s.id!=intent.getStringExtra("id")) {
            if(session==null) stopSelf(startId)
            return START_NOT_STICKY
        }
        session=s
        s.shutdown={
            projection?.stop()
            projection=null
            stopSelf(startId)
        }
        try {
            val channel="audio_capture"
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel,tr(R.string.host_analysis_channel),NotificationManager.IMPORTANCE_LOW))
            val stop=PendingIntent.getService(this,0,Intent(this,javaClass).setAction("stop").putExtra("id",s.id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            startForeground(1826 + (SlotProcess.index?.plus(1) ?: 0),Notification.Builder(this,channel)
                .setSmallIcon(android.R.drawable.ic_media_play).setOngoing(true)
                .setContentTitle(tr(R.string.host_analysis_active)).setContentText(s.name)
                .addAction(android.R.drawable.ic_media_pause,tr(R.string.host_analysis_stop),stop).build())
            val grant=intent.getParcelableExtra<Intent>("grant") ?: error("grant")
            val media=getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(Activity.RESULT_OK,grant) ?: error("projection")
            projection=media
            media.registerCallback(object:MediaProjection.Callback(){
                override fun onStop(){s.stop(tr(R.string.host_analysis_ended))}
            },main)
            val cfg=AudioPlaybackCaptureConfiguration.Builder(media)
            if(s.rule.source=="self") cfg.addMatchingUid(android.os.Process.myUid())
            for(usage in listOf(AudioAttributes.USAGE_MEDIA,AudioAttributes.USAGE_GAME,AudioAttributes.USAGE_UNKNOWN))
                cfg.addMatchingUsage(usage)
            val record=AudioRecord.Builder().setAudioPlaybackCaptureConfig(cfg.build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(96000).build()
            s.haptics=HostHaptics(applicationContext,media=true)
            Thread({ capture(s,record) },"phub-playback").start()
        } catch (_:Exception) { s.stop(tr(R.string.host_analysis_start_failed)) }
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        session?.stop()
        super.onDestroy()
    }

    private fun capture(s:CaptureState,a:AudioRecord) {
        val worker=Executors.newSingleThreadExecutor()
        var model:com.k2fsa.sherpa.onnx.AudioTagging?=null
        val busy=AtomicBoolean()
        try {
            a.startRecording()
            check(a.recordingState==AudioRecord.RECORDSTATE_RECORDING)
            main.post {
                if(s.state=="starting") {
                    s.state="running"
                    val ready=s.onStarted
                    s.onStarted=null
                    ready?.invoke(null)
                }
            }
            val pcm=ShortArray(2400)
            val window=FloatArray(32000)
            val peaks=FloatArray(100)
            var epoch=-1L
            var count=0
            var sequence=0L
            var elapsed=0L
            var last=-5000L
            var pulses=0L
            var features=HostAudioFeatures()
            var base=0L
            val classified=java.util.concurrent.atomic.AtomicReference<HostAudioFrame?>()
            while(s.state!="stopped") {
                val n=a.read(pcm,0,pcm.size)
                check(n==pcm.size)
                if(s.state!="running") continue
                if(epoch!=s.generation) {
                    epoch=s.generation
                    count=0
                    classified.set(null)
                    peaks.fill(0f)
                    base=elapsed
                    features=HostAudioFeatures()
                }
                for(i in 0 until 800) window[count+i]=(pcm[i*3]+pcm[i*3+1]+pcm[i*3+2])/98304f
                if(elapsed-base>=51200) { base=elapsed;features=HostAudioFeatures() }
                features.append(window,count,800)
                val f=features.at(elapsed,base)!!.put("startMs",elapsed)
                peaks[((elapsed/50)%100).toInt()]=f.getDouble("peak").toFloat()
                elapsed+=50
                count+=800
                if(count==window.size) {
                    if(s.rule.signal!="energy" && busy.compareAndSet(false,true)) {
                        val samples=window.copyOf()
                        val end=elapsed
                        val version=epoch
                        worker.execute {
                            try {
                                val tagger=model ?: HostAudioAnalyzer.createTagger(this@HostAudioCaptureService).also { model=it }
                                val scores=HostAudioAnalyzer.scores(tagger,samples)
                                if(s.generation==version) classified.set(HostAudioFrame(end-2000,end,
                                    10*kotlin.math.log10(samples.sumOf { it.toDouble()*it }/samples.size+1e-12),scores))
                            } catch (_:Throwable) { main.post { s.stop(tr(R.string.host_analysis_no_classifier)) } }
                            finally { busy.set(false) }
                        }
                    }
                    window.copyInto(window,0,8000)
                    count-=8000
                }
                val frame=classified.get()?.takeIf { elapsed-it.end<=1200 }
                val level=s.rule.level(f.getDouble("rmsDbfs"),frame?.scores)
                synchronized(s) {
                    if(s.state=="running" && s.generation==epoch) {
                        val now=SystemClock.elapsedRealtime()
                        val amplitude=s.rule.amplitude(level,now-last)
                        if(amplitude>0 && s.haptics?.perform("pulse",s.rule.duration,amplitude)?.optBoolean("played")==true) {
                            last=now
                            pulses++
                        }
                        if(elapsed%100==0L) {
                            val wave=JSONArray()
                            for(i in 0 until 100) wave.put(peaks[((elapsed/50+i)%100).toInt()].toDouble())
                            s.latest=JSONObject().put("sequence",++sequence).put("elapsedMs",elapsed)
                                .put("features",f).put("frame",frame?.json() ?: JSONObject.NULL)
                                .put("level",level).put("pulses",pulses).put("peaks",wave)
                        }
                    }
                }
            }
        } catch (_:Exception) { main.post { s.stop(tr(R.string.host_analysis_unavailable)) } }
        finally {
            a.release()
            worker.execute { model?.release() }
            worker.shutdown()
        }
    }
}
