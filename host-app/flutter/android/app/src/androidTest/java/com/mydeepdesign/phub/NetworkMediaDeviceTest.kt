package com.mydeepdesign.phub

import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.Cookie
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Requires the debug sandbox and a locally built sample in cache/network-media.
 * No injected credentials or pre-approved scopes. Proxy tests use a loopback tunnel. */
class NetworkMediaDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext

    private fun <T> main(action: () -> T): T {
        val task = FutureTask<T> { action() }
        inst.runOnMainSync(task)
        return task.get()
    }

    private fun note(message: String) {
        inst.sendStatus(0, Bundle().apply { putString("stream", "NetworkMedia $message\n") })
    }

    private fun await(label: String, timeout: Long = 15_000, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeout
        while (!condition()) {
            if (SystemClock.elapsedRealtime() >= end) error("Timed out: $label")
            SystemClock.sleep(150)
        }
    }

    private fun AccessibilityNodeInfo.find(label: String): AccessibilityNodeInfo? {
        if (isVisibleToUser && (contentDescription?.toString() == label || text?.toString() == label ||
                (label == "quality:fallback" && text?.startsWith("分轨播放失败，已切回原单文件") == true))) return this
        for (i in 0 until childCount) getChild(i)?.find(label)?.let { return it }
        return null
    }

    private fun AccessibilityNodeInfo.firstCard(): String? {
        val label = contentDescription?.toString()
        if (isVisibleToUser && label?.startsWith("播放视频 · ") == true) return label
        for (i in 0 until childCount) getChild(i)?.firstCard()?.let { return it }
        return null
    }

    private fun root() = inst.uiAutomation.rootInActiveWindow?.takeIf { it.packageName == context.packageName }

    // Never dump the accessibility tree. A login screen may contain a QR code or account data.
    private val failureCode = Regex("error:(http_[0-9]{3}|api_-?[0-9]{1,8}|unavailable|network_error|" +
        "invalid_response|expired|login_failed|not_logged_in|no_public_video|no_approved_mp4|host_not_allowed|" +
        "consent_required|permission_denied|video_error|timeout|request_failed)")

    private fun AccessibilityNodeInfo.checkStatus() {
        for (value in listOfNotNull(contentDescription, text)) {
            val label = value.toString()
            if (!isVisibleToUser) continue
            val code = label.removePrefix("quality:").replace("操作未完成 · ", "error:").replace("查询失败 · ", "error:")
            if (failureCode.matches(code)) error("Sample $code")
            if (label == "quality:none" || label.startsWith("暂无可用分轨")) error("No approved public split tracks")
            if (label.startsWith("quality:error:") || label.startsWith("查询失败 · ")) error("Public quality query failed")
        }
        for (i in 0 until childCount) getChild(i)?.checkStatus()
    }

    private fun waitForStatus(status: String, timeout: Long) {
        val stages = mutableSetOf<String>()
        await(status, timeout) {
            val page = root() ?: return@await false
            for ((code, label) in listOf("waiting" to "请用哔哩哔哩客户端扫码", "scanned" to "已扫码，请在手机上确认",
                    "loggedIn" to "登录成功，正在读取收藏夹")) {
                if (code !in stages && (page.find(code) != null || page.find(label) != null)) {
                    stages.add(code)
                    note("stage=$code")
                }
            }
            page.checkStatus()
            val localized = when (status) {
                "favorites" -> "已登录"
                "restored" -> "已恢复登录"
                "loggedOut" -> "已清除本机登录状态"
                else -> status
            }
            page.find(status) != null || page.find(localized) != null
        }
        note("$status PASS")
    }

    private fun tap(label: String) {
        await(label) {
            val node = root()?.find(label) ?: return@await false
            val bounds = Rect().also { node.getBoundsInScreen(it) }
            if (bounds.isEmpty || !node.isEnabled) return@await false
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try { inst.sendPointerSync(event) } finally { event.recycle() }
                SystemClock.sleep(60)
            }
            true
        }
    }

    private fun release(directory: File, app: String, build: String, dynamicCdn: Boolean): DebugBundleVerifier.VerifiedRelease {
        val input = File(context.cacheDir.canonicalFile, "network-media")
        val paths = listOf("main.lynx.bundle", "app.json")
        for (path in paths) {
            val file = File(input, path)
            require(file.isFile) { "Missing test asset: $path" }
            require(file.canonicalFile == file) { "Test asset must be a regular file" }
            require(file.length() in 1..16_777_216L) { "Invalid asset length" }
            file.copyTo(File(directory, path))
        }
        val config = File(directory, "app.json")
        val manifest = JSONObject(config.readText())
        val hosts = manifest.getJSONArray("networkHosts")
        require(hosts.length() in 1..16 && manifest.getJSONArray("networkGroups").length() > 0)
        if (dynamicCdn) {
            // Test-only development opt-in. Production still validates every source and redirect.
            val domains = manifest.getJSONArray("mediaDomains")
            require(domains.length() in 1..2 && domains.getString(0) == "*.bilivideo.com")
            if (domains.length() == 2) require(domains.getString(1) == "upos-lcdn-cqgl01.solseed.cn")
        }
        return DebugBundleVerifier.VerifiedRelease(
            app, build, build, manifest.getString("title"), HostAppKind.APP, directory,
            paths, List(hosts.length()) { hosts.getString(it) },
            storage = manifest.optBoolean("storage"), bluetooth = false, development = true,
        ).apply {
            navigation = DebugBundleVerifier.Navigation.read(config)
            unrestrictedNetwork = dynamicCdn
        }
    }

    private fun previewId() = UUID.nameUUIDFromBytes("phub.network-media.test".toByteArray()).toString()

    /** Clean up only this test's preview, even after upstream timeouts or a failed restore. */
    @Test fun clearTestPreview() {
        check(BuildConfig.DEBUG && context.packageName.endsWith(".minigametest"))
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("mode") == "cleanup")
        val owner = HostSessionStore(context).let { it.load()?.userId ?: it.lastLocalAccountId() ?: HOST_GUEST }
        HostNetworkGroups.revokeApp(context, owner, previewId(), true)
        check(HostNetworkGroups.grants(context, owner).none { it["appId"] == previewId() && it["preview"] == true })
        note("preview cleared PASS")
    }

    @Test fun directPlayback() {
        check(BuildConfig.DEBUG && context.packageName.endsWith(".minigametest"))
        check(!HostNetworkSettings.host().enabled) { "Disable the sandbox proxy for direct playback verification" }
        val args = InstrumentationRegistry.getArguments()
        val requested = args.getString("mode", "guest")
        val viaProxy = requested == "proxy" || requested == "socks"
        val mode = if (viaProxy) "guest" else requested
        require(mode in setOf("guest", "browse", "quality", "qualityMp4", "qualityFallback", "login", "restore", "logout"))
        val guest = mode == "guest" || mode == "browse" || mode == "quality" || mode == "qualityMp4" || mode == "qualityFallback"
        val dynamicCdn = args.getString("dynamicCdn", "false").toBooleanStrict()
        require(!dynamicCdn || guest) { "Dynamic CDN testing is guest-only" }
        val owner = HostSessionStore(context).let { it.load()?.userId ?: it.lastLocalAccountId() ?: HOST_GUEST }
        // Guest launches cannot reuse the dedicated login example's cookies.
        val app = if (guest) UUID.randomUUID().toString() else previewId()
        val build = UUID.randomUUID().toString()
        val directory = File(context.cacheDir, "${DebugBundleVerifier.cacheDirectory(true)}/$app/$build/$build")
        check(directory.mkdirs())
        val monitor = inst.addMonitor(HostMiniappActivity::class.java.name, null, false)
        val original = HostNetworkSettings.manual(context)
        val proxy = if (viaProxy) PlaybackProxy(requested == "socks") else null
        try {
            if (proxy != null) HostNetworkSettings.save(context, true, proxy.address)
            val release = release(directory, app, build, dynamicCdn)
            if (!viaProxy && guest) note("API DNS count=" + java.net.InetAddress.getAllByName("api.bilibili.com").size)
            note("mode=$requested proxy=$viaProxy dynamicCdn=$dynamicCdn")
            inst.uiAutomation.serviceInfo
            launchRuntimeFixture().use { scenario ->
                scenario.onActivity { host ->
                    host.startActivity(HostMiniappActivity.launchIntent(host, release.name, release.kind,
                        isolated = false) { reply ->
                        reply(HostMiniappActivity.LaunchResult.Ready(release, owner, ""))
                    })
                }
                val activity = inst.waitForMonitorWithTimeout(monitor, 15_000) as? HostMiniappActivity
                    ?: error("Missing native Lynx host")
                try {
                    await("Lynx view") { main { activity.createdLynxView && activity.hasWindowFocus() } }
                    if (!guest) tap("我的")
                    if (mode == "login") {
                        // Allow time for a user to opt into persistence, but never click that choice here.
                        val setup = args.getString("loginSetupMs", "0").toLong()
                        require(setup in 0..120_000L)
                        await("login controls") { root()?.find("扫码登录") != null }
                        val until = SystemClock.elapsedRealtime() + setup
                        while (SystemClock.elapsedRealtime() < until && root()?.find("扫码登录") != null) {
                            SystemClock.sleep(200)
                        }
                        if (root()?.find("扫码登录") != null) tap("扫码登录")
                        note("awaiting user approval and sign-in")
                        waitForStatus("favorites", 260_000)
                    } else if (mode == "restore" || mode == "logout") {
                        fun remembered() = HostNetworkGroups.grants(context, owner).any {
                            it["appId"] == app && it["preview"] == true && it["persist"] == true
                        }
                        check(remembered()) { "No previously approved persistent test session" }
                        tap("恢复登录")
                        waitForStatus("restored", 60_000)
                        if (mode == "logout") {
                            tap("退出登录")
                            waitForStatus("loggedOut", 15_000)
                            check(!remembered())
                        }
                        return
                    }
                    if (!guest) tap("热门")
                    if (mode == "browse") {
                        var card: String? = null
                        await("popular card", 45_000) {
                            root()?.checkStatus()
                            card = root()?.firstCard()
                            card != null
                        }
                        tap(requireNotNull(card))
                        note("popular card selected")
                    } else tap("播放公开视频")
                    checkVideo(activity, mode)
                } finally { main { activity.finish() } }
            }
            if (proxy != null) {
                proxy.verify()
                proxy.close()
                val client = okhttp3.OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS).build()
                val request = okhttp3.Request.Builder().url("https://api.bilibili.com/").build()
                try {
                    client.hostCall(request).execute().close()
                    error("Disconnected proxy unexpectedly returned a response")
                } catch (error: java.net.SocketException) {
                    // Android wraps refusal in SocketException for SOCKS sockets.
                    val detail = error.message.orEmpty()
                    check("127.0.0.1" in detail && proxy.address.substringAfterLast(':') in detail)
                    note("$requested API and media tunnels, disconnected proxy PASS")
                }
            }
        } finally {
            if (proxy != null) {
                // Instrumentation can terminate before SharedPreferences.apply reaches disk.
                check(context.getSharedPreferences("app_proxy", android.content.Context.MODE_PRIVATE)
                    .edit().putBoolean("enabled", false).putString("address", original).commit())
                proxy.close()
            }
            inst.removeMonitor(monitor)
            directory.parentFile?.deleteRecursively()
        }
    }

    private fun publicQualities(view: HostVideoView, hd: Boolean = false): List<String> {
        await("native quality menu", 45_000) {
            main {
                val controls = view.getPlayerView() as HostVideoControls
                val button = controls.findViewWithTag<android.view.View>("video-quality")
                if (button == null || button.visibility != android.view.View.VISIBLE) return@main false
                controls.setControls(true)
                button.performClick()
            }
        }
        var choices = emptyList<String>()
        await("no approved public quality returned", 45_000) {
            val page = root() ?: return@await false
            page.checkStatus()
            choices = (if (hd) listOf("360p", "720p") else listOf("360p", "480p", "240p")).filter { page.find(it) != null }
            if (hd) choices.size == 2 else choices.isNotEmpty() && page.find("单文件") != null
        }
        note("public choices=${choices.joinToString()}")
        return choices
    }

    private fun checkVideo(activity: HostMiniappActivity, mode: String) {
        // Observe the SDK-created native player, including apps with no companion/watch registration.
        val scope = HostMiniappActivity::class.java.getDeclaredField("capabilities").apply { isAccessible = true }
        val media = HostCapabilitySession::class.java.getDeclaredField("mediaPlaybacks").apply { isAccessible = true }
        val player = HostVideoView::class.java.getDeclaredField("player").apply { isAccessible = true }
        val rendered = HostVideoView::class.java.getDeclaredField("hasFiredFirstFrame").apply { isAccessible = true }
        val sources = HostVideoView::class.java.getDeclaredField("sources").apply { isAccessible = true }
        fun video(): HostVideoView? {
            val session = scope.get(activity) as? HostCapabilitySession ?: return null
            return (media.get(session) as Collection<*>).filterIsInstance<HostVideoView>().singleOrNull()
        }
        fun playing(from: Long) = main {
            val view = video() ?: return@main false
            // Enhanced playback intentionally disallows watchFrame / pixel analysis.
            view.getPlayerView().isShown && view.isPlaying() && view.getCurrentPosition() >= from &&
                rendered.getBoolean(view) && (player.get(view) as ExoPlayer).videoSize.width > 0
        }
        await("native first frame", 90_000) {
            root()?.checkStatus()
            playing(1200)
        }
        fun inspect(label: String, split: Boolean): HostMediaSources = main {
            val view = requireNotNull(video())
            val exo = player.get(view) as ExoPlayer
            val plan = requireNotNull(sources.get(view) as? HostMediaSources)
            check(view.splitActive == split && (plan.audio != null) == split)
            plan.checkAll {
                check(it.sessionId == null && it.headers.keys == setOf("Referer", "User-Agent"))
            }
            check(exo.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO))
            check(exo.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO))
            check(exo.volume == 0f && exo.videoSize.width > 0 && view.getDuration() > (if (mode == "browse") 0L else 92_000L))
            note("$label audio-selected muted durationMs=${view.getDuration()} width=${exo.videoSize.width} " +
                "height=${exo.videoSize.height} split=$split positionMs=${view.getCurrentPosition()} " +
                "sourceIndex=${view.sourceIndex} referer=true userAgent=true mediaSession=false")
            plan
        }
        val initial = inspect("first frame", false)
        if (mode == "browse") {
            await("video detail") { root()?.find("简介") != null }
            tap("返回")
            await("released player and visible catalog") {
                main { video() == null } && root()?.firstCard() != null
            }
            tap("搜索")
            await("search page") { root()?.find("搜索历史") != null }
            tap("热门")
            await("popular page") { root()?.firstCard() != null }
            note("details, release, search and return PASS")
            return
        }
        if (mode == "quality" || mode == "qualityMp4" || mode == "qualityFallback") {
            val originals = mutableSetOf<String>()
            initial.checkAll { originals.add(it.src) }
            var previous = initial

            // A 403 may arrive before the next accessibility poll. Capture only numeric
            // error codes and require an actual split item on the native player.
            fun switch(label: String, split: Boolean, seek: Boolean = false): Boolean {
                val view = main { requireNotNull(video()) }
                val exo = main { player.get(view) as ExoPlayer }
                val listener = object : Player.Listener {
                    var attempted = false
                    var failure: String? = null
                    override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                        if (item != null && view.splitActive && sources.get(view) !== previous) attempted = true
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        if (!attempted || failure != null) return
                        val http = generateSequence<Throwable>(error) { it.cause }
                            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
                        failure = "media3=${error.errorCode} http=${http?.responseCode ?: 0}"
                    }
                }
                var before = main {
                    exo.addListener(listener)
                    view.getCurrentPosition()
                }
                var fallback = false
                var failureReported = false
                try {
                    tap(label)
                    fun progress(afterSeek: Boolean) {
                        var start: Long? = null
                        var lastState = ""
                        await("new rendered source and progress for $label", 45_000) {
                            val page = root()
                            page?.checkStatus()
                            val failure = main { listener.failure }
                            if (failure != null && mode == "qualityFallback") {
                                val notice = page?.find("quality:fallback") != null
                                val state = main {
                                    "notice=$notice mounted=${video() === view} source=${sources.get(view) != null} " +
                                        "pair=${view.splitActive} frame=${rendered.getBoolean(view)} " +
                                        "state=${exo.playbackState} resume=${exo.playWhenReady} active=${view.isPlaying()}"
                                }
                                if (state != lastState) {
                                    note("recovery $state")
                                    lastState = state
                                }
                            }
                            if (failure != null && !fallback) {
                                if (!failureReported) {
                                    note("split failed choice=$label $failure")
                                    failureReported = true
                                }
                                check(split && mode == "qualityFallback") { "Split playback failed: $failure" }
                                if (page?.find("quality:fallback") == null) return@await false
                                fallback = true
                                start = null
                            }
                            main {
                                val plan = sources.get(view) as? HostMediaSources ?: return@main false
                                val wantSplit = split && !fallback
                                if (view.splitActive != wantSplit || plan === previous ||
                                    (!fallback && plan.current.src == previous.current.src) ||
                                    !view.getPlayerView().isShown || !rendered.getBoolean(view) ||
                                    !view.isPlaying() || exo.videoSize.width <= 0) return@main false
                                val now = view.getCurrentPosition()
                                if (afterSeek && !fallback) return@main now in 16_000L..22_000L
                                if (start == null) {
                                    check(now in (before - 500)..(before + 5_000)) {
                                        "$label lost playback position (beforeMs=$before afterMs=$now)"
                                    }
                                    start = now
                                }
                                now >= requireNotNull(start) + 450
                            }
                        }
                    }
                    progress(false)
                    if (seek && !fallback) {
                        inspect(label, split)
                        before = 15_000
                        main { view.seek(before) }
                        progress(true)
                    }
                    val plan = inspect(if (fallback) "automatic MP4 recovery" else label, split && !fallback)
                    if (label == "720p") {
                        check(plan.current.src !in originals && main { exo.videoSize.height == 720 })
                    } else if (split && !fallback) {
                        check(plan.current.src !in originals && plan.audio?.src != plan.current.src)
                    } else check(plan.current.src in originals) { "Did not return to the original MP4" }
                    previous = plan
                    return !fallback
                } finally { main { exo.removeListener(listener) } }
            }
            if (mode == "qualityMp4") {
                val view = main { requireNotNull(video()) }
                fun checkOriginal() = main {
                    check(video() === view && (player.get(view) as ExoPlayer).videoSize.height == 360)
                }
                checkOriginal()
                publicQualities(view, hd = true)
                check(switch("720p", false, seek = true))
                publicQualities(view, hd = true)
                check(switch("360p", false))
                checkOriginal()
                note("quality result=720p-played manual-return=original-360p")
            } else {
                val choices = publicQualities(main { requireNotNull(video()) })
                val switched = switch(choices.first(), true, seek = true) &&
                    (choices.size < 2 || run {
                        publicQualities(main { requireNotNull(video()) })
                        switch(choices[1], true)
                    })
                if (switched) {
                    publicQualities(main { requireNotNull(video()) })
                    switch("单文件", false)
                    note("quality result=split-played manual-return=original-MP4")
                } else {
                    note("quality result=split-failed automatic-return=original-MP4")
                }
            }
        }
        main { requireNotNull(video()).setFullscreen(true) {} }
        await("fullscreen") { main { video()?.watchFullscreen == true } }
        main { requireNotNull(video()).seek(90_000) }
        await("playback after seek", 35_000) { playing(91_000) }
        main {
            val view = requireNotNull(video())
            check(view.watchFullscreen && view.getCurrentPosition() < 110_000)
            note("fullscreen seekMs=${view.getCurrentPosition()} sourceIndex=${view.sourceIndex}")
            view.pause()
            view.setFullscreen(false) {}
        }
        await("paused inline") { main { video()?.let { !it.watchFullscreen && !it.isPlaying() } == true } }
        note("pause PASS")
    }

    @Test fun cookieIsolationAndRevocation() {
        check(BuildConfig.DEBUG && context.packageName.endsWith(".minigametest"))
        val owner = UUID.randomUUID().toString()
        val app = UUID.randomUUID().toString()
        val config = JSONObject("""{"networkGroups":[{"id":"test","origins":["https://login.example.org","https://api.example.org"]}]}""")
        val login = ServiceOrigin.parse("https://login.example.org/")
        val api = ServiceOrigin.parse("https://api.example.org/account")
        fun cookie(value: String) = requireNotNull(Cookie.parse(login, "$value; Secure; Max-Age=60; Path=/"))
        fun denied(operation: () -> Unit) {
            assertTrue("Expected a permission rejection", runCatching(operation).exceptionOrNull() is SecurityException)
        }
        launchRuntimeFixture().use { scenario ->
            val scopes = mutableListOf<HostNetworkGroups>()
            fun scope(account: String, application: String, preview: Boolean): HostNetworkGroups {
                scenario.onActivity { host ->
                    scopes.add(HostNetworkGroups(host, account, application, "Fixture", preview, config,
                        { it.host in setOf(login.host, api.host) }, { true }))
                }
                return scopes.last()
            }
            try {
                val groups = scope(owner, app, true)
                val replies = LinkedBlockingQueue<Pair<String?, String?>>()
                main {
                    groups.create(login, JSONObject().put("group", "test").put("persist", false)) { id, error ->
                        replies.offer(id to error)
                    }
                }
                // Only this synthetic, no-network fixture can receive automated consent.
                await("fixture grant sheet") {
                    val dialog = root() ?: return@await false
                    dialog.find("允许共享登录状态？") != null && dialog.find("允许本次") != null &&
                        dialog.find("允许并记住") == null
                }
                tap("允许本次")
                val session = requireNotNull(replies.poll(10, TimeUnit.SECONDS)?.first)
                groups.save(session, login, listOf(cookie("local=A"), cookie("shared=B; Domain=example.org")))
                assertEquals("shared=B", groups.header(session, api))
                assertTrue(groups.header(session, login)?.contains("local=A") == true)
                denied { groups.header(session, ServiceOrigin.parse("https://other.example.org/")) }
                denied { scope(owner, UUID.randomUUID().toString(), true).header(session, api) }
                denied { scope(UUID.randomUUID().toString(), app, true).header(session, api) }
                denied { scope(owner, app, false).header(session, api) }
                val grant = HostNetworkGroups.grants(context, owner).single()
                assertEquals(false, grant["persist"])
                check(HostNetworkGroups.revoke(context, owner, grant["grantId"] as String))
                denied { groups.save(session, login, listOf(cookie("late=C; Domain=example.org"))) }
                denied { groups.header(session, api) }
                assertTrue(HostNetworkGroups.grants(context, owner).isEmpty())
                note("synthetic host-only, account, app, preview isolation and late-write denial PASS")

                // These two pages share only the synthetic grant and its protected cookie store.
                // No HTTP calls or pre-existing account permissions are involved.
                fun durable(page: HostNetworkGroups, prompt: Boolean): String {
                    main {
                        page.create(login, JSONObject().put("group", "test").put("persist", true)) { id, error ->
                            replies.offer(id to error)
                        }
                    }
                    if (prompt) {
                        await("synthetic persistence prompt") {
                            val dialog = root() ?: return@await false
                            dialog.find("允许共享登录状态？") != null && dialog.find("允许并记住") != null &&
                                dialog.find("允许本次") == null
                        }
                        tap("允许并记住")
                    }
                    return requireNotNull(replies.poll(10, TimeUnit.SECONDS)?.first)
                }
                val saved = durable(groups, true)
                groups.save(saved, login, listOf(cookie("persistent=A; Domain=example.org"),
                    requireNotNull(Cookie.parse(login, "session=B; Domain=example.org; Path=/; Secure"))))
                main { groups.close() }
                val restored = scope(owner, app, true)
                val opened = durable(restored, false)
                assertNotEquals(saved, opened)
                assertEquals("persistent=A", restored.header(opened, api))
                restored.clear(opened)
                denied { restored.header(opened, api) }
                assertTrue(HostNetworkGroups.grants(context, owner).isEmpty())
                note("synthetic Keystore restore, session expiry and clear PASS")
            } finally {
                main { scopes.forEach { it.close() } }
                HostNetworkGroups.revokeAll(context, owner)
            }
        }
    }
}
