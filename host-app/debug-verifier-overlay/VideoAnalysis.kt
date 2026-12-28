package __PACKAGE__

import android.content.Context
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun File.publish(text: String) {
    parentFile?.mkdirs()
    val atomic = AtomicFile(this)
    val stream = atomic.startWrite()
    try {
        stream.write(text.toByteArray())
        atomic.finishWrite(stream)
    } catch (e: Throwable) {
        atomic.failWrite(stream)
        throw e
    }
}

internal data class VideoTrack(val name: String, val values: FloatArray, val labels: Map<Int,String> = emptyMap()) {
    fun save(file: File) {
        val data = JSONArray()
        values.forEach { data.put(it.toDouble()) }
        val notes = JSONObject()
        labels.forEach { (i, text) -> notes.put(i.toString(), text) }
        file.publish(JSONObject().put("name", name).put("values", data).put("labels", notes).toString())
    }

    companion object {
        fun load(file: File): VideoTrack {
            val json = JSONObject(file.readText())
            val values = json.getJSONArray("values")
            val labels = json.getJSONObject("labels")
            return VideoTrack(json.getString("name"), FloatArray(values.length()) { values.getDouble(it).toFloat() },
                labels.keys().asSequence().associate { it.toInt() to labels.getString(it) })
        }
    }
}

internal class AudioScoreCache(file: File) : java.io.Closeable {
    private val cache = java.io.RandomAccessFile(file,"rw")
    fun getOrCompute(ms: Long, infer: () -> FloatArray): FloatArray {
        val offset = cache.filePointer
        val scores = 7
        if (offset + 8 + scores*4 <= cache.length() && cache.readLong() == ms)
            return FloatArray(scores) { cache.readFloat() }
        if (cache.length() != offset) cache.setLength(offset)
        cache.seek(offset)
        val result = infer()
        require(result.size == scores)
        cache.writeLong(ms)
        result.forEach(cache::writeFloat)
        return result
    }
    override fun close() = cache.close()
}

internal fun analyzeAudio(context: Context, file: File, output: File, duration: Long,
                          progress: (Int) -> Unit) {
    val timeline = HostAudioTimeline()
    timeline.onFrame = { frame -> progress((frame.end * 100 / duration).toInt().coerceIn(0,99)) }
    output.mkdirs()
    val checkpoint = output.resolve("audio-v1.partial")
    try {
        // Replay the decoder after interruption. Reuse model scores only for matching offsets.
        AudioScoreCache(checkpoint).use { cache ->
            file.extract { extractor ->
                HostAudioAnalyzer.scan(context,extractor,timeline,cache::getOrCompute)
            }
        }
    } catch (e: IllegalStateException) {
        if (e.message != "no_audio") throw e
        checkpoint.delete()
        output.resolve("silent").publish("1")
        return
    }
    timeline.state = "ready"
    val bins = (duration / 500).toInt().coerceIn(1,4096)
    val activity = FloatArray(bins)
    val voices = FloatArray(bins)
    val whisper = FloatArray(bins)
    for (i in 0 until bins) {
        val start = duration*i/bins
        val end = duration*(i+1)/bins
        var t = start
        while (t < end) {
            val frame = timeline.at(t)
            if (frame != null) {
                activity[i] = maxOf(activity[i], ((frame.db+60)/60).toFloat().coerceIn(0f,1f))
                voices[i] = maxOf(voices[i], frame.scores.take(5).maxOrNull() ?: 0f)
                whisper[i] = maxOf(whisper[i], frame.scores[3])
            }
            t += 500
        }
    }
    val temp = output.resolve("events.tmp")
    temp.bufferedWriter().use { writer ->
        var cursor = 0L
        do {
            val page = timeline.page(cursor, duration+1)
            writer.appendLine(page.getJSONArray("frames").toString())
            cursor = page.optLong("nextCursor", -1)
        } while (cursor in 0..duration)
    }
    check(temp.renameTo(output.resolve("events.jsonl")))
    VideoTrack("人声事件", voices).save(output.resolve("voice.track"))
    VideoTrack("呢喃", whisper).save(output.resolve("whisper.track"))
    VideoTrack("声音活跃度", activity).save(output.resolve("activity.track"))
    checkpoint.delete()
}

