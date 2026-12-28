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

internal data class VideoPlan(val sound: Boolean = true, val plugins: Set<String> = emptySet()) {
    fun write(task: JSONObject) {
        task.put("sound",sound).put("plugins",JSONArray(plugins.toList()))
    }

    fun resolve(hooks: List<VideoHook>): VideoPlan {
        val selected = hooks.filter { it.digest in plugins }
        require(selected.size == plugins.size) { "分析扩展不可用" }
        return copy(sound = sound || selected.any { it.audio })
    }

    companion object {
        fun read(task: JSONObject): VideoPlan {
            val ids = task.optJSONArray("plugins") ?: JSONArray()
            return VideoPlan(task.optBoolean("sound",true), (0 until ids.length()).map { ids.getString(it) }.toSet())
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
    fun install(c: Context, owner: String, code: String): VideoHook {
        val hook = VideoHook(code)
        plugins(c,owner).resolve(hook.digest+".js").publish(code)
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
        if (Build.VERSION.SDK_INT < 29) return null
        return bundledBrightness ?: VideoHook(c.assets.open("video-hooks/brightness.js").bufferedReader().use { it.readText() })
            .also { bundledBrightness = it }
    }

    fun available(c: Context, owner: String) =
        (listOfNotNull(brightness(c)) + installed(c,owner)).distinctBy { it.digest }

    fun uninstall(c: Context, owner: String, hook: VideoHook): Boolean {
        val file=plugins(c,owner).resolve(hook.digest+".js")
        return !file.exists() || file.delete()
    }
    fun readTracks(c: Context, id: String, receive: (List<VideoTrack>) -> Unit) {
        io.execute {
            val tracks = tracks(dir(c,id))
            main.post { receive(tracks) }
        }
    }
    fun tracks(dir: File) = dir.resolve("analysis").listFiles().orEmpty()
        .filter { it.extension == "track" }.sortedBy { it.name }.mapNotNull { runCatching { VideoTrack.load(it) }.getOrNull() }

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
        val hooks = available(c,request.getString("owner"))
        val existing = dir(c,request.getString("id")).resolve("video.mp4").isFile
        val sheet = HostSheet(c,HostTheme(c),tr(R.string.video_downloads),
            if (existing) "视频已下载。更改分析项会替换原有分析结果。" else "下载后保留视频，所选分析在本机运行。")
        val quality = if (existing || android.net.Uri.parse(src).path?.endsWith(".mp4",true) == true) null
            else sheet.choice("清晰度",listOf("优先 720p","优先 480p","最高画质"))
        var rememberOrigin = false
        if (!existing) session.downloadOrigin(src)?.let { origin ->
            sheet.toggle("记住服务授权并允许后台下载",
                "$origin\n仅限当前账号和小程序，可在权限中清除。" +
                    if (origin.startsWith("http:")) " HTTP 未加密，请仅在可信网络中使用。" else "", false) {
                rememberOrigin = it
            }
        }
        var unmetered = true
        var charging = false
        var sound = true
        if (!existing) sheet.toggle("仅在不限流量网络下载","使用 Wi-Fi 等非计费网络",unmetered) { unmetered = it }
        sheet.toggle("仅在充电时分析","下载不受影响",charging) { charging = it }
        val selected = mutableSetOf<String>()
        val watch = session.watch?.takeIf { it.registered }
        if (watch != null) sheet.note("下载时一并保存简介、热门评论和可用的整集弹幕、字幕，供备课使用。")
        sheet.section("本次分析")
        sheet.toggle("声音分析","首次使用从 Hugging Face 下载约 27 MB，之后在本机分析",true) { sound = it }
        hooks.forEach { hook ->
            sheet.toggle(hook.name, "读取${hook.grant} · 不联网" +
                if (hook.audio) " · 需要开启声音分析" else "",false) {
                if (it) selected.add(hook.digest) else selected.remove(hook.digest)
            }
        }
        sheet.action(tr(R.string.host_cancel)) { sheet.dismiss() }
        sheet.action("加入队列",primary = true) {
            if (existing && !sound && selected.isEmpty()) {
                Toast.makeText(c,"请选择分析项",Toast.LENGTH_SHORT).show()
                return@action
            }
            if (!sound && hooks.any { it.audio && it.digest in selected }) {
                Toast.makeText(c,"所选扩展需要开启声音分析",Toast.LENGTH_SHORT).show()
                return@action
            }
            if (!existing && !session.authorizeDownload(src,rememberOrigin)) {
                Toast.makeText(c,"后台下载需要记住服务授权，请勾选或重新授权",Toast.LENGTH_LONG).show()
                return@action
            }
            sheet.dismiss()
            VideoPlan(sound,selected).write(request)
            request.put("wifi",unmetered).put("charge",charging)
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

    fun run(c: Context, id: String, local: Boolean): Boolean {
        val task = synchronized(this) {
            val current = read(c,id) ?: return false
            if (!current.optBoolean("active")) return false
            if (!running.add(id)) return true
            current
        }
        val folder = dir(c,id)
        val file = folder.resolve("video.mp4")
        val output = folder.resolve("analysis")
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
                next = true
            } else {
                val duration = verifyVideo(file,0)
                if (duration > 86400000L) throw VideoFailure("分析上限为 24 小时")
                check(duration > 0)
                val plan = VideoPlan.read(task)
                if (task.optBoolean("replaceAnalysis")) {
                    check(output.deleteRecursively())
                    task.remove("replaceAnalysis")
                    revision.incrementAndGet()
                    update("准备分析",0)
                }
                if (plan.sound && !output.resolve("activity.track").exists() && !output.resolve("silent").exists()) {
                    update("声音分析",0)
                    analyzeAudio(c,file,output,duration) { update("声音分析",it) }
                    revision.incrementAndGet()
                }
                if (plan.sound && output.resolve("silent").exists()) outcome = "已完成 · 无音轨"
                val owner = task.getString("owner")
                val hooks = available(c,owner).associateBy { it.digest }
                val failed = mutableListOf<String>()
                for (digest in plan.plugins) {
                    val hook = hooks[digest]
                    if (hook == null) { failed.add("插件已移除"); continue }
                    try {
                        val bundled = hook.digest == brightness(c)?.digest
                        hook.run(c,file,output,duration) {
                            update(hook.name,it)
                            check(bundled || plugins(c,owner).resolve(hook.digest+".js").isFile)
                        }
                    } catch (e: InterruptedException) { throw e }
                    catch (_: Exception) { failed.add(hook.name) }
                }
                if (failed.isNotEmpty()) outcome = "部分失败 · "+failed.joinToString()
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
            .setContentTitle("视频分析").setContentText(state).setAutoCancel(true).build())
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
