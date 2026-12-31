package __PACKAGE__

import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

internal class VideoTarget(val destination: String, val request: (HostChatCall, JSONObject) -> JSONObject)

// Flutter uses code_cache as Directory.systemTemp on current Android engines.
internal fun validVideoMailbox(dir: java.io.File, vararg roots: java.io.File): Boolean {
    val canonical = dir.canonicalFile
    return dir.isDirectory && dir.name == canonical.name &&
        dir.name.matches(Regex("phub-asr-[a-zA-Z0-9_-]{6,64}")) &&
        roots.any { canonical.parentFile == it.canonicalFile }
}

/** One foreground job per settings engine. The media id has already been scoped by VideoLibrary. */
internal class DownloadPrep(private val activity: HostFlutterActivity, private val checkOwner: () -> Unit) {
    internal class Task(val id: String, private val owner: String, val legacy: Boolean, val job: String) {
        val call = HostChatCall()
        @Volatile var stage = "检查视频"

        // On Android both local plugins and preparation publish prep.stage.
        fun progress(account: String, request: Map<*,*>): Map<String,String>? {
            if (request.size != 3 || account != owner || request["id"] != id || request["jobId"] != job ||
                request["preparing"] != true || call.isCancelled) return null
            val label = stage
            if (label.length !in 1..256) return null
            return mapOf("id" to id,"jobId" to job,"stage" to label)
        }
    }
    @Volatile private var task: Task? = null
    private val failures = java.util.concurrent.ConcurrentHashMap<String, String>()
    private fun folder(id: String) = VideoLibrary.dir(activity, id)
    private fun output(id: String) = folder(id).resolve("prep.json")
    fun running(id: String) = task?.id == id
    val busy get() = task != null

    fun progress(owner: String, request: Map<*,*>): Map<String,String>? {
        val current = task ?: return null
        val result = current.progress(owner,request)
        return result.takeIf { current === task }
    }
    fun job(id: String) = task?.takeIf { it.id == id }?.job
    @Synchronized fun cancel() { task?.call?.cancel() }
    @Synchronized fun cancelJob(id: String, action: String, job: Any?) {
        val work = task ?: throw BusinessFailure("stale_job")
        val decision = HostCore.call("videoJob", JSONObject().put("action", action)
            .put("active", !work.call.isCancelled).put("stage", "prepare").put("unified", !work.legacy)
            .put("id", id).put("current", work.id).put("job", work.job).put("jobId", job))
        if (!decision.getBoolean("allow")) throw BusinessFailure("stale_job")
        work.call.cancel()
    }
    fun forget(id: String) {
        check(!running(id))
        val file = output(id)
        check(!file.exists() || file.delete())
        failures.remove(id)
        summaries.remove(id)
        VideoLibrary.revision.incrementAndGet()
    }

    private val reader = VideoTimeline.Reader()
    fun inspect(id: String, aliases: Map<String,String>, preview: Map<*,*>?) =
        reader.inspect(folder(id),VideoLibrary.revision.get(),aliases,preview)

    // A list poll should never reparse every video's transcript and both SRTs.
    private data class Summary(val modified: Long, val bytes: Long, val values: Map<String, Any?>)
    private val summaries = java.util.concurrent.ConcurrentHashMap<String, Summary>()
    private fun summary(id: String): Map<String, Any?> {
        val file = output(id)
        if (!file.isFile) {
            summaries.remove(id)
            return emptyMap()
        }
        val modified = file.lastModified()
        val size = file.length()
        summaries[id]?.takeIf { it.modified == modified && it.bytes == size }?.let { return it.values }
        val track = VideoTimeline.readVideo(file) ?: return mapOf("error" to "备课文件无法读取，请重新生成")
        val usage = track.raw.optJSONArray("usage")
        val tokens = usage?.let { array ->
            (0 until array.length()).map { array.getJSONObject(it).optInt("tokens", -1) }
                .takeIf { it.isNotEmpty() && it.all { value -> value >= 0 } }?.sum()
        }
        val values = mapOf("ready" to true, "lines" to track.narration.size, "dialogue" to track.dialogue.size,
            "tokens" to tokens, "seconds" to track.raw.optLong("elapsedMs") / 1000)
        summaries[id] = Summary(modified, size, values)
        return values
    }

