package com.mydeepdesign.phub

import android.content.ComponentName
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.Button
import android.widget.ImageButton
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import com.lynx.tasm.LynxView
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

// Must match fakeOwnerID for owner-token in the Workbench loopback server.
private fun loopbackUser(source: String) = when (source) {
    "qr", "private" -> "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    "release", "offline" -> HOST_GUEST
    else -> error("Unknown test source")
}

internal fun loopbackQr(origin: String, project: UUID, build: UUID): String {
    val request = Request.Builder().url("$origin/api/projects/$project/host-preview?build=$build")
        .header("Authorization", "Bearer owner-token").build()
    val url = OkHttpClient.Builder().followRedirects(false).build().newCall(request).execute().use {
        check(it.isSuccessful)
        JSONObject(it.body!!.string()).getString("url")
    }
    val matrix = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 640, 640)
    val pixels = IntArray(640 * 640) { if (matrix[it % 640, it / 640]) -16777216 else -1 }
    return MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(640, 640, pixels)))).text
}

class MiniGameWebTest {
    @Test fun loopbackAccountsMatchAccessMode() {
        val owner = loopbackUser("qr")
        assertEquals(owner, UUID.fromString(owner).toString())
        assertEquals(owner, loopbackUser("private"))
        assertEquals(HOST_GUEST, loopbackUser("release"))
        assertEquals(HOST_GUEST, loopbackUser("offline"))
        assertTrue(runCatching { loopbackUser("unknown") }.isFailure)
    }

    private val instrument = InstrumentationRegistry.getInstrumentation()
    @Test fun phaserCoordinatesPreserveSubpixels() {
        assertEquals(779.99994, sceneCoordinate("779.99994"), 0.0)
        assertEquals(780.0, sceneCoordinate("780"), 0.0)
    }

    @Test fun privateActivity() {
        val context = instrument.targetContext
        assertFalse(context.packageManager.getActivityInfo(ComponentName(context, MiniGameActivity::class.java), 0).exported)
    }