/** A local MiniService entry point. The controlled input is the entire capability grant. */
internal class VideoHook(val code: String) {
    private val meta = JSONObject(code.lineSequence().first().removePrefix("// "))
    val id = meta.getString("id")
    val version = meta.getString("version")
    val name = meta.getString("name")
    val hook = meta.getString("hook")
    val digest = HostMediaFiles.digest(code)
    val interval = meta.getInt("intervalMs")
    private val permissions = meta.getJSONArray("permissions").let { a ->
        (0 until a.length()).map { a.getString(it) }.toSet()
    }
    val frames = "video.frames.read" in permissions
    val audio = "video.audio.read" in permissions
    val grant get() = listOfNotNull(if (frames) "缩略图" else null, if (audio) "声音曲线" else null).joinToString("、")

    init {
        require(code.toByteArray().size <= 256*1024 && meta.getInt("apiVersion") == 1)
        require(id.matches(Regex("[a-zA-Z0-9_.-]{1,64}")) && version.matches(Regex("[a-zA-Z0-9_.-]{1,24}")))
        require(name.length in 1..32 && name.none { it.isISOControl() })
        require(interval in 1000..600000 && permissions.all { it in setOf("video.frames.read","video.audio.read") })
        require(when(hook) {
            "frames.analyze" -> frames
            "audio.ready" -> audio && !frames
            else -> false
        })
    }

    fun sampleCount(duration: Long): Int {
        require(duration in 1..86400000L)
        return ((duration+interval-1)/interval).coerceIn(1,10000).toInt()
    }

    fun run(context: Context, file: File, output: File, duration: Long, progress: (Int) -> Unit) {
        val count = sampleCount(duration)
        val result = output.resolve("$digest.track")
        if (result.exists()) return
        val checkpoint = output.resolve("$digest.partial")
        val values = FloatArray(count)
        val labels = mutableMapOf<Int,String>()
        val tracks = if (audio) listOf("activity","voice","whisper").mapNotNull { key ->
            val track = output.resolve("$key.track")
            if (track.exists()) key to VideoTrack.load(track).values else null
        } else emptyList()
        val session = UUID.randomUUID().toString()
        val port = object : ServiceHostPort {
            override fun onEvent(eventJson: String) = Unit
            override fun onFailure(code: String, message: String) = Unit
        }
        val worker = HostServiceRuntime(context).start(
            ServiceInstanceSpec("video."+session.replace("-",""), restricted = true), code.toByteArray(), port)
        var retriever: MediaMetadataRetriever? = null
        try {
            if (frames) {
                retriever = MediaMetadataRetriever()
                retriever.setDataSource(file.path)
            }
            val saved = if (checkpoint.exists()) VideoTrack.load(checkpoint) else null
            saved?.values?.copyInto(values)
            if (saved != null) labels.putAll(saved.labels)
            for (i in (saved?.values?.size ?: 0) until count) {
                progress(100*i/count)
                val t = i*duration/count
                val params = JSONObject().put("positionMs", t).put("durationMs", duration).put("hook", hook)
                if (retriever != null) params.put("frame", frame(retriever,t))
                if (audio) params.put("audio",JSONObject().apply {
                    tracks.forEach { (key, data) -> put(key, data[(t*data.size/duration).toInt()].toDouble()) }
                })
                val request = ServiceWireRequest(UUID.randomUUID().toString(),session,"analyze",
                    SystemClock.elapsedRealtime()+5000,params.toString())
                val reply = worker.dispatch(request) as? ServiceWireResponse.Ok ?: error("hook_failed")
                check(reply.sessionId == session && reply.requestId == request.requestId)
                val json = JSONObject(reply.resultJson)
                val value = json.get("value") as Number
                require(value.toDouble() in 0.0..1.0)
                values[i] = value.toFloat()
                val label = json.optString("label").take(80)
                if (label.isNotBlank()) labels[i] = label
                if (i % 16 == 15) VideoTrack(name,values.copyOf(i+1),labels).save(checkpoint)
            }
            VideoTrack(name,values,labels).save(result)
            checkpoint.delete()
        } finally {
            worker.kill()
            retriever?.release()
        }
    }

    private fun frame(reader: MediaMetadataRetriever, t: Long): JSONObject {
        val image = requireNotNull(reader.getScaledFrameAtTime(t*1000,MediaMetadataRetriever.OPTION_CLOSEST,96,96))
        try {
            val pixels = IntArray(image.width*image.height)
            image.getPixels(pixels,0,image.width,0,0,image.width,image.height)
            val rgb = buildString {
                val hex = "0123456789abcdef"
                pixels.forEach { pixel ->
                    for (shift in 20 downTo 0 step 4) append(hex[(pixel ushr shift) and 15])
                }
            }
            return JSONObject().put("width",image.width).put("height",image.height).put("rgb",rgb)
        } finally { image.recycle() }
    }
}
