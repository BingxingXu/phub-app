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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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

    @Test fun resumeOnlyUnfinishedLocalTracksAfterInterruption() {
        val context = inst.targetContext
        val owner = "analysis-"+UUID.randomUUID()
        val dir = File(context.cacheDir,owner).apply { check(mkdirs()) }
        val primary = dir.resolve("video.mp4")
        val code = """// {"apiVersion":2,"id":"demo.scene","version":"1","name":"Scene","hook":"tracks.analyze","permissions":["video.tracks.read"],"inputs":["scene.description"],"intervalMs":10000,"output":{"id":"marker","name":"Marker","kind":"event"}}
export function createService(){return {methods:{analyze(input){
  if (input.frame || input.audio || input.tracks.some(t => t.endMs > input.endMs || t.track !== 'scene.description')) throw Error()
  return input.tracks.length ? {text:input.tracks[0].text} : {}
}}}}"""
        val plugin = VideoLibrary.install(context,owner,code)
        try {
            val input = dir.resolve("short.mp4").apply { writeBytes(tracks().getValue(video)) }
            // Reuse a sync frame every second. Exercise actual extraction and 20 analysis windows.
            input.extract { reader ->
                reader.selectTrack(0)
                val bytes = ByteBuffer.allocateDirect(256*1024)
                val size = reader.readSampleData(bytes,0)
                check(size > 0 && reader.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                val mux = MediaMuxer(primary.path,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                try {
                    val index = mux.addTrack(reader.getTrackFormat(0))
                    mux.start()
                    repeat(200) { i ->
                        val info = MediaCodec.BufferInfo().apply {
                            set(0,size,i*1_000_000L,MediaCodec.BUFFER_FLAG_KEY_FRAME)
                        }
                        bytes.rewind()
                        mux.writeSampleData(index,bytes,info)
                    }
                    mux.stop()
                } finally { mux.release() }
            }
            val duration = verifyVideo(primary,0)
            dir.resolve("media.sha256").writeText(HostMediaFiles.checksum(primary))
            val prep = dir.resolve("prep.json")
            prep.writeText("""{"duration":$duration,"video":{"duration":$duration,"chunks":[{"offset":0,"dialogue":[[1,2,"secret"]],"narration":[[1,12000,"visible"]]}]}}""")
            val previous = HostMediaFiles.checksum(prep)
            val light = requireNotNull(VideoLibrary.brightness(context))
            val initial = VideoPlan(false,setOf(light.digest,plugin.digest))
            check(light.sampleCount(duration) == 20)
            val attempt = runCatching {
                VideoLibrary.analyze(context,dir,owner,initial,duration,true) { name,percent ->
                    if (name == plugin.name && percent == 80) throw InterruptedException()
                }
            }
            assertTrue("interrupted at checkpoint: $attempt",attempt.exceptionOrNull() is InterruptedException)
            val pending = requireNotNull(AnalysisResume.read(dir))
            assertEquals(VideoPlan(false,setOf(plugin.digest)),pending.plan)
            val args = mapOf("selected" to listOf(plugin.id),"selectedDigests" to mapOf(plugin.id to plugin.digest),
                "restart" to false)
            check(VideoLibrary.uninstall(context,owner,plugin))
            val changed = VideoLibrary.install(context,owner,code+"\n")
            try {
                assertThrows(IllegalArgumentException::class.java) {
                    VideoTimeline.request(args,VideoLibrary.catalog(context,owner,true))
                }
                val other = VideoPlan(false,setOf(changed.digest))
                assertThrows(IllegalArgumentException::class.java) {
                    VideoLibrary.analyze(context,dir,owner,other,duration,false) { _,_ -> error("invalid resume started") }
                }
                assertEquals(pending,AnalysisResume.read(dir))
            } finally {
                VideoLibrary.uninstall(context,owner,changed)
                VideoLibrary.install(context,owner,code)
            }
            val continuation = VideoTimeline.request(args,VideoLibrary.catalog(context,owner,true))
            val result = dir.resolve("analysis/${light.digest}.track")
            val published = result.lastModified()
            val percents = mutableListOf<Int>()
            val status = VideoLibrary.analyze(context,dir,owner,continuation.plan,duration,continuation.restart) { name,percent ->
                assertEquals(plugin.name,name)
                percents.add(percent)
            }
            assertEquals("已完成",status)
            assertEquals(80,percents.first())
            assertNull(AnalysisResume.read(dir))
            assertEquals(published,result.lastModified())
            assertEquals(previous,HostMediaFiles.checksum(prep))
            assertEquals(mapOf(0 to "visible"),VideoTrack.load(dir.resolve("analysis/${plugin.digest}.track")).labels)
            note("resume: $duration ms, 20 windows, $percents, script replacement rejected, no prep or brightness replay")
        } finally {
            VideoLibrary.uninstall(context,owner,plugin)
            dir.deleteRecursively()
        }
    }

    @Test fun renderedBulletsFollowPlaybackAndFreezeOnPause() = play(tracks()) { run, _ ->
        val cues = List(36) { i -> BulletCue(i * 90L,"第 ${i+1} 条移动弹幕") }
        val view = main {
            run.view.setSources(video,null,pair(),"episode-1")
            run.view.setDanmaku(cues)
            run.view.play()
            HostVideoView::class.java.getDeclaredField("bullets").apply { isAccessible = true }
                .get(run.view) as WatchOverlay
        }
        await("comments on rendered media") { view.isShown && run.player.isPlaying && view.clock.cursor > 120 }
        val samples = mutableListOf<Pair<Long,Double>>()
        val listener = android.view.ViewTreeObserver.OnDrawListener {
            samples.add(SystemClock.elapsedRealtimeNanos() to view.clock.cursor)
        }
        main { view.viewTreeObserver.addOnDrawListener(listener) }
        SystemClock.sleep(680)
        main { run.view.setDanmaku(cues.drop(1)) }
        SystemClock.sleep(720)
        main {
            view.viewTreeObserver.removeOnDrawListener(listener)
            run.view.pause()
        }
        await("paused") { !run.player.isPlaying && kotlin.math.abs(view.clock.cursor-run.player.currentPosition) < 12 }
        val paused = main { view.clock.cursor }
        SystemClock.sleep(240)
        main {
            check(view.clock.cursor == paused)
            run.view.seek(600)
        }
        await("seek while paused") { view.clock.cursor in 550.0..650.0 }
        val intervals = samples.zipWithNext { a,b -> (b.first-a.first)/1000000.0 }.sorted()
        val moving = samples.zipWithNext().count { (a,b) -> b.second > a.second }
        check(intervals.size >= 20 && moving >= intervals.size * .75)
        note("bullets updates=$moving frames=${samples.size} p50Ms=${intervals[intervals.size/2]} p95Ms=${intervals[intervals.size*95/100]} pauseSeek=ok")
    }

    @Test fun densePreviewSurvivesChannelAndEndTies() {
        val dir = File(inst.targetContext.cacheDir,"page-"+UUID.randomUUID()).apply { check(mkdir()) }
        try {
            val duration = 60000
            val chunk = JSONObject().put("offset",0).put("dialogue",JSONArray())
                .put("narration",JSONArray().put(JSONArray().put(0).put(500).put("画面")))
            val raw = JSONObject().put("duration",duration).put("chunks",JSONArray().put(chunk))
            dir.resolve("prep.json").writeText(JSONObject().put("duration",duration).put("video",raw).toString())
            VideoTrack("voice",FloatArray(120) { it/120f }).save(dir.resolve("analysis/voice.track"))
            val reader = VideoTimeline.Reader()
            val codec = io.flutter.plugin.common.StandardMessageCodec.INSTANCE
            var maxBytes = 0
            fun roundTrip(data: Map<*,*>): Map<*,*> {
                val buffer = requireNotNull(codec.encodeMessage(data))
                maxBytes = maxOf(maxBytes,buffer.position())
                buffer.flip()
                return codec.decodeMessage(buffer) as Map<*,*>
            }
            fun read(from: Int, limit: Int): List<Int> {
                var offset = 0
                val starts = mutableListOf<Int>()
                do {
                    val args = roundTrip(mapOf("producer" to VideoTimeline.AUDIO, "trackId" to "voice",
                        "digest" to VideoTimeline.AUDIO,"startMs" to from,"endMs" to duration+1,
                        "offset" to offset,"limit" to limit))
                    val page = roundTrip(reader.inspect(dir,0L,emptyMap(),args))
                    val rows = page["entries"] as List<*>
                    check(rows.size in 1..limit)
                    for (row in rows) starts.add(((row as Map<*,*>)["startMs"] as Number).toInt())
                    val next = page["nextOffset"] ?: break
                    check(rows.size == limit && next == starts.size && starts.size < 120)
                    offset = next as Int
                } while (true)
                return starts
            }
            check(read(0,64) == List(120) { it*500 })
            check(read(duration,2) == List(5) { 57500+it*500 })
            check(maxBytes in 1..65536)
            note("densePreview rows=120 pages=64+56 ties=2+2+1 maxEncoded=$maxBytes")
        } finally { dir.deleteRecursively() }
    }

    @Test fun timelinePreviewCosts() {
        val dir = File(inst.targetContext.cacheDir,"preview-"+UUID.randomUUID()).apply { check(mkdir()) }
        try {
            val duration = 86400000L
            val lines = JSONArray()
            repeat(10000) { i -> lines.put(JSONArray().put(i*8640).put(i*8640+4000).put("词条 $i")) }
            val chunk = JSONObject().put("offset",0).put("dialogue",lines).put("narration",lines)
            val raw = JSONObject().put("duration",duration).put("chunks",JSONArray().put(chunk))
            val prep = dir.resolve("prep.json")
            prep.writeText(JSONObject().put("duration",duration).put("video",raw).toString())
            for (id in VideoTimeline.audio)
                VideoTrack(id,FloatArray(10000) { (it%250)/250f },id=id).save(dir.resolve("analysis/$id.track"))
            val reader = VideoTimeline.Reader()
            val codec = io.flutter.plugin.common.StandardMessageCodec.INSTANCE
            var maxBytes = 0
            fun query(i: Int, cached: Boolean): Map<String,Any> {
                val start = i*173L%1439*60000L
                val speech = i%2 == 0
                val args = mapOf("producer" to if (speech) VideoTimeline.AI else VideoTimeline.AUDIO,
                    "trackId" to if (speech) "dialogue" else "voice",
                    "startMs" to start, "endMs" to start+60000L, "limit" to 64)
                if (cached) return reader.inspect(dir,0L,emptyMap(),args)
                return VideoTimeline.inspect(dir,VideoTimeline.readVideo(prep),emptyMap(),args)
            }
            val bytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val start = System.nanoTime()
            val tracks = reader.inspect(dir,0L,emptyMap(),null)["tracks"] as List<*>
            val cold = (System.nanoTime()-start)/1000
            check(tracks.size == 6)
            val before = LongArray(8) { i ->
                val t = System.nanoTime()
                val ref = query(i,false)
                val elapsed = (System.nanoTime()-t)/1000
                check(ref == query(i,true))
                elapsed
            }.sorted()
            val after = LongArray(240) { i ->
                val t = System.nanoTime()
                val results = query(i,true)
                val count = (results["entries"] as List<*>).size
                check(count in 1..8)
                val size = requireNotNull(codec.encodeMessage(results)).position()
                check(size in 1..65536)
                maxBytes = maxOf(size,maxBytes)
                (System.nanoTime()-t)/1000
            }.sorted()
            note("preview bytes=$bytes coldUs=$cold parse8P50Us=${before[4]} cached240P50Us=${after[120]} cachedP95Us=${after[227]} maxEncoded=$maxBytes")
        } finally { dir.deleteRecursively() }
    }

    @Test fun authorizedSessionControlsExistingDualStream() = play(tracks()) { run, opened ->
        main {
            run.view.setSources(video, null, pair())
            run.view.play()
        }
        await("published after render") {
            run.player.isPlaying && run.player.currentPosition > 100 &&
                OnlineSources.latest(HOST_GUEST) != null
        }
        val route = main {
            val latest = requireNotNull(OnlineSources.latest(HOST_GUEST))
            check(OnlineSources.latest("different") == null)
            check(runCatching { OnlineSources.lookup("different", latest.id) }.isFailure)
            OnlineSources.lookup(HOST_GUEST, latest.id)
        }
        fun rpc(action: String, vararg entries: Pair<String,Any?>) =
            runBlocking(Dispatchers.Main) { route.send(action, mapOf(*entries)) }
        fun Map<String,Any?>.state() = getValue("player") as Map<*,*>
        fun Map<String,Any?>.handle() = getValue("session") as Map<*,*>
        val start = rpc("open")
        check(start.state()["playing"] == true && !start.toString().contains("example.org"))
        val paused = rpc("command", "session" to start.handle(), "op" to "pause")
        check(paused.state()["playing"] == false)
        check(runCatching { rpc("command", "session" to start.handle(), "op" to "play") }.isFailure)
        check(runCatching { rpc("watch", "session" to paused.handle(), "roleId" to "other") }.isFailure)
        val moved = rpc("command", "session" to paused.handle(), "op" to "seek", "positionMs" to 1500)
        check((moved.state()["positionMs"] as Long) in 1450..1600)
        val speed = rpc("command", "session" to moved.handle(), "op" to "speed", "value" to 1.25)
        rpc("command", "session" to speed.handle(), "op" to "volume", "value" to 0.0)
        val events = rpc("events", "session" to start.handle(), "after" to 0)
        val history = (events["events"] as List<*>).map { (it as Map<*,*>)["type"] }
        check("paused" in history && "seeked" in history)
        val playing = rpc("command", "session" to events.handle(), "op" to "play")
        await("resumed same player") { run.player.isPlaying && run.player.currentPosition > 1670 }
        val closed = rpc("close", "session" to playing.handle())
        check(closed.state()["type"] == "closed")
        main {
            check(run.player.isPlaying && run.player.playbackParameters.speed == 1.25f)
            check(run.player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO))
            check(run.player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO))
            run.view.pause()
        }
        val pausedAgain = rpc("open")
        check(pausedAgain.state()["playing"] == false && pausedAgain.handle()["id"] != start.handle()["id"])
        main {
            run.view.setSources(muxed, JSONArray().put(JSONObject().put("src", muxed)
                .put("headers", JSONObject().put("User-Agent", "fixture-video"))).toString())
            check(!route.valid)
        }
        check(runCatching { rpc("command", "session" to pausedAgain.handle(), "op" to "play") }.isFailure)
        check(opened.containsAll(listOf(video,audio)))
        note("authorized source, dual decoders, paused attach, stale generation, seek, speed, close, source replacement passed")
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
            val scope = main { WatchMediaScope("episode",requireNotNull(run.view.watchSourceKey()),"role") }
            val endpoint = requireNotNull(HostCustomModel.Endpoint.parse("https://model.example.invalid","fixture","unused"))
            val grant = WatchCloudGrant(scope,null,endpoint)
            val pausedAt = main {
                run.view.pause()
                val position = run.player.currentPosition
                run.view.setSources(replacement, null, pair(videoUrl = replacement), playbackId = "fixture")
                position
            }
            await("replacement prepared") { run.player.playbackState == Player.STATE_READY }
            assertTrue(replacement in opened)
            main {
                check(grant.matches(scope.copy(source=requireNotNull(run.view.watchSourceKey())),null,endpoint))
                check(!run.player.playWhenReady && kotlin.math.abs(run.player.currentPosition - pausedAt) < 150)
                check(run.player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO))
                run.view.play()
            }
            await("replacement resumed") { run.player.isPlaying && run.player.currentPosition > pausedAt + 250 }
            note("paused replacement retained positionMs=$pausedAt")
            main { run.view.setSources(video, null, pair(), playbackId = "different-title") }
            await("different title prepared") { run.player.playbackState == Player.STATE_READY }
            main {
                check(!run.player.playWhenReady && run.player.currentPosition < 150)
                check(!grant.matches(scope.copy(source=requireNotNull(run.view.watchSourceKey())),null,endpoint))
                run.view.stop()
                check(run.view.watchSourceKey() == null)
            }
            note("watch grant: same episode quality accepted, new playback ID rejected, stopped source unavailable")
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
