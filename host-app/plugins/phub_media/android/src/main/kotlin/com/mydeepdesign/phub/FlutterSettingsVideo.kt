package com.mydeepdesign.phub

import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import android.app.AlertDialog
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import java.util.concurrent.Executors
import android.widget.Toast
import kotlinx.coroutines.withContext

/** Return only scoped summaries. Source URLs, file paths, headers and plugin source stay in Android. */
internal suspend fun videoSettings(
    activity: HostFlutterActivity, owner: String, action: String, args: Map<*, *>, uri: Uri?,
    prep: DownloadPrep, playback: AndroidMediaSessions, target: () -> VideoTarget?,
): Map<String, Any?> {
    if (action == "read") {
        val query = args["progressOnly"] as? Map<*,*>
        if (query != null) prep.progress(owner,query)?.let { return mapOf("progress" to it) }
    }
    if (action == "open" && args.containsKey("authorizedSourceId")) {
        val source = VideoSession.authorizedId(args)
        return withContext(Dispatchers.Main.immediate) { playback.attach(owner, source) }
    }
    val bundled by lazy { VideoLibrary.brightness(activity)?.digest }
    val extensions = Build.VERSION.SDK_INT >= 29
    val endpoint by lazy { target() }
    val destination by lazy { endpoint?.destination }
    var job: String? = null
    fun catalog() = VideoLibrary.catalog(activity,owner,VideoPrepAgent.available)
    fun aliases() = catalog().associate { it["digest"] as String to it["id"] as String }
    val roles by lazy { savedRoleCards(activity,owner) }
    fun selection() = VideoPlan(
        args["sound"] as? Boolean ?: false,
        (args["plugins"] as? List<*>)?.map { it as? String ?: throw BusinessFailure("invalid") }?.toSet().orEmpty())
    when (action) {
        "read" -> Unit
        "import" -> {
            require(extensions)
            val stream = requireNotNull(activity.contentResolver.openInputStream(requireNotNull(uri)))
            val code = stream.bufferedReader().use {
                val chars = CharArray(262145)
                var size = 0
                while (size < chars.size) {
                    val n = it.read(chars, size, chars.size - size)
                    if (n < 0) break
                    size += n
                }
                require(size < chars.size)
                String(chars, 0, size)
            }
            VideoLibrary.install(activity, owner, code)
        }
        "uninstall" -> {
            val hook = VideoLibrary.installed(activity, owner).singleOrNull {
                it.digest == args["id"] && it.digest != bundled
            } ?: throw BusinessFailure("invalid")
            check(VideoLibrary.uninstall(activity, owner, hook))
        }
        "analyze", "cancel", "open", "preview", "listTracks", "prepare", "cancelPrep", "deletePrep", "playPrepared", "play", "pause", "resume", "analysis", "delete", "redo", "removeTrack" -> {
            val id = args["id"] as? String ?: throw BusinessFailure("invalid")
            val task = VideoLibrary.lookup(activity, owner, id)
                ?: throw BusinessFailure("invalid")
            if (action == "preview" || action == "listTracks") {
                val builtin = action == "preview" && args["producer"] in setOf(VideoTimeline.AI,VideoTimeline.AUDIO)
                return prep.inspect(id,if (builtin) emptyMap() else aliases(),args.takeIf { action == "preview" })
            } else if (action == "prepare" || action == "analyze") {
                check(!task.optBoolean("active"))
                val (ai, plan, restart) = if (action == "prepare") VideoTimeline.Request(true,selection(),true)
                    else VideoTimeline.request(args,catalog())
                require("jobId" !in args && (ai || ("destination" !in args && "asrDir" !in args)))
                if (ai) check(destination != null && destination == args["destination"])
                val info = task.optJSONObject("prepMeta") ?: JSONObject()
                    .put("video", JSONObject().put("title", task.optString("title").take(120)))
                job = prep.start(id, if (ai) requireNotNull(endpoint) else null, info, owner,
                    if (ai) java.io.File(args["asrDir"] as String) else null, plan, restart, legacy = action == "prepare")
            } else if (action == "cancelPrep" || action == "cancel") {
                prep.cancelJob(id, action, args["jobId"])
            } else if (action == "deletePrep" || (action == "removeTrack" && args["producer"] == VideoTimeline.AI)) {
                prep.forget(id)
            } else if (action == "play" || action == "playPrepared" || action == "open") {
                val grant = if (action == "play") null else args["roleId"] as? String
                if (action == "playPrepared") requireNotNull(grant)
                if (action == "open") require((grant == null) == (args["destination"] == null))
                val factory: (String,String) -> DownloadWatch = { roleId, expected ->
                    val model = requireNotNull(target())
                    check(model.destination == expected)
                    val card = savedRoleCards(activity,owner).single { it.id == roleId }
                    val role = PromptRole.load(activity,owner,card)
                    val dir = VideoLibrary.dir(activity,id)
                    val evidence = VideoTimeline.readVideo(dir.resolve("prep.json"))?.withAnalysis(dir) ?: VideoTracks.local(dir)
                    DownloadWatch(evidence,
                        "你是${role.name}。${role.override ?: role.persona}", null, model.request)
                }
                val watch = grant?.let { factory(it,args["destination"] as String) }
                val canWatch = prep.state(id)["ready"] == true ||
                    VideoTimeline.files(VideoLibrary.dir(activity,id)).any { it.extension == "track" }
                val choices = if (destination != null && canWatch)
                    roles.associate { it.id to it.name } else emptyMap()
                val opened = withContext(Dispatchers.Main.immediate) {
                    playback.open(id, task.getString("title"), grant, watch, choices, destination, factory)
                }
                if (action == "open") return opened
            } else {
                check(!prep.running(id))
                val plan = when (action) {
                    "redo" -> selection()
                    "removeTrack" -> {
                        val key = args["producer"] as String
                        VideoPlan(false, setOf(aliases().entries.singleOrNull { it.value == key }?.key ?: key))
                    }
                    else -> null
                }
                check(VideoLibrary.action(activity, id, action, plan))
            }
        }
        else -> throw BusinessFailure("invalid")
    }
    val catalog = catalog()
    val online = withContext(Dispatchers.Main.immediate) { OnlineSources.latest(owner)?.id }
    return mapOf(
        "authorizedSourceId" to online, "supportsAnalysisProgress" to true,
        "mediaVersion" to 2, "jobId" to job, "analysisExtensions" to catalog, "analysisBusy" to prep.busy,
        "watchRoles" to roles.map { mapOf("id" to it.id, "name" to it.name) },
        "rigWatch" to true, "prepSupported" to VideoPrepAgent.available, "destination" to destination,
        "speechCached" to VideoPrepAgent.cached(activity), "audioCached" to VideoPrepAgent.audioCached(activity),
        "extensions" to extensions,
        "hooks" to catalog.drop(2).map { it + ("id" to it.getValue("digest")) },
        "videos" to VideoLibrary.list(activity, owner).map {
            val id = it.getString("id")
            val dir = VideoLibrary.dir(activity, id)
            val state = prep.state(id)
            val files = VideoTimeline.files(dir)
            val plan = VideoPlan.read(it)
            val ready = state["ready"] == true
            val producers = files.filter { file -> file.extension == "track" || file.name == "silent" }.map { file ->
                if (file.nameWithoutExtension in VideoTimeline.audio || file.name == "silent") VideoTimeline.AUDIO
                else file.nameWithoutExtension
            }.plus(if (ready) listOf(VideoTimeline.AI) else emptyList())
            mapOf("jobId" to prep.job(id),"id" to id, "title" to it.getString("title"), "state" to it.getString("state"),
                "active" to (it.optBoolean("active") || state["stage"] != null), "downloading" to it.optBoolean("active"), "percent" to it.optInt("percent", -1),
                "local" to dir.resolve("video.mp4").isFile, "bytes" to it.optLong("bytes"),
                "tracks" to (files.count { file -> file.extension == "track" } + if (ready) 3 else 0),
                "audioReusable" to (files.any { file -> file.name == AudioOutputs.BINDING } && AudioOutputs.reusable(dir)),
                "analysis" to files.any { file -> file.extension == "track" || file.name == "silent" },
                "pendingAnalysis" to if (state["stage"] == null && !it.optBoolean("active"))
                    AnalysisResume.read(dir)?.snapshot() else null,
                "prep" to state, "resultSources" to producers,
                "watchReady" to (ready || files.any { file -> file.extension == "track" }),
                "sound" to plan.sound, "plugins" to plan.plugins.toList())
        })
}

