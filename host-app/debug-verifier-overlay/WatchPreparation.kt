package __PACKAGE__

import android.content.Context
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Sparse samples in media time. Keep successful slots when a CDN seek fails. */
internal class WatchPlan(val duration:Long) {
    var video:VideoTracks?=null
        private set
    fun applyVideo(value:VideoTracks?) {
        lines.clear()
        video=value
        value?.narration?.forEach { lines[it.start]=it.text }
    }
    val times: List<Long>
    val lines = sortedMapOf<Long,String>()
    init {
        require(duration in 10_000L..86_400_000L)
        val count=(duration/60_000).toInt().coerceIn(1,30)
        times=List(count) { (2*it+1)*duration/(2*count) }
    }
    fun save()=video?.let { JSONObject().put("duration",duration).put("video",it.raw)
        .put("dialogueSrt",it.srt(it.dialogue)).put("narrationSrt",it.srt(it.narration)).toString() } ?: JSONObject().put("duration",duration).put("lines",JSONArray().apply {
        lines.forEach { (at,text) -> put(JSONArray().put(at).put(text)) }
    }).toString()
    fun restore(raw:String?) {
        if(raw==null) return
        runCatching {
            val saved=JSONObject(raw)
            if(kotlin.math.abs(saved.getLong("duration")-duration)>1000) return
            saved.optJSONObject("video")?.let { applyVideo(VideoTracks(saved.getLong("duration"),it));return }
            val entries=saved.getJSONArray("lines")
            for(i in 0 until minOf(entries.length(),times.size)) {
                val row=entries.getJSONArray(i)
                val at=times.firstOrNull { kotlin.math.abs(it-row.getLong(0))<=1000 } ?: continue
                val text=row.getString(1).trim().take(80)
                if(text.isNotEmpty()) lines[at]=text
            }
        }
    }
    fun track()=if(lines.isEmpty()) null else WatchCueTrack(lines.map { WatchCue(it.key,it.value) })
}

/** An online player can consume saved evidence. Only download details may
 * generate it. Legacy sparse plans are read under their original role key. */
internal class WatchPreparation(
    private val owner: HostMiniappActivity, private val account: String, app: String,
    private val allowed: () -> Boolean, private val role: () -> WatchParticipant,
    private val update: (WatchCueTrack?) -> Unit, private val status: (String) -> Unit
) {
    private val legacy = "watch-plan-" + HostMediaFiles.digest("$account:$app")
    private var episode = ""
    private var plan: WatchPlan? = null
    private var loading: Job? = null
    val running get() = loading?.isActive == true

    fun stop() {
        loading?.cancel()
        loading = null
    }

    fun media(id: String) {
        stop()
        episode = id
        plan = null
        update(null)
        status("备课")
    }

    private fun downloaded(id: String, episodeKey: String?, duration: Long): WatchPlan? {
        fun load(key: String): WatchPlan? {
            val folder = VideoLibrary.dir(owner,key)
            val file = folder.resolve("prep.json")
            if (!file.isFile) return null
            val video = VideoTimeline.readVideo(file) ?: return null
            if (kotlin.math.abs(video.duration - duration) > 1000) return null
            return WatchPlan(duration).apply { applyVideo(video.withAnalysis(folder)) }
        }
        if (VideoLibrary.lookup(owner,account,id) != null) load(id)?.let { return it }
        // The same episode can use a new signed URL after a quality change.
        if (episodeKey == null) return null
        for (item in VideoLibrary.list(owner,account)) {
            if (item.optString("episodeKey") != episodeKey) continue
            val key = item.optString("id")
            if (key != id && VideoLibrary.lookup(owner,account,key) != null) load(key)?.let { return it }
        }
        return null
    }

    fun bind(view: HostVideoView) {
        if (episode.isBlank() || plan != null || running || !allowed()) return
        val duration = view.getDuration()
        if (duration !in 10_000L..86_400_000L) return
        val keys = view.preparationKeys() ?: return
        val who = role().id
        val source = episode
        loading = owner.lifecycleScope.launch {
            val data = withContext(Dispatchers.IO) {
                runCatching { downloaded(keys.first,keys.second,duration) }.getOrNull()
                    ?: WatchPlan(duration).apply {
                        val key = HostMediaFiles.digest("$who:$source")
                        restore(owner.getSharedPreferences(legacy,Context.MODE_PRIVATE).getString(key,null))
                    }
            }
            if (!allowed() || episode != source || role().id != who || view.preparationKeys() != keys) return@launch
            plan = data
            update(data.track())
            status(if (data.lines.isEmpty()) "备课" else "已备课 · ${data.lines.size}")
        }
    }

    fun evidence(now: Long): JSONObject? {
        if (!allowed()) return null
        val data = plan ?: return null
        data.video?.let { return it.evidence(now) }
        val rows = JSONArray()
        for ((at, text) in data.lines) {
            if (at in (now - 8000)..now) rows.put(JSONArray().put(at).put(at + 1).put(text))
        }
        return JSONObject().put("narration", rows)
    }
}
