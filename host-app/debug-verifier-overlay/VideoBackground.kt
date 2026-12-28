package __PACKAGE__

import org.json.JSONArray
import org.json.JSONObject

/** Store only the display fields of the confirmed episode. Keep page capabilities out of jobs. */
internal object VideoBackground {
    fun displayText(raw: Any?, limit: Int): String? {
        val text = raw as? String ?: return null
        if (text.isBlank() || "://" in text || text.contains("access_token=", ignoreCase=true) ||
            text.trimStart().startsWith("//") || '\u0000' in text) return null
        return text.take(limit)
    }

    private fun videoInfo(video: JSONObject?) = JSONObject().also { info ->
        for (key in listOf("title", "author", "description", "part")) {
            displayText(video?.opt(key),220)?.let { info.put(key,it) }
        }
    }

    private fun comments(rows: JSONArray) = JSONArray().also { out ->
        for (i in 0 until minOf(rows.length(),8)) {
            val text = displayText(rows.optJSONObject(i)?.opt("text"),100) ?: continue
            out.put(JSONObject().put("text",text))
        }
    }

    fun cue(row: JSONObject, limit: Int, subtitles: Boolean): JSONObject? {
        val from = (row.opt("from") as? Number)?.toDouble() ?: return null
        if (!from.isFinite() || from < 0 || from >= 86400) return null
        val text = displayText(row.opt("text"),limit) ?: return null
        val item = JSONObject().put("from",from).put("text",text)
        val end = (row.opt("to") as? Number)?.toDouble()
        if (subtitles && end != null && end > from && end <= 86400) item.put("to",end)
        return item
    }

    // Rig has an eight-row budget per track per turn. Spread it across the actual chunk.
    fun chunk(meta: JSONObject?, start: Int, end: Int): JSONObject? {
        if (meta == null) return null
        // Older cached jobs predate the display filter. Re-project before model access.
        val result = JSONObject().put("video",videoInfo(meta.optJSONObject("video")))
        if (start==0) meta.optJSONArray("comments")?.let { result.put("comments",comments(it)) }
        for (key in listOf("danmaku","subtitles")) {
            val rows = meta.optJSONArray(key) ?: continue
            val matches = ArrayList<JSONObject>()
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val ms = Math.round(row.optDouble("from",-1.0)*1000)
                if (ms>=start && ms<end) cue(row,320,key=="subtitles")?.let(matches::add)
            }
            val selected = JSONArray()
            for (i in 0 until minOf(8,matches.size))
                selected.put(matches[if (matches.size<=8) i else i*(matches.size-1)/7])
            result.put(key,selected)
        }
        return result
    }

    fun snapshot(data: JSONObject, episode: String): JSONObject? {
        if (episode.isBlank() || data.optJSONObject("status")?.optString("video") != "ready") return null
        val video = data.optJSONObject("video") ?: return null
        if (video.optString("episode") != episode) return null
        val result = JSONObject().put("video",videoInfo(video))
        data.optJSONArray("comments")?.let { result.put("comments",comments(it)) }
        for (key in listOf("danmaku", "subtitles")) {
            val rows = data.optJSONArray(key) ?: continue
            val out = JSONArray()
            for (i in 0 until minOf(rows.length(),8)) {
                val row = rows.optJSONObject(i) ?: continue
                cue(row,100,key=="subtitles")?.let { out.put(it) }
            }
            result.put(key,out)
        }
        return result
    }
}