/** One foreground player owns this session. No history or credentials are serialized. */
internal class DownloadWatch(
    private val video: VideoTracks,
    private val persona: String,
    private val search: RigSearch? = null,
    private val complete: (HostChatCall, JSONObject) -> JSONObject,
) {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var active: HostChatCall? = null
    private var requestedAt = 0L
    private var lastPosition = -1L
    private var history = org.json.JSONArray()
    private var next = 0L
    private var failed = false

    fun interrupt(seek: Boolean = true) {
        active?.cancel()
        active = null
        if (seek) {
            history = org.json.JSONArray()
            lastPosition = -1L
            next = 0L
        }
    }

    fun close() {
        interrupt()
        worker.shutdownNow()
    }

    fun tick(now: Long, title: String, stillCurrent: () -> Boolean = { true }, display: (String?) -> Unit) {
        // A playback clock update can arrive before Media3's seek callback.
        // Invalidate completed history as well as any still-running request.
        if (now !in 0..86_400_000L) return interrupt()
        val clock = video.clock(now, lastPosition, next, requestedAt)
        if (clock.getBoolean("reset")) interrupt()
        lastPosition = now
        if (active != null && !clock.getBoolean("fresh")) interrupt(seek = false)
        if (active != null || failed || !clock.getBoolean("due")) return
        val evidence = video.evidence(now)
        if (evidence.getJSONArray("narration").length() == 0 &&
            evidence.getJSONArray("dialogue").length() == 0 && evidence.getJSONArray("analysis").length() == 0) return
        next = clock.getLong("next")
        val call = HostChatCall()
        requestedAt = now
        active = call
        val input = JSONObject().put("kind", "auto").put("persona", persona)
            .put("state", JSONObject().put("title", title.take(160)).put("positionMs", now)
                .put("analysis", evidence.getJSONArray("analysis")))
            .put("history", (0 until history.length()).joinToString("\n") { history.getString(it) }).put("evidence", evidence)
        worker.execute {
            val reply = runCatching {
                search?.lookup("video", title, call)?.takeIf { it.isNotEmpty() }?.let { input.put("webContext", it) }
                RigWatchTurn.run(input, call) { complete(call, it) }
            }.getOrNull()
            main.post {
                if (active !== call || call.isCancelled) return@post
                active = null
                if (!stillCurrent()) return@post
                if (reply == null) {
                    failed = true
                    display(null)
                } else if (reply.bullet && reply.text.isNotBlank()) {
                    val text = reply.text.videoPrefix(100)
                    val result = HostCore.call("watchClock", JSONObject().put("ms", lastPosition)
                        .put("next", next).put("requested", requestedAt).put("duration", video.duration)
                        .put("history", history).put("reply", text))
                    if (!result.getBoolean("fresh")) return@post
                    history = result.getJSONArray("history")
                    display(text)
                }
            }
        }
    }
}

