package com.mydeepdesign.phub

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.Button
import androidx.test.platform.app.InstrumentationRegistry
import com.lynx.tasm.LynxView
import java.io.File
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Exercise the real verifier for loopback previews or an authenticated private release. */
internal class NativeGamePreview {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val privateRelease = args.getString("source") == "private"
    init {
        require(app.packageName.endsWith(".minigametest") && BuildConfig.PHASER_NATIVE)
        require(privateRelease || args.getString("source") == "qr")
    }
    private val project = UUID.fromString(args.getString("project"))
    private val build = UUID.fromString(args.getString("build"))
    private val token = if (privateRelease) requireNotNull(HostSessionStore(app).load()) {
        "Sign in to the sandbox before testing a private release"
    }.accessToken else "owner-token"
    private val url = if (privateRelease) {
        val release = requireNotNull(hostClientConfig.releaseOrigin).newBuilder()
            .addPathSegments("distribution/v1/apps/$project/manifest").build()
        DebugBundleVerifier.requireManifestUrl(release.toString())
    } else {
        val origin = "http://127.0.0.1:" + requireNotNull(args.getString("port")).toInt()
        DebugBundleVerifier.requireScanManifestUrl(loopbackQr(origin, project, build)).also {
            require(it.toString().startsWith("$origin/") && DebugBundleVerifier.isDevelopmentManifest(it))
        }
    }
    val appId = project.toString()
    val owner = HostSessionStore(app).let { it.load()?.userId ?: it.lastLocalAccountId() ?: HOST_GUEST }
    lateinit var game: MiniGamePackage
        private set
    @Volatile var failure: String? = null
        private set

    fun open(host: RuntimeFixtureActivity, isolated: Boolean) {
        host.startActivity(HostMiniappActivity.launchIntent(host, "Phaser", HostAppKind.GAME, isolated = isolated) { reply ->
            fun reject(reason: String) {
                failure = reason
                reply(HostMiniappActivity.LaunchResult.Failed(reason))
            }
            DebugBundleVerifier.resolveManifest(host, url, token, { release ->
                val pack = release.miniGame
                if (release.development == privateRelease || pack == null || pack.appId != appId || pack.buildId != build.toString() ||
                    pack.spec.webOnly || "phaser-native-v1" !in pack.spec.requires) {
                    reject("Unexpected Phaser preview")
                } else {
                    game = pack
                    reply(HostMiniappActivity.LaunchResult.Ready(release, owner, ""))
                }
            }, { reject(it.message ?: "Verification failed") })
        })
    }
}

class PhaserNativeTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val output = File(inst.targetContext.filesDir, "phaser-native")
    private val stats = PhaserNativeStats
    private lateinit var activity: MiniGameActivity
    private lateinit var surface: SurfaceView

    private fun <T> ui(action: () -> T): T {
        val result = LinkedBlockingQueue<Result<T>>()
        inst.runOnMainSync { result.add(runCatching(action)) }
        return result.take().getOrThrow()
    }

    private fun View.tree(): List<View> = listOf(this) + if (this is ViewGroup)
        (0 until childCount).flatMap { getChildAt(it).tree() } else emptyList()

    private fun views() = activity.window.decorView.tree().also { views ->
        check(views.none { it is WebView || it is LynxView }) { "Unexpected WebView or LynxView" }
        val error = views.filterIsInstance<Button>().firstOrNull { it.isShown && it.text.contains("点击重试") }
        check(error == null) { error!!.text.toString() }
    }

    private fun await(label: String, check: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (!check()) {
            if (SystemClock.elapsedRealtime() >= deadline)
                error("Timed out: $label, state=${ui { activity.publicState }}, frames=${stats.framesPresented.get()}")
            SystemClock.sleep(40)
        }
    }

    private fun control(label: String) = ui {
        val view = views().single { it.contentDescription == label }
        check(view.isShown && view.isClickable && view.isEnabled)
        val xy = IntArray(2)
        view.getLocationOnScreen(xy)
        PointF(xy[0] + view.width / 2f, xy[1] + view.height / 2f)
    }

    // Independent FIT calculation in physical pixels. The SurfaceView already excludes the host bar.
    private fun point(x: Int, y: Int) = ui {
        val xy = IntArray(2)
        surface.getLocationOnScreen(xy)
        val scale = minOf(surface.width / 1080f, surface.height / 540f)
        PointF(xy[0] + surface.width / 2f + (x - 540) * scale, xy[1] + surface.height / 2f + (y - 270) * scale)
    }

    private fun send(down: Long, action: Int, p: PointF) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, p.x, p.y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        try { inst.sendPointerSync(event) } finally { event.recycle() }
    }

    private fun touch(end: PointF, start: PointF = end) {
        val down = SystemClock.uptimeMillis()
        send(down, MotionEvent.ACTION_DOWN, start)
        if (start != end) for (i in 1..5) {
            SystemClock.sleep(22)
            send(down, MotionEvent.ACTION_MOVE, PointF(start.x + (end.x - start.x) * i / 5f, end.y))
        }
        SystemClock.sleep(36)
        send(down, MotionEvent.ACTION_UP, end)
    }

    private fun capture(name: String) {
        val bitmap = requireNotNull(inst.uiAutomation.takeScreenshot())
        try {
            File(output, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    private fun pixels(): Bitmap {
        val result = LinkedBlockingQueue<Int>()
        val bitmap = Bitmap.createBitmap(540, 270, Bitmap.Config.ARGB_8888)
        PixelCopy.request(surface, bitmap, { result.offer(it) }, Handler(Looper.getMainLooper()))
        assertEquals(PixelCopy.SUCCESS, result.poll(3, TimeUnit.SECONDS) ?: -1)
        return bitmap
    }

    private fun pauseAndResume() {
        touch(point(1020, 54))
        // The sample does not publish a pause state. Check its rendered yellow action button,
        // then compare game pixels (including the falling star) across a real three second pause.
        await("pause panel") {
            val frame = pixels()
            val color = frame.getPixel(222, 181)
            frame.recycle()
            Color.red(color) > 220 && Color.green(color) > 180 && Color.blue(color) < 155
        }
        val paused = pixels()
        capture("paused")
        SystemClock.sleep(3000)
        val after = pixels()
        assertTrue("Game kept moving while paused", paused.sameAs(after))
        paused.recycle()
        after.recycle()
        touch(point(540, 363))
    }

    private fun backgroundDuringDrag() {
        val down = SystemClock.uptimeMillis()
        val end = point(780, 420)
        send(down, MotionEvent.ACTION_DOWN, point(360, 420))
        val monitor = inst.addMonitor(HostMiniappActivity::class.java.name, null, false)
        try {
            SystemClock.sleep(60)
            send(down, MotionEvent.ACTION_MOVE, end)
            SystemClock.sleep(120)
            ui {
                activity.startActivity(HostMiniappActivity.launchIntent(activity, "测试", HostAppKind.GAME,
                    isolated = false) {})
            }
            val cover = requireNotNull(inst.waitForMonitorWithTimeout(monitor, 5000))
            try {
                await("surface released") { ui { !surface.holder.surface.isValid } }
                val frame = stats.framesPresented.get()
                SystemClock.sleep(2000)
                assertEquals("Presented while hidden", frame, stats.framesPresented.get())
            } finally { ui { cover.finish() } }
            val frame = stats.framesPresented.get()
            await("surface recreated") {
                ui { activity.hasWindowFocus() && surface.holder.surface.isValid } && stats.framesPresented.get() > frame
            }
            assertEquals(1, ui { requireNotNull(activity.publicState).getInt("score") })
        } finally {
            inst.removeMonitor(monitor)
            send(down, MotionEvent.ACTION_UP, end)
        }
    }

    private fun playRound(round: Int) {
        fun score(expected: Int) = await("round $round, score $expected") {
            ui {
                views()
                val state = activity.publicState ?: return@ui false
                state.optInt("round") == round && state.optInt("score", -1) == expected &&
                    state.optString("phase") == if (expected == 3) "end" else "play"
            }
        }
        score(0)
        var from = 540
        for ((i, x) in listOf(360, 780, 475).withIndex()) {
            if (round == 1 && i == 1) backgroundDuringDrag()
            else touch(point(x, 420), point(from, 420))
            score(i + 1)
            from = x
        }
        val frame = stats.framesPresented.get()
        await("settlement presented") { stats.framesPresented.get() > frame }
        capture("round-$round")
    }

    private fun overlays() {
        val before = stats.pointers.get()
        val buddy = ui { views().single { it.contentDescription?.startsWith("角色陪伴") == true } }
        assertTrue(ui { buddy.isShown && buddy.isEnabled && buddy.isClickable })
        touch(control(activity.getString(R.string.host_more_info)))
        await("menu") { ui { !activity.hasWindowFocus() } }
        SystemClock.sleep(450)
        val frame = stats.framesPresented.get()
        capture("menu")
        SystemClock.sleep(300)
        assertEquals("Presented behind menu", frame, stats.framesPresented.get())
        touch(point(40, 65))
        SystemClock.sleep(500)
        if (ui { !activity.hasWindowFocus() }) inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        await("menu dismissed") { ui { activity.hasWindowFocus() } }
        assertEquals("Tap leaked through host menu", before, stats.pointers.get())
    }

    private fun checkGpuFrames(gpu: Int, total: Int): Int {
        if (InstrumentationRegistry.getArguments().getString("requireGpu") == "true") {
            assertTrue("Missing GPU frames", total > 0)
            assertEquals("Unexpected CPU frame or fallback", total, gpu)
        }
        return gpu
    }

    // Run separately so five minutes of wall time are never added to normal smoke.
    private fun profile() {
        val intervals = mutableListOf<Double>()
        val latency = JSONArray()
        val pss = JSONArray()
        var peak = 0L
        val opened = stats.opened.get()
        val closed = stats.closed.get()
        val web = stats.webViewCreates.get()
        fun sampleMemory(): Long = android.os.Debug.getPss().also { peak = maxOf(peak, it) }
        val initialWorkers = Thread.getAllStackTraces().keys.count { it.name == "phub-phaser" }
        val report = File(output, "android-profile.json")
        if (report.exists()) check(report.delete())
        var total = 0
        var durationMs = 0L
        var gpuTotal = 0
        try {
            launchRuntimeFixture().use { scenario ->
                for (cycle in 1..20) {
                    val framesBefore = stats.framesPresented.get()
                    val gpuBefore = stats.gpuFrames.get()
                    val preview = NativeGamePreview()
                    val times = mutableListOf<Long>()
                    var gpuAtLastFrame = 0
                    stats.onFrame = { time ->
                        synchronized(times) {
                            times.add(time)
                            gpuAtLastFrame = stats.gpuFrames.get()
                        }
                    }
                    // waitForMonitorWithTimeout unregisters the monitor after each hit.
                    val game = inst.addMonitor(MiniGameActivity::class.java.name, null, false)
                    var started = 0L
                    scenario.onActivity {
                        started = SystemClock.elapsedRealtimeNanos()
                        preview.open(it, isolated = false)
                    }
                    activity = inst.waitForMonitorWithTimeout(game, 25_000) as? MiniGameActivity
                        ?: error(preview.failure ?: "No game on cycle $cycle")
                    try {
                        await("active game $cycle") {
                            ui {
                                val target = views().filterIsInstance<SurfaceView>().singleOrNull {
                                    it.contentDescription == "Phaser Canvas"
                                } ?: return@ui false
                                surface = target
                                activity.hasWindowFocus() && activity.publicState?.optInt("score") == 0 &&
                                    target.holder.surface.isValid && synchronized(times) { times.size >= 8 }
                            }
                        }
                        latency.put((synchronized(times) { times.first() } - started) / 1e6)
                        if (cycle == 20) {
                            ui { activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                            // Exclude warm-up frames from both the time and submission counts.
                            val gpuStart = synchronized(times) {
                                times.clear()
                                gpuAtLastFrame
                            }
                            val start = SystemClock.elapsedRealtime()
                            var nextSample = start
                            var last = 0
                            while (SystemClock.elapsedRealtime() - start < 300_000) {
                                // Both positions miss every drop, keeping play active and silent.
                                touch(point(960,420),point(980,420))
                                SystemClock.sleep(1300)
                                val count = synchronized(times) { times.size }
                                check(count > last && ui { activity.hasWindowFocus() && activity.publicState?.optString("phase") == "play" })
                                last = count
                                if (SystemClock.elapsedRealtime() >= nextSample) {
                                    sampleMemory()
                                    nextSample += 15_000
                                }
                            }
                            durationMs = SystemClock.elapsedRealtime() - start
                            synchronized(times) {
                                total = times.size
                                gpuTotal = gpuAtLastFrame - gpuStart
                                intervals.addAll(times.zipWithNext { a, b -> (b - a) / 1e6 })
                            }
                        }
                        touch(control(activity.getString(R.string.host_close_app, HostAppKind.GAME.label)))
                        await("closed $cycle") {
                            ui { activity.isDestroyed } && stats.closed.get() == closed + cycle &&
                                Thread.getAllStackTraces().keys.count { it.name == "phub-phaser" } == initialWorkers
                        }
                        checkGpuFrames(stats.gpuFrames.get() - gpuBefore, stats.framesPresented.get() - framesBefore)
                        pss.put(sampleMemory())
                        android.util.Log.i("PhaserNativeTest","cycle=$cycle closed=$cycle firstMs=" + latency.getDouble(cycle - 1))
                    } finally {
                        ui { if (!activity.isFinishing) activity.finish() }
                    }
                }
            }
        } finally {
            stats.onFrame = null
        }
        assertEquals(20, stats.opened.get() - opened)
        assertEquals(20, stats.closed.get() - closed)
        assertEquals(web, stats.webViewCreates.get())
        intervals.sort()
        val result = JSONObject().put("packageDigest",BuildConfig.PHASER_DIGEST).put("launchMs",latency)
            .put("afterClosePssKiB",pss).put("peakSampledPssKiB",peak)
            .put("durationMs",durationMs).put("framesPresented",total)
            .put("gpuFrames", checkGpuFrames(gpuTotal, total))
            .put("intervalsOver25Ms", intervals.count { it > 25.0 })
            .put("frameIntervalP99Ms", intervals[intervals.size * 99 / 100])
            .put("frameIntervalMaxMs", intervals.last())
            .put("frameIntervalP50Ms", intervals[intervals.size / 2])
            .put("frameIntervalP95Ms", intervals[intervals.size * 95 / 100])
            .put("sessionsOpened",stats.opened.get()-opened).put("sessionsClosed",stats.closed.get()-closed)
            .put("webViewCreates",stats.webViewCreates.get()-web)
        report.writeText(result.toString(2))
    }

    private fun orbitRound(round: Int) {
        fun score(n: Int) = await("WebGL round $round, score $n") {
            ui {
                val state = activity.publicState ?: return@ui false
                state.getInt("round") == round && state.getInt("score") == n
            }
        }
        score(0)
        // PixelCopy samples the actual window, independently of the JS snapshots.
        await("lit beacon") {
            val image = pixels()
            val color = image.getPixel(113, 146)
            image.recycle()
            Color.green(color) > 220 && Color.blue(color) > 160 && Color.red(color) < 100
        }
        touch(point(226, 292))
        score(1)
        if (round == 1) backgroundDuringDrag()
        touch(point(540, 214))
        score(2)
        touch(point(854, 292))
        score(3)
        await("completed beacon") {
            val image = pixels()
            val color = image.getPixel(427, 146)
            image.recycle()
            Color.red(color) > 220 && Color.green(color) > 140 && Color.blue(color) < 120
        }
        capture("orbit-$round")
    }

    @Test fun verifiedTwoRounds() {
        check(output.isDirectory || output.mkdirs())
        if (InstrumentationRegistry.getArguments().getString("profile") == "true") return profile()
        val webgl = InstrumentationRegistry.getArguments().getString("renderer") == "webgl"
        val report = File(output, if (webgl) "webgl.json" else "android.json")
        if (report.exists()) check(report.delete())
        val preview = NativeGamePreview()
        val opened = stats.opened.get()
        val closed = stats.closed.get()
        val ready = stats.ready.get()
        val web = stats.webViewCreates.get()
        val frames = stats.framesPresented.get()
        val gpuStart = stats.gpuFrames.get()
        val snapshots = mutableListOf<JSONObject>()
        val times = mutableListOf<Long>()
        val entry = inst.addMonitor(HostMiniappActivity::class.java.name, null, false)
        val game = inst.addMonitor(MiniGameActivity::class.java.name, null, false)
        var started = 0L
        try {
            stats.onState = { type, state ->
                snapshots.add(JSONObject(state.toString()).put("source", type))
            }
            stats.onFrame = { time -> synchronized(times) { times.add(time) } }
            launchRuntimeFixture().use { scenario ->
                scenario.onActivity {
                    started = SystemClock.elapsedRealtimeNanos()
                    preview.open(it, isolated = false)
                }
                val loader = inst.waitForMonitorWithTimeout(entry, 5000) as? HostMiniappActivity
                    ?: error("No verification activity")
                activity = inst.waitForMonitorWithTimeout(game, 30_000) as? MiniGameActivity
                    ?: error(preview.failure ?: "No MiniGameActivity after verification")
                try {
                    assertFalse(ui { loader.createdLynxView })
                    await("native ready") {
                        ui {
                            val target = views().filterIsInstance<SurfaceView>().singleOrNull {
                                it.contentDescription == (if (webgl) "Phaser WebGL" else "Phaser Canvas")
                            } ?: return@ui false
                            surface = target
                            target.isShown && target.width > target.height && target.holder.surface.isValid &&
                                activity.hasWindowFocus() && stats.ready.get() > ready && activity.publicState != null
                        }
                    }
                    // The Surface can present before the host has composited the
                    // removal of its loading overlay. Wait for the window as well.
                    val readyFrame = stats.framesPresented.get()
                    await("host overlay dismissed") {
                        stats.framesPresented.get() >= readyFrame + 4 && ui {
                            views().filterIsInstance<Button>().none { it.isShown && it.text == "正在加载…" }
                        }
                    }
                    inst.waitForIdleSync()
                    if (webgl) {
                        capture("orbit")
                        orbitRound(1)
                        touch(point(226, 292))
                        orbitRound(2)
                    } else {
                        capture("playing")
                        pauseAndResume()
                        playRound(1)
                        overlays()
                        touch(point(540, 363))
                        playRound(2)
                    }
                    touch(control(activity.getString(R.string.host_close_app, HostAppKind.GAME.label)))
                    await("native exit") { ui { activity.isDestroyed } && stats.closed.get() > closed }
                } finally {
                    ui { if (!activity.isFinishing) activity.finish() }
                }
            }
        } finally {
            stats.onState = null
            stats.onFrame = null
            inst.removeMonitor(game)
            inst.removeMonitor(entry)
        }
        assertEquals(1, stats.opened.get() - opened)
        assertEquals(1, stats.closed.get() - closed)
        assertEquals(1, stats.ready.get() - ready)
        assertEquals(0, stats.webViewCreates.get() - web)
        val expected = (1..2).flatMap { round -> (0..3).map { score -> round to score } }
        assertEquals(expected, snapshots.map { it.getInt("round") to it.getInt("score") })
        val settlements = snapshots.filter { it.getString("phase") == "end" }
        assertEquals(listOf(1, 2), settlements.map { it.getInt("round") })
        assertTrue(settlements.all { it.getInt("score") == 3 })
        val intervals = times.zipWithNext { a, b -> (b - a) / 1e6 }.sorted()
        val presented = stats.framesPresented.get() - frames
        assertTrue(presented > 1)
        assertEquals(presented, times.size)
        val firstFrameMs = (times.first() - started) / 1e6
        assertTrue(firstFrameMs > 0)
        val spec = preview.game.spec
        val digest = PhaserNativeGate.indexDigest(preview.game.files)
        assertEquals(if (webgl) "webgl" else "canvas2d", spec.renderer)
        assertEquals(if (webgl) BuildConfig.PHASER_WEBGL_DIGEST else BuildConfig.PHASER_DIGEST, digest)
        val evidence = JSONObject().put("packageDigest", digest)
            .put("engineVersion", spec.engineVersion).put("renderer", spec.renderer).put("backend", "native")
            .put("firstFrameMs", firstFrameMs).put("framesPresented", presented)
            .put("gpuFrames", checkGpuFrames(stats.gpuFrames.get() - gpuStart, presented))
            .put("frameIntervalP50Ms", intervals[intervals.size / 2])
            .put("frameIntervalP95Ms", intervals[intervals.size * 95 / 100])
            .put("snapshots", JSONArray(snapshots)).put("settlements", JSONArray(settlements))
            .put("webViewCreates", stats.webViewCreates.get() - web)
            .put("sessionsOpened", stats.opened.get() - opened).put("sessionsClosed", stats.closed.get() - closed)
        report.writeText(evidence.toString(2))
        android.util.Log.i("PhaserNativeTest", evidence.toString())
    }
}
