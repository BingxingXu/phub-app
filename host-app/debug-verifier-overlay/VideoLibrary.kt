package __PACKAGE__

import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong

internal data class VideoPlan(
    val sound: Boolean = true, val plugins: Set<String> = emptySet(), val reuseAudio: Boolean = false
) {
    init { require(!reuseAudio || (!sound && plugins.isNotEmpty())) }
    fun write(task: JSONObject) {
        task.put("sound",sound).put("plugins",JSONArray(plugins.toList()))
        if (reuseAudio) task.put("reuseAudio",true) else task.remove("reuseAudio")
    }

    fun dependencies(hooks: List<VideoHook>): JSONObject {
        val selected = hooks.filter { it.digest in plugins }
        require(selected.size == plugins.size) { "分析扩展不可用" }
        return HostCore.call("videoDependencies", JSONObject().put("audio", selected.any { it.audio })
            .put("notes", selected.any { it.inputs.isNotEmpty() }).put("prepare", false)
            .put("sound", sound).put("reuse", reuseAudio))
    }

    fun resolve(hooks: List<VideoHook>) = copy(sound = dependencies(hooks).getBoolean("sound"))

    companion object {
        fun read(task: JSONObject): VideoPlan {
            val ids = task.optJSONArray("plugins") ?: JSONArray()
            val reuse = if (task.has("reuseAudio")) requireNotNull(task.get("reuseAudio") as? Boolean) else false
            return VideoPlan(task.optBoolean("sound",true), (0 until ids.length()).map { ids.getString(it) }.toSet(),reuse)
        }
    }
}

/** Only unfinished local work is resumable. No AI permission, model settings, or
 * media coordinates survive the foreground job. A different script is a new job. */
internal data class AnalysisResume(val stamp: String, val plan: VideoPlan, val audioReady: Boolean = false) {
    fun matches(selected: VideoPlan) = !HostCore.call("videoRestore",JSONObject()
        .put("saved",JSONObject(snapshot())).put("requested",JSONObject().also(selected::write))).isNull("plan")
    fun snapshot() = buildMap<String,Any> {
        put("sound",plan.sound)
        put("plugins",plan.plugins.sorted())
        if (plan.reuseAudio) put("reuseAudio",true)
    }
    fun encode() = JSONObject().put("stamp",stamp).put("audioReady",audioReady).also(plan::write).toString()

    fun completed(id: String, hooks: List<VideoHook>): AnalysisResume? {
        val next = HostCore.call("videoAdvance",JSONObject().put("saved",JSONObject(snapshot()))
            .put("ready",audioReady).put("id",id)
            .put("audio",JSONArray(hooks.filter { it.audio }.map { it.digest })))
        val remaining = next.optJSONObject("plan") ?: return null
        return AnalysisResume(stamp,VideoPlan.read(remaining),next.getBoolean("ready"))
    }

    companion object {
        private val hex = Regex("[0-9a-f]{64}")
        private fun journal(dir: File) = dir.resolve("analysis/pending-v2.json")
        fun fingerprint(dir: File) = dir.resolve("media.sha256")
            .takeIf { it.isFile && it.length() == 64L }?.readText()?.takeIf { it.matches(hex) }
        fun parse(raw: String, stamp: String): AnalysisResume? = runCatching {
            val saved = HostCore.call("videoJournal",JSONObject()
                .put("saved",JSONObject(raw)).put("stamp",stamp)).optJSONObject("journal") ?: return null
            AnalysisResume(stamp,VideoPlan.read(saved),saved.getBoolean("audioReady"))
        }.getOrNull()
        fun read(dir: File): AnalysisResume? = runCatching {
            val file = journal(dir)
            if (!file.isFile || file.length() !in 1L..4096L) return null
            parse(file.readText(),fingerprint(dir) ?: return null)
        }.getOrNull()
        fun store(dir: File, pending: AnalysisResume?) {
            val file = journal(dir)
            HostCore.output(file,if (pending == null) "clear" else "write",pending?.encode())
        }
    }
}

