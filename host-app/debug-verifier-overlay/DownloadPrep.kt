package __PACKAGE__

import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

/** One foreground job per settings engine. The media id has already been scoped by VideoLibrary. */
internal class DownloadPrep(private val activity: HostFlutterActivity, private val checkOwner: () -> Unit) {
    private class Task(val id: String, val call: HostChatCall = HostChatCall()) {
        @Volatile var stage = "检查视频"
    }
    @Volatile private var task: Task? = null
    private val failures = java.util.concurrent.ConcurrentHashMap<String, String>()
    private fun folder(id: String) = VideoLibrary.dir(activity, id)
    private fun output(id: String) = folder(id).resolve("prep.json")
    fun running(id: String) = task?.id == id
    @Synchronized fun cancel() { task?.call?.cancel() }
    fun forget(id: String) {
        check(!running(id))
        val file = output(id)
        check(!file.exists() || file.delete())
        failures.remove(id)
    }

    fun read(id: String): WatchPlan? = runCatching {
        val raw = output(id).readText()
        WatchPlan(JSONObject(raw).getLong("duration")).apply { restore(raw) }.also { check(it.video != null) }
    }.getOrNull()

    // A list poll should never reparse every video's transcript and both SRTs.
    private data class Summary(val modified: Long, val bytes: Long, val values: Map<String, Any?>)
    private val summaries = mutableMapOf<String, Summary>()
    private fun summary(id: String): Map<String, Any?> {
        val file = output(id)
        if (!file.isFile) {
            summaries.remove(id)
            return emptyMap()
        }
        val modified = file.lastModified()
        val size = file.length()
        summaries[id]?.takeIf { it.modified == modified && it.bytes == size }?.let { return it.values }
        val track = read(id)?.video ?: return mapOf("error" to "备课文件无法读取，请重新生成")
        val usage = track.raw.optJSONArray("usage")
        val tokens = usage?.let { array ->
            (0 until array.length()).map { array.getJSONObject(it).optInt("tokens", -1) }
                .takeIf { it.isNotEmpty() && it.all { value -> value >= 0 } }?.sum()
        }
        val values = mapOf("ready" to true, "lines" to track.narration.size, "dialogue" to track.dialogue.size,
            "tokens" to tokens, "seconds" to track.raw.optLong("elapsedMs") / 1000,
            "preview" to track.narration.take(3).map { mapOf("ms" to it.start, "text" to it.text) })
        summaries[id] = Summary(modified, size, values)
        return values
    }

    fun state(id: String): Map<String, Any?> {
        val current = task
        return mapOf("stage" to current?.takeIf { it.id == id }?.stage,
            "occupied" to (current != null), "error" to failures[id]) + summary(id)
    }

    @Synchronized fun start(id: String, endpoint: HostCustomModel.Endpoint, meta: JSONObject?, owner: String) {
        checkOwner()
        check(task == null && VideoPrepAgent.available)
        val work = Task(id)
        task = work
        failures.remove(id)
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val started = android.os.SystemClock.elapsedRealtime()
            val call = work.call
            var failure = "请检查视频是否完整，支持 10 秒到 24 小时的视频"
            try {
                val dir = folder(id)
                val video = dir.resolve("video.mp4")
                val stamp = dir.resolve("media.sha256")
                val fingerprint = stamp.readText()
                val duration = verifyVideo(video, 0)
                val source = if (meta?.optBoolean("storedTracks") == true) runCatching {
                    JSONObject(dir.resolve("prep-source.json").readText())
                }.getOrDefault(meta) else meta
                val plan = WatchPlan(duration)
                work.stage = "检查语音模型"
                failure = "模型下载或校验失败，请检查 Hugging Face 连接和可用空间"
                val models = VideoPrepAgent.models(activity, call) { work.stage = it }
                failure = "生成失败，请检查网络及模型是否支持图片和工具调用"
                val agent = VideoPrepAgent(activity, call, { work.stage = it }) { body ->
                    checkOwner()
                    check(!call.isCancelled)
                    VideoPrepAgent.request(endpoint, call, body)
                }
                plan.applyVideo(VideoTracks(duration, agent.prepare(video, models, duration.toInt(),
                    "像一起看视频的朋友，简短解说画面中的关键变化，不复述台词。", source, RigSearch(activity, owner))))
                work.stage = "保存解说与字幕"
                failure = "保存失败，请检查视频和存储空间"
                plan.video?.raw?.put("elapsedMs", android.os.SystemClock.elapsedRealtime() - started)
                val raw = plan.save()
                synchronized(this@DownloadPrep) {
                    checkOwner()
                    check(!call.isCancelled && video.isFile && stamp.readText() == fingerprint)
                    output(id).publish(raw)
                }
            } catch (e: Exception) {
                failures[id] = when {
                    call.isCancelled -> "备课已停止"
                    e is VideoFailure -> e.reason
                    else -> failure
                }
            } finally {
                task = null
            }
        }
    }
}
