package __PACKAGE__

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Stable IDs are scoped to a producer. The digest, never a script-supplied path, owns its output. */
internal object VideoTimeline {
    const val AI = "builtin.preparation"
    const val AUDIO = "builtin.audio"
    const val LIGHT = "builtin.brightness"
    val speech = setOf("dialogue", "scene.description", "scene.summary")
    val audio = setOf("activity", "voice", "whisper")
    val kinds = setOf("curve", "event", "segment", "summary")

    fun source(id: String, version: String = "1", digest: String = id) =
        JSONObject().put("extension", id).put("version", version).put("digest", digest)

    val titles = mapOf("dialogue" to "对白", "scene.description" to "画面解说", "scene.summary" to "片段摘要",
        "voice" to "人声事件", "whisper" to "呢喃", "activity" to "声音活跃度")
    fun catalog(hooks: List<VideoHook>, bundled: String?, enabled: Boolean) = buildList<Map<String, Any>> {
        fun spec(id: String, kind: String, name: String = titles.getValue(id)) =
            mapOf("id" to id, "kind" to kind, "name" to name)
        fun native(id: String, name: String, grant: String, outputs: List<Map<String,String>>) =
            mapOf("id" to id, "name" to name, "version" to "1", "digest" to id, "bundled" to true,
                "grant" to grant, "enabled" to (id != AI || enabled), "audio" to false, "outputs" to outputs,
                "inputs" to emptyList<String>(), "requires" to emptyList<String>())
        add(native(AI, "AI 备课", "ASR + 大模型", speech.map { spec(it, if (it == "scene.summary") "summary" else "segment") }))
        add(native(AUDIO, "声音分析", "音轨", audio.map { spec(it, "curve") }))
        val seen = mutableSetOf<String>()
        for (hook in hooks) {
            val builtin = hook.digest == bundled
            val id = if (builtin) LIGHT else if (seen.add(hook.id)) hook.id else hook.digest
            add(mapOf("id" to id, "digest" to hook.digest, "name" to hook.name, "bundled" to builtin,
                "version" to hook.version, "audio" to hook.audio, "enabled" to true, "grant" to hook.grant,
                "requires" to listOfNotNull(AUDIO.takeIf { hook.audio }, AI.takeIf { hook.inputs.isNotEmpty() }),
                "inputs" to hook.inputs.toList(), "outputs" to listOf(spec(hook.trackId, hook.kind, hook.trackName))))
        }
    }

    data class Request(val prepare: Boolean, val plan: VideoPlan, val restart: Boolean)

    fun request(args: Map<*,*>, catalog: List<Map<String,Any>>): Request {
        val restart = if ("restart" in args) requireNotNull(args["restart"] as? Boolean) else true
        val pins = if ("selectedDigests" in args) requireNotNull(args["selectedDigests"] as? Map<*,*>) else null
        val ids = requireNotNull(args["selected"] as? List<*>)
        val (prepare, plan) = plan(ids,catalog,pins)
        require(restart || (!prepare && "asrDir" !in args && "destination" !in args))
        val reuse = if ("reuseAudio" in args) requireNotNull(args["reuseAudio"] as? Boolean) else false
        // Missing dependency consent must never silently schedule the model.
        if (reuse) {
            require(plan.sound && AUDIO !in ids)
            return Request(prepare,plan.copy(sound=false,reuseAudio=true),restart)
        }
        require(!plan.sound || AUDIO in ids)
        return Request(prepare,plan,restart)
    }

    fun plan(ids: List<*>, catalog: List<Map<String,Any>>, pins: Map<*,*>? = null): Pair<Boolean, VideoPlan> {
        require(ids.isNotEmpty() && ids.size <= catalog.size && ids.distinct().size == ids.size)
        val chosen = ids.map { key ->
            require(key is String)
            catalog.single { (it["id"] == key || it["digest"] == key) && it["enabled"] == true }
        }
        require(chosen.distinctBy { it["digest"] }.size == chosen.size)
        if (pins != null) {
            val scripts = chosen.filter { it["bundled"] != true }
            require(scripts.size == pins.size && scripts.all { pins[it.getValue("id")] == it.getValue("digest") }) {
                "分析扩展已变化，请重新选择"
            }
        }
        // Never start an implicit cloud job. The caller must have explicitly granted AI.
        val prepare = chosen.any { it["id"] == AI }
        val sound = chosen.any { it["id"] == AUDIO || it["audio"] == true }
        return prepare to VideoPlan(sound,chosen.map { it["digest"] as String }.toSet() - setOf(AI,AUDIO))
    }