    @Test fun localBaseResolvesOnlyInsidePackage() {
        val context = instrument.targetContext
        assumeTrue(context.packageName.endsWith(".minigametest"))
        val app = UUID.randomUUID().toString()
        val build = UUID.randomUUID().toString()
        val root = File(context.cacheDir, DebugBundleVerifier.cacheDirectory(true) + "/" + app)
        check(root.mkdirs())
        try {
            val directory = File(root, "$build/$build")
            val spec = MiniGameSpec("index.html", 1, "html", "none", null, "web", "portrait", emptySet(), true)
            val files = mapOf(
                "index.html" to """<!DOCTYPE html><base href="assets/"><script>window.runs=(window.runs||0)+1;window.early=!!window.tt</script><script src="test.js?v=1"></script>""",
                "assets/test.js" to """document.title=window.early?"loaded":"missing" """,
                "game.json" to """{"deviceOrientation":"portrait","showStatusBar":true}""",
                "phub-game.json" to spec.encode().toString(),
            ).map { (path, text) ->
                val bytes = text.toByteArray()
                File(directory, path).apply { parentFile!!.mkdirs(); writeBytes(bytes) }
                MiniGameFile(path, bytes.size.toLong(), MessageDigest.getInstance("SHA-256")
                    .digest(bytes).joinToString("") { "%02x".format(it) })
            }
            val pack = MiniGamePackage(app, build, build, spec, files)
            val release = DebugBundleVerifier.VerifiedRelease(app, build, build, "Base", HostAppKind.GAME,
                directory, files.map { it.path }, emptyList(), false, false, true, miniGame = pack)
            MiniGameDevice().launch("fixture", { _, reply ->
                reply(HostMiniappActivity.LaunchResult.Ready(release, HOST_GUEST, ""))
            }) {
                assertEquals("true", js("document.title==='loaded' && window.runs===1"))
                assertEquals("true", js("document.baseURI===location.origin+'/assets/'"))
                js("document.querySelector('base').href='https://other.invalid/assets/'")
                assertEquals("true", js("new URL('test.js',document.baseURI).origin===location.origin"))
                assertNavigationBlocked()
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun verifiedGame() = MiniGameDevice().play {
        assertEquals("true", js("window.GameGlobal===window && typeof tt.createCanvas==='function'"))
        assertEquals("true", js("!window.opener && !window.localStorage && !window.RTCPeerConnection"))
        assertEquals("false", js("!!window.open('https://other.invalid/')"))
        assertNavigationBlocked()
        when (InstrumentationRegistry.getArguments().getString("sample")) {
            "A" -> playMeow()
            "B" -> playCanvasCards()
            "C" -> playStars()
            else -> if (game.spec.mode == "html") playMeow()
                else waitFor("one canvas") { js("document.querySelectorAll('canvas').length") == "1" }
        }
    }
}

/** Optional isolated Workbench loopback. Arguments: port, project, build, source=qr|release|offline|private. */
internal class MiniGameDevice {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    lateinit var activity: MiniGameActivity
    lateinit var game: MiniGamePackage
    private lateinit var web: WebView
    private val main get() = activity.window.decorView

    private fun View.descendants(): List<View> = listOf(this) + if (this is ViewGroup)
        (0 until childCount).flatMap { getChildAt(it).descendants() } else emptyList()

    private fun <T> ui(action: () -> T): T {
        val value = LinkedBlockingQueue<Result<T>>()
        instrument.runOnMainSync { value.add(runCatching(action)) }
        return value.take().getOrThrow()
    }

    fun waitFor(label: String, timeout: Long = 8000, check: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!check()) {
            if (SystemClock.elapsedRealtime() > deadline) error("Timed out: $label")
            SystemClock.sleep(70)
        }
    }

    fun play(actions: MiniGameDevice.() -> Unit) {
        assumeTrue(args.containsKey("port"))
        require(instrument.targetContext.packageName.endsWith(".minigametest"))
        val project = UUID.fromString(args.getString("project"))
        val build = UUID.fromString(args.getString("build"))
        val origin = "http://127.0.0.1:" + args.getString("port")!!.toInt()
        val source = args.getString("source", "qr")
        val user = loopbackUser(source)
        val raw = if (source == "qr") loopbackQr(origin, project, build) else "$origin/distribution/v1/apps/$project/manifest"
        val url = DebugBundleVerifier.requireScanManifestUrl(raw)
        require(raw.startsWith("$origin/") && DebugBundleVerifier.isDevelopmentManifest(url) == (source == "qr"))
        launch(source, { host, reply ->
            fun ready(release: DebugBundleVerifier.VerifiedRelease) {
                val game = requireNotNull(release.miniGame)
                check(game.appId == project.toString() && game.buildId == build.toString())
                reply(HostMiniappActivity.LaunchResult.Ready(release, user, ""))
            }
            if (source == "offline") {
                Thread {
                    val cached = DebugBundleVerifier.cachedPublicRelease(host, url, user)
                    host.runOnUiThread { ready(requireNotNull(cached)) }
                }.start()
            } else DebugBundleVerifier.resolveManifest(host, url, if (user == HOST_GUEST) "" else "owner-token",
                { release ->
                    Thread {
                        if (source != "qr") check(HostDownloadStore(host).recordSuccess(user, release, null) != null)
                        // Only a public release may cold-start, and only under the account that cached it.
                        check((DebugBundleVerifier.cachedPublicRelease(host, url, user) != null) == (source == "release"))
                        check(DebugBundleVerifier.cachedPublicRelease(host, url, "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb") == null)
                        host.runOnUiThread { ready(release) }
                    }.start()
                }, { reply(HostMiniappActivity.LaunchResult.Failed(it.message.orEmpty())) })
        }) {
            // One fresh UUID for the entire write → upgrade → rollback → offline sequence.
            when (val save = args.getString("save", "none")) {
                "none" -> Unit
                "write", "verify" -> {
                    val marker = UUID.fromString(requireNotNull(args.getString("marker")))
                    val matches = "tt.getStorageSync('qa-v1')==='$marker'"
                    if (save == "write") {
                        assertEquals("Reuse of a previous save marker", "false", js(matches))
                        js("tt.setStorageSync('qa-v1','$marker')")
                    }
                    assertEquals("true", js(matches))
                }
                else -> error("Invalid save action")
            }
            actions()
        }
    }

    fun launch(
        source: String,
        verify: (RuntimeFixtureActivity, (HostMiniappActivity.LaunchResult) -> Unit) -> Unit,
        actions: MiniGameDevice.() -> Unit,
    ) {
        val entryMonitor = instrument.addMonitor(HostMiniappActivity::class.java.name, null, false)
        val monitor = instrument.addMonitor(MiniGameActivity::class.java.name, null, false)
        val started = SystemClock.elapsedRealtime()
        try {
            launchRuntimeFixture().use { scenario ->
                scenario.onActivity { host ->
                    host.startActivity(HostMiniappActivity.launchIntent(host, "MiniGame", HostAppKind.GAME, isolated = false) { reply ->
                        verify(host) { result ->
                            if (result is HostMiniappActivity.LaunchResult.Ready) game = requireNotNull(result.release.miniGame)
                            reply(result)
                        }
                    })
                }
                val entry = instrument.waitForMonitorWithTimeout(entryMonitor, 5000) as? HostMiniappActivity
                    ?: error("No HostMiniappActivity before verification")
                activity = instrument.waitForMonitorWithTimeout(monitor, 15000) as? MiniGameActivity
                    ?: error("No MiniGameActivity after verification")
                try {
                    assertFalse("Lynx created in entry activity", ui { entry.createdLynxView })
                    waitFor("WebView load") {
                        ui {
                            val views = main.descendants()
                            check(views.none { it is LynxView })
                            val button = views.filterIsInstance<Button>().firstOrNull { it.text.contains("点击重试") }
                            check(button == null) { button!!.text.toString() }
                            views.filterIsInstance<WebView>().singleOrNull()?.let { web = it } != null &&
                                views.filterIsInstance<Button>().none { it.isShown && it.text == "正在加载…" }
                        }
                    }
                    android.util.Log.i("MiniGameTest", "$source ${game.buildId} ${game.spec.entrypoint} readyMs=" +
                        (SystemClock.elapsedRealtime() - started))
                    assertEquals("48", js("tt.getSystemInfoSync().safeArea.top"))
                    waitFor("immersive navigation and configured status bar") {
                        ui {
                            val insets = ViewCompat.getRootWindowInsets(web) ?: return@ui false
                            !insets.isVisible(WindowInsetsCompat.Type.navigationBars()) &&
                                insets.isVisible(WindowInsetsCompat.Type.statusBars()) == (source == "fixture")
                        }
                    }
                    actions()
                    ui {
                        val buttons = main.descendants().filterIsInstance<ImageButton>()
                        val more = buttons.single { it.contentDescription == activity.getString(R.string.host_more_info) }
                        val close = buttons.single {
                            it.contentDescription == activity.getString(R.string.host_close_app, HostAppKind.GAME.label)
                        }
                        val buddy = main.descendants().single {
                            it.contentDescription == "角色陪伴" || it.contentDescription == "角色陪伴，已开启"
                        }
                        val origin = IntArray(2)
                        val control = IntArray(2)
                        web.getLocationOnScreen(origin)
                        buddy.getLocationOnScreen(control)
                        assertEquals(origin[1], control[1])
                        assertTrue(buddy.isShown && buddy.isClickable && buddy.isEnabled)
                        assertTrue(more.parent === close.parent && more.isShown && close.isShown)
                        close.performClick()
                    }
                    waitFor("exit") { activity.isDestroyed }
                } finally {
                    ui { if (!activity.isFinishing) activity.finish() }
                }
            }
        } finally {
            instrument.removeMonitor(entryMonitor)
            instrument.removeMonitor(monitor)
        }
    }

    fun assertNavigationBlocked() {
        val url = js("location.href")
        val sentinel = UUID.randomUUID().toString()
        js("document.navigationSentinel='$sentinel'; location.href='https://other.invalid/'")
        SystemClock.sleep(500)
        instrument.waitForIdleSync()
        assertEquals(url, js("location.href"))
        assertEquals(JSONObject.quote(sentinel), js("document.navigationSentinel"))
    }

    fun js(expression: String): String {
        val result = LinkedBlockingQueue<String>()
        ui { web.evaluateJavascript(expression) { result.offer(it ?: "null") } }
        return result.poll(3, TimeUnit.SECONDS) ?: error("WebView callback timed out")
    }

    fun tap(x: Double, y: Double, fromX: Double = x) {
        val point = ui {
            val offset = IntArray(2)
            web.getLocationOnScreen(offset)
            Triple(offset[0].toFloat(), web.width, (offset[1] + web.height * y).toFloat())
        }
        val down = SystemClock.uptimeMillis()
        val steps = if (x == fromX) 1 else 5
        for (i in 0..steps) {
            val action = when (i) {
                0 -> MotionEvent.ACTION_DOWN
                steps -> MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
            val px = point.first + point.second * (fromX + (x - fromX) * i.coerceAtMost(steps - 1) / maxOf(steps - 1, 1))
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, px.toFloat(), point.third, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            instrument.sendPointerSync(event)
            event.recycle()
            SystemClock.sleep(60)
        }
    }

    private fun touch(selector: String) {
        waitFor(selector) { js("!!document.querySelector('$selector')") == "true" }
        val rect = JSONArray(js("(()=>{const b=document.querySelector('$selector').getBoundingClientRect();" +
            "return [(b.left+b.width/2)/innerWidth,(b.top+b.height/2)/innerHeight]})()"))
        tap(rect.getDouble(0), rect.getDouble(1))
    }

    fun background() {
        // Cover the game with another full-screen host activity to exercise Android pause/stop/resume.
        val monitor = instrument.addMonitor(HostMiniappActivity::class.java.name, null, false)
        try {
            ui { activity.startActivity(HostMiniappActivity.launchIntent(activity, "测试", HostAppKind.GAME, isolated = false) {}) }
            val cover = requireNotNull(instrument.waitForMonitorWithTimeout(monitor, 5000))
            waitFor("background") { ui { !main.isShown } }
            ui { cover.finish() }
            waitFor("foreground") { ui { activity.hasWindowFocus() } }
        } finally { instrument.removeMonitor(monitor) }
    }

    fun state(): JSONObject? = ui { activity.publicState }

    fun playMeow() {
        touch(".dialog a")
        touch("#pause")
        repeat(3) { background() }
        assertEquals("1", js("document.querySelectorAll('#resume').length"))
        touch("#resume")
        touch("#sound")
        assertEquals("true", js("document.querySelector('#sound').textContent.includes('♩')"))
        touch(".card.bottom.cat")
        assertEquals("true", js("getComputedStyle(document.querySelector('.bar.top')).transform==='none'"))
        waitFor("computer response") { ui { activity.publicState?.optInt("turn") == 2 } }
        // Select inside the document so neither private cards nor draw order cross the bridge.
        waitFor("solo settlement", 120_000) {
            val before = state()!!
            if (before.optString("phase") == "end") return@waitFor true
            val turn = before.getInt("turn")
            val index = js("""(()=>{
                const cards=Array.from(document.querySelectorAll('.card.bottom'))
                const pick=choose(cards.map(c=>c.game.value),Number(phubSnapshot.played))
                return cards.findIndex(c=>c.game.value===pick)
            })()""").toInt()
            check(index >= 0)
            touch(".card.bottom:nth-child(${index + 1} of .card.bottom)")
            waitFor("solo move") { state()?.let { it.optString("phase") == "end" || it.optInt("turn") == turn + 2 } == true }
            false
        }
        SystemClock.sleep(550)
        touch(".dialog a")
        waitFor("solo restart") { state()?.optInt("turn") == 0 }
        // Wait for the new table to be laid out and the old dialog to disappear.
        waitFor("new table") { js("!document.querySelector('.dialog') && !!document.querySelector('#pause')") == "true" }
        waitFor("pause after restart") {
            if (js("!!document.querySelector('#back')") == "true") return@waitFor true
            touch("#pause")
            SystemClock.sleep(300)
            false
        }
        touch("#back")
        touch(".dialog .player")
        touch(".card.bottom.cat")
        waitFor("next player") { ui { activity.publicState?.optInt("turn") == 1 } }
        touch(".card.top.cat")
        waitFor("settlement") { ui { activity.publicState?.optString("phase") == "end" } }
        assertTrue(ui { activity.publicState!!.getString("summary").startsWith("本局计分") })
        assertFalse(ui { activity.publicState!!.has("hand") })
        SystemClock.sleep(550)
        touch(".dialog a")
        waitFor("next round") { ui { activity.publicState?.optInt("turn") == 0 } }
    }
}
