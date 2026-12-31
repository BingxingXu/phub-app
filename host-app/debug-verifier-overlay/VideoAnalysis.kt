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

internal data class VideoTrack(
    val name: String, val values: FloatArray, val labels: Map<Int,String> = emptyMap(),
    val id: String = name, val kind: String = "curve",
    val source: JSONObject = VideoTimeline.source(VideoTimeline.AUDIO),
) {
    fun save(file: File) = HostCore.output(file,"write",encode()) { !Thread.currentThread().isInterrupted }
    fun encode(): String {
        val data = JSONArray()
        values.forEach { data.put(it.toDouble()) }
        val notes = JSONObject()
        labels.forEach { (i, text) -> notes.put(i.toString(), text) }
        return JSONObject().put("name", name).put("values", data).put("labels", notes)
            .put("id", id).put("kind", kind).put("source", source).toString()
    }

    companion object {
        fun load(file: File) = decode(JSONObject(file.readText()),file.nameWithoutExtension)
        fun decode(json: JSONObject, key: String): VideoTrack {
            val values = json.getJSONArray("values")
            val labels = json.getJSONObject("labels")
            val producer = if (key in VideoTimeline.audio) VideoTimeline.AUDIO else key
            require(values.length() in 1..10000)
            return VideoTrack(json.getString("name"), FloatArray(values.length()) { values.getDouble(it).toFloat() },
                labels.keys().asSequence().associate { it.toInt() to labels.getString(it) },
                json.optString("id", key), json.optString("kind", "curve"),
                json.optJSONObject("source") ?: VideoTimeline.source(producer))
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

internal fun analyzeAudio(context: Context, file: File, output: File, duration: Long, call: HostChatCall,
                          progress: (Int) -> Unit) {
    val timeline = HostAudioTimeline()
    timeline.onFrame = { frame -> progress((frame.end * 100 / duration).toInt().coerceIn(0,99)) }
    output.mkdirs()
    val checkpoint = output.resolve("audio-v1.partial")
    try {
        // Replay the decoder after interruption. Reuse model scores only for matching offsets.
        AudioScoreCache(checkpoint).use { cache ->
            file.extract { extractor ->
                HostAudioAnalyzer.scan(context,extractor,timeline,cache::getOrCompute,call)
            }
        }
    } catch (e: IllegalStateException) {
        if (e.message != "no_audio") throw e
        AudioOutputs.publish(output,call,progress) { it.resolve("silent").publish("1") }
        checkpoint.delete()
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
    AudioOutputs.publish(output,call,progress) { stage ->
        stage.resolve("events.jsonl").bufferedWriter().use { writer ->
            var cursor = 0L
            do {
                if (call.isCancelled || Thread.currentThread().isInterrupted) throw InterruptedException()
                val page = timeline.page(cursor, duration+1)
                writer.appendLine(page.getJSONArray("frames").toString())
                cursor = page.optLong("nextCursor", -1)
            } while (cursor in 0..duration)
        }
        VideoTrack("人声事件", voices, id = "voice").save(stage.resolve("voice.track"))
        VideoTrack("呢喃", whisper, id = "whisper").save(stage.resolve("whisper.track"))
        VideoTrack("声音活跃度", activity, id = "activity").save(stage.resolve("activity.track"))
        AudioOutputs.bind(file,stage,duration)
    }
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
    private val api = meta.getInt("apiVersion")
    private val spec = if (api == 2) meta.getJSONObject("output") else null
    val kind = spec?.getString("kind") ?: "curve"
    val trackId = spec?.getString("id") ?: if (id == "example.brightness") "brightness" else id
    val trackName = spec?.getString("name") ?: name
    val inputs = if (api == 2 && meta.has("inputs")) meta.getJSONArray("inputs").let { a ->
        (0 until a.length()).map { a.getString(it) }.toSet()
    } else emptySet()
    val grant get() = (listOfNotNull(if (frames) "缩略图" else null, if (audio) "声音曲线" else null) + inputs).joinToString("、")
    init {
        // org.json on Android silently coerces strings and rounds decimal numbers.
        // Require the same field types as the shared QuickJS runtime.
        require(meta.get("apiVersion") is Int)
        if (api == 2) {
            require(code.startsWith("// ") && meta.get("intervalMs") is Int)
            require(listOf("id","name","version","hook").all { meta.get(it) is String })
            require(listOf("id","name","kind").all { spec!!.get(it) is String })
        }
        require(!id.startsWith("builtin.") && !id.matches(Regex("[a-f0-9]{64}")))
        require(meta.getJSONArray("permissions").length() == permissions.size)
        require(!meta.has("inputs") || (api == 2 && meta.getJSONArray("inputs").length() == inputs.size))
        require(code.toByteArray().size <= 256*1024 && api in 1..2)
        require(trackId.matches(Regex("[a-zA-Z0-9_.-]{1,64}")) && kind in VideoTimeline.kinds)
        require(trackName.length in 1..32 && trackName.none { it.isISOControl() })
        require(inputs.all { it in VideoTimeline.speech } && ("video.tracks.read" in permissions) == inputs.isNotEmpty())
        require(id.matches(Regex("[a-zA-Z0-9_.-]{1,64}")) && version.matches(Regex("[a-zA-Z0-9_.-]{1,24}")))
        require(name.length in 1..32 && name.none { it.isISOControl() })
        require(interval in 1000..600000 && permissions.all { it in setOf("video.frames.read","video.audio.read","video.tracks.read") })
        require(when(hook) {
            "frames.analyze" -> frames
            "audio.ready" -> audio && !frames
            "tracks.analyze" -> inputs.isNotEmpty() && !frames && !audio
            else -> false
        })
    }

    fun sampleCount(duration: Long): Int {
        require(duration in 1..86400000L)
        val count = (duration+interval-1)/interval
        require(api == 1 || count <= 10000)
        return count.coerceAtMost(10000).toInt()
    }

    // Bind partial output to the content, sampler and every granted input. No paths or
    // source text are stored in the checkpoint, and the key is never sent to JS.
    internal fun checkpointKey(file: File, duration: Long): String? {
        val dir = requireNotNull(file.parentFile)
        val stamp = dir.resolve("media.sha256").takeIf { it.isFile }?.readText() ?: return null
        if (!stamp.matches(Regex("[0-9a-f]{64}"))) return null
        val key = java.security.MessageDigest.getInstance("SHA-256")
        key.update("sample-v2:$stamp:$digest:$duration:$interval".toByteArray())
        val buffer = ByteArray(32768)
        fun include(input: File) {
            val present = input.isFile
            key.update(":${input.name}:${if (present) input.length() else -1}:".toByteArray())
            if (present) input.inputStream().use { stream ->
                while (true) {
                    val size = stream.read(buffer)
                    if (size < 0) break
                    key.update(buffer,0,size)
                }
            }
        }
        if (inputs.isNotEmpty()) include(dir.resolve("prep.json"))
        if (audio) AudioOutputs.read(dir.resolve("analysis")) {
            VideoTimeline.audio.sorted().forEach { include(dir.resolve("analysis/$it.track")) }
        }
        return key.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    internal fun resume(partial: File, key: String?, count: Int): VideoTrack? {
        if (key == null || !partial.isFile || partial.length() !in 1L..(16L shl 20)) return null
        return runCatching {
            val data = JSONObject(partial.readText())
            val decision = HostCore.call("videoSamples",JSONObject().put("track",data)
                .put("key",key).put("id",trackId).put("kind",kind).put("count",count))
            if (decision.getBoolean("resume")) VideoTrack.decode(data,partial.nameWithoutExtension) else null
        }.getOrNull()
    }
    internal fun progressTrack(key: String, values: FloatArray, labels: Map<Int,String>) =
        VideoTrack(trackName,values,labels,trackId,kind,VideoTimeline.source(id,version,digest).put("checkpoint",key))

    /** Only called for the bundled digest. Never serialize image pixels across the JS bridge. */
    fun runBrightness(file: File, output: File, duration: Long, progress: (Int) -> Unit) {
        val count = sampleCount(duration)
        val partial = output.resolve("$digest.partial")
        val key = checkpointKey(file,duration)
        val checkpoint = resume(partial,key,count)
        val values = FloatArray(count)
        checkpoint?.values?.copyInto(values)
        val labels = checkpoint?.labels?.toMutableMap() ?: mutableMapOf()
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(file.path)
            for (i in (checkpoint?.values?.size ?: 0) until count) {
                progress(100*i/count)
                val frame = requireNotNull(reader.getScaledFrameAtTime(i*duration/count*1000,
                    MediaMetadataRetriever.OPTION_CLOSEST,96,96))
                try {
                    val pixels = IntArray(frame.width*frame.height)
                    frame.getPixels(pixels,0,frame.width,0,0,frame.width,frame.height)
                    val light = pixels.sumOf { pixel ->
                        2126L*((pixel ushr 16) and 255) + 7152L*((pixel ushr 8) and 255) + 722L*(pixel and 255)
                    }
                    values[i] = (light / (2550000.0 * pixels.size)).toFloat()
                    if (values[i] < .2f) labels[i] = "暗场"
                } finally { frame.recycle() }
                if (key != null && i % 16 == 15) progressTrack(key,values.copyOf(i+1),labels).save(partial)
            }
            progress(100)
            VideoTrack(name, values, labels, trackId, kind, VideoTimeline.source(VideoTimeline.LIGHT,version,digest))
                .save(output.resolve("$digest.track"))
            partial.delete()
        } finally { reader.release() }
    }

    fun run(context: Context, file: File, output: File, duration: Long,
            cachedAudio: List<Pair<String,FloatArray>>? = null, progress: (Int) -> Unit) {
        val count = sampleCount(duration)
        val result = output.resolve("$digest.track")
        val binding = checkpointKey(file,duration)
        val speech = if (inputs.isEmpty()) null else {
            val prep = output.parentFile!!.resolve("prep.json")
            if (!prep.isFile) throw VideoFailure("请先运行 AI 备课")
            VideoTracks(duration, JSONObject(prep.readText()).getJSONObject("video"))
        }
        val checkpoint = output.resolve("$digest.partial")
        val values = FloatArray(count)
        val labels = mutableMapOf<Int,String>()
        val tracks = if (audio) cachedAudio ?: AudioOutputs.read(output) {
            VideoTimeline.audio.mapNotNull { key ->
                val track = output.resolve("$key.track")
                if (track.exists()) key to VideoTrack.load(track).values else null
            }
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
            val saved = resume(checkpoint,binding,count)
            saved?.values?.copyInto(values)
            if (saved != null) labels.putAll(saved.labels)
            for (i in (saved?.values?.size ?: 0) until count) {
                progress(100*i/count)
                val t = i*duration/count
                val params = JSONObject().put("positionMs", t).put("durationMs", duration).put("hook", hook)
                if (api == 2) {
                    val end = (i + 1) * duration / count
                    params.put("endMs", end)
                    speech?.let { params.put("tracks", it.query(inputs, t, end)) }
                }
                if (retriever != null) params.put("frame", frame(retriever,t))
                if (audio) params.put("audio",JSONObject().apply {
                    val cutoff = if (api == 2) (i + 1) * duration / count else duration
                    tracks.forEach { (key, data) ->
                        val limit = if (cutoff == duration) duration else (cutoff-2000L).coerceAtLeast(0)
                        val finished = (((limit+1)*data.size-1)/duration).toInt()-1
                        if (finished >= 0) put(key, data[minOf(finished,(t*data.size/duration).toInt())].toDouble())
                    }
                })
                val input = boundedInput(params)
                val request = ServiceWireRequest(UUID.randomUUID().toString(),session,"analyze",
                    SystemClock.elapsedRealtime()+5000,input)
                val reply = worker.dispatch(request) as? ServiceWireResponse.Ok ?: error("hook_failed")
                check(reply.sessionId == session && reply.requestId == request.requestId)
                val json = JSONObject(reply.resultJson)
                if (kind == "curve") {
                    val value = json.get("value") as Number
                    require(value.toDouble() in 0.0..1.0)
                    values[i] = value.toFloat()
                    val label = (json.opt("label") as? String).orEmpty().filterNot { it.isISOControl() }.videoPrefix(80)
                    if (label.isNotBlank()) labels[i] = label
                } else if (json.has("text")) {
                    val text = (json.get("text") as String).trim()
                    require(text.length <= 320 && text.none { it.isISOControl() })
                    if (text.isNotEmpty()) labels[i] = text
                } else require(json.length() == 0)
                if (binding != null && i % 16 == 15) progressTrack(binding,values.copyOf(i+1),labels).save(checkpoint)
            }
            progress(100)
            VideoTrack(trackName,values,labels,trackId,kind,VideoTimeline.source(id,version,digest)).save(result)
            checkpoint.delete()
        } finally {
            worker.kill()
            retriever?.release()
        }
    }

    // Drop only trailing optional rows. Avoid serializing the RGB hex string for
    // each candidate row. The UTF-8 bound applies after JSON string escaping.
    internal fun boundedInput(params: JSONObject): String {
        val rows = params.remove("tracks") as? JSONArray
        val base = params.toString()
        var remaining = 65536 - base.toByteArray().size
        require(remaining >= 0)
        if (rows == null) return base
        remaining -= 12 // ,"tracks":[]
        require(remaining >= 0)
        return buildString {
            append(base,0,base.lastIndex)
            append(",\"tracks\":[")
            for (i in 0 until minOf(rows.length(),16)) {
                val item = rows.getJSONObject(i).toString()
                remaining -= item.toByteArray().size + if (i == 0) 0 else 1
                if (remaining < 0) break
                if (i > 0) append(',')
                append(item)
            }
            append("]}")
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