    private fun JSONObject.wire() = keys().asSequence().associateWith { key ->
        val v = get(key)
        if (v is JSONObject) v.keys().asSequence().associateWith { v.get(it) } else v
    }

    fun duration(dir: File): Long = dir.resolve("video.mp4").extract { extractor ->
            (0 until extractor.trackCount).asSequence().map { extractor.getTrackFormat(it) }
                .first { it.getString("mime")?.startsWith("video/") == true }.getLong("durationUs") / 1000
        }.also { require(it in 1..86400000L) }

    /** One owner and one open detail at a time. Playback has its own mutable analysis list.
     * Cache completed files only, never temporary results, JS code or cross-account data. */
    class Reader {
        private data class Stamp(val file: File, val bytes: Long, val modified: Long)
        private fun File.stamp() = Stamp(this,length(),lastModified())
        private var folder: File? = null
        private var revision = -1L
        private var prep: Stamp? = null
        private var transcript: VideoTracks? = null
        private var media: Stamp? = null
        private var length = 0L
        private val loaded = mutableMapOf<Stamp,VideoTrack>()
        private fun select(dir: File, version: Long) {
            if (dir == folder && revision == version) return
            folder = dir
            revision = version
            prep = null
            transcript = null
            media = null
            loaded.clear()
        }
        @Synchronized fun video(dir: File, version: Long): VideoTracks? {
            select(dir,version)
            val file = dir.resolve("prep.json")
            val key = file.takeIf { it.isFile }?.stamp()
            if (key != prep) {
                transcript = if (key == null) null else readVideo(file)
                prep = key
            }
            return transcript
        }
        @Synchronized fun inspect(dir: File, version: Long, aliases: Map<String,String>, preview: Map<*,*>?): Map<String,Any> {
            val video = video(dir,version)
            val duration = video?.duration ?: run {
                val key = dir.resolve("video.mp4").stamp()
                if (key != media) {
                    length = duration(dir)
                    media = key
                }
                length
            }
            val producer = preview?.get("producer")
            if (producer == AI) return render(duration,video,emptyList(),aliases,preview)
            val selected = AudioOutputs.read(dir.resolve("analysis")) { selectTracks(dir,producer,aliases,preview) }
            return render(duration,video,selected,aliases,preview)
        }
        private fun selectTracks(dir: File, producer: Any?, aliases: Map<String,String>, preview: Map<*,*>?): List<VideoTrack> {
            // File names are taken only from the validated media directory. Never resolve a caller's key.
            val files = trackFiles(dir).map { it.stamp() }
            loaded.keys.retainAll(files.toSet())
            var budget = 4L*1024*1024 - loaded.keys.sumOf { it.bytes }
            return files.mapNotNull { key ->
                val name = key.file.nameWithoutExtension
                val extension = if (name in audio) AUDIO else aliases[name] ?: name
                if (preview != null && (producer != extension || (extension == AUDIO && name != preview["trackId"])))
                    return@mapNotNull null
                loaded[key] ?: runCatching { VideoTrack.load(key.file) }.getOrNull()?.also {
                    if (key.bytes <= budget) {
                        loaded[key] = it
                        budget -= key.bytes
                    }
                }
            }
        }
    }

    fun readVideo(file: File): VideoTracks? = runCatching {
        val root = JSONObject(file.readText())
        val duration = root.getLong("duration")
        require(duration in 10000L..86400000L)
        VideoTracks(duration,root.getJSONObject("video"))
    }.getOrNull()

    // The uncached implementation is also used as a reference by device benchmarks.
    fun inspect(dir: File, video: VideoTracks?, aliases: Map<String,String>, preview: Map<*,*>?) =
        render(video?.duration ?: duration(dir),video,load(dir),aliases,preview)