internal object VideoLibrary {
    val revision = AtomicLong()
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val running = mutableSetOf<String>()
    private fun prefs(c: Context) = c.getSharedPreferences("video-library-v1",0)
    fun dir(c: Context, id: String) = File(c.noBackupFilesDir,"video-library/$id")
    private fun plugins(c: Context, owner: String) = File(c.noBackupFilesDir,"video-plugins/"+HostMediaFiles.digest(owner))
    @Synchronized fun install(c: Context, owner: String, code: String): VideoHook {
        val hook = VideoHook(code)
        val previous = installed(c,owner)
        require(previous.size < 32 || previous.any { it.digest == hook.digest })
        require(previous.none { it.id == hook.id && it.digest != hook.digest }) { "请先卸载旧版扩展" }
        plugins(c,owner).resolve(hook.digest+".js").publish(code)
        descriptors = null
        return hook
    }
    fun installed(c: Context, owner: String): List<VideoHook> {
        if (Build.VERSION.SDK_INT < 29) return emptyList()
        return plugins(c,owner).listFiles().orEmpty().filter { it.extension == "js" }.mapNotNull {
            runCatching { VideoHook(it.readText()).also { hook -> check(hook.digest == it.nameWithoutExtension) } }.getOrNull()
        }
    }
    private var bundledBrightness: VideoHook? = null
    @Synchronized fun brightness(c: Context): VideoHook? {
        if (Build.VERSION.SDK_INT < 27) return null
        return bundledBrightness ?: VideoHook(c.assets.open("video-hooks/brightness.js").bufferedReader().use { it.readText() })
            .also { bundledBrightness = it }
    }

    fun available(c: Context, owner: String) =
        (listOfNotNull(brightness(c)) + installed(c,owner)).distinctBy { it.digest }

    // Polling only needs descriptors. The execution path re-reads and verifies every script.
    private data class Catalog(val owner: String, val enabled: Boolean, val files: List<Triple<String,Long,Long>>,
                               val rows: List<Map<String,Any>>)
    private var descriptors: Catalog? = null
    @Synchronized fun catalog(c: Context, owner: String, enabled: Boolean): List<Map<String,Any>> {
        val files = plugins(c,owner).listFiles().orEmpty().filter { it.extension == "js" }
            .sortedBy { it.name }.map { Triple(it.name,it.length(),it.lastModified()) }
        descriptors?.takeIf { it.owner == owner && it.enabled == enabled && it.files == files }?.let { return it.rows }
        val rows = VideoTimeline.catalog(available(c,owner),brightness(c)?.digest,enabled)
        descriptors = Catalog(owner,enabled,files,rows)
        return rows
    }

    @Synchronized fun uninstall(c: Context, owner: String, hook: VideoHook): Boolean {
        val file=plugins(c,owner).resolve(hook.digest+".js")
        descriptors = null
        return !file.exists() || file.delete()
    }
    fun readTracks(c: Context, id: String, receive: (List<VideoTrack>) -> Unit) {
        io.execute {
            val tracks = tracks(dir(c,id))
            main.post { receive(tracks) }
        }
    }
    fun tracks(dir: File) = VideoTimeline.load(dir).filter { it.kind == "curve" }