/** Main thread only. A handle is never reused, even when replaying the same file. */
internal class AndroidMediaSessions(private val c: HostFlutterActivity, private val checkOwner: () -> Unit) {
    private var active: DownloadPlayer? = null
    private var borrowed: Pair<OnlineRoute, String>? = null
    private var epoch = 0L

    fun detach() {
        epoch++
        borrowed?.let { (route, handle) -> route.detach(handle) }
        borrowed = null
    }
    fun release() { detach(); active?.close(); active = null }
    fun revoke() { active?.revoke() }

    suspend fun attach(owner: String, source: String): Map<String,Any?> {
        checkOwner()
        check(c.lifecycle.currentState == Lifecycle.State.RESUMED)
        val route = OnlineSources.lookup(owner, source)
        release()
        val opening = epoch
        val reply = route.send("open", emptyMap<String,Any>())
        val handle = (reply["session"] as Map<*,*>)["id"] as String
        try {
            checkOwner()
            check(opening == epoch && c.lifecycle.currentState == Lifecycle.State.RESUMED)
            borrowed = route to handle
            return reply
        } catch (e: Exception) { route.detach(handle); throw e }
    }

    fun open(id: String, title: String, role: String?, watch: DownloadWatch?, roles: Map<String,String>,
             destination: String?, factory: (String,String) -> DownloadWatch): Map<String,Any?> {
        try {
            checkOwner()
            check(c.lifecycle.currentState == Lifecycle.State.RESUMED)
            release()
            val session = DownloadPlayer(c,id,title,role,watch,roles,destination,factory,checkOwner)
            active = session
            return session.snapshot()
        } catch (e: Exception) { watch?.close(); throw e }
    }