    private fun render(duration: Long, video: VideoTracks?, inputs: List<VideoTrack>, aliases: Map<String,String>, preview: Map<*,*>?): Map<String,Any> {
        require(duration in 1..86400000L)
        val tracks = inputs.map { t ->
            val digest = t.source.getString("digest")
            val producer = aliases[digest] ?: if (digest == AUDIO) AUDIO else digest
            t.copy(source = source(producer,t.source.optString("version","1"),digest))
        }
        if (preview == null) {
            val rows = buildList {
                video?.let { for (id in speech) add(mapOf("id" to id, "name" to titles.getValue(id),
                    "kind" to if (id == "scene.summary") "summary" else "segment", "source" to source(AI).wire(),
                    "count" to it.lines(id).size)) }
                for (t in tracks) add(mapOf("id" to t.id,"name" to t.name,"kind" to t.kind,"source" to t.source.wire(),
                    "count" to if (t.kind == "curve") t.values.size else t.labels.count { (i,label) -> i in t.values.indices && label.isNotBlank() }))
            }
            return mapOf("durationMs" to duration,"tracks" to rows)
        }
        val id = preview["trackId"] as String
        val producer = preview["producer"] as String
        fun integer(key: String): Long {
            val value = preview[key]
            require(value is Int || value is Long)
            return (value as Number).toLong()
        }
        val from = integer("startMs")
        val to = integer("endMs")
        val limit = integer("limit").also { require(it in 1L..64L) }.toInt()
        require(from in 0 until to && to <= duration+1)
        val offset = if ("offset" in preview) integer("offset").also {
            require(it in 0L..Int.MAX_VALUE.toLong())
        }.toInt() else 0
        fun verifyDigest(actual: String) {
            if ("digest" in preview) require(actual.isNotEmpty() && preview["digest"] == actual)
        }
        // Offsets count visible rows, not timestamps. Several audio bins can become visible at EOF.
        fun page(first: Int, stop: Int, row: (Int) -> JSONObject): Map<String,Any> {
            val start = first + minOf(offset,stop-first)
            val end = minOf(start+limit,stop)
            return buildMap {
                put("entries",(start until end).map { row(it).wire() })
                if (end < stop) put("nextOffset",end-first)
            }
        }
        if (producer == AI) {
            require(id in speech)
            verifyDigest(AI)
            requireNotNull(video)
            return page(video.firstLine(id,from),video.firstLine(id,to)) { video.lineRow(id,it) }
        }
        val t = tracks.single { it.id == id && it.source.getString("extension") == producer }
        verifyDigest(t.source.getString("digest"))
        val first = lowerBound(t,duration,from)
        val stop = lowerBound(t,duration,to)
        if (t.kind == "curve") return page(first,stop) { requireNotNull(entry(t,duration,it)) }
        val marked = (first until stop).filter { !t.labels[it].isNullOrBlank() }
        return page(0,marked.size) { requireNotNull(entry(t,duration,marked[it])) }
    }

    private fun trackFiles(dir: File) = dir.resolve("analysis").listFiles().orEmpty()
        .filter { it.extension == "track" }.sortedBy { it.name }
    fun files(dir: File): List<File> {
        val output = dir.resolve("analysis")
        return AudioOutputs.read(output) { output.listFiles().orEmpty().filter { it.isFile } }
    }
    fun load(dir: File) = AudioOutputs.read(dir.resolve("analysis")) {
        trackFiles(dir).mapNotNull { runCatching { VideoTrack.load(it) }.getOrNull() }
    }

    // Zipformer analyzes overlapping two-second windows. A bin's nominal end is
    // insufficient to decide whether its evidence is safe after a backwards seek.
    private fun available(track: VideoTrack, duration: Long, index: Int): Long {
        val end = duration * (index + 1) / track.values.size
        return if (track.id in audio && track.source.optString("extension") == AUDIO)
            minOf(duration, end + 2000) else end
    }

    private fun lowerBound(track: VideoTrack, duration: Long, time: Long): Int {
        var lo = 0
        var hi = track.values.size
        while (lo < hi) {
            val mid = (lo+hi) ushr 1
            if (available(track,duration,mid) < time) lo = mid + 1 else hi = mid
        }
        return lo
    }

    fun recent(track: VideoTrack, duration: Long, now: Long): JSONObject? {
        if (now !in 0..duration) return null
        var index = lowerBound(track,duration,now+1)-1
        while (index >= 0 && available(track,duration,index) > now - 8000) {
            entry(track,duration,index)?.let { return it }
            index--
        }
        return null
    }

    private fun entry(track: VideoTrack, duration: Long, index: Int): JSONObject? {
        val size = track.values.size
        val end = duration * (index + 1) / size
        val row = JSONObject().put("source", track.source).put("track", track.id)
            .put("kind", track.kind).put("startMs", duration * index / size)
            .put("availableAtMs", available(track,duration,index))
        val label = track.labels[index]
        if (track.kind == "curve") return row.put("value", track.values[index].toDouble()).put("label", label)
        if (label.isNullOrBlank()) return null
        if (track.kind != "event") row.put("endMs", end)
        return row.put("text", label.videoPrefix(320))
    }
}
