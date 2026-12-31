package __PACKAGE__

import org.json.JSONObject
import org.json.JSONArray
import java.util.Locale

/** Kotlin's take counts UTF-16 units. Never send half a supplementary character to JS or Rig. */
internal fun String.videoPrefix(units: Int): String {
    if (length <= units) return this
    return substring(0, if (units > 0 && this[units-1].isHighSurrogate()) units-1 else units)
}

internal class VideoTracks private constructor(val duration: Long, val raw: JSONObject, analysisOnly: Boolean) {
    fun clock(now: Long, last: Long = -1, next: Long = 0, requested: Long = -1) =
        HostCore.call("watchClock", JSONObject().put("ms", now).put("last", last).put("next", next)
            .put("requested", requested).put("duration", duration))
    constructor(duration: Long, raw: JSONObject) : this(duration,raw,false)
    companion object {
        fun local(folder: java.io.File): VideoTracks {
            val duration = VideoTimeline.duration(folder)
            val empty = JSONObject().put("duration",duration).put("chunks",JSONArray())
            return VideoTracks(duration,empty,true).withAnalysis(folder).also { require(it.analysis.isNotEmpty()) }
        }
    }
    data class Line(val start: Long,val end: Long,val text: String)
    init { require(raw.getLong("duration")==duration) }
    private fun read(name:String)=buildList<Line> {
        val parts=raw.getJSONArray("chunks")
        for(i in 0 until parts.length()){
            val part=parts.getJSONObject(i)
            val offset=part.getLong("offset")
            val rows=part.getJSONArray(name)
            for(j in 0 until rows.length()){
                val row=rows.getJSONArray(j)
                val line=Line(offset+row.getLong(0),offset+row.getLong(1),row.getString(2).trim())
                require(line.start >= (lastOrNull()?.end ?: 0L) && line.start < line.end &&
                    line.end <= duration && line.text.isNotEmpty())
                add(line)
            }
        }
    }
    val narration=read("narration").also { require(analysisOnly || it.isNotEmpty()) }
    val dialogue=read("dialogue")
    private val summaries = buildList {
        val parts = raw.getJSONArray("chunks")
        for (i in 0 until parts.length()) {
            val part = parts.getJSONObject(i)
            val text = part.optString("summary").trim().videoPrefix(320)
            val end = parts.optJSONObject(i + 1)?.getLong("offset") ?: duration
            if (text.isNotEmpty()) add(Line(part.getLong("offset"), end, text))
        }
    }
    private var analysis = emptyList<VideoTrack>()
    fun withAnalysis(folder: java.io.File) = apply { analysis = VideoTimeline.load(folder) }

    /** A bounded query, sorted by availability, with separate grants per AI track. */
    fun lines(id: String) = when (id) {
        "dialogue" -> dialogue
        "scene.description" -> narration
        "scene.summary" -> summaries
        else -> error("unknown track")
    }

    fun firstLine(id: String, ms: Long): Int {
        val frame = id == "scene.description"
        val found = lines(id).binarySearchBy(ms) { if (frame) it.start else it.end }
        return if (found < 0) -found-1 else found
    }

    fun lineRow(id: String, index: Int, until: Long = duration): JSONObject {
        val line = lines(id)[index]
        return JSONObject().put("source", VideoTimeline.source(VideoTimeline.AI))
            .put("track", id).put("kind", if (id == "scene.summary") "summary" else "segment")
            .put("startMs", line.start).put("endMs", minOf(line.end,until))
            .put("availableAtMs", if (id == "scene.description") line.start else line.end)
            .put("text", line.text.videoPrefix(320))
    }

    fun query(ids: Set<String>, from: Long, until: Long, limit: Int = 16, preview: Boolean = false): JSONArray {
        require(from in 0..until && limit in 1..64 && until <= (if (preview) duration+1 else duration) && ids.all { it in VideoTimeline.speech })
        val result = mutableListOf<JSONObject>()
        for (id in ids) {
            // Hook dialogue and summaries must finish in (from,until]. Frames and previews use [from,until).
            val shift = if (preview || id == "scene.description") 0 else 1
            val first = firstLine(id,from+shift)
            val stop = firstLine(id,until+shift)
            for (i in first until minOf(first+limit,stop))
                result.add(lineRow(id,i,if (preview) duration else until))
        }
        return JSONArray(result.sortedBy { it.getLong("availableAtMs") }.take(limit))
    }

    // Sorted, non-overlapping rows. Seek directly into long videos without a full scan.
    private fun window(rows: List<Line>, now: Long, completed: Boolean = false): JSONArray {
        val found = rows.binarySearchBy(now) { it.start }
        val last = if (found >= 0) found else -found - 2
        return JSONArray().apply {
            for (i in maxOf(0, last - 7)..last) {
                val line = rows[i]
                if ((!completed || line.end <= now) && line.end > now - 8000) put(JSONArray().put(line.start).put(minOf(line.end,now)).put(line.text.videoPrefix(320)))
            }
        }
    }
    fun evidence(now: Long): JSONObject {
        val at = now.coerceIn(0, duration)
        val rows = query(setOf("scene.summary"), maxOf(0, at - 8000), at)
        for (track in analysis) {
            if (rows.length() >= 12) break
            VideoTimeline.recent(track, duration, at)?.let { rows.put(it) }
        }
        return JSONObject().put("analysis", rows)
            .put("dialogue", window(dialogue, at, true)).put("narration", window(narration, at))
    }

    private fun stamp(ms:Long)=String.format(Locale.ROOT,"%02d:%02d:%02d,%03d",ms/3600000,ms/60000%60,ms/1000%60,ms%1000)
    fun srt(rows:List<Line>)=buildString {
        rows.forEachIndexed { i,line ->
            append("${i+1}\n${stamp(line.start)} --> ${stamp(line.end)}\n${line.text}\n\n")
        }
    }
}
