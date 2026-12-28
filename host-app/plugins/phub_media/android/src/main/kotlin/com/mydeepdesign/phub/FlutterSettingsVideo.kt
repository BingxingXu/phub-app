package com.mydeepdesign.phub

import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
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
    prep: DownloadPrep, play: (id: String, title: String, track: DownloadWatch?) -> Unit,
): Map<String, Any?> {
    val bundled = VideoLibrary.brightness(activity)?.digest
    val extensions = Build.VERSION.SDK_INT >= 29
    val endpoint = if (VideoPrepAgent.available) HostCustomModel(activity, owner).saved else null
    val destination = endpoint?.let { "${it.model} · ${it.url.host}" }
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
        "prepare", "cancelPrep", "deletePrep", "playPrepared", "play", "pause", "resume", "analysis", "delete", "redo" -> {
            val task = VideoLibrary.list(activity, owner).singleOrNull { it.getString("id") == args["id"] }
                ?: throw BusinessFailure("invalid")
            val id = task.getString("id")
            if (action == "prepare") {
                check(!task.optBoolean("active") && destination == args["destination"])
                val info = task.optJSONObject("prepMeta") ?: JSONObject()
                        .put("video", JSONObject().put("title", task.optString("title").take(120)))
                    prep.start(id, requireNotNull(endpoint), info, owner, java.io.File(args["asrDir"] as String))
            } else if (action == "cancelPrep") {
                if (prep.running(id)) prep.cancel()
            } else if (action == "deletePrep") {
                prep.forget(id)
            } else if (action == "play" || action == "playPrepared") {
                val track = if (action == "play") null else {
                    check(destination != null && args["destination"] == destination)
                    val role = PromptRole.load(activity, owner, BuiltinRole.card(activity))
                    val target = requireNotNull(endpoint)
                    DownloadWatch(requireNotNull(prep.read(id)?.video),
                        "你是${role.name}。${role.override ?: role.persona}", RigSearch(activity, owner)) { call, body ->
                        VideoPrepAgent.request(target, call, body)
                    }
                }
                withContext(Dispatchers.Main.immediate) { play(id, task.getString("title"), track) }
            } else {
                check(!prep.running(id))
                val plan = if (action != "redo") null else VideoPlan(
                    args["sound"] as? Boolean ?: throw BusinessFailure("invalid"),
                    (args["plugins"] as? List<*>)?.map { it as? String ?: throw BusinessFailure("invalid") }?.toSet()
                        ?: throw BusinessFailure("invalid"))
                check(VideoLibrary.action(activity, id, action, plan))
            }
        }
        else -> throw BusinessFailure("invalid")
    }
    return mapOf(
        "rigWatch" to true, "prepSupported" to VideoPrepAgent.available, "destination" to destination,
        "speechCached" to VideoPrepAgent.cached(activity),
        "extensions" to extensions,
        "hooks" to VideoLibrary.available(activity, owner).map {
            mapOf("id" to it.digest, "name" to it.name, "audio" to it.audio, "grant" to it.grant,
                "version" to it.version, "bundled" to (it.digest == bundled))
        },
        "videos" to VideoLibrary.list(activity, owner).map {
            val id = it.getString("id")
            val dir = VideoLibrary.dir(activity, id)
            val files = dir.resolve("analysis").listFiles().orEmpty()
            val plan = VideoPlan.read(it)
            val state = prep.state(id)
            mapOf("id" to id, "title" to it.getString("title"), "state" to it.getString("state"),
                "active" to (it.optBoolean("active") || state["stage"] != null), "downloading" to it.optBoolean("active"), "percent" to it.optInt("percent", -1),
                "local" to dir.resolve("video.mp4").isFile, "bytes" to it.optLong("bytes"),
                "tracks" to files.count { file -> file.extension == "track" }, "analysis" to files.isNotEmpty(),
                "prep" to state,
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
    private val history = ArrayDeque<String>()
    private var next = 0L
    private var failed = false

    fun interrupt(seek: Boolean = true) {
        active?.cancel()
        active = null
        if (seek) {
            history.clear()
            next = 0L
        }
    }

    fun close() {
        interrupt()
        worker.shutdownNow()
    }

    fun tick(now: Long, title: String, stillCurrent: () -> Boolean = { true }, display: (String?) -> Unit) {
        if (active != null || now < next || failed) return
        val evidence = video.evidence(now)
        if (evidence.getJSONArray("narration").length() == 0 &&
            evidence.getJSONArray("dialogue").length() == 0) return
        next = now + 30000L
        val call = HostChatCall()
        active = call
        val input = JSONObject().put("kind", "auto").put("persona", persona)
            .put("state", JSONObject().put("title", title.take(160)).put("positionMs", now))
            .put("history", history.joinToString("\n")).put("evidence", evidence)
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
                    val text = reply.text.take(100)
                    history.addLast(text)
                    if (history.size > 4) history.removeFirst()
                    display(text)
                }
            }
        }
    }
}

// The native Media3 fullscreen surface belongs to the invoking engine, not the downloads page.
internal fun playSettingsVideo(c: HostFlutterActivity, id: String, title: String, track: DownloadWatch?): () -> Unit {
    val file = VideoLibrary.dir(c,id).resolve("video.mp4")
    check(file.isFile)
    val view = LayoutInflater.from(c).inflate(R.layout.host_video_player,null) as PlayerView
    val player = ExoPlayer.Builder(c).build()
    val overlay = track?.let {
        WatchOverlay(c) { player.currentPosition }.also { view.overlayFrameLayout?.addView(it) }
    }
    val handler = Handler(Looper.getMainLooper())
    val observer = object: DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) { player.pause() }
    }
    c.lifecycle.addObserver(observer)
    lateinit var controls: HostVideoControls
    var closed = false
    fun close() {
        if (closed) return
        closed = true
        c.lifecycle.removeObserver(observer)
        handler.removeCallbacksAndMessages(null)
        track?.close()
        controls.release()
        view.player = null
        player.release()
    }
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
    controls.setTitle(title)
    controls.setControls(true)
    if (!controls.setFullscreen(true)) { close(); throw BusinessFailure("unavailable") }
    VideoLibrary.readTracks(c,id) { if (!closed) controls.tracks(it) }
    player.addListener(object: Player.Listener {
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            overlay?.clear()
            track?.interrupt()
        }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) track?.interrupt(seek = false)
        }
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            controls.videoSize(videoSize.width,videoSize.height,videoSize.pixelWidthHeightRatio)
        }
    })
    view.player=player
    player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
    player.prepare()
    player.play()
    handler.post(object: Runnable {
        override fun run() {
            if (closed) return
            if (player.isPlaying) {
                val at = player.currentPosition
                track?.tick(at, title, stillCurrent = {
                    !closed && player.isPlaying && player.currentPosition - at in 0L..12000L
                }) { reply ->
                    if (reply != null) overlay?.send(reply, true)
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
    return ::close
}
