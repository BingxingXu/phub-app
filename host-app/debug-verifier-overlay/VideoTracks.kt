package __PACKAGE__

import org.json.JSONObject
import org.json.JSONArray
import java.util.Locale

internal class VideoTracks(val duration: Long, val raw: JSONObject) {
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
    val narration=read("narration").also { require(it.isNotEmpty()) }
    val dialogue=read("dialogue")
    // Sorted, non-overlapping rows. Seek directly into long videos without a full scan.
    private fun window(rows: List<Line>, now: Long): JSONArray {
        val found = rows.binarySearchBy(now) { it.start }
        val last = if (found >= 0) found else -found - 2
        return JSONArray().apply {
            for (i in maxOf(0, last - 7)..last) {
                val line = rows[i]
                if (line.end > now - 8000) put(JSONArray().put(line.start).put(line.end).put(line.text.take(320)))
            }
        }
    }
    fun evidence(now: Long): JSONObject = JSONObject()
        .put("dialogue", window(dialogue, now)).put("narration", window(narration, now))

    private fun stamp(ms:Long)=String.format(Locale.ROOT,"%02d:%02d:%02d,%03d",ms/3600000,ms/60000%60,ms/1000%60,ms%1000)
    fun srt(rows:List<Line>)=buildString {
        rows.forEachIndexed { i,line ->
            append("${i+1}\n${stamp(line.start)} --> ${stamp(line.end)}\n${line.text}\n\n")
        }
    }
}
