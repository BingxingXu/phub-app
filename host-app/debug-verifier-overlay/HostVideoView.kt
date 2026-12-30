// Copyright 2026 The Lynx Authors. All rights reserved.
// Licensed under the Apache License Version 2.0 that can be found in the
// HostVideo-LICENSE.txt file beside this source.

// Derived from org.lynxsdk.lynx:xelement-video:4.2.0.
// Source archive: org.lynxsdk.lynx:xelement-video:4.2.0:sources (Maven Central).
// Host changes inject release-scoped networking and native lifecycle cancellation.
package __PACKAGE__

import com.lynx.xelement.video.LynxVideoPlayable

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.LayoutInflater
import android.widget.ImageView
import android.widget.FrameLayout
import android.graphics.BitmapFactory
import com.lynx.react.bridge.Callback
import org.json.JSONObject
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.FilteringMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

internal class HostVideoView(
    private val context: Context,
    private val session: HostCapabilitySession,
    private val sourceFactory: ((HostMediaSource) -> DataSource.Factory)? = null,
    private val onHostInterrupted: (String) -> Unit,
) : LynxVideoPlayable, HostMediaPlayback {

    private val playerView: PlayerView = LayoutInflater.from(context).inflate(R.layout.host_video_player, null) as PlayerView
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var player: ExoPlayer
    private val poster = ImageView(context).apply { scaleType=ImageView.ScaleType.FIT_CENTER; visibility=View.GONE }
    private var posterVersion = 0
    private var currentPoster: String? = null
    private var playbackError: String? = null
    private var startupPending = false
    var onFullscreenChange: ((Boolean) -> Unit)? = null
    var onControlsChange: ((Boolean) -> Unit)? = null
    private val controls = HostVideoControls(context, playerView, object : HostVideoControls.Actions {
        override fun togglePlayback() {
            if (player.playbackState == Player.STATE_ENDED || !player.playWhenReady) play()
            else { onHostInterrupted("native pause"); pause() }
        }
        override fun seekTo(positionMs: Long) { seek(positionMs); updateControls() }
        override fun download(owner: android.app.Activity, title: String) =
            if (enhanced) sources?.downloadable?.let { VideoLibrary.offer(owner, session, it.src, title, it, preparationKey()) }
            else currentSrc?.let { VideoLibrary.offer(owner, session, it, title) }
        override fun retry() { play() }
        override fun speed(value: Float) { setSpeed(value) }
        override fun mute(value: Boolean) { setMuted(value) }
        override fun fullscreenChanged(fullscreen: Boolean) { updateWatchBar(fullscreen); onFullscreenChange?.invoke(fullscreen) }
        override fun controlsChanged(visible: Boolean) { onControlsChange?.invoke(visible) }
    })
    val horizontal get() = controls.horizontal
    private val analysis=HostAudioSession(context.applicationContext,session,controls)
    private var analysisRequested = false
    fun setAnalysis(enabled: Boolean) = runOnMainThread {
        analysisRequested = enabled
        analysis.enable(enabled && !enhanced)
        if (protectedSource && enabled) failPlayback(-1, "unavailable: 授权视频不支持分析")
    }
    private var requestedWaveMode = "off"
    private var requestedWaveButton = true
    fun waveMode(mode:String) {
        requestedWaveMode = mode
        controls.setWaveMode(if (protectedSource) "off" else mode)
    }
    fun waveButton(show:Boolean) {
        requestedWaveButton = show
        controls.setWaveButton(show && !protectedSource)
    }
    fun audioCommand(request:JSONObject):JSONObject {
        check(!isReleased) { "closed" }
        check(!enhanced) { "unavailable" }
        val state=when {
            player.playbackState==Player.STATE_ENDED -> "ended"
            player.playbackState==Player.STATE_BUFFERING -> "buffering"
            player.isPlaying -> "playing"
            else -> "paused"
        }
        return analysis.command(request,player.currentPosition,player.playbackParameters.speed,state)
    }
    private val startupDeadline = Runnable {
        if (!isReleased && startupPending && player.playWhenReady) {
            if (switchBackup()) return@Runnable
            if (!splitActive) {
                player.pause()
                player.stop()
            }
            failPlayback(-1, "timeout: 视频连接超时，请重试")
        }
    }
    private val controlsTick = object : Runnable {
        override fun run() {
            if (isReleased) return
            if (hasFiredFirstFrame) remote.ready()
            refreshPlaybackSnapshot()
            updateControls()
            session.watch?.takeUnless { protectedSource }?.let { watch ->
                if (watch.registered && watch.player == null && player.isPlaying) watch.attach(this@HostVideoView)
                watch.tick(this@HostVideoView)
            }
            if ((player.playWhenReady || player.isPlaying) && player.playbackState != Player.STATE_ENDED && playbackError==null) mainHandler.postDelayed(this, 500)
        }
    }
    @Volatile
    private var callback: LynxVideoPlayable.Callback? = null
    private var loop: Boolean = false
    private var volume: Float = 1.0f
    private var muted: Boolean = false
    private var speed: Float = 1.0f
    private var objectFit: String? = "contain"
    private var currentSrc: String? = null
    // Keep the enhanced flag distinct from parsing success. Bad payloads must never
    // start the legacy data source or authorize a download by retrying play().
    private var enhanced = false
    private var sources: HostMediaSources? = null
    // Remain protected even when validation fails or the session has closed.
    // No retry may reinterpret this URL as a public source.
    private var protectedSource = false
    private var protectedSession: HostClearKeySession? = null
    private fun closeProtectedSession() {
        val old = protectedSession
        protectedSession = null
        old?.close()
        if (fallbackQuality?.authorization != null) discardFallback()
    }
    private fun missingSource() = enhanced && sources == null && protectedSession == null
    private var activePlaybackId: String? = null
    // Keep only a scoped digest and transport state, never a credential or a media source.
    private data class Mp4Resume(val key: String, val position: Long, val playing: Boolean)
    private var previousMp4: Mp4Resume? = null
    internal val sourceIndex: Int get() = sources?.index ?: 0
    internal val splitActive: Boolean get() = sources?.audio != null
    private var hasFiredFirstFrame: Boolean = false
    private var isExplicitlyStopped: Boolean = false
    private var isBuffering: Boolean = false
    private var suppressNextPlayingForLoop: Boolean = false
    private var suppressNextPaused: Boolean = false
    @Volatile
    private var isReleased: Boolean = false
    @Volatile
    private var cachedDurationMs: Long = 0
    @Volatile
    private var cachedCurrentPositionMs: Long = 0
    @Volatile
    private var cachedIsPlaying: Boolean = false
    private val quality by lazy {
        VideoQualityController(player, controls, mainHandler, ::replaceQuality, ::restoreQuality,
            { reason -> failPlayback(-1, "$reason: 视频暂时无法播放") }).also { controller ->
            controller.event = { name, id, token, code -> onQualityEvent?.invoke(name, id, token, code) }
        }
    }
    var onQualityEvent: ((String, String, String?, String?) -> Unit)? = null
    fun updateQualityMenu(raw: String?) = runOnMainThread {
        if (!protectedSource || (protectedSession != null && activePlaybackId != null)) quality.updateMenu(raw)
    }
    fun qualityCommand(request: JSONObject, reply: QualityReply) {
        if (isReleased) return reply(null, "closed")
        if (protectedSource && (protectedSession == null || activePlaybackId == null)) return reply(null, "unavailable")
        quality.command(request, reply)
    }

    private val playerListener: Player.Listener by lazy { createPlayerListener() }

    // A borrowed session drives this exact player. It may not create a source,
    // relax a network grant, or start another decoder.
    private val remote = OnlineVideo(session::publishVideo, ::controlAllowed,
        { player.currentPosition }, { player.duration }, { player.isPlaying }) { cmd ->
        when (cmd.op) {
            "play" -> play()
            "pause" -> { onHostInterrupted("native pause"); pause() }
            "seek" -> {
                require(player.isCurrentMediaItemSeekable && cmd.position <= player.duration)
                seek(cmd.position)
            }
            "speed" -> { speed = cmd.value; applySpeed() }
            "volume" -> setVolume(cmd.value)
        }
    }

    private fun controlAllowed(): Boolean {
        if (isReleased || isExplicitlyStopped || !hasFiredFirstFrame || playbackError != null ||
            !playerView.isShown || player.mediaItemCount == 0) return false
        return runCatching {
            session.requireMediaPlayback()
            if (protectedSource) {
                checkNotNull(protectedSession)
                session.checkControlSource(HostMediaSource(requireNotNull(currentSrc), emptyMap(), null))
            } else if (enhanced) {
                val plan = requireNotNull(sources)
                session.checkControlSource(plan.current)
                plan.audio?.let(session::checkControlSource)
            } else session.validateMediaUrl(requireNotNull(currentSrc))
        }.isSuccess
    }

    private fun isOnMainThread(): Boolean = Looper.myLooper() == mainHandler.looper

    private fun runOnMainThread(allowAfterRelease: Boolean = false, action: () -> Unit) {
        if (!allowAfterRelease && isReleased) {
            return
        }
        if (isOnMainThread()) {
            if (allowAfterRelease || !isReleased) {
                action()
            }
            return
        }
        mainHandler.post {
            if (allowAfterRelease || !isReleased) {
                action()
            }
        }
    }

    private fun notifyCallback(action: LynxVideoPlayable.Callback.() -> Unit) {
        runOnMainThread {
            callback?.action()
        }
    }

    private fun refreshPlaybackSnapshot() {
        cachedDurationMs = player.duration.coerceAtLeast(0)
        cachedCurrentPositionMs = player.currentPosition.coerceAtLeast(0)
        cachedIsPlaying = player.isPlaying && player.playbackState != Player.STATE_ENDED
    }

    private fun updateControls() {
        if (libraryRevision != VideoLibrary.revision.get()) refreshTracks()
        controls.update(HostVideoControls.Snapshot(player.isPlaying, player.playWhenReady && player.playbackState != Player.STATE_ENDED,
            player.playWhenReady && (isBuffering || startupPending), cachedCurrentPositionMs,
            cachedDurationMs, player.bufferedPosition.coerceAtLeast(0), speed, muted,
            player.playbackState == Player.STATE_ENDED, playbackError))
    }

    private fun finishStartup() { startupPending=false; mainHandler.removeCallbacks(startupDeadline) }
    private fun failPlayback(code: Int, message: String) {
        remote.retire()
        finishStartup(); isBuffering=false
        val reason = message.substringBefore(':')
        if (quality.playbackFailed(reason)) return
        if (protectedSource) {
            closeProtectedSession()
            hasFiredFirstFrame = false
            player.pause()
            player.stop()
            player.clearMediaItems()
        }
        if (fallbackQuality != null) {
            // Neither the requested source nor its fallback could be authorized or prepared.
            fallbackQuality = null
            player.pause()
            player.stop()
            player.clearMediaItems()
            sources = null
            currentSrc = null
            controls.showDownloadButton(false)
        }
        previousMp4 = if (splitActive && reason in setOf("video_error", "timeout", "network_error")) {
            // Until the new quality renders, the last good position belongs to the MP4.
            previousMp4?.let { state ->
                state.copy(position = if (hasFiredFirstFrame) player.currentPosition.coerceAtLeast(0) else state.position,
                    playing = player.playWhenReady)
            }
        } else null
        if (previousMp4 == null) activePlaybackId = null
        if (splitActive) {
            // The pair is atomic. A denied or failed leg invalidates both;
            // a subsequent play() cannot silently start the bare video URL.
            sources = null
            player.pause()
            player.stop()
            player.clearMediaItems()
            hasFiredFirstFrame = false
        }
        mainHandler.removeCallbacks(controlsTick)
        playbackError=when(reason) {
            "consent_required", "session_revoked" -> "请在小程序权限中允许网络访问后重试"
            "not_declared" -> "此小程序未申请网络能力"
            "host_not_allowed" -> "视频域名未获准，请检查应用网络配置"
            "blocked_address" -> "视频域名未获授权或没有可用地址"
            "timeout" -> "视频连接超时，请重试"
            "background" -> "已暂停，请回到前台重试"
            else -> "视频暂时无法播放，请重试"
        }
        refreshPlaybackSnapshot(); updateControls()
        notifyCallback { onError(code, message) }
    }

    private fun <T> readPlayerState(cachedValue: T, read: () -> T): T =
        if (!isReleased && isOnMainThread()) {
            read()
        } else {
            cachedValue
        }

    private fun requireSelectedTracks(): Boolean {
        if (missingSource()) return false
        if (!splitActive) return true
        val tracks = player.currentTracks
        if (tracks.isTypeSelected(C.TRACK_TYPE_VIDEO) && tracks.isTypeSelected(C.TRACK_TYPE_AUDIO)) return true
        failPlayback(-1, "video_error: 分轨媒体缺少可用的音轨或视频轨")
        return false
    }

    private fun createPlayerListener(): Player.Listener = object : Player.Listener {
        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            if (!isReleased && !enhanced) quality.tracks(tracks)
        }

        override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
            controls.videoSize(videoSize.width, videoSize.height, videoSize.pixelWidthHeightRatio)
        }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!isReleased && !playWhenReady) {
                remote.emit("paused", true)
                session.watch?.takeIf { it.player === this@HostVideoView }?.interruptPlayback()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (isReleased) {
                return
            }
            refreshPlaybackSnapshot()
            when (playbackState) {
                Player.STATE_READY -> {
                    if (!requireSelectedTracks()) return
                    remote.emit("ready")
                    isBuffering = false
                    if (hasFiredFirstFrame) finishStartup()
                }
                Player.STATE_ENDED -> {
                    remote.emit("ended", true)
                    session.watch?.takeIf { it.player === this@HostVideoView }?.interruptPlayback()
                    if (loop) {
                        notifyCallback { onLooped() }
                        suppressNextPlayingForLoop = true
                        suppressNextPaused = true
                        player.seekTo(0)
                        player.play()
                        refreshPlaybackSnapshot()
                    } else {
                        notifyCallback { onEnded() }
                    }
                }
                Player.STATE_BUFFERING -> {
                    remote.emit("buffering")
                    isBuffering = true
                    val bufferedMs = if (player.bufferedPosition == C.TIME_UNSET) {
                        player.currentPosition
                    } else {
                        player.bufferedPosition
                    }
                    notifyCallback { onBuffering(bufferedMs.coerceAtLeast(0)) }
                }
            }
            updateControls()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isReleased) {
                return
            }
            bullets?.resync()
            refreshPlaybackSnapshot()
            updateControls()
            if (isPlaying) {
                if (!requireSelectedTracks()) return
                remote.emit("playing")
                if (suppressNextPlayingForLoop) {
                    suppressNextPlayingForLoop = false
                    return
                }
                notifyCallback { onPlaying() }
            } else {
                if (suppressNextPaused) {
                    suppressNextPaused = false
                } else if (!isExplicitlyStopped && !player.playWhenReady && player.playbackState != Player.STATE_ENDED) {
                    // Buffering/audio suppression can stop rendered playback while play intent remains active.
                    notifyCallback { onPaused() }
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (isReleased || missingSource()) {
                return
            }
            val policyCode = generateSequence<Throwable>(error) { it.cause }
                .take(8).mapNotNull { it.message?.substringBefore(':') }
                .firstOrNull { it in setOf("closed", "background", "consent_required", "not_declared",
                    "invalid_url", "host_not_allowed", "workbench-blocked", "blocked_address", "session_revoked") }
            if (policyCode == null && recoverable(error.errorCode) && switchBackup()) return
            if (!protectedSource && policyCode == null && quality.recoverAdaptive()) return
            // Neither signed source URLs nor the network stack's exception text
            // belong in enhanced playback events.
            val errorMsg = when {
                policyCode == "workbench-blocked" -> "blocked_address: 目标域名未获授权或没有可用地址"
                policyCode != null -> "$policyCode: 视频请求被拒绝"
                enhanced -> "video_error: 视频暂时无法播放"
                else -> error.message ?: "Unknown playback error"
            }
            failPlayback(error.errorCode, errorMsg)
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            if (isReleased) {
                return
            }
            analysis.epoch++
            remote.emit("seeked", true)
            clearComments()
            if(session.watch?.player===this@HostVideoView) {
                session.watch?.positionChanged()
            }
        }

        override fun onRenderedFirstFrame() {
            if (isReleased || !requireSelectedTracks()) {
                return
            }
            refreshPlaybackSnapshot()
            finishStartup()
            poster.visibility=View.GONE
            updateControls()
            if (!hasFiredFirstFrame) {
                hasFiredFirstFrame = true
                discardFallback()
                quality.firstFrame()
                val durationMs = cachedDurationMs
                notifyCallback { onFirstFrame(durationMs) }
            }
            remote.ready()
        }
    }

    init {
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val renderersFactory = DefaultRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)

        player = ExoPlayer.Builder(context, renderersFactory)
            .setLooper(mainHandler.looper)
            .setAudioAttributes(audioAttributes, true)
            .setMediaSourceFactory(DefaultMediaSourceFactory(session.playbackFactory()))
            .build()

        runOnMainThread {
            playerView.player = player
            playerView.useController = false
            playerView.overlayFrameLayout?.addView(poster, FrameLayout.LayoutParams(-1,-1))
            applyObjectFit()
            applyVolume()
            applySpeed()
            player.addListener(playerListener)
            refreshPlaybackSnapshot()
            mainHandler.post(controlsTick)
        }
    }

    // Lynx constructs the Android view from its superclass constructor. Attach only after
    // HostVideoUI's handler and command queue have finished initializing.
    private var bullets:WatchOverlay?=null
    private fun overlay() = bullets ?: WatchOverlay(context,{
        if (!isReleased && player.isPlaying) player.playbackParameters.speed else 0f
    }) { getCurrentPosition() }.also {
        playerView.overlayFrameLayout?.addView(it,FrameLayout.LayoutParams(-1,-1))
        bullets = it
    }
    fun setDanmaku(cues: List<BulletCue>) = runOnMainThread {
        if (cues.isNotEmpty() || bullets != null) overlay().replace(cues)
    }
    private var watchBar:android.widget.LinearLayout?=null
    val watchFullscreen get()=controls.isFullscreen
    fun comment(text:String,role:Boolean=false) { bullets?.send(text,role) }
    fun commentsVisible(show:Boolean) { bullets?.apply { clear(); visibility=if(show) View.VISIBLE else View.GONE } }
    fun clearComments() { bullets?.clear() }
    private fun preparationKey() = activePlaybackId?.let { session.videoKey("episode:$it") }
    internal fun watchSourceKey(): String? {
        if (isReleased || isExplicitlyStopped || playbackError != null || protectedSource) return null
        val src = currentSrc?.takeIf { it.isNotBlank() } ?: return null
        return preparationKey() ?: session.videoKey(src)
    }
    internal fun preparationKeys() = if (protectedSource) null else (sources?.downloadable?.src ?: currentSrc)?.let {
        session.videoKey(it) to preparationKey()
    }
    fun watchFrame() = runCatching {
        val view=playerView.videoSurfaceView as? android.view.TextureView
        if(enhanced || !hasFiredFirstFrame || view==null || !view.isAvailable) null
        else view.getBitmap(320,(320f*view.height/view.width.coerceAtLeast(1)).toInt().coerceIn(100,480))
    }.getOrNull()
    fun watchContext()=if (protectedSource) JSONObject() else JSONObject().put("positionMs",player.currentPosition).put("playing",player.isPlaying)
        .put("subtitle",player.currentCues.cues.mapNotNull { it.text }.joinToString(" ").take(300))
        .put("audio",analysis.watchFeatures(player.currentPosition))
    private fun updateWatchBar(full:Boolean) {
        if(full && session.watch?.player===this) controls.mountFullscreenAvatar(session.avatar)
        watchBar?.visibility=if(full && !protectedSource) View.VISIBLE else View.GONE
    }
    fun watchActive(enabled:Boolean) {
        if (protectedSource) {
            session.watch?.detach(this)
            watchBar?.visibility = View.GONE
            return
        }
        if(!enabled) bullets?.clearRole()
        analysis.enable(!enhanced && (analysisRequested ||
            enabled && currentSrc?.substringBefore('?')?.endsWith(".mp4",true)==true))
        overlay()
        if(watchBar!=null) return
        watchBar=android.widget.LinearLayout(context).apply {
            fun button(label:String, action:()->Unit) {
                addView(android.widget.TextView(context).apply {
                    text=label; setTextColor(-1); setPadding(24,12,24,12); setOnClickListener { action() }
                })
            }
            button("陪看") { session.watch?.configure() }
            button("发弹幕") { session.watch?.fullscreenInput(true) }
            button("聊天") { session.watch?.let { if(it.enabled) it.openChat() else it.configure() } }
        }.also { controls.addWatchControls(it) }
        updateWatchBar(controls.isFullscreen)
    }
    fun attachToSession() { session.registerMedia(this); if (!protectedSource) session.watch?.attach(this) }

    fun getPlayerView(): View = controls

    fun setControls(value: Boolean) = runOnMainThread { controls.setControls(value) }
    fun setTitle(value: String?) = runOnMainThread { controls.setTitle(value) }
    fun setShowFullscreen(value: Boolean) = runOnMainThread { controls.setShowFullscreen(value) }
    fun setShowRate(value: Boolean) = runOnMainThread { controls.setShowRate(value) }
    fun setProgressGesture(value: Boolean) = runOnMainThread { controls.setProgressGesture(value) }
    fun setFullscreen(value: Boolean, result: (Boolean) -> Unit) = runOnMainThread {
        if (value && runCatching { session.requireMediaPlayback() }.isFailure) result(false)
        else result(controls.setFullscreen(value))
    }

    fun setPoster(value: String?) = runOnMainThread {
        currentPoster=value
        loadPoster(value)
    }

    private fun loadPoster(value: String?) {
        val generation=++posterVersion
        poster.setImageDrawable(null); poster.visibility=View.GONE
        if (value.isNullOrBlank() || hasFiredFirstFrame) return
        fun display(src: String) {
            val file=runCatching { session.resolveImage(src) }.getOrNull() ?: return
            Thread({
                val bitmap=runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
                mainHandler.post {
                    if (isReleased || generation!=posterVersion || hasFiredFirstFrame ||
                        runCatching { session.requireMediaPlayback() }.isFailure) bitmap?.recycle()
                    else { poster.setImageBitmap(bitmap); poster.visibility=if(bitmap==null) View.GONE else View.VISIBLE }
                }
            }, "host-video-poster").start()
        }
        if (value.startsWith("phub-image://")) display(value)
        else session.prepareImage(value,null, Callback { args ->
            val response=runCatching { JSONObject(args.firstOrNull()?.toString().orEmpty()) }.getOrNull()
            val src=response?.optString("src").orEmpty()
            if (src.isNotEmpty()) runOnMainThread { if(generation==posterVersion && !hasFiredFirstFrame) display(src) }
        })
    }

    private var trackKey: String? = null
    private var libraryRevision = -1L
    private fun refreshTracks() {
        libraryRevision = VideoLibrary.revision.get()
        val key = trackKey ?: return
        val revision = libraryRevision
        VideoLibrary.readTracks(context.applicationContext, key) { tracks ->
            if (!isReleased && trackKey == key && revision == libraryRevision) controls.tracks(tracks)
        }
    }

    private fun watchMediaItem(src:String):MediaItem =
        MediaItem.Builder().setUri(src).setMimeType(session.mediaTypeFor(src)).build()

    private fun recoverable(code: Int) = when (code) {
        PlaybackException.ERROR_CODE_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> true
        else -> false
    }

    // Progressive MP4/M4A only. Never infer a playlist, share cache entries,
    // mix leg-specific headers or fall back to the uncredentialed source.
    private fun progressive(entry: HostMediaSource, peer: HostMediaSource?, mime: String): MediaSource {
        val data = sourceFactory?.invoke(entry) ?: run {
            val factory = OkHttpDataSource.Factory(session.mediaSourceClient(entry, peer))
            DataSource.Factory { HostVideoRangeSource(factory.createDataSource()) }
        }
        val item = MediaItem.Builder().setUri(entry.src).setMimeType(mime).build()
        return ProgressiveMediaSource.Factory(data, ExtractorsFactory {
            arrayOf(Mp4Extractor(), FragmentedMp4Extractor())
        }).createMediaSource(item)
    }

    private fun prepareSource(positionMs: Long = 0) {
        remote.retire()
        if (protectedSource) {
            val src = requireNotNull(currentSrc)
            val authorized = checkNotNull(protectedSession)
            val factory = DataSource.Factory { authorized.dataSource() }
            val item = MediaItem.Builder().setUri(src).setMimeType(MimeTypes.VIDEO_MP4).build()
            val source = ProgressiveMediaSource.Factory(factory, ExtractorsFactory {
                arrayOf(Mp4Extractor(), FragmentedMp4Extractor())
            }).createMediaSource(item)
            player.setMediaSource(source, positionMs)
        } else if (!enhanced) {
            player.setMediaItem(watchMediaItem(requireNotNull(currentSrc)), positionMs)
        } else {
            val plan = requireNotNull(sources)
            val entry = plan.current
            val audio = plan.audio
            session.checkMediaSource(entry)
            audio?.let(session::checkMediaSource)
            val video = progressive(entry, audio, MimeTypes.VIDEO_MP4)
            val media = if (audio == null) video else {
                // One clock and one timeline control pause, speed and seek for
                // both legs. Clip to the shorter duration and align period offsets.
                MergingMediaSource(true, true,
                    FilteringMediaSource(video, C.TRACK_TYPE_VIDEO),
                    FilteringMediaSource(progressive(audio, entry, MimeTypes.AUDIO_MP4), C.TRACK_TYPE_AUDIO))
            }
            player.setMediaSource(media, positionMs)
        }
        player.prepare()
    }

    private fun scheduleStartup() {
        startupPending = true
        mainHandler.removeCallbacks(startupDeadline)
        mainHandler.postDelayed(startupDeadline, 15000)
    }

    private fun switchBackup(): Boolean {
        val plan = sources ?: return false
        if (isExplicitlyStopped || isReleased) return false
        val position = player.currentPosition.coerceAtLeast(0)
        val playing = player.playWhenReady
        return try {
            session.requireMediaPlayback()
            if (!plan.advance(session::checkMediaSource)) return false
            controls.showDownloadButton(plan.downloadable != null)
            finishStartup()
            prepareSource(position)
            player.playWhenReady = playing
            if (playing) scheduleStartup()
            true
        } catch (_: Exception) {
            false
        }
    }

    // Only keep the last approved plan during preparation. A retry checks the grants again.
    private class ResumeSource(val src: String, val plan: HostMediaSources?, val position: Long,
                               val authorization: HostClearKeySession? = null)

    private fun discardFallback() {
        val previous = fallbackQuality
        fallbackQuality = null
        previous?.authorization?.takeUnless { it === protectedSession }?.close()
    }

    private fun authorizedSource(src: String, kid: String, key: String): HostClearKeySession {
        check(HostClearKeySession.supported)
        val url = session.validateMediaUrl(src)
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null)
        val entry = HostMediaSource(src, emptyMap(), null)
        session.checkMediaSource(entry)
        val owner = session
        return HostClearKeySession(src, kid, key, owner.mediaSourceClient(entry)) {
            owner.requireMediaPlayback()
            owner.checkMediaSource(entry)
        }
    }
    private var fallbackQuality: ResumeSource? = null
    private var interruptedPosition: Long? = null

    private fun interruptQuality(background: Boolean) {
        quality.cancel()
        val original = fallbackQuality ?: return
        fallbackQuality = null
        // Do not prepare or start analysis in the background. play() must re-check authorization.
        player.stop()
        player.clearMediaItems()
        bindQuality(original, false)
        interruptedPosition = if (background) original.position else null
    }

    private fun replaceQuality(request: JSONObject) {
        require(hasFiredFirstFrame && !isExplicitlyStopped && playbackError == null)
        val src = request.get("src") as String
        val pair = qualityAuthorization(request, protectedSource)
        if (pair != null) {
            session.requireMediaPlayback()
            val position = player.currentPosition.coerceAtLeast(0)
            val previous = ResumeSource(requireNotNull(currentSrc), null, position, checkNotNull(protectedSession))
            val next = authorizedSource(src, pair.kid, pair.key)
            fallbackQuality = previous
            activateProtectedQuality(ResumeSource(src, null, position, next))
            return
        }
        val raw = if (request.has("mediaSources")) request.get("mediaSources") as String else null
        val tracks = if (request.has("mediaTracks")) request.get("mediaTracks") as String else null
        val plan = if (raw == null && tracks == null) null else HostMediaSources.forPlayer(raw, tracks, src)
        val position = player.currentPosition.coerceAtLeast(0)
        val previous = ResumeSource(requireNotNull(currentSrc), sources, position)
        activateQuality(ResumeSource(src, plan, position)) { fallbackQuality = previous }
    }

    private fun restoreQuality() {
        val previous = fallbackQuality ?: return // rejected before the current source was changed
        if (protectedSource) {
            session.requireMediaPlayback()
            session.checkMediaSource(HostMediaSource(previous.src, emptyMap(), null))
            val failed = protectedSession
            try {
                activateProtectedQuality(previous)
            } finally {
                if (failed !== protectedSession) failed?.close()
            }
        } else activateQuality(previous) {}
        fallbackQuality = null
    }

    private fun activateProtectedQuality(source: ResumeSource) {
        protectedSession = checkNotNull(source.authorization)
        currentSrc = source.src
        hasFiredFirstFrame = false
        finishStartup()
        // Use the same player and surface. Preserve speed, pause state and position.
        prepareSource(source.position)
        if (player.playWhenReady) scheduleStartup()
        refreshPlaybackSnapshot()
        updateControls()
    }

    private fun activateQuality(source: ResumeSource, validated: () -> Unit) {
        check(!protectedSource)
        session.requireMediaPlayback()
        if (source.plan == null) session.validateMediaUrl(source.src)
        else source.plan.checkAll(session::checkMediaSource)
        validated()
        finishStartup()
        previousMp4 = null
        bindQuality(source, true)
        // Replacing the media item on the same player preserves playWhenReady, speed and surface.
        prepareSource(source.position)
        if (player.playWhenReady) scheduleStartup()
        refreshPlaybackSnapshot()
        updateControls()
    }

    private fun bindQuality(source: ResumeSource, analyze: Boolean) {
        remote.retire()
        hasFiredFirstFrame = false
        enhanced = source.plan != null
        currentSrc = source.src
        sources = source.plan
        controls.showDownloadButton(!enhanced || source.plan?.downloadable != null)
        controls.tracks(emptyList())
        trackKey = if (enhanced) null else session.videoKey(source.src)
        refreshTracks()
        if (!analyze) analysis.enable(false)
        analysis.source(source.src.takeUnless { enhanced })
        if (analyze) analysis.enable(analysisRequested && !enhanced)
        session.watch?.takeIf { it.player === this }?.sourceChanged(sameMedia = activePlaybackId != null)
    }

    override fun setSrc(src: String?) = setSources(src, null)

    fun setSources(src: String?, raw: String?, tracks: String? = null, playbackId: String? = null,
                   qualityMenu: String? = null, keyHex: String? = null, kidHex: String? = null,
                   analyze: Boolean = analysisRequested) {
        runOnMainThread {
            remote.retire()
            closeProtectedSession()
            val wasProtected = protectedSource
            protectedSource = keyHex != null || kidHex != null ||
                (wasProtected && src != null && src == currentSrc)
            analysisRequested = analyze
            interruptedPosition = null
            quality.reset(qualityMenu)
            fallbackQuality = null
            // A stable ID explicitly identifies alternate encodings of one title.
            // URLs change between qualities and cannot establish this identity.
            val sameTitle = !wasProtected && !protectedSource && activePlaybackId != null &&
                activePlaybackId == playbackId && !isExplicitlyStopped
            val identityChanged = activePlaybackId != null && !sameTitle
            if (!sameTitle) bullets?.apply { clear(); replace(emptyList()) }
            val switching = sameTitle && sources != null && (raw != null || tracks != null) &&
                playbackError == null && player.playbackState != Player.STATE_ENDED
            // A failed split never opens the plain URL itself. The app must
            // resubmit the same MP4 under the same ID, with fresh authorization.
            val restore = previousMp4?.takeIf {
                sameTitle && sources == null && playbackError != null &&
                    raw != null && tracks == null && src != null && session.videoKey(src) == it.key
            }
            val position = restore?.position ?: if (switching) player.currentPosition.coerceAtLeast(0) else 0L
            val resume = restore?.playing ?: (switching && player.playWhenReady)
            previousMp4 = when {
                !switching || tracks == null -> null
                splitActive -> previousMp4?.copy(position = position, playing = resume)
                hasFiredFirstFrame -> currentSrc?.let { Mp4Resume(session.videoKey(it), position, resume) }
                else -> null
            }
            activePlaybackId = null
            enhanced = protectedSource || raw != null || tracks != null
            sources = null
            controls.showDownloadButton(!enhanced)
            if (protectedSource || wasProtected) {
                waveMode(requestedWaveMode)
                waveButton(requestedWaveButton)
            }
            controls.tracks(emptyList())
            trackKey = src?.takeUnless { enhanced }?.let { session.videoKey(it) }
            refreshTracks()
            if (!analysisRequested || enhanced) analysis.enable(false)
            analysis.source(src?.takeUnless { enhanced })
            if (protectedSource) {
                session.watch?.detach(this)
                watchBar?.visibility = View.GONE
            } else if ((currentSrc!=src || enhanced || identityChanged) && session.watch?.player===this) {
                session.watch?.sourceChanged(sameMedia = sameTitle)
            }
            currentSrc = src
            if (session.watch?.player===this) watchActive(session.watch?.enabled==true)
            else if (analysisRequested && !enhanced) analysis.enable(true)
            finishStartup()
            playbackError=null
            isBuffering=false
            if (!switching) controls.interrupt()
            posterVersion++
            poster.setImageDrawable(null)
            poster.visibility=View.GONE
            hasFiredFirstFrame = false
            isExplicitlyStopped = false
            suppressNextPlayingForLoop = false
            suppressNextPaused = suppressNextPaused || player.isPlaying
            player.pause()
            player.stop()
            player.clearMediaItems()
            cachedCurrentPositionMs = 0
            if (src.isNullOrEmpty()) {
                if (enhanced) failPlayback(-1, "invalid_url: 视频源无效")
                refreshPlaybackSnapshot()
                return@runOnMainThread
            }
            try {
                session.requireMediaPlayback()
                if (protectedSource) {
                    check(HostClearKeySession.supported)
                    require(raw == null && tracks == null && !analysisRequested)
                    val hex = Regex("[0-9a-fA-F]{32}")
                    require(keyHex != null && hex.matches(keyHex) && kidHex != null && hex.matches(kidHex))
                    activePlaybackId = HostMediaSources.playbackIdentity(playbackId)
                    require(qualityMenu == null || (activePlaybackId != null && VideoQualityMenu.parse(qualityMenu) != null))
                    protectedSession = authorizedSource(src, kidHex, keyHex)
                } else if (enhanced) {
                    val plan = HostMediaSources.forPlayer(raw, tracks, src)
                    plan.checkAll(session::checkMediaSource)
                    sources = plan
                    controls.showDownloadButton(plan.downloadable != null)
                    activePlaybackId = HostMediaSources.playbackIdentity(playbackId)
                } else {
                    session.validateMediaUrl(src)
                    if (qualityMenu != null) activePlaybackId = HostMediaSources.playbackIdentity(playbackId)
                }
                prepareSource(position)
                if (resume) {
                    player.play()
                    scheduleStartup()
                    mainHandler.removeCallbacks(controlsTick)
                    mainHandler.post(controlsTick)
                }
            } catch (error: Exception) {
                failPlayback(-1, sourceError(error))
                return@runOnMainThread
            }
            refreshPlaybackSnapshot()
            updateControls()
            loadPoster(currentPoster)
        }
    }

    override fun setLoop(loop: Boolean) {
        runOnMainThread {
            this.loop = loop
            // Always use REPEAT_MODE_OFF and handle looping manually in onPlaybackStateChanged
            // so that STATE_ENDED fires and we can dispatch onEnded / onLooped events.
            player.repeatMode = Player.REPEAT_MODE_OFF
        }
    }

    override fun setVolume(volume: Float) {
        runOnMainThread {
            this.volume = volume.coerceIn(0f, 1f)
            applyVolume()
        }
    }

    override fun setMuted(muted: Boolean) {
        runOnMainThread {
            this.muted = muted
            applyVolume()
        }
    }

    private fun applyVolume() {
        val effectiveVolume = if (muted) 0f else volume
        player.volume = effectiveVolume
        updateControls()
    }

    override fun setSpeed(speed: Float) {
        runOnMainThread {
            this.speed = speed.coerceIn(0.1f, 2.0f)
            applySpeed()
        }
    }

    private fun applySpeed() {
        bullets?.resync()
        player.setPlaybackSpeed(speed)
        updateControls()
    }

    override fun setObjectFit(objectFit: String?) {
        runOnMainThread {
            this.objectFit = objectFit
            applyObjectFit()
        }
    }

    private fun applyObjectFit() {
        playerView.resizeMode = when (objectFit) {
            "cover" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            "fill" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }

    private fun sourceError(error: Exception): String {
        if (!enhanced && error is java.io.IOException) return error.message ?: "Media request denied"
        val code = error.message?.substringBefore(':')?.takeIf {
            it in setOf("closed", "background", "consent_required", "not_declared", "invalid_url",
                "host_not_allowed", "blocked_address", "session_revoked")
        } ?: "invalid_url"
        return "$code: 视频源无效或未授权"
    }

    override fun play() {
        runOnMainThread {
            try {
                session.requireMediaPlayback()
                if (protectedSource) {
                    checkNotNull(protectedSession)
                    session.checkMediaSource(HostMediaSource(requireNotNull(currentSrc), emptyMap(), null))
                } else if (enhanced) {
                    val plan = requireNotNull(sources)
                    session.checkMediaSource(plan.current)
                    plan.audio?.let(session::checkMediaSource)
                } else session.validateMediaUrl(currentSrc.orEmpty())
                if (player.mediaItemCount == 0 && !currentSrc.isNullOrEmpty()) {
                    prepareSource(interruptedPosition ?: 0)
                    interruptedPosition = null
                    analysis.enable(analysisRequested && !enhanced)
                }
                else if (player.playbackState == Player.STATE_IDLE) player.prepare()
                else if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
            } catch (error: Exception) {
                failPlayback(-1, sourceError(error))
                return@runOnMainThread
            }
            analysis.resume()
            isExplicitlyStopped = false
            playbackError=null
            player.play()
            if (player.playbackState != Player.STATE_READY || !hasFiredFirstFrame) scheduleStartup()
            mainHandler.removeCallbacks(controlsTick)
            mainHandler.post(controlsTick)
            refreshPlaybackSnapshot()
            updateControls()
        }
    }

    override fun pause() {
        runOnMainThread {
            finishStartup()
            if (sources == null) previousMp4 = previousMp4?.copy(playing = false)
            // Always acknowledge pause, including startup/buffering/already-paused states.
            // Suppress the player's matching transition so the public event fires once.
            suppressNextPaused = suppressNextPaused || player.isPlaying
            player.pause()
            refreshPlaybackSnapshot()
            updateControls()
            notifyCallback { onPaused() }
        }
    }

    override fun stop() {
        runOnMainThread {
            remote.retire()
            closeProtectedSession()
            interruptQuality(false)
            interruptedPosition = null
            isExplicitlyStopped = true
            session.watch?.takeIf { it.player === this }?.sourceChanged()
            previousMp4 = null
            finishStartup()
            suppressNextPaused = suppressNextPaused || player.isPlaying
            player.pause()
            player.stop()
            player.clearMediaItems()
            cachedCurrentPositionMs = 0
            refreshPlaybackSnapshot()
            updateControls()
            notifyCallback { onStopped() }
        }
    }

    override fun seek(positionMs: Long) {
        runOnMainThread {
            val targetPositionMs = if (cachedDurationMs>0) positionMs.coerceIn(0,cachedDurationMs) else positionMs.coerceAtLeast(0)
            player.seekTo(targetPositionMs)
            cachedCurrentPositionMs = targetPositionMs
            updateControls()
        }
    }

    override fun getDuration(): Long =
        readPlayerState(cachedDurationMs) {
            player.duration.coerceAtLeast(0).also { cachedDurationMs = it }
        }

    override fun getCurrentPosition(): Long =
        readPlayerState(cachedCurrentPositionMs) {
            player.currentPosition.coerceAtLeast(0).also { cachedCurrentPositionMs = it }
        }

    override fun isPlaying(): Boolean =
        readPlayerState(cachedIsPlaying) {
            (player.isPlaying && player.playbackState != Player.STATE_ENDED).also {
                cachedIsPlaying = it
            }
        }

    override fun setCallback(callback: LynxVideoPlayable.Callback?) {
        if (callback == null) {
            this.callback = null
        }
        runOnMainThread {
            this.callback = callback
        }
    }

    override fun onHostBackground() {
        runOnMainThread {
            remote.retire()
            closeProtectedSession()
            interruptQuality(true)
            analysis.reset()
            previousMp4 = null
            onHostInterrupted("background")
            controls.interrupt()
            posterVersion++
            poster.setImageDrawable(null)
            poster.visibility=View.GONE
            pause()
            mainHandler.removeCallbacks(controlsTick)
            player.stop()
            if (protectedSource) player.clearMediaItems()
            refreshPlaybackSnapshot()
        }
    }

    override fun onNetworkRevoked() {
        runOnMainThread {
            remote.retire()
            closeProtectedSession()
            quality.cancel()
            fallbackQuality = null
            analysis.reset()
            sources = null
            previousMp4 = null
            activePlaybackId = null
            onHostInterrupted("network permission revocation")
            controls.interrupt()
            posterVersion++
            poster.setImageDrawable(null)
            poster.visibility=View.GONE
            pause()
            player.stop()
            player.clearMediaItems()
            refreshPlaybackSnapshot()
            failPlayback(-1, "consent_required: 网络授权已撤销或能力会话已关闭")
        }
    }

    @Synchronized
    override fun release() {
        if (isReleased) {
            return
        }
        isReleased = true
        bullets?.apply { clear(); replace(emptyList()) }
        session.unregisterMedia(this)
        callback = null
        runOnMainThread(allowAfterRelease = true) {
            remote.retire()
            closeProtectedSession()
            quality.cancel()
            fallbackQuality = null
            sources = null
            previousMp4 = null
            activePlaybackId = null
            finishStartup()
            mainHandler.removeCallbacks(controlsTick)
            posterVersion++
            poster.setImageDrawable(null)
            analysis.reset()
            session.watch?.detach(this)
            controls.release()
            player.removeListener(playerListener)
            playerView.player = null
            player.clearVideoSurface()
            player.stop()
            player.clearMediaItems()
            player.release()
        }
    }
}
