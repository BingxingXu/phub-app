package com.mydeepdesign.phub

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import android.os.SystemClock
import android.view.ViewGroup
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicLong
import okio.buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Real host player and codecs. Only the progressive streams' byte transport is local. */
class SplitTracksDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val muxed = "https://video.example.org/original.mp4"
    private val video = "https://video.example.org/video.mp4"
    private val audio = "https://audio.example.org/audio.m4a"
    private val hosts = listOf("video.example.org", "audio.example.org")

    private fun note(message: String) =
        inst.sendStatus(0, Bundle().apply { putString("stream", "SplitTracks $message\n") })

    private fun <T> main(block: () -> T): T {
        val task = FutureTask<T> { block() }
        inst.runOnMainSync(task)
        return task.get()
    }

    private fun await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (!main(condition)) {
            if (SystemClock.elapsedRealtime() >= deadline) error("Timed out: $label")
            SystemClock.sleep(40)
        }
    }

    // Repackage the existing four-second AVC/AAC fixture without transcoding. Neither
    // source can satisfy both renderers by itself.
    private fun tracks(): Map<String, ByteArray> {
        val dir = File(inst.targetContext.cacheDir, "split-${UUID.randomUUID()}")
        check(dir.mkdir())
        try {
            val input = File(dir, "input.mp4")
            input.outputStream().use { out ->
                for (file in listOf("init.mp4", "fmp40.m4s", "fmp41.m4s")) {
                    inst.context.assets.open("video-test/$file").use { it.copyTo(out) }
                }
            }
            fun single(name: String, mime: String): ByteArray {
                val file = File(dir, name)
                input.extract { extractor ->
                    val track = (0 until extractor.trackCount).single {
                        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == mime
                    }
                    extractor.selectTrack(track)
                    val mux = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    try {
                        val index = mux.addTrack(extractor.getTrackFormat(track))
                        mux.start()
                        val buffer = ByteBuffer.allocateDirect(256 * 1024)
                        val info = MediaCodec.BufferInfo()
                        while (true) {
                            buffer.clear()
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) break
                            val sync = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                            info.set(0, size, extractor.sampleTime, if (sync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                            mux.writeSampleData(index, buffer, info)
                            if (!extractor.advance()) break
                        }
                        mux.stop()
                    } finally { mux.release() }
                }
                file.extract {
                    check(it.trackCount == 1 && it.getTrackFormat(0).getString(MediaFormat.KEY_MIME) == mime)
                    check(it.getTrackFormat(0).getLong(MediaFormat.KEY_DURATION) in 3_800_000L..4_300_000L)
                }
                return file.readBytes()
            }
            return mapOf(muxed to input.readBytes(), video to single("video.mp4", "video/avc"),
                audio to single("audio.m4a", "audio/mp4a-latm"))
        } finally { dir.deleteRecursively() }
    }

    private fun pair(audioUrl: String = audio, videoUrl: String = video): String {
        fun source(url: String, agent: String) = JSONObject().put("src", url)
            .put("headers", JSONObject().put("User-Agent", agent))
        return JSONObject().put("videoSrc", source(videoUrl, "fixture-video"))
            .put("audioSrc", source(audioUrl, "fixture-audio")).toString()
    }

    private class Playback(val session: HostCapabilitySession, val view: HostVideoView) {
        val player = HostVideoView::class.java.getDeclaredField("player")
            .apply { isAccessible = true }.get(view) as ExoPlayer
        private val failure = HostVideoView::class.java.getDeclaredField("playbackError").apply { isAccessible = true }
        val failed get() = failure.get(view) != null
    }

    private fun play(data: Map<String, ByteArray>, block: (Playback, Collection<String>) -> Unit) {
        check(BuildConfig.DEBUG && inst.targetContext.packageName.endsWith(".minigametest"))
        val opened = ConcurrentLinkedQueue<String>()
        launchRuntimeFixture().use { scenario ->
            lateinit var playback: Playback
            scenario.onActivity { activity ->
                val app = UUID.randomUUID().toString()
                val session = HostCapabilitySession(activity, HOST_GUEST, app, app, app,
                    hosts, false, false, preview = true,
                    appManifest = JSONObject().put("mediaDomains", JSONArray(hosts)))
                val view = HostVideoView(activity, session, sourceFactory = { entry ->
                    opened.add(entry.src)
                    val bytes = data.getValue(entry.src)
                    val agent = if (entry.src == audio) "fixture-audio" else "fixture-video"
                    check(entry.headers == mapOf("User-Agent" to agent) && entry.sessionId == null)
                    DataSource.Factory { ByteArrayDataSource(bytes) }
                }) {}
                view.attachToSession()
                view.setMuted(true)
                activity.addContentView(view.getPlayerView(), ViewGroup.LayoutParams(-1, -1))
                playback = Playback(session, view)
            }
            try {
                await("player attached") { playback.view.getPlayerView().isShown }
                block(playback, opened)
            } finally {
                main {
                    playback.view.release()
                    playback.session.close()
                }
            }
        }
    }

    private val qualityMenu = """{"current":"sd","options":[{"id":"sd","label":"360P"},{"id":"hd","label":"720P"}]}"""

    private fun Playback.currentQuality(): String {
        var value = ""
        view.qualityCommand(JSONObject().put("action","list")) { data, error ->
            check(error == null)
            value = JSONObject(requireNotNull(data)).optString("current")
        }
        return value
    }

    @Test fun truncatedRangesResumeOnlyForTheSameRepresentation() {
        fun exercise(replacement: String?, expected: Int) {
            val starts = mutableListOf<Long>()
            val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val start = request.header("Range")?.removePrefix("bytes=")?.substringBefore("-")?.toLong() ?: 0L
                starts.add(start)
                if (start > 0) assertEquals("\"original\"", request.header("If-Range"))
                val buffer = okio.Buffer().write(ByteArray(3) { (start + it).toByte() })
                val body = object : okhttp3.ResponseBody() {
                    val input = object : okio.ForwardingSource(buffer) {
                        override fun read(sink: okio.Buffer, byteCount: Long): Long {
                            if (buffer.exhausted()) throw java.net.ProtocolException("unexpected end of stream")
                            return super.read(sink, byteCount)
                        }
                    }.buffer()
                    override fun source() = input
                    override fun contentType(): okhttp3.MediaType? = null
                    override fun contentLength() = 9 - start
                }
                okhttp3.Response.Builder().protocol(okhttp3.Protocol.HTTP_1_1).request(request)
                    .code(206).message("Partial Content").header("Content-Range", "bytes $start-8/9")
                    .header("Content-Length", (9-start).toString())
                    .header("ETag", if (start == 0L) "\"original\"" else replacement ?: "\"original\"")
                    .body(body).build()
            }.build()
            val http = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(client).createDataSource()
            val input = HostVideoRangeSource(http)
            val bytes = ByteArray(9)
            var offset = 0
            try {
                input.open(androidx.media3.datasource.DataSpec(android.net.Uri.parse(muxed)))
                while (offset < bytes.size) {
                    val n = input.read(bytes, offset, bytes.size-offset)
                    check(n > 0)
                    offset += n
                }
            } catch (e: java.io.IOException) {
                if (replacement == null) throw e
            } finally { input.close() }
            assertEquals(expected, offset)
            assertArrayEquals(ByteArray(expected) { it.toByte() }, bytes.copyOf(expected))
            assertEquals(if (replacement == null) listOf(0L,3L,6L) else listOf(0L,3L), starts)
        }
        exercise(null, 9)
        exercise("\"another\"", 3)
    }

    @Test fun qualityRequestPreservesPausedPlayback() = exerciseQuality(false)
    @Test fun qualityFailureRollsBackPlayingSource() = exerciseQuality(true)

    @Test fun backgroundBeforeQualityFrameRestoresOriginalOnPlay() = exerciseQuality(false, true)

    private fun exerciseQuality(broken: Boolean, background: Boolean = false) {
        val files = tracks()
        val raw = JSONArray().put(JSONObject().put("src", muxed)
            .put("headers", JSONObject().put("User-Agent", "fixture-video"))).toString()
        play(if (broken) files + (audio to ByteArray(1024)) else files) { run, opened ->
            var token: String? = null
            var result: String? = null
            main {
                run.view.onQualityEvent = { name, _, key, _ -> if (name == "qualityrequest") token = key }
                run.view.setSources(muxed, raw, null, "fixture", qualityMenu)
                run.view.setSpeed(1.25f)
                run.view.play()
            }
            await("initial playback") { run.player.isPlaying && run.player.currentPosition >= 450 }
            val position = main {
                if (!broken) run.view.pause()
                val select = JSONObject().put("action","select").put("id","hd")
                run.view.qualityCommand(select) { _, error -> result = error ?: "ok" }
                val stale = requireNotNull(token)
                run.view.qualityCommand(select) { _, error -> result = error ?: "ok" }
                check(result == "cancelled" && token != stale)
                result = null
                val request = JSONObject().put("action","resolve").put("token", stale)
                    .put("src", video).put("mediaTracks",pair())
                run.view.qualityCommand(request) { _, error -> check(error == "cancelled") }
                check(run.currentQuality() == "sd" && !run.view.splitActive && opened.size == 1)
                val before = run.player.currentPosition
                run.view.qualityCommand(request.put("token", token)) { _, error -> check(error == null) }
                if (background) {
                    run.view.onHostBackground()
                    check(result == "cancelled")
                    run.view.play()
                }
                before
            }
            await("quality result and decoded frame") {
                check(!run.failed)
                result != null && run.player.playbackState == Player.STATE_READY
            }
            main {
                check(run.player.playbackParameters.speed == 1.25f)
                if (background) {
                    check(!run.view.splitActive && run.currentQuality() == "sd")
                    check(opened.count { it == muxed } == 2)
                    check(run.player.currentPosition >= position - 150)
                    return@main
                }
                check(run.player.playWhenReady == broken)
                check(run.view.splitActive == !broken)
                check(run.currentQuality() == if (broken) "sd" else "hd")
                check(result == if (broken) "video_error" else "ok")
                check(opened.count { it == muxed } == if (broken) 2 else 1)
                check(run.player.currentPosition in (position - 150)..(position + 500))
                note("quality result=$result paused=${!broken} before=$position after=${run.player.currentPosition}")
            }
        }
    }

    @Test fun hlsMasterAllowsManualSelectionAndAuto() = play(emptyMap()) { run, _ ->
        val dir = File(inst.targetContext.cacheDir, "hls-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            for (name in listOf("init.mp4","fmp40.m4s","fmp41.m4s","fmp4.m3u8")) {
                inst.context.assets.open("video-test/$name").use { input ->
                    File(dir,name).outputStream().use { input.copyTo(it) }
                }
            }
            File(dir,"fmp4.m3u8").copyTo(File(dir,"other.m3u8"))
            // Two declared heights over the same short fixture exercise selection, not picture quality.
            val playlist = File(dir,"master.m3u8").apply { writeText("""
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=640x360,CODECS="avc1.42c01e,mp4a.40.2"
                fmp4.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=1280x720,CODECS="avc1.42c01e,mp4a.40.2"
                other.m3u8
            """.trimIndent()) }
            main {
                run.player.setMediaSource(androidx.media3.exoplayer.hls.HlsMediaSource.Factory(
                    androidx.media3.datasource.FileDataSource.Factory()).createMediaSource(
                    androidx.media3.common.MediaItem.fromUri(android.net.Uri.fromFile(playlist))))
                run.player.prepare()
            }
            await("HLS tracks") { run.currentQuality() == "auto" }
            main {
                for (id in listOf("360","720","auto")) {
                    run.view.qualityCommand(JSONObject().put("action","select").put("id",id)) { _, error -> check(error == null) }
                    check(run.currentQuality() == id)
                    val overrides = run.player.trackSelectionParameters.overrides
                    if (id == "auto") check(overrides.isEmpty())
                    else overrides.values.single().let { check(it.mediaTrackGroup.getFormat(it.trackIndices.single()).height == id.toInt()) }
                }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun renderSeekAndRevoke() = play(tracks()) { run, opened ->
        val pts = AtomicLong(-1)
        var rendered = false
        main {
            run.player.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() { rendered = true }
            })
            run.player.setVideoFrameMetadataListener { timeUs, _, _, _ -> pts.set(timeUs) }
            run.view.setSources(video, null, pair())
            run.view.play()
        }
        await("both decoders and first video frame") {
            check(!run.failed)
            rendered && run.player.isPlaying && run.player.currentPosition > 250 &&
                (run.player.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0 &&
                (run.player.audioDecoderCounters?.renderedOutputBufferCount ?: 0) > 0 && pts.get() >= 0
        }
        assertEquals(setOf(video, audio), opened.toSet())
        main {
            val player = run.player
            check(run.view.splitActive && player.volume == 0f)
            check(player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO))
            check(player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO))
            check(player.videoSize.width == 144 && player.audioFormat?.sampleRate == 44100)
            check(player.duration in 3800L..4300L)
            note("AVC + AAC first frame, muted, durationMs=${player.duration}")
            run.view.pause()
            run.view.seek(2_000)
            run.view.play()
        }
        await("render after seek") {
            run.player.isPlaying && run.player.currentPosition in 2_200L..3_650L &&
                pts.get() >= 2_000_000 && kotlin.math.abs(pts.get() / 1000 - run.player.currentPosition) < 350
        }
        main {
            note("seekMs=${run.player.currentPosition} videoPtsMs=${pts.get()/1000}")
            run.session.revokeServiceAccess()
        }
        await("revoke stops both streams") {
            !run.view.splitActive && !run.player.isPlaying && run.player.mediaItemCount == 0 && run.failed
        }
        val before = opened.size
        main { run.view.play() }
        SystemClock.sleep(450)
        main { check(run.failed && run.player.mediaItemCount == 0 && !run.player.isPlaying) }
        assertEquals(before, opened.size)
        note("revoked; replay refused")
    }

    @Test fun replacementWhilePausedKeepsPosition() {
        // Different URI, identical encoded fixture. This checks replacement semantics, not a quality gain.
        val replacement = "https://video.example.org/replacement.mp4"
        val files = tracks()
        play(files + (replacement to files.getValue(video))) { run, opened ->
            main {
                run.view.setSources(video, null, pair(), playbackId = "fixture")
                run.view.play()
            }
            await("initial play") { run.player.isPlaying && run.player.currentPosition >= 600 }
            val pausedAt = main {
                run.view.pause()
                val position = run.player.currentPosition
                run.view.setSources(replacement, null, pair(videoUrl = replacement), playbackId = "fixture")
                position
            }
            await("replacement prepared") { run.player.playbackState == Player.STATE_READY }
            assertTrue(replacement in opened)
            main {
                check(!run.player.playWhenReady && kotlin.math.abs(run.player.currentPosition - pausedAt) < 150)
                check(run.player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO))
                run.view.play()
            }
            await("replacement resumed") { run.player.isPlaying && run.player.currentPosition > pausedAt + 250 }
            note("paused replacement retained positionMs=$pausedAt")
            main { run.view.setSources(video, null, pair(), playbackId = "different-title") }
            await("different title prepared") { run.player.playbackState == Player.STATE_READY }
            main { check(!run.player.playWhenReady && run.player.currentPosition < 150) }
            note("new title reset playback")
        }
    }

    private fun failAndReturn(paused: Boolean, denied: Boolean = false, newTitle: Boolean = false) {
        val files = tracks() + (audio to ByteArray(1024))
        val raw = JSONArray().put(JSONObject().put("src", muxed)
            .put("headers", JSONObject().put("User-Agent", "fixture-video"))).toString()
        play(files) { run, opened ->
            main {
                run.view.setSources(muxed, raw, playbackId = "fixture")
                run.view.play()
            }
            await("muxed playback before quality switch") {
                check(!run.failed)
                run.player.isPlaying && run.player.currentPosition >= 650 &&
                    (run.player.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0
            }
            val before = main {
                if (paused) run.view.pause()
                val position = run.player.currentPosition
                val tracks = if (denied) pair("https://outside.example.org/denied.m4a") else pair()
                run.view.setSources(video, null, tracks, playbackId = "fixture")
                position
            }
            await("split playback fully stopped") {
                run.failed && !run.view.splitActive && !run.player.isPlaying && run.player.mediaItemCount == 0
            }
            // A failure must never initiate a credential-free request on its own.
            assertEquals(1, opened.count { it == muxed })
            assertEquals(!denied, audio in opened)
            main { run.view.setSources(muxed, raw, playbackId = if (newTitle) "new-title" else "fixture") }
            await("MP4 submitted again without a second play command") {
                check(!run.failed)
                run.player.playbackState == Player.STATE_READY
            }
            main {
                val restored = run.player.currentPosition
                if (denied || newTitle) {
                    check(!run.player.playWhenReady && restored < 150)
                } else {
                    check(run.player.playWhenReady == !paused)
                    check(kotlin.math.abs(restored - before) < 300)
                }
                note("return paused=$paused denied=$denied newTitle=$newTitle before=$before restored=$restored")
            }
            if (!paused && !denied && !newTitle) {
                await("resumed MP4 advances") { run.player.isPlaying && run.player.currentPosition > before + 200 }
            }
        }
    }

    @Test fun splitFailureRestoresPlayingMp4() = failAndReturn(paused = false)
    @Test fun splitFailureRestoresPausedMp4() = failAndReturn(paused = true)
    @Test fun splitDenialDiscardsMp4State() = failAndReturn(paused = false, denied = true)
    @Test fun splitFailureDoesNotResumeAnotherTitle() = failAndReturn(paused = false, newTitle = true)

    @Test fun unavailableAudioDoesNotLeaveVideoPlaying() {
        val files = tracks().toMutableMap()
        files[audio] = ByteArray(1024)
        play(files) { run, opened ->
            main {
                run.view.setSources(video, null, pair())
                run.view.play()
            }
            await("corrupt audio rejected") { run.failed && !run.view.splitActive }
            assertTrue(audio in opened)
            main { check(!run.player.isPlaying && run.player.playbackState != Player.STATE_READY) }
            note("corrupt audio rejected")
        }
    }

    @Test fun unauthorizedAudioIsRejectedBeforeEitherStreamOpens() = play(emptyMap()) { run, opened ->
        main {
            run.view.setSources(video, null, pair("https://outside.example.org/audio.m4a"))
            check(run.failed && !run.view.splitActive && run.player.mediaItemCount == 0)
        }
        assertTrue(opened.isEmpty())
        note("undeclared audio denied before transport")
    }
}
