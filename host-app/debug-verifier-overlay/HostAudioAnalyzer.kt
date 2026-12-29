package __PACKAGE__

import android.content.Context
import android.media.*
import com.k2fsa.sherpa.onnx.*
import java.nio.ByteOrder
import kotlin.math.*

/** One decoder and one two-second sliding buffer per active analysis. */
internal object HostAudioAnalyzer {
    private const val RATE = 16000
    private const val WINDOW = RATE * 2
    private const val STEP = RATE / 2
    private val labels = intArrayOf(25,38,24,15,0,41,43)

    fun createTagger(context:Context, call: HostChatCall = HostChatCall()):AudioTagging {
        val dir = VideoPrepAgent.tagger(context, call)
        val config = AudioTaggingConfig().apply {
            model.zipformer.model = dir.resolve("model.int8.onnx").absolutePath
            model.numThreads = 1
            this.labels = dir.resolve("class_labels_indices.csv").absolutePath
            topK = 527
        }
        return AudioTagging(null,config)
    }

    fun scores(tagger:AudioTagging, buffer:FloatArray):FloatArray {
        val stream = tagger.createStream()
        val scores = FloatArray(labels.size)
        try {
            stream.acceptWaveform(buffer, RATE)
            for (event in tagger.compute(stream,527)) {
                val index = labels.indexOf(event.index)
                if (index >= 0) scores[index] = event.prob
            }
        } finally { stream.release() }
        return scores
    }

    fun scan(context: Context, extractor: MediaExtractor, timeline: HostAudioTimeline,
             offlineScores: ((Long, () -> FloatArray) -> FloatArray)? = null, call: HostChatCall = HostChatCall()) {
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: error("no_audio")
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val start = extractor.sampleTime.coerceAtLeast(0) / 1000
        timeline.offset=start
        if (format.containsKey(MediaFormat.KEY_DURATION)) timeline.duration = start + format.getLong(MediaFormat.KEY_DURATION)/1000
        val tagger = createTagger(context,call)
        try {
            val buffer = FloatArray(WINDOW)
            val tail = FloatArray(STEP)
            var count = 0
            var offset = 0
            var peak = 0f
            fun classify(size: Int, sampleOffset: Int) {
                timeline.checkActive()
                val ms = start + sampleOffset / 16
                val scores = offlineScores?.invoke(ms) { scores(tagger, buffer) } ?: scores(tagger,buffer)
                var energy = 0.0
                for (i in 0 until size) energy += buffer[i]*buffer[i]
                timeline.append(HostAudioFrame(ms,ms+max(1,size/16),10*log10(max(1e-12,energy/size)),scores))
            }
            decode(extractor, format, RATE, timeline::checkActive) { value ->
                buffer[count++] = value
                peak = max(peak, abs(value))
                if (offlineScores == null && count % 800 == 0) {
                    timeline.features.append(buffer,count-800,800)
                    timeline.addPeak(peak)
                    peak = 0f
                }
                if (count == WINDOW) {
                    classify(count,offset)
                    buffer.copyInto(tail,0,0,STEP)
                    buffer.copyInto(buffer,0,STEP)
                    offset += STEP
                    count -= STEP
                }
            }
            if(offlineScores == null && count%800 != 0) {
                timeline.features.append(buffer,count-count%800,count%800)
                timeline.addPeak(peak)
            }
            if (offset+count == 0) error("no_audio")
            if (offset == 0) classify(count,0)
            else if (count > WINDOW-STEP) {
                // Align the last full window to EOF rather than padding with silence.
                val missing = WINDOW-count
                buffer.copyInto(buffer,missing,0,count)
                tail.copyInto(buffer,0,STEP-missing,STEP)
                classify(WINDOW,offset-missing)
            }
            timeline.duration = start + (offset+count)/16
        } finally { tagger.release() }
    }

    internal inline fun decode(ex: MediaExtractor, input: MediaFormat, outputRate: Int, checkActive: () -> Unit, emit: (Float) -> Unit) {
        val codec = MediaCodec.createDecoderByType(input.getString(MediaFormat.KEY_MIME)!!)
        try {
            codec.configure(input,null,null,0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var eof = false
            var phase = 0
            var sum = 0f
            var samples = 0
            var stalls = 0
            while(true) {
                checkActive()
                if (!eof) {
                    val i = codec.dequeueInputBuffer(5000)
                    if(i>=0) {
                        val bytes = ex.readSampleData(codec.getInputBuffer(i)!!,0)
                        eof = bytes<0
                        codec.queueInputBuffer(i,0,max(0,bytes),if(eof) 0L else ex.sampleTime,if(eof) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                        if(!eof) ex.advance()
                    }
                }
                val i = codec.dequeueOutputBuffer(info,10000)
                if(i<0) {
                    if(++stalls>500) error("decoder_timeout")
                    continue
                }
                stalls=0
                val format=codec.getOutputFormat(i)
                val channels=format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val rate=format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                require(channels in 1..32 && rate in 8000..384000)
                val encoding=if(format.containsKey("pcm-encoding")) format.getInteger("pcm-encoding") else AudioFormat.ENCODING_PCM_16BIT
                val float=encoding==AudioFormat.ENCODING_PCM_FLOAT
                require(float || encoding==AudioFormat.ENCODING_PCM_16BIT)
                val pcm=codec.getOutputBuffer(i)?.order(ByteOrder.LITTLE_ENDIAN)
                if(pcm!=null) while(pcm.remaining()>=channels*(if(float) 4 else 2)) {
                    var mono=0f
                    repeat(channels) { mono += if(float) pcm.float else pcm.short/32768f }
                    sum+=mono/channels
                    samples++
                    phase+=outputRate
                    if(phase>=rate) {
                        val v=sum/samples
                        while(phase>=rate) { emit(v); phase-=rate }
                        sum=0f
                        samples=0
                    }
                }
                codec.releaseOutputBuffer(i,false)
                if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0) break
            }
        } finally { codec.release() }
    }
}