    fun offer(c: Activity, session: HostCapabilitySession, src: String, title: String,
              source: HostMediaSource? = null, episodeKey: String? = null): HostSheet? {
        val request = runCatching {
            val task = session.videoRequest(src,title).put("episodeKey", episodeKey)
            if (source != null) {
                require(source.src == src && source.sessionId == null)
                session.checkMediaSource(source)
                task.put("mp4Headers", JSONObject(source.headers))
            }
            task
        }.getOrElse {
            Toast.makeText(c,"当前视频无法下载",Toast.LENGTH_SHORT).show()
            return null
        }
        if (dir(c,request.getString("id")).resolve("video.mp4").isFile) {
            Toast.makeText(c,"视频已下载，请到「我的 → 下载与分析」管理",Toast.LENGTH_LONG).show()
            return null
        }
        val sheet = HostSheet(c,HostTheme(c),tr(R.string.video_downloads),
            "下载后可在「我的 → 下载与分析」选择分析扩展。")
        val quality = if (android.net.Uri.parse(src).path?.endsWith(".mp4",true) == true) null
            else sheet.choice("清晰度",listOf("优先 720p","优先 480p","最高画质"))
        var rememberOrigin = false
        session.downloadOrigin(src)?.let { origin ->
            sheet.toggle("记住服务授权并允许后台下载",
                "$origin\n仅限当前账号和小程序，可在权限中清除。" +
                    if (origin.startsWith("http:")) " HTTP 未加密，请仅在可信网络中使用。" else "", false) {
                rememberOrigin = it
            }
        }
        var unmetered = true
        sheet.toggle("仅在不限流量网络下载","使用 Wi-Fi 等非计费网络",unmetered) { unmetered = it }
        val watch = session.watch?.takeIf { it.registered }
        if (watch != null) sheet.note("下载时一并保存简介、热门评论和可用的整集弹幕、字幕，供备课使用。")
        sheet.action(tr(R.string.host_cancel)) { sheet.dismiss() }
        sheet.action("加入队列",primary = true) {
            if (!session.authorizeDownload(src,rememberOrigin)) {
                Toast.makeText(c,"后台下载需要记住服务授权，请勾选或重新授权",Toast.LENGTH_LONG).show()
                return@action
            }
            sheet.dismiss()
            VideoPlan(false).write(request)
            request.put("wifi",unmetered).put("charge",false)
                .put("height",listOf(720,480,Int.MAX_VALUE)[quality?.invoke() ?: 0])

            fun submit() {
                val accepted = enqueue(c.applicationContext,request)
                Toast.makeText(c,if (accepted) "已加入「我的 → 下载与分析」" else "任务已存在或系统未接受任务",Toast.LENGTH_LONG).show()
            }
            if (watch != null && c is HostMiniappActivity) c.lifecycleScope.launch {
                Toast.makeText(c,"正在读取视频资料、弹幕和字幕",Toast.LENGTH_SHORT).show()
                val info = watch.videoInfo()
                if (info != null) request.put("prepMeta", info)
                if (!c.isFinishing && session.authorizeDownload(src, false)) {
                    val accepted = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        enqueue(c.applicationContext,request)
                    }
                    Toast.makeText(c,if(accepted) "已加入「我的 → 下载与分析」" else "任务已存在或系统未接受任务",Toast.LENGTH_LONG).show()
                }
            } else submit()
        }
        return sheet
    }

    fun list(c: Context, owner: String) = prefs(c).all.values.filterIsInstance<String>()
        .mapNotNull { runCatching { JSONObject(it) }.getOrNull() }.filter { it.optString("owner") == owner }
        .sortedByDescending { it.optLong("created") }
    // The preferences key is the download ID. A detail read should not decode
    // every other transfer, its signed URL, headers and preparation metadata.
    private val downloadId = Regex("[a-f0-9]{64}")
    fun lookup(c: Context, owner: String, id: String): JSONObject? {
        if (!downloadId.matches(id)) return null
        return runCatching { read(c,id) }.getOrNull()?.takeIf {
            it.opt("id") == id && it.opt("owner") == owner
        }
    }
    private fun read(c: Context, id: String) = prefs(c).getString(id,null)?.let(::JSONObject)
    private fun save(c: Context, task: JSONObject) {
        prefs(c).edit().putString(task.getString("id"),task.toString()).apply()
    }
    @Synchronized fun enqueue(c: Context, task: JSONObject): Boolean {
        val id = task.getString("id")
        val old = read(c,id)
        if (id in running || old?.optBoolean("active") == true) return false
        val job = old?.getInt("job") ?: (prefs(c).getInt("counter",350000)+1).also {
            prefs(c).edit().putInt("counter",it).apply()
        }
        val meta = task.optJSONObject("prepMeta")
        if (meta?.has("trackStatus") == true) {
            val folder = dir(c,id)
            val target = folder.resolve("prep-source.json")
            val stored = runCatching {
                folder.mkdirs()
                val tmp = folder.resolve("prep-source.tmp")
                tmp.writeText(meta.toString())
                check(tmp.renameTo(target))
            }.isSuccess
            task.put("prepMeta",JSONObject().put("video",meta.optJSONObject("video"))
                .put("comments",meta.optJSONArray("comments")).put("storedTracks",stored))
        }
        if (old != null && !task.has("prepMeta")) task.put("prepMeta", old.optJSONObject("prepMeta"))
        if (old != null && (old.optBoolean("replaceAnalysis") || VideoPlan.read(old) != VideoPlan.read(task))) task.put("replaceAnalysis",true)
        task.put("job",job).put("created",System.currentTimeMillis())
        return schedule(c,task)
    }
    private fun schedule(c: Context, task: JSONObject): Boolean {
        val id = task.getString("id")
        val local = dir(c,id).resolve("video.mp4").isFile
        val args = PersistableBundle().apply { putString("id",id); putBoolean("local",local) }
        val job = JobInfo.Builder(task.getInt("job"), ComponentName(c,VideoJobService::class.java))
            .setPersisted(true).setExtras(args).setRequiresStorageNotLowCompat()
        if (local) job.setRequiresCharging(task.optBoolean("charge"))
        else job.setRequiredNetworkType(if (task.optBoolean("wifi")) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY)
        task.put("active",true).put("percent",-1).put("state",when {
            local && task.optBoolean("charge") -> "等待分析 · 需充电"
            local -> "等待分析"
            task.optBoolean("wifi") -> "等待下载 · 需不限流量网络"
            else -> "等待下载"
        })
        save(c,task)
        val ok = runCatching { scheduler(c).schedule(job.build()) == JobScheduler.RESULT_SUCCESS }.getOrDefault(false)
        if (!ok) save(c,task.put("active",false).put("state","系统未接受任务，请重试"))
        return ok
    }
    private fun JobInfo.Builder.setRequiresStorageNotLowCompat() = apply {
        if (Build.VERSION.SDK_INT >= 26) setRequiresStorageNotLow(true)
        else setMinimumLatency(0)
    }
    private fun scheduler(c: Context) = c.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

    @Synchronized fun action(c: Context, id: String, op: String, plan: VideoPlan? = null): Boolean {
        val task = read(c,id) ?: return false
        if (op == "pause") {
            save(c,task.put("active",false).put("state","已暂停"))
            scheduler(c).cancel(task.getInt("job"))
            return true
        }
        if (id in running || task.optBoolean("active")) return false
        val folder = dir(c,id)
        when (op) {
            "resume" -> return schedule(c,task)
            "delete" -> {
                if (!folder.deleteRecursively()) return false
                prefs(c).edit().remove(id).apply()
            }
            "analysis" -> {
                if (!folder.resolve("analysis").deleteRecursively()) return false
                save(c,task.put("state","已移除分析").put("percent",-1))
            }
            "removeTrack" -> {
                val key = plan?.plugins?.singleOrNull() ?: return false
                val output = folder.resolve("analysis")
                val names = when {
                    key == VideoTimeline.AUDIO -> listOf("silent","events.jsonl","audio-v1.partial","events.tmp",AudioOutputs.BINDING) +
                        VideoTimeline.audio.map { "$it.track" }
                    key.matches(Regex("[a-f0-9]{64}")) -> listOf("$key.track","$key.partial")
                    else -> return false
                }
                if (!AudioOutputs.read(output) {
                    names.all { output.resolve(it).let { f -> !f.exists() || f.delete() } }
                }) return false
                AnalysisResume.read(folder)?.let {
                    if (key in it.plan.plugins || key == VideoTimeline.AUDIO && (it.plan.sound || it.plan.reuseAudio))
                        AnalysisResume.store(folder,null)
                }
                save(c,task.put("state","已移除所选轨道").put("percent",-1))
            }
            "redo" -> {
                if (!folder.resolve("video.mp4").isFile || plan == null) return false
                val resolved = runCatching { plan.resolve(available(c,task.getString("owner"))) }.getOrNull()
                    ?: return false
                if (!resolved.sound && resolved.plugins.isEmpty()) return false
                resolved.write(task)
                return schedule(c,task.put("replaceAnalysis",true))
            }
            else -> return false
        }
        revision.incrementAndGet()
        return true
    }

    /** Native and imported analyzers publish only their own outputs. Keep other tracks and the
     * last successful result while recomputing. Only partial checkpoints are reset on explicit redo. */
    fun analyze(c: Context, folder: File, owner: String, requested: VideoPlan, duration: Long,
                restart: Boolean, call: HostChatCall = HostChatCall(), legacyJob: Boolean = false,
                update: (String, Int) -> Unit): String {
        if (duration !in 1..86400000L) throw VideoFailure("分析上限为 24 小时")
        val hooks = available(c,owner)
        val dependencies = requested.dependencies(hooks)
        val plan = requested.copy(sound = dependencies.getBoolean("sound"))
        val file = folder.resolve("video.mp4")
        val output = folder.resolve("analysis")
        val selected = hooks.filter { it.digest in plan.plugins }
        if (dependencies.getBoolean("requireNotes") && !folder.resolve("prep.json").isFile)
            throw VideoFailure("请先运行 AI 备课")
        // Freeze one verified local input for the job before replacing any checkpoints.
        val cachedAudio = if (dependencies.getString("input") == "cached") AudioOutputs.inputs(folder,duration) else null
        val previous = if (restart) null else AnalysisResume.read(folder)?.takeIf { it.matches(plan) }
        // The media or script may have changed since the settings command was validated.
        require(restart || previous != null || legacyJob) { "分析进度已失效，请重新选择" }
        if (previous == null) {
            // Legacy jobs may not have a journal. Never attach unbound partial
            // scores to a different download or reuse a superseded selection.
            fun reset(name: String) = output.resolve(name).let { check(!it.exists() || it.delete()) }
            if (plan.sound) reset("audio-v1.partial")
            selected.forEach { reset(it.digest+".partial") }
        }
        var pending = previous ?: AnalysisResume.fingerprint(folder)?.let { AnalysisResume(it,plan) }
        AnalysisResume.store(folder,pending)
        fun completed(id: String) {
            pending = pending?.completed(id,selected)
            AnalysisResume.store(folder,pending)
            revision.incrementAndGet()
        }
        val scored = previous?.audioReady == true && AudioOutputs.read(output) {
            output.resolve("silent").isFile || VideoTimeline.audio.all { output.resolve("$it.track").isFile }
        }
        if (plan.sound && !scored) {
            update("声音分析",0)
            analyzeAudio(c,file,output,duration,call) { update("声音分析",it) }
            completed(VideoTimeline.AUDIO)
        }
        val failed = mutableListOf<String>()
        for (hook in selected) {
            try {
                val bundled = hook.digest == brightness(c)?.digest
                if (bundled) hook.runBrightness(file,output,duration) { update(hook.name,it) }
                else hook.run(c,file,output,duration,cachedAudio) {
                    update(hook.name,it)
                    if (!plugins(c,owner).resolve(hook.digest+".js").isFile) throw InterruptedException()
                }
                completed(hook.digest)
            } catch (e: InterruptedException) { throw e }
            catch (error: Exception) {
                if (call.isCancelled || Thread.currentThread().isInterrupted) throw InterruptedException()
                failed.add(hook.name)
            }
        }
        return when {
            failed.isNotEmpty() -> "部分失败 · "+failed.joinToString()
            plan.sound && output.resolve("silent").exists() -> "已完成 · 无音轨"
            else -> "已完成"
        }
    }

    fun run(c: Context, id: String, local: Boolean): Boolean {
        val task = synchronized(this) {
            val current = read(c,id) ?: return false
            if (!current.optBoolean("active")) return false
            if (!running.add(id)) return true
            current
        }
        val folder = dir(c,id)
        val file = folder.resolve("video.mp4")
        var last = 0L
        fun update(state: String, percent: Int, bytes: Long = file.length()) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val now = android.os.SystemClock.elapsedRealtime()
            if (now-last < 500 && task.optString("state")==state) return
            last = now
            synchronized(this) {
                if (read(c,id)?.optBoolean("active") != true) throw InterruptedException()
                save(c,task.put("state",state).put("percent",percent).put("bytes",bytes))
            }
        }
        var next = false
        var outcome = "已完成"
        try {
            if (!local) {
                VideoDownload(c,task,folder,::update).run()
                val plan = VideoPlan.read(task)
                next = plan.sound || plan.plugins.isNotEmpty()
            } else {
                val restart = task.optBoolean("replaceAnalysis")
                task.remove("replaceAnalysis")
                outcome = analyze(c,folder,task.getString("owner"),VideoPlan.read(task),verifyVideo(file,0),restart,legacyJob = true) {
                    state, percent -> update(state,percent)
                }
            }
        } catch (e: InterruptedException) {
            return true
        } catch (e: Exception) {
            if (Thread.currentThread().isInterrupted) return true
            outcome = (e as? VideoFailure)?.reason ?: if (local) "分析失败" else "下载或校验失败"
        } catch (_: LinkageError) { outcome = "模型不可用" }
        finally { synchronized(this) { running.remove(id) } }
        synchronized(this) {
            if (read(c,id)?.optBoolean("active") != true) return false
            if (next) schedule(c,task)
            else {
                save(c,task.put("active",false).put("state",outcome).put("percent",if (outcome.startsWith("已完成")) 100 else -1)
                    .put("bytes",if (file.exists()) file.length() else if (local) 0 else task.optLong("bytes")))
                revision.incrementAndGet()
                runCatching { notify(c,task.getInt("job"),outcome) }
            }
        }
        return false
    }

    private fun notify(c: Context, id: Int, state: String) {
        val notifications = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!notifications.areNotificationsEnabled()) return
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            notifications.createNotificationChannel(NotificationChannel("video","下载与分析",NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(c,"video")
        } else Notification.Builder(c)
        notifications.notify(id,builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("下载与分析").setContentText(state).setAutoCancel(true).build())
    }
}

class VideoJobService : JobService() {
    private val tasks = mutableMapOf<Int,Pair<JobParameters,Future<*>>>()
    private val main = Handler(Looper.getMainLooper())
    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.extras.getString("id") ?: return false
        val local = params.extras.getBoolean("local")
        val future = (if (local) analysis else downloads).submit {
            val retry = try { VideoLibrary.run(applicationContext,id,local) }
                catch (_: Exception) { true }
            main.post {
                if (tasks[params.jobId]?.first === params) {
                    tasks.remove(params.jobId)
                    jobFinished(params,retry)
                }
            }
        }
        tasks[params.jobId] = params to future
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        if (tasks[params.jobId]?.first === params) tasks.remove(params.jobId)?.second?.cancel(true)
        return true
    }
    companion object {
        private val downloads = Executors.newFixedThreadPool(2)
        private val analysis = Executors.newSingleThreadExecutor()
    }
}