    suspend fun handle(action: String, args: Map<*,*>): Map<String,Any?> {
        val session = args["session"] as Map<*,*>
        borrowed?.let { link ->
            val (route, handle) = link
            require(session["id"] == handle && action != "watch")
            if (action == "command") check(c.lifecycle.currentState == Lifecycle.State.RESUMED)
            val result = route.send(action, args)
            checkOwner()
            check(borrowed === link)
            if (action == "close") borrowed = null
            return result
        }
        val player = active ?: throw BusinessFailure("invalid")
        player.journal.validate(session, action == "events")
        if (action == "events") return player.snapshot((args["after"] as? Number)?.toLong() ?: 0)
        val before = player.journal.sequence
        when (action) {
            "watch" -> player.change(args["roleId"] as? String, args["destination"] as? String)
            "close" -> player.close()
            "command" -> player.command(args)
            else -> throw BusinessFailure("invalid")
        }
        return player.snapshot(before)
    }
}

private class DownloadPlayer(private val c: HostFlutterActivity, id: String, private val title: String,
    private var role: String?, private var track: DownloadWatch?, private val roles: Map<String,String>,
    private val destination: String?, private val factory: (String,String) -> DownloadWatch,
    private val checkOwner: () -> Unit) {
    val journal = VideoSession()
    private val generation get() = journal.generation
    private val closed get() = journal.closed
    private val file = VideoLibrary.dir(c,id).resolve("video.mp4").also { check(it.isFile) }
    private val view = LayoutInflater.from(c).inflate(R.layout.host_video_player,null) as PlayerView
    private val player = ExoPlayer.Builder(c).build()
    private val overlay = WatchOverlay(c, {
        if (!closed && player.isPlaying) player.playbackParameters.speed else 0f
    }) { if (closed) 0 else player.currentPosition }
    private val handler = Handler(Looper.getMainLooper())
    private var picker: AlertDialog? = null
    private val observer = object: DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) { if (!closed) player.pause() }
    }
    private lateinit var controls: HostVideoControls

    fun snapshot(after: Long = journal.sequence) = journal.snapshot(after)

    private fun emit(type: String) {
        if (closed) return
        journal.emit(type, player.currentPosition, player.duration, player.isPlaying, role,
            player.playerError?.errorCodeName)
    }

    private fun interrupt(seek: Boolean) {
        journal.invalidate()
        overlay.clear()
        track?.interrupt(seek)
    }
    fun close() {
        if (closed) return
        interrupt(true)
        emit("closed")
        picker?.dismiss()
        c.lifecycle.removeObserver(observer)
        handler.removeCallbacksAndMessages(null)
        track?.close()
        track = null
        controls.release()
        view.player = null
        player.release()
    }

    fun command(args: Map<*,*>) {
        val command = VideoCommand.read(args)
        when (command.op) {
            "play" -> { if (player.playbackState == Player.STATE_ENDED) player.seekTo(0); player.play() }
            "pause" -> player.pause()
            "seek" -> player.seekTo(command.position.also { require(it <= player.duration) })
            "speed" -> player.setPlaybackSpeed(command.value)
            "volume" -> player.volume = command.value
            else -> throw BusinessFailure("invalid")
        }
        emit("progress")
    }

    fun revoke() {
        if (closed) return
        interrupt(true)
        track?.close()
        track = null
        role = null
        emit("watch")
        selector()
    }

    suspend fun change(next: String?, grant: String?) {
        check((next == null) == (grant == null))
        if (next != null) require(next in roles && grant == destination)
        revoke()
        if (next == null) return
        val expected = generation
        val loaded = withContext(Dispatchers.IO) { factory(next,requireNotNull(grant)) }
        try {
            checkOwner()
            check(!closed && generation == expected && c.lifecycle.currentState == Lifecycle.State.RESUMED)
            track = loaded
            role = next
            emit("watch")
            selector()
        } catch (e: Exception) { loaded.close(); throw e }
    }

    private fun selector() {
        if (roles.isEmpty()) return
        controls.watchSelector(roles[role]) {
            val choices = roles.keys.toList()
            val names = listOf("关闭陪看") + roles.values
            picker = AlertDialog.Builder(c).setTitle("陪看角色").setItems(names.toTypedArray()) { _, index ->
                if (index == 0) revoke()
                else {
                    val selected = choices[index-1]
                    val expected = generation
                    picker = AlertDialog.Builder(c).setTitle("让${roles[selected]}陪看？")
                        .setMessage("将角色设定、视频标题、近期轨道和陪看对话发送至 $destination。")
                        .setNegativeButton("取消",null).setPositiveButton("开启陪看") { _, _ ->
                            if (!closed && generation == expected) c.lifecycleScope.launch {
                                try { change(selected,destination) }
                                catch (_: Exception) {
                                    if (!closed) Toast.makeText(c,"无法开启陪看，请检查角色和模型",Toast.LENGTH_LONG).show()
                                }
                            }
                        }.show()
                }
            }.show()
        }
    }
    init {
        view.overlayFrameLayout?.addView(overlay)
        c.lifecycle.addObserver(observer)
        controls = HostVideoControls(c,view,object: HostVideoControls.Actions {
            override fun togglePlayback() {
                if (player.playbackState == Player.STATE_ENDED) { player.seekTo(0); player.play() }
                else if (player.playWhenReady) player.pause() else player.play()
            }
            override fun seekTo(positionMs: Long) = player.seekTo(positionMs)
            override fun retry() { player.prepare(); player.play() }
            override fun speed(value: Float) = player.setPlaybackSpeed(value)
            override fun mute(value: Boolean) { player.volume=if(value) 0f else 1f }
            override fun fullscreenChanged(fullscreen: Boolean) { if (!fullscreen) close() }
            override fun controlsChanged(visible: Boolean) {}
        })
        controls.hideDownload()
        selector()
        controls.setTitle(title)
        controls.setControls(true)
        if (!controls.setFullscreen(true)) { close(); throw BusinessFailure("unavailable") }
        VideoLibrary.readTracks(c,id) { if (!closed) controls.tracks(it) }
        player.addListener(object: Player.Listener {
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (closed) return
                interrupt(true)
                emit("seeked")
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (closed) return
                if (!playWhenReady) { interrupt(false); emit("paused") }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                overlay.resync()
                if (isPlaying) emit("playing")
            }
            override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
                overlay.resync()
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (closed) return
                when (state) {
                    Player.STATE_BUFFERING -> emit("buffering")
                    Player.STATE_READY -> emit(if (player.isPlaying) "playing" else "ready")
                    Player.STATE_ENDED -> { interrupt(true); emit("ended") }
                }
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                if (!closed) { interrupt(true); emit("error") }
            }
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                controls.videoSize(videoSize.width,videoSize.height,videoSize.pixelWidthHeightRatio)
            }
        })
        emit("ready")
        view.player=player
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
        player.prepare()
        player.play()
        handler.post(object: Runnable {
            override fun run() {
                if (closed) return
                if (player.isPlaying) {
                    emit("progress")
                    val at = player.currentPosition
                    track?.tick(at, title, stillCurrent = {
                        !closed && player.isPlaying && player.currentPosition - at in 0L..12000L
                    }) { reply ->
                        if (reply != null) overlay.send(reply, true)
                        else Toast.makeText(c, "陪看模型连接失败，视频继续播放", Toast.LENGTH_LONG).show()
                    }
                }
                controls.update(HostVideoControls.Snapshot(player.isPlaying,player.playWhenReady,
                    player.playbackState == Player.STATE_BUFFERING,player.currentPosition,player.duration.coerceAtLeast(0),
                    player.bufferedPosition,player.playbackParameters.speed,player.volume == 0f,
                    player.playbackState == Player.STATE_ENDED,player.playerError?.errorCodeName))
                handler.postDelayed(this,300)
            }
        })
    }
}