    fun state(id: String): Map<String, Any?> {
        val current = task
        return mapOf("stage" to current?.takeIf { it.id == id }?.stage,
            "occupied" to (current != null), "error" to failures[id]) + summary(id)
    }

    @Synchronized fun start(id: String, target: VideoTarget?, meta: JSONObject?, owner: String,
                            models: java.io.File?, selected: VideoPlan, restart: Boolean, legacy: Boolean): String {
        checkOwner()
        check(target == null || VideoPrepAgent.available)
        if (target != null) {
            val mailbox = requireNotNull(models)
            require(validVideoMailbox(mailbox,activity.cacheDir,activity.codeCacheDir))
        }
        val extensions = selected.resolve(VideoLibrary.available(activity,owner))
        if (extensions.reuseAudio) require(AudioOutputs.reusable(folder(id))) { "声音分析结果已失效" }
        val start = HostCore.call("videoBegin", JSONObject().put("id", id).put("busy", task != null)
            .put("prepare", target != null).put("mailbox", models != null).put("resume", !restart)
            .put("analyze", extensions.sound || extensions.plugins.isNotEmpty()))
        if (start.getBoolean("busy")) throw BusinessFailure("busy")
        if (start.getBoolean("resume")) require(AnalysisResume.read(folder(id))?.matches(extensions) == true)
        val work = Task(id,owner,legacy,start.getString("jobId"))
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
                checkOwner()
                check(!call.isCancelled)
                val duration = verifyVideo(video, 0)
                // A combined plan must detect a corrupt local dependency before any AI request.
                if (target != null && extensions.reuseAudio) AudioOutputs.inputs(dir,duration)
                if (target != null) {
                    val source = if (meta?.optBoolean("storedTracks") == true) runCatching {
                        JSONObject(dir.resolve("prep-source.json").readText())
                    }.getOrDefault(meta) else meta
                    val plan = WatchPlan(duration)
                    work.stage = "检查语音模型"
                    val asr = requireNotNull(models)
                    failure = "生成失败，请检查网络及模型是否支持图片和工具调用"
                    val agent = VideoPrepAgent(activity, call, { work.stage = it }) { body ->
                        checkOwner()
                        check(!call.isCancelled)
                        target.request(call, body)
                    }
                    plan.applyVideo(VideoTracks(duration, agent.prepare(video, asr, duration.toInt(),
                        "像一起看视频的朋友，简短解说画面中的关键变化，不复述台词。", source, RigSearch(activity, owner))))
                    work.stage = "保存解说与字幕"
                    failure = "保存失败，请检查视频和存储空间"
                    plan.video?.raw?.put("elapsedMs", android.os.SystemClock.elapsedRealtime() - started)
                    val raw = plan.save()
                    synchronized(this@DownloadPrep) {
                        checkOwner()
                        check(!call.isCancelled && video.isFile && stamp.readText() == fingerprint)
                        HostCore.output(output(id),"write",raw) { !call.isCancelled && video.isFile && stamp.readText() == fingerprint }
                        summaries.remove(id)
                        VideoLibrary.revision.incrementAndGet()
                    }
                }
                if (extensions.sound || extensions.plugins.isNotEmpty()) {
                    checkOwner()
                    check(!call.isCancelled && stamp.readText() == fingerprint)
                    failure = if (target == null) "分析失败，请检查视频和扩展" else "备课已保存，其他分析未完成"
                    val outcome = VideoLibrary.analyze(activity,dir,owner,extensions,duration,restart,call) { step,percent ->
                        checkOwner()
                        if (call.isCancelled) throw InterruptedException()
                        work.stage = "$step · $percent%"
                    }
                    if (outcome.startsWith("部分失败")) failures[id] = outcome
                }
            } catch (e: Exception) {
                failures[id] = when {
                    call.isCancelled -> "分析已停止"
                    e is VideoFailure -> e.reason
                    else -> failure
                }
            } finally {
                synchronized(this@DownloadPrep) { if (task === work) task = null }
                VideoLibrary.revision.incrementAndGet()
            }
        }
        return work.job
    }
}
