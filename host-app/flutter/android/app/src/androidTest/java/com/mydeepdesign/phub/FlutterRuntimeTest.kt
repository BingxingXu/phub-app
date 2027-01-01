package com.mydeepdesign.phub

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** One isolated run per runtime. Checks the same engine across Flutter routes. */
class FlutterRuntimeTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext
    private val manager = app.getSystemService(ActivityManager::class.java)
    private val registry = HostRuntimeRegistry.shared
    private val flutter = "com.mydeepdesign.phub.HostFlutterActivity"
    private val engineCount by lazy { Class.forName(flutter, true, app.classLoader).getMethod("liveEngines") }

    private fun <T> main(block: () -> T): T {
        val task = FutureTask<T> { block() }
        inst.runOnMainSync(task)
        return task.get()
    }

    private fun engines() = main { engineCount.invoke(null) as Int }

    private fun trace(line: String) {
        Log.i("FlutterRuntimeTest", line)
        inst.sendStatus(0, Bundle().apply { putString("stream", "$line\n") })
    }

    private fun await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 30_000
        while (!condition()) {
            if (SystemClock.elapsedRealtime() > deadline) {
                val states = main { registry.snapshot().map { it["state"] to it["errorCode"] } }
                error("Timed out: $label, sessions=$states, engines=${engines()}, top=${foreground()?.topActivity}")
            }
            SystemClock.sleep(100)
        }
    }

    @Suppress("DEPRECATION")
    private fun foreground() = manager.getRunningTasks(1).firstOrNull()

    @Suppress("DEPRECATION")
    private fun ActivityManager.RecentTaskInfo.documentId() = if (Build.VERSION.SDK_INT >= 29) taskId else id

    private fun documents() = manager.appTasks.mapNotNull { runCatching { it.taskInfo }.getOrNull() }
        .filter { it.baseIntent.component?.className in setOf(MiniTaskActivity::class.java.name,
            GodotSessionActivity::class.java.name) }

    // Flutter exposes virtual AccessibilityNodeInfo children. Text search on the Android
    // view hierarchy alone misses them, especially when the label is merged into a button.
    private fun AccessibilityNodeInfo.nodes(): Sequence<AccessibilityNodeInfo> = sequence {
        yield(this@nodes)
        for (i in 0 until childCount) getChild(i)?.let { yieldAll(it.nodes()) }
    }

    private fun visibleNodes(home: Activity): List<AccessibilityNodeInfo> {
        if (!main { home.hasWindowFocus() }) return emptyList()
        val root = inst.uiAutomation.rootInActiveWindow ?: return emptyList()
        if (root.packageName != app.packageName) return emptyList()
        return root.nodes().filter { it.isVisibleToUser }.toList()
    }

    private fun AccessibilityNodeInfo.hasLabel(label: String, exact: Boolean): Boolean =
        listOfNotNull(text, contentDescription, if (Build.VERSION.SDK_INT >= 28) tooltipText else null).any { value ->
            if (exact) value.lines().any { it.trim() == label } else value.contains(label)
        }

    private fun click(home: Activity, label: String, exact: Boolean = false, longPress: Boolean = false) {
        val action = if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        var lastScroll = 0L
        await("Flutter action $label") {
            val nodes = visibleNodes(home)
            for (match in nodes.filter { it.hasLabel(label, exact) }) {
                val button = generateSequence(match) { it.parent }.firstOrNull {
                    it.isEnabled && (if (longPress) it.isLongClickable else it.isClickable)
                }
                if (button?.performAction(action) == true) return@await true
            }
            if (!exact && SystemClock.elapsedRealtime() - lastScroll > 800) {
                nodes.firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                lastScroll = SystemClock.elapsedRealtime()
            }
            false
        }
    }

    private fun launch(): Activity {
        val intent = Intent().setClassName(app, flutter)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        return inst.startActivitySync(intent)
    }

    private fun openApps(home: Activity) = click(home, "应用", exact = true)

    // A new engine or a popping route can replace the semantics tree between
    // ACTION_CLICK and the Flutter frame. Only reselect an unselected shell
    // tab. Never replay a form submission, role edit or account operation.
    private fun selectTab(home: Activity, tab: String, marker: String) {
        var nextAttempt = 0L
        var attempts = 0
        await("tab $tab -> $marker") {
            val nodes = visibleNodes(home)
            val button = nodes.firstOrNull { it.hasLabel(tab, true) && it.isClickable && it.isEnabled }
                ?: return@await false
            if (nodes.any { it.hasLabel(marker, false) }) return@await true
            val now = SystemClock.elapsedRealtime()
            if (!button.isSelected && attempts < 3 && now >= nextAttempt) {
                if (button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) attempts++
                nextAttempt = now + 1000
            }
            false
        }
    }

    // Capture only the Flutter renderer, never the device display or other app windows.
    private fun View.flutterRenderer(): View? {
        if (!isShown || width == 0 || height == 0) return null
        if (javaClass.name in setOf("io.flutter.embedding.android.FlutterSurfaceView",
                "io.flutter.embedding.android.FlutterTextureView")) return this
        if (this is ViewGroup) for (index in 0 until childCount) {
            getChildAt(index).flutterRenderer()?.let { return it }
        }
        return null
    }

    private fun capturePage(home: Activity, name: String) {
        if (InstrumentationRegistry.getArguments().getString("pages") != "yes") return
        check(app.packageName in setOf("com.mydeepdesign.phub.community.minigametest",
                "com.mydeepdesign.phub.community.rigchat.minigametest",
                "com.mydeepdesign.phub.community.parity.minigametest") && BuildConfig.DEBUG)
        inst.waitForIdleSync()
        SystemClock.sleep(350) // Let the Flutter route transition and glass animation finish.
        val (view, bounds, frame) = main {
            check(home.hasWindowFocus() && home.javaClass.name == flutter)
            val root = home.window.decorView
            val renderer = requireNotNull(root.flutterRenderer())
            val edges = requireNotNull(ViewCompat.getRootWindowInsets(root)).getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime())
            val offset = IntArray(2)
            renderer.getLocationInWindow(offset)
            val crop = Rect(edges.left, edges.top, root.width - edges.right, root.height - edges.bottom)
            crop.offset(-offset[0], -offset[1])
            check(crop.intersect(0, 0, renderer.width, renderer.height))
            val bitmap = when (renderer) {
                is TextureView -> requireNotNull(renderer.bitmap)
                is SurfaceView -> Bitmap.createBitmap(renderer.width, renderer.height, Bitmap.Config.ARGB_8888)
                else -> error("Unsupported Flutter renderer")
            }
            Triple(renderer, crop, bitmap)
        }
        try {
            if (view is SurfaceView) {
                val status = LinkedBlockingQueue<Int>(1)
                PixelCopy.request(view, frame, { status.offer(it) }, Handler(Looper.getMainLooper()))
                assertEquals(PixelCopy.SUCCESS, status.poll(5, TimeUnit.SECONDS) ?: -1)
            }
            val page = Bitmap.createBitmap(frame, bounds.left, bounds.top, bounds.width(), bounds.height())
            try {
                check(main { home.hasWindowFocus() && view.isAttachedToWindow })
                val dir = File(app.filesDir, "flutter-pages")
                check(dir.isDirectory || dir.mkdirs())
                File(dir, "$name.png").outputStream().use { check(page.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                trace("SHELL capture=files/flutter-pages/$name.png width=${page.width} height=${page.height}")
            } finally {
                if (page !== frame) page.recycle()
            }
        } finally {
            frame.recycle()
        }
    }

    // Compare the rendered messages against committed Rust turns.
    private fun sharedHistory(role: String, thread: String = ""): List<HostChatMessage> {
        val file = File(app.noBackupFilesDir, "role-chat-v1.sqlite3")
        if (!file.exists()) return emptyList()
        val owner = HostMediaFiles.digest(HOST_GUEST)
        return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT id,question,answer FROM turns WHERE owner=? AND role=? AND thread=? ORDER BY id DESC LIMIT 2",
                arrayOf(owner, role, thread)).use { rows ->
                val messages = mutableListOf<HostChatMessage>()
                while (rows.moveToNext()) {
                    val id = rows.getLong(0)
                    messages.add(0, HostChatMessage("assistant", rows.getString(2), 0L, id))
                    messages.add(0, HostChatMessage("user", rows.getString(1), 0L, id))
                }
                messages
            }
        }
    }

    /** Exercise the real Dart shell and Rust GGUF model. */
    @Test fun businessShell() {
        assumeTrue("Explicit sandbox test", InstrumentationRegistry.getArguments().getString("shell") == "rig")
        check(BuildConfig.DEBUG && app.packageName.endsWith(".minigametest"))
        val auth = HostSessionStore(app)
        fun requireGuest() {
            check(auth.load() == null && auth.lastLocalAccountId() == null) { "Requires an isolated guest" }
        }
        requireGuest()
        check(documents().isEmpty() && engines() == 0) { "Existing tasks must remain untouched" }
        val roleId = BuiltinRole.card(app).id
        fun recent() = sharedHistory(roleId).takeLast(2)
        val previous = recent().lastOrNull()?.rowId ?: 0L
        val prompt = "只回答数字，七加五等于几？"
        val homes = mutableListOf<Activity>()
        fun shown(home: Activity, marker: String) =
            visibleNodes(home).any { it.hasLabel(marker, exact = false) }
        fun composer(home: Activity) = visibleNodes(home).singleOrNull { it.isEditable && it.isEnabled }
        fun openInbox(): Activity {
            val home = launch().also(homes::add)
            await("chat inbox") {
                engines() == 1 && shown(home, "我的角色") &&
                    (composer(home) != null || shown(home, "与小皮聊天"))
            }
            return home
        }
        fun enterChat(home: Activity, restored: Boolean) {
            if (composer(home) == null) {
                click(home, if (restored) "最近与小皮的对话" else "与小皮聊天")
            }
            await("chat composer") { composer(home) != null }
        }
        fun closeChat(home: Activity) {
            main { home.finish() }
            await("shell teardown") { main { home.isDestroyed } && engines() == 0 }
        }
        try {
            inst.uiAutomation.serviceInfo
            val home = openInbox()
            openApps(home)
            await("apps") { shown(home, "应用市场") }
            capturePage(home, "apps")
            click(home, "设备", exact = true)
            await("devices") { shown(home, "服务市场") && shown(home, "设备") }
            capturePage(home, "devices")
            click(home, "我的", exact = true)
            await("profile") { shown(home, "外观") && shown(home, "语言") }
            capturePage(home, "profile")
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            await("back to inbox") { shown(home, "我的角色") }
            enterChat(home, restored = false)
            trace("SHELL navigation=chat,apps,devices,profile,back")
            requireGuest()
            val input = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, prompt)
            }
            // Flutter only registers SET_TEXT on a focused, editable field.
            await("focus composer") {
                val field = composer(home) ?: return@await false
                check(field.text.isNullOrBlank()) { "Refusing to overwrite a draft" }
                field.isFocused || field.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            await("composer input") {
                val field = composer(home) ?: return@await false
                field.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT } &&
                    field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, input)
            }
            await("draft") { composer(home)?.text?.contains(prompt) == true }
            val start = SystemClock.elapsedRealtime()
            click(home, "发送", exact = true)
            await("new committed local turn") {
                val messages = recent()
                messages.size == 2 && messages.first().rowId > previous &&
                    messages.first().role == "user" && messages.first().content == prompt &&
                    messages.last().role == "assistant"
            }
            val reply = recent().last()
            check(Regex("(?<![0-9])12(?![0-9])|十二").containsMatchIn(reply.content)) {
                "Unexpected arithmetic result"
            }
            await("visible answer") { shown(home, reply.content.trim()) }
            trace("SHELL guest arithmetic=pass ms=${SystemClock.elapsedRealtime() - start}")
            closeChat(home)
            val reopened = openInbox()
            var lastScroll = SystemClock.elapsedRealtime()
            await("restored inbox preview") {
                val nodes = visibleNodes(reopened)
                val section = nodes.firstOrNull { it.hasLabel("最近会话", false) }
                if (section != null && nodes.any {
                        it.hasLabel("最近与小皮的对话", false) && it.hasLabel(reply.content.trim().take(40), false)
                    }) return@await true
                // Short landscape layouts may initially clip the bottom of the inbox.
                if (SystemClock.elapsedRealtime() - lastScroll > 900) {
                    val anchor = section ?: nodes.firstOrNull { it.hasLabel("我的角色", false) }
                    generateSequence(anchor) { it.parent }.firstOrNull { it.isScrollable }
                        ?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    lastScroll = SystemClock.elapsedRealtime()
                }
                false
            }
            requireGuest()
            capturePage(reopened, "chat")
            enterChat(reopened, restored = true)
            await("restored chat") { shown(reopened, prompt) && shown(reopened, reply.content.trim()) }
            requireGuest()
            assertEquals(reply.rowId, recent().last().rowId)
            closeChat(reopened)
            trace("SHELL history=restored engines=0")
        } finally {
            main { homes.filterNot { it.isDestroyed || it.isFinishing }.forEach { it.finish() } }
        }
    }

    /** Read-only flows from the normal isolated guest shell. No BLE scan or device grants. */
    @Test fun sharedHostPages() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("shell") == "rig")
        check(BuildConfig.DEBUG && app.packageName == "com.mydeepdesign.phub.community.rigchat.minigametest")
        check(HostOwner.read(app) == HostOwner(HOST_GUEST, null))
        check(documents().isEmpty() && engines() == 0)
        inst.uiAutomation.serviceInfo
        val home = launch()
        fun shown(label: String) = visibleNodes(home).any { it.hasLabel(label, false) }
        fun back(label: String) {
            main { (home as ComponentActivity).onBackPressedDispatcher.onBackPressed() }
            await("back to $label") { shown(label) }
        }
        try {
            await("guest inbox") { shown("我的角色") }
            click(home, "设备", exact = true)
            await("service inventory") { shown("已安装的服务") && shown("视频服务") }
            trace("SHARED services and device inventory")
            click(home, "我的", exact = true)
            click(home, "账号管理")
            await("guest account") { shown("未登录") && shown("登录") }
            click(home, "登录", exact = true)
            // Flutter exposes field labels as hintText on recent Android versions.
            await("login form") {
                val fields = visibleNodes(home).filter { it.isEditable && it.isEnabled }
                fields.size == 2 && fields.any { it.isPassword } && shown("登录 PHub")
            }
            back("未登录")
            back("外观")
            trace("SHARED guest account and login form")
            click(home, "外观")
            await("appearance options") { shown("跟随系统") && shown("深色") && shown("浅色") }
            back("账号管理")
            click(home, "语言")
            await("language options") { shown("English") && shown("简体中文") }
            back("账号管理")
            trace("SHARED appearance and language")
            openApps(home)
            click(home, "下载管理")
            await("download list") { shown("还没有下载的应用") || shown("左滑应用可移除下载") }
            check(HostOwner.read(app) == HostOwner(HOST_GUEST, null))
            trace("SHARED scoped download list")
        } finally {
            main { if (!home.isDestroyed && !home.isFinishing) home.finish() }
            await("host pages closed") { main { home.isDestroyed } && engines() == 0 }
        }
    }

    @Test fun boundReplayMemory() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("shell") == "rig")
        check(BuildConfig.DEBUG && app.packageName == "com.mydeepdesign.phub.community.rigchat.minigametest")
        check(HostOwner.read(app) == HostOwner(HOST_GUEST, null) && engines() == 0)
        val archive = HostAgentStore(app, HOST_GUEST, agentId(), "fixture")
        // Do not evict, edit or delete any pre-existing replay or character.
        check(archive.replays().isEmpty() && documents().isEmpty())
        val library = RoleLibrary(app, HOST_GUEST)
        val profiles = app.getSharedPreferences("home_role_profiles", 0)
        val prefs = app.getSharedPreferences("chat-settings", 0)
        val key = "roles-$HOST_GUEST"
        val hadList = prefs.contains(key)
        val id = agentId()
        val card = HostCharacter(id, "晴空", "", "测试", "", "natural", true, marketVersion = "v1")
        val title = "经历验证" + id.take(6)
        val seat = AgentRole(id, card.name, card.marketVersion)
        val grant = agentGrant(title, mapOf("A" to seat), "fixture", false, 0)
        inst.uiAutomation.serviceInfo
        try {
            check(profiles.edit().also { library.saveMarket(it, card, RoleAvatar(null)) }.commit())
            check(prefs.edit().putStringSet(key, prefs.getStringSet(key, null).orEmpty() + id).commit())
            val handle = archive.create(org.json.JSONObject(), grant).getString("handle")
            archive.finish(handle, org.json.JSONObject().put("label", "完成"))
            val home = launch()
            try {
                openApps(home)
                click(home, "对局回放")
                click(home, title)
                val offer = "保存经历 · A 席 晴空"
                click(home, offer)
                click(home, "取消", true)
                await("cancel memory") { visibleNodes(home).any { it.hasLabel(offer, false) } }
                check(archive.experiences(id).isEmpty())
                click(home, offer)
                click(home, "确认并允许引用")
                await("approved memory") { archive.approvedForHome(id).singleOrNull()?.contains(title) == true }
                click(home, "删除本局")
                click(home, "同时删除经历")
                await("linked deletion") { archive.replays().isEmpty() && archive.experiences(id).isEmpty() }
            } finally { main { if (!home.isDestroyed) home.finish() } }
        } finally {
            archive.discard()
            archive.replays().filter { it.title == title && it.bindings.optJSONObject("A")?.optString("id") == id }
                .forEach { archive.deleteReplay(it.game, true) }
            val others = prefs.getStringSet(key, null).orEmpty() - id
            check(prefs.edit().apply {
                if (!hadList && others.isEmpty()) remove(key) else putStringSet(key, others)
            }.commit())
            check(profiles.edit().also { library.remove(it, id) }.commit())
        }
    }

    @Test fun sharedMarketAndReplay() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("shell") == "rig")
        check(BuildConfig.DEBUG && app.packageName == "com.mydeepdesign.phub.community.rigchat.minigametest")
        check(HostOwner.read(app) == HostOwner(HOST_GUEST, null) && engines() == 0)
        inst.uiAutomation.serviceInfo
        val archive = HostAgentStore(app, HOST_GUEST, agentId(), "fixture")
        // The store has a retention cap. Never displace even one existing game.
        val fixture = if (archive.replays().isEmpty()) {
            val title = "回放验证"
            val handle = archive.create(org.json.JSONObject(), org.json.JSONObject().put("title", title))
            archive.finish(handle.getString("handle"), org.json.JSONObject().put("label", "记录完成"))
            archive.replays().single { it.title == title }.game
        } else null
        val home = launch()
        fun shown(label: String, exact: Boolean = false) = visibleNodes(home).any { it.hasLabel(label, exact) }
        try {
            openApps(home)
            click(home, "应用市场")
            await("live catalog") { shown("探索市场") && (shown("下载", true) || shown("打开", true)) }
            trace("P1 Flutter catalog with live offers")
            click(home, "下载管理")
            await("download inventory") { shown("还没有下载的应用") || shown("左滑应用可移除下载") }
            trace("P1 download inventory")
            main { (home as ComponentActivity).onBackPressedDispatcher.onBackPressed() }
            click(home, "对局回放")
            if (fixture != null) {
                click(home, "回放验证")
                await("public replay") { shown("查看总结") && shown("记录完成") }
                trace("P1 public replay detail")
            } else {
                await("replay list") { shown(archive.replays().first().title) }
                trace("P1 existing replay list")
            }
        } finally {
            main { if (!home.isDestroyed) home.finish() }
            if (fixture != null) archive.deleteReplay(fixture, false)
        }
    }

    // Only an empty, isolated guest library can be used for this live download.
    @Test fun downloadRoundTrip() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveDownload") == "true")
        check(BuildConfig.DEBUG && app.packageName == "com.mydeepdesign.phub.community.rigchat.minigametest")
        check(HostOwner.read(app) == HostOwner(HOST_GUEST, null) && engines() == 0)
        val library = HostDownloadStore(app)
        check(library.load(HOST_GUEST).isEmpty())
        inst.uiAutomation.serviceInfo
        val home = launch()
        fun shown(label: String) = visibleNodes(home).any { it.hasLabel(label, false) }
        try {
            openApps(home)
            click(home, "应用市场")
            click(home, "下载", exact = true)
            await("download result") { check(!shown("重试")); shown("安装完成") }
            val copy = library.load(HOST_GUEST).single()
            check(library.isPresent(copy))
            trace("P1 signed payload verified and recorded")
            click(home, "完成", exact = true)
            await("installed offer") { visibleNodes(home).any { it.hasLabel("打开", true) } }
            click(home, "下载管理")
            await("stored copy") { shown(copy.name) && shown("左滑应用可移除下载") }
            check(library.load(HOST_GUEST).single() == copy)
            await("remove action") {
                visibleNodes(home).firstOrNull { it.isDismissable }
                    ?.performAction(AccessibilityNodeInfo.ACTION_DISMISS) == true
            }
            await("confirm removal") { shown("仅移除下载文件") }
            click(home, "移除", exact = true)
            await("empty library") { shown("还没有下载的应用") }
            check(library.load(HOST_GUEST).isEmpty())
            trace("P1 downloads and confirmed removal")
        } finally {
            main { if (!home.isDestroyed) home.finish() }
        }
    }

    // Opt-in only. Read two lines from a private FIFO in the isolated debug app sandbox.

    @Test fun accountRoundTrip() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveAccount") == "true")
        check(BuildConfig.DEBUG && app.packageName == "com.mydeepdesign.phub.community.rigchat.minigametest")
        val input = File(app.cacheDir, "account-round-trip")
        val values = try {
            check(android.system.OsConstants.S_ISFIFO(android.system.Os.lstat(input.path).st_mode))
            input.readLines()
        } finally { check(input.delete()) }
        check(values.size == 2 && values.all { it.isNotBlank() })
        val store = HostSessionStore(app)
        check(store.load() == null && engines() == 0)
        val remembered = store.lastLocalAccountId()
        inst.uiAutomation.serviceInfo
        var home = launch()
        fun shown(label: String) = visibleNodes(home).any { it.hasLabel(label, false) }
        fun recreated() {
            await("new owner engine") {
                val live = main {
                    androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                        .singleOrNull { it.javaClass.name == flutter && it !== home }
                }
                if (live == null || !main { live.hasWindowFocus() }) false else {
                    home = live
                    true
                }
            }
        }
        try {
            click(home, "我的", exact = true)
            click(home, "账号管理")
            click(home, "登录", exact = true)
            await("login") { shown("登录 PHub") && visibleNodes(home).count { it.isEditable && it.isEnabled } == 2 }
            for ((i,value) in values.withIndex()) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                }
                fun field() = visibleNodes(home).singleOrNull { it.isEditable && it.isEnabled && it.isPassword == (i == 1) }
                await("focus login field $i") {
                    val node = field() ?: return@await false
                    if (!node.isFocused) node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    node.isFocused
                }
                await("set login field $i") { field()?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) == true }
                if (i == 0) await("email entered") { field()?.text?.contains(value) == true }
                SystemClock.sleep(350)
            }
            trace("P1 login form filled")
            click(home, "登录", exact = true)
            await("session persisted") {
                val errors = listOf("请输入有效邮箱", "请输入密码", "无法登录", "网络不可用", "请求过于频繁", "请检查输入", "操作失败")
                errors.firstOrNull { shown(it) }?.let { error("Login page: $it") }
                store.load() != null
            }
            recreated()
            trace("P1 login and owner change")
            val client = HostAuthClient(requireNotNull(hostClientConfig.authOrigin), hostClientConfig.authKey, store)
            val session = checkNotNull(client.restore())
            val fresh = client.refreshAfterUnauthorized(session.accessToken)
            check(session.userId == fresh.userId && session.loginId == fresh.loginId &&
                session.refreshToken != fresh.refreshToken && store.load() == fresh)
            trace("P1 refresh rotation persisted")
            await("signed-in inbox") { shown("我的角色") }
            selectTab(home, "应用", "最近使用")
            click(home, "应用市场")
            await("signed in offers") {
                shown("探索市场") && visibleNodes(home).any { it.hasLabel("下载", true) || it.hasLabel("打开", true) }
            }
            trace("P1 signed-in market")
            main { (home as ComponentActivity).onBackPressedDispatcher.onBackPressed() }
            click(home, "我的", exact = true)
            await("signed-in account card") { shown("积分余额") || shown("账号管理") }
            click(home, if (shown("积分余额")) "积分余额" else "账号管理")
            click(home, "退出登录")
            click(home, "退出", exact = true)
            await("guest owner restored") { store.load() == null }
            recreated()
            await("guest shell") { shown("我的角色") }
            if (remembered == null && store.lastLocalAccountId() == session.userId) {
                app.getSharedPreferences("workbench_host_local_account", 0).edit()
                    .remove("last_account_id").commit()
            }
            trace("P1 logout to guest")
        } finally {
            main { if (!home.isDestroyed) home.finish() }
        }
    }

    @Test fun directRigChat() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("shell") == "rig")
        check(BuildConfig.DEBUG && app.packageName == "com.mydeepdesign.phub.community.rigchat.minigametest")
        check(HostOwner.read(app) == HostOwner(HOST_GUEST, null))
        check(documents().isEmpty() && engines() == 0)
        check(app.getSharedPreferences("chat-settings", 0).getString("rig-engine-$HOST_GUEST", "local") == "local")
        val role = BuiltinRole.card(app).id
        fun history() = sharedHistory(role)
        inst.uiAutomation.serviceInfo
        val home = launch()
        fun shown(text: String) = visibleNodes(home).any { it.hasLabel(text, false) }
        fun field() = visibleNodes(home).singleOrNull { it.isEditable && it.isEnabled }
        fun ask(prompt: String, status: String): String {
            val previous = history().lastOrNull()?.rowId ?: 0L
            await("focus composer") {
                val input = field() ?: return@await false
                check(input.text.isNullOrBlank())
                input.isFocused || input.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, prompt)
            }
            await("set prompt") { field()?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) == true }
            await("draft") { field()?.text?.contains(prompt) == true }
            click(home, "发送", exact = true)
            await("agent progress $status") { shown(status) }
            await("one persisted and visible answer") {
                // A second SQLite implementation must not try to recover Rust's
                // active rollback journal through an OPEN_READONLY handle.
                if (shown("停止生成") || field()?.isEnabled != true) return@await false
                val rows = history().filter { it.rowId > previous }
                rows.size == 2 && rows.first().content == prompt && rows.last().role == "assistant" &&
                    rows.last().content.isNotBlank() && shown(rows.last().content.trim())
            }
            // The streaming placeholder and final row have separate semantics trees.
            await("completed agent activity $status") { shown(status) && !shown("停止生成") }
            return history().last().content
        }
        try {
            await("entry") { field() != null || shown("与小皮聊天") || shown("最近与小皮的对话") }
            if (field() == null) click(home, if (shown("最近与小皮的对话")) "最近与小皮的对话" else "与小皮聊天")
            val answer = ask("只回答数字，七加五等于几？", "Skill · role-chat")
            check(answer.contains("12") || answer.contains("十二"))
            trace("DIRECT chat skill=role-chat arithmetic=pass provider=rust-gguf")
            fun clock() = java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(java.util.Date())
            val before = clock()
            val time = ask("现在几点？", "local_time ✓")
            check(time.contains(before) || time.contains(clock())) { "Clock reply differs from device time" }
            capturePage(home, "rig-chat")
            trace("DIRECT chat mcp=local_time ui=pass history=two-turns")
        } finally {
            main { if (!home.isDestroyed) home.finish() }
        }
    }

    @Test fun guestRoleEditors() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("roles") == "yes")
        check(BuildConfig.DEBUG && BuildConfig.PHUB_FLUTTER_HOST &&
            app.packageName in setOf("com.mydeepdesign.phub.community.parity.minigametest",
                "com.mydeepdesign.phub.community.rigchat.minigametest"))
        // Sign-out retains the last ID. Only the active owner may scope a draft.
        fun guest() = check(HostOwner.read(app) == HostOwner(HOST_GUEST, null))
        guest()
        check(engines() == 0 && documents().isEmpty())
        inst.uiAutomation.serviceInfo
        // A previous run may have left a test role. Never edit an older namesake.
        val suffix = java.util.UUID.randomUUID().toString().take(6)
        val original = "小松$suffix"
        val renamed = "松果$suffix"
        val home = launch()
        fun editor(label: String, page: String, name: String) {
            guest()
            // Home imports files and a long press manages shortcuts.
            // Both creating a blank card and editing it live in the library.
            click(home, "全部历史与角色管理")
            await("role library") { visibleNodes(home).any { it.hasLabel("管理角色", true) } }
            if (page == "role.edit") click(home, original)
            click(home, label, exact = true)
            await("Flutter editor $page") {
                val nodes = visibleNodes(home)
                nodes.any { it.hasLabel(label, true) } && nodes.any { it.isEditable } &&
                    nodes.any { it.hasLabel("保存", true) }
            }
            assertEquals(1, engines())
            // Wait for the editor route to replace the split-pane composer, then
            // focus the name field before sending text to Flutter's input connection.
            await("role name field") {
                visibleNodes(home).any { it.isEditable && it.isEnabled &&
                    (it.hasLabel("角色名称", false) || (Build.VERSION.SDK_INT >= 26 && it.hintText?.contains("角色名称") == true) ||
                        (page == "role.edit" && it.hasLabel(original, false))) &&
                    it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            }
            await("name focused") { visibleNodes(home).any { it.isEditable && it.isFocused } }
            val field = visibleNodes(home).single { it.isEditable && it.isFocused }
            if (page == "role.edit") check(field.hasLabel(original, false))
            val input = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, name)
            }
            check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, input))
            await("name updated") { visibleNodes(home).any { it.isEditable && it.hasLabel(name, false) } }
            click(home, "保存", true)
            await("role saved in library") {
                val nodes = visibleNodes(home)
                nodes.any { it.hasLabel(name, false) } && nodes.none { it.hasLabel("保存", true) }
            }
            main { (home as ComponentActivity).onBackPressedDispatcher.onBackPressed() }
            var lastScroll = 0L
            try {
                await("return to Flutter inbox") {
                    val nodes = visibleNodes(home)
                    if (nodes.any { it.hasLabel("与${name}聊天", true) }) return@await true
                    // Downloaded roles wrap into additional rows on narrow screens.
                    if (SystemClock.elapsedRealtime() - lastScroll > 800) {
                        nodes.firstOrNull { node ->
                            node.isScrollable && node.actionList.contains(
                                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN)
                        }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                        lastScroll = SystemClock.elapsedRealtime()
                    }
                    false
                }
            } catch (failure: IllegalStateException) {
                guest()
                runCatching { capturePage(home, "roleFailure") }
                throw failure
            }
            guest()
            trace("ROLE $page saved and refreshed flutter=1")
        }
        try {
            await("role inbox") { visibleNodes(home).any { it.hasLabel("创建角色", true) || it.hasLabel("导入角色", true) } }
            capturePage(home, "inbox")
            click(home, "全部历史与角色管理")
            await("manage from inbox") { visibleNodes(home).any { it.hasLabel("管理角色", true) } }
            capturePage(home, "library")
            main { (home as ComponentActivity).onBackPressedDispatcher.onBackPressed() }
            await("back from library") { visibleNodes(home).any { it.hasLabel("我的角色", true) } }
            for ((tab, marker, file) in listOf(
                Triple("应用", "最近使用", "apps"),
                Triple("设备", "管理设备", "devices"),
                Triple("我的", "账号管理", "profile"),
            )) {
                guest()
                selectTab(home, tab, marker)
                capturePage(home, file)
                if (tab == "我的") check(visibleNodes(home).none { it.hasLabel("管理角色", false) })
            }
            click(home, "聊天", true)
            await("back to inbox") { visibleNodes(home).any { it.hasLabel("我的角色", true) } }
            editor("创建角色", "role.create", original)
            editor("编辑角色", "role.edit", renamed)
            click(home, "与${renamed}聊天", true)
            await("role chat") {
                val nodes = visibleNodes(home)
                nodes.any { it.hasLabel(renamed, true) } && nodes.any { it.isEditable }
            }
            capturePage(home, "roles")
            trace("ROLE library create, edit and direct chat opened")
        } finally { main { home.finish() } }
    }

    @Test fun companionPermissionsFromProfile() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("companionSettings") == "yes")
        check(BuildConfig.DEBUG && app.packageName == "com.mydeepdesign.phub.community.rigchat.minigametest")
        val auth = HostSessionStore(app)
        fun guest() = check(auth.load() == null && auth.lastLocalAccountId() == null)
        guest()
        check(documents().isEmpty())
        inst.uiAutomation.serviceInfo
        val home = launch()
        fun visible(label: String) = visibleNodes(home).any { it.hasLabel(label, false) }
        val title = "允许游戏请求陪玩和代玩"
        fun toggle() = visibleNodes(home).firstOrNull { node ->
            node.hasLabel(title, false) && node.isCheckable && node.isEnabled
        }
        fun waitFor(expected: Boolean) = await("companion setting $expected") {
            guest()
            toggle()?.isChecked == expected
        }
        fun back() = main { (home as ComponentActivity).onBackPressedDispatcher.onBackPressed() }
        try {
            click(home, "我的", exact = true)
            click(home, "陪玩词典")
            waitFor(true)
            check(visible("与角色聊天共用模型"))
            click(home, title)
            waitFor(false)
            back()
            await("return to profile") { visible("我的") && !visible(title) }
            click(home, "陪玩词典")
            waitFor(false)
            click(home, title)
            waitFor(true)
            click(home, "与角色聊天共用模型")
            await("shared model page") { visible("对话模型") && !visible(title) }
            back()
            waitFor(true)
            trace("COMPANION settings revoke, reopen, allow, model and return passed")
        } finally {
            if (auth.load() == null && auth.lastLocalAccountId() == null && toggle()?.isChecked == false) {
                click(home, title)
                waitFor(true)
            }
            main { home.finish() }
        }
    }

    @Test fun guestProfilePages() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("pages") == "yes" && args.getString("shell") == "rig")
        check(BuildConfig.DEBUG && BuildConfig.PHUB_FLUTTER_HOST && BuildConfig.FLAVOR == "community")
        check(app.packageName in setOf("com.mydeepdesign.phub.community.minigametest",
                "com.mydeepdesign.phub.community.parity.minigametest"))
        fun requireGuest() {
            // Avoid loading or refreshing any credentials, including a previous local account.
            check(!app.getSharedPreferences("workbench_host_session", 0).contains("payload"))
            check(!app.getSharedPreferences("workbench_host_local_account", 0).contains("last_account_id"))
        }
        requireGuest()
        check(documents().isEmpty() && engines() == 0)
        val rows = listOf(
            "账号管理" to "profile.account", "外观" to "profile.appearance", "语言" to "profile.language",
            "对话模型" to "profile.model", "语音模型" to "profile.voice", "陪玩词典" to "profile.lexicon",
            "自定义 API" to "profile.api", "下载与分析" to "profile.videos",
            "数据与缓存" to "profile.storage", "应用代理" to "profile.network",
        )
        inst.uiAutomation.serviceInfo
        val home = launch()
        val visited = mutableListOf<String>()

        fun onProfile(): Boolean {
            val nodes = visibleNodes(home)
            return nodes.any { it.hasLabel("我的", true) && it.isClickable } &&
                nodes.any { node -> rows.any { node.hasLabel(it.first, false) } }
        }

        fun tapRow(index: Int) {
            val label = rows[index].first
            var lastScroll = SystemClock.elapsedRealtime()
            await("Flutter profile row $label") {
                val nodes = visibleNodes(home)
                val row = nodes.firstOrNull { it.hasLabel(label, false) }
                if (row != null) {
                    // During refresh the rows are temporarily disabled. Wait instead of
                    // scrolling past them. Never tap a trailing login button or switch.
                    val target = generateSequence(row) { it.parent }
                        .firstOrNull { it.isClickable && !it.isCheckable && it.isEnabled }
                    return@await target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                }
                if (SystemClock.elapsedRealtime() - lastScroll > 800) {
                    val firstVisible = rows.indexOfFirst { item -> nodes.any { it.hasLabel(item.first, false) } }
                    val action = if (firstVisible > index) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                        else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    nodes.firstOrNull { it.isScrollable && it.actionList.any { a -> a.id == action } }
                        ?.performAction(action)
                    lastScroll = SystemClock.elapsedRealtime()
                }
                false
            }
        }

        try {
            await("guest inbox") { visibleNodes(home).any { it.hasLabel("我的角色", false) } }
            click(home, "我的", exact = true)
            await("Flutter profile") { onProfile() }
            for ((index, item) in rows.withIndex()) {
                requireGuest()
                val page = item.second
                tapRow(index)
                await("Flutter detail $page") {
                    val nodes = visibleNodes(home)
                    !onProfile() && nodes.any { it.hasLabel(item.first, true) } &&
                        nodes.any { it.hasLabel("返回", false) || it.hasLabel("Back", true) }
                }
                assertEquals(1, engines())
                capturePage(home, page.substringAfter("."))
                main {
                    check(home.hasWindowFocus())
                    (home as ComponentActivity).onBackPressedDispatcher.onBackPressed()
                }
                await("return from $page") { onProfile() }
                requireGuest()
                assertEquals(1, engines())
                visited += page
                trace("PROFILE returned=$page back=1 flutter=1")
            }
            assertEquals(rows.map { it.second }, visited)
            trace("PROFILE guest pages=${visited.joinToString(",")}")
        } finally {
            main { if (!home.isDestroyed && !home.isFinishing) home.finish() }
            await("profile shell teardown") { main { home.isDestroyed } && engines() == 0 }
        }
    }

    /** Restore a second thread for the built-in role without modifying its default history. */
    @Test fun guestIndependentThread() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("pages") == "yes" && args.getString("shell") == "rig")
        check(BuildConfig.DEBUG && BuildConfig.PHUB_FLUTTER_HOST && BuildConfig.PHUB_RIG)
        check(app.packageName in setOf("com.mydeepdesign.phub.community.minigametest",
                "com.mydeepdesign.phub.community.parity.minigametest",
                "com.mydeepdesign.phub.community.rigchat.minigametest"))
        val guest = HOST_GUEST
        fun requireGuest() {
            check(!app.getSharedPreferences("workbench_host_session", 0).contains("payload"))
            check(!app.getSharedPreferences("workbench_host_local_account", 0).contains("last_account_id"))
            check(app.getSharedPreferences("chat-settings", 0).getString("rig-engine-$guest", "local") == "local")
        }
        requireGuest()
        check(documents().isEmpty() && engines() == 0)
        val role = BuiltinRole.card(app)
        val nonce = java.util.UUID.randomUUID().toString()
        val thread = "rig:$nonce"
        val question = "练习 $nonce 开始了吗？"
        val answer = "练习 $nonce 已开始。"
        val prompt = "只回答数字，七加五等于几？"
        val file = File(app.noBackupFilesDir, "role-chat-v1.sqlite3")
        val owner = HostMediaFiles.digest(guest)
        fun rows() = sharedHistory(role.id, thread)
        val original = sharedHistory(role.id)
        check(rows().isEmpty())
        fun isolated() {
            requireGuest()
            check(sharedHistory(role.id) == original) { "Default home history changed" }
        }
        val homes = mutableListOf<Activity>()
        fun composer(home: Activity) = visibleNodes(home).singleOrNull { it.isEditable && it.isEnabled }
        fun close(home: Activity) {
            main { if (!home.isDestroyed && !home.isFinishing) home.finish() }
            await("independent thread teardown") { main { home.isDestroyed } && engines() == 0 }
        }
        fun openThread(preview: String): Activity {
            isolated()
            val home = launch().also(homes::add)
            await("thread inbox") { engines() == 1 && visibleNodes(home).any { it.hasLabel("我的角色", false) } }
            // Always select the actual recent row, including in split view. After a restart
            // another home thread may have the same numeric preview. The newest row is first.
            val label = "最近与${role.name}的对话，$preview"
            click(home, label)
            await("independent transcript") {
                val nodes = visibleNodes(home)
                composer(home) != null && nodes.any { it.hasLabel(question, true) } &&
                    nodes.any { it.hasLabel(answer, true) }
            }
            isolated()
            return home
        }
        try {
            // Let the real Flutter host initialize Rust storage before seeding this isolated thread.
            val bootstrap = launch().also(homes::add)
            await("Rust store initialized") {
                file.exists() && visibleNodes(bootstrap).any { it.hasLabel("我的角色", false) }
            }
            close(bootstrap)
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("INSERT INTO turns(owner,role,thread,question,answer,updated,duration,steps) VALUES(?,?,?,?,?,?,0,'[]')",
                    arrayOf<Any>(owner, role.id, thread, question, answer, System.currentTimeMillis()))
            }
            val seed = rows()
            check(seed.map { it.content } == listOf(question, answer))
            inst.uiAutomation.serviceInfo
            val home = openThread(answer)
            check(visibleNodes(home).none { node ->
                listOf("分享这条回复", "分享这条消息", "清空聊天记录", "对话设置").any { node.hasLabel(it, true) }
            }) { "Removed chat actions are visible" }
            if (args.getString("replayVoice") == "yes") {
                val initial = app.getSharedPreferences("chat-settings", 0).getBoolean("rig-voice-$guest", true)
                fun shown(label: String) = visibleNodes(home).any { it.hasLabel(label, true) }
                val play = "朗读这条回复"
                val stop = "停止朗读"
                click(home, play, exact = true)
                await("manual playback action") { shown(stop) }
                capturePage(home, "replay")
                click(home, stop, exact = true)
                await("restore action after stop") { shown(play) && !shown(stop) }
                val start = SystemClock.elapsedRealtime()
                click(home, play, exact = true)
                await("second playback action") { shown(stop) }
                await("completion of spoken reply") { shown(play) && !shown(stop) }
                val duration = SystemClock.elapsedRealtime() - start
                check(duration >= 350 && !shown("设置")) { "Manual TTS failed" }
                check(initial == app.getSharedPreferences("chat-settings", 0).getBoolean("rig-voice-$guest", true))
                check(rows() == seed)
                isolated()
                trace("VOICE replay stopped completedMs=$duration setting=unchanged history=unchanged")
            }
            val input = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, prompt)
            }
            await("focus independent composer") {
                val field = composer(home) ?: return@await false
                check(field.text.isNullOrBlank()) { "Refusing to overwrite a draft" }
                field.isFocused || field.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            await("independent composer input") {
                val field = composer(home) ?: return@await false
                field.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT } &&
                    field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, input)
            }
            await("independent draft") { composer(home)?.text?.contains(prompt) == true }
            isolated()
            click(home, "发送", exact = true)
            await("Rig reply in independent thread") { rows().size >= 4 }
            val committed = rows()
            check(committed.size == 4 && committed.take(2) == seed)
            check(committed[2].role == "user" && committed[2].content == prompt)
            val reply = committed.last()
            check(reply.role == "assistant" && Regex("(?<![0-9])12(?![0-9])|十二").containsMatchIn(reply.content))
            isolated()
            await("independent reply visible") { visibleNodes(home).any { it.hasLabel(reply.content.trim(), true) } }
            close(home)
            val reopened = openThread(reply.content.take(160))
            await("restored independent turn") {
                val nodes = visibleNodes(reopened)
                nodes.any { it.hasLabel(prompt, true) } && nodes.any { it.hasLabel(reply.content.trim(), true) }
            }
            check(rows() == committed)
            close(reopened)
            isolated()
            trace("THREAD guest independent Rig=12 restored=4 default=unchanged")
        } finally {
            try {
                homes.filterNot { main { it.isDestroyed } }.forEach { close(it) }
            } finally {
                if (file.exists()) SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use {
                    it.delete("turns", "owner=? AND role=? AND thread=?", arrayOf(
                        owner, role.id, thread))
                }
                check(rows().isEmpty())
                isolated()
            }
        }
    }

    private data class Session(val id: String, val generation: Long) {
        fun matches(event: Map<String, Any>) =
            event["sessionId"] == id && event["generation"] == generation
    }

    private fun state(session: Session) = main { registry.snapshot().singleOrNull(session::matches)?.get("state") }

    private data class Renderer(val task: Int, val pid: Int, val activity: String, val backend: String)

    private fun foregroundRenderer(runtime: String): Renderer? {
        val top = foreground() ?: return null
        @Suppress("DEPRECATION")
        val topId = if (Build.VERSION.SDK_INT >= 29) top.taskId else top.id
        val doc = documents().singleOrNull { it.documentId() == topId } ?: return null
        if (Build.VERSION.SDK_INT >= 34 && !doc.isVisible) return null
        val godot = runtime == "godot"
        val slot = MiniTasks.descriptor(doc.baseIntent)?.index
        if (!godot && slot == null) return null
        val activity = when (runtime) {
            "godot" -> GodotGameActivity::class.java.name
            "lynx" -> "com.mydeepdesign.phub.LynxSlot$slot"
            else -> "com.mydeepdesign.phub.WebGameSlot$slot"
        }
        if (top.topActivity?.className != activity) return null
        val name = if (godot) "godot" else "miniapp$slot"
        val pid = manager.runningAppProcesses.orEmpty().singleOrNull {
            it.uid == Process.myUid() && it.processName == "${app.packageName}:$name"
        }?.pid ?: return null
        val diagnostics = app.getSharedPreferences("mini-runtime-errors", 0)
        val key = if (godot) "godot-ready" else "ready:$slot"
        val marker = diagnostics.getString(key, null) ?: return null
        if (marker.substringAfterLast(':') != pid.toString()) return null
        val expected = if (runtime == "phaser") "native" else runtime
        if (!godot && diagnostics.getString("renderer:$slot", null) != "$expected:$pid") return null
        return Renderer(topId, pid, activity, expected)
    }

    // The embedded apps page opens the downloaded item's details sheet.
    // The separate task list still exposes explicit open/focus/close buttons.
    private fun openFixture(home: Activity, title: String, resume: Boolean = false) {
        await("fixture $title") { visibleNodes(home).any { it.hasLabel(title, false) } }
        val action = if (resume) "继续 $title" else "打开 $title"
        if (visibleNodes(home).any { it.hasLabel(action, false) }) {
            click(home, action)
        } else {
            click(home, title)
            click(home, "打开应用", exact = true)
        }
    }

    /** Keep the ordinary Flutter UI attached throughout the user's game turn. */
    internal fun withGameFromHome(title: String, local: Boolean, exercise: () -> Unit) {
        check(app.packageName == "com.mydeepdesign.phub.community.rigchat.minigametest")
        check(documents().isEmpty())
        inst.uiAutomation.serviceInfo
        val home = launch()
        try {
            if (local) check(home.dialogueLocalModel()?.first == LocalFiles.qwen)
            openApps(home)
            openFixture(home, title)
            exercise()
            await("return to downloaded games") {
                visibleNodes(home).any { it.hasLabel(title, false) }
            }
        } finally {
            main { home.finish() }
        }
    }

    @Test fun sessionOutlivesFlutter() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Opt-in Flutter test requires -e runtime", args.containsKey("runtime"))
        check(app.packageName.endsWith(".minigametest") && BuildConfig.DEBUG)
        val runtime = requireNotNull(args.getString("runtime"))
        val title = when (runtime) {
            "lynx" -> args.getString("lynxTitle", "ICE-X · 信号突围")
            "webview" -> "黑猫换牌"
            "phaser" -> tr(R.string.phaser_stars_name)
            "godot" -> "点亮星环"
            else -> error("Unknown runtime")
        }
        val hold = args.getString("holdMs", "30000").toLong()
        require(hold in 0L..300_000L)
        check(documents().isEmpty()) { "Existing documents must remain untouched" }
        check(engines() == 0) { "An existing Flutter host is running" }
        val homes = mutableListOf<Activity>()
        var owned: Session? = null
        try {
            inst.uiAutomation.serviceInfo // Enable accessibility before Flutter builds its first semantics tree.
            val first = launch().also(homes::add)
            await("first engine") { engines() == 1 }
            val baseline = main { registry.snapshot() }
            check(baseline.all { it["state"] in setOf("closed", "failed") })
            val hostHold = args.getString("hostMs", "0").toLong()
            require(hostHold in 0L..30_000L)
            SystemClock.sleep(hostHold)
            openApps(first)
            openFixture(first, title)
            await("session registered") {
                val event = main { registry.snapshot() }.singleOrNull { candidate ->
                    baseline.none { it["sessionId"] == candidate["sessionId"] }
                } ?: return@await false
                owned = Session(event["sessionId"] as String, event["generation"] as Long)
                true
            }
            val session = requireNotNull(owned)
            await("renderer ready") { state(session) == "ready" && foregroundRenderer(runtime) != null }
            val renderer = requireNotNull(foregroundRenderer(runtime))
            assertNotEquals(first.taskId, renderer.task)
            assertNotEquals(Process.myPid(), renderer.pid)
            trace("READY runtime=$runtime hostTask=${first.taskId} hostPid=${Process.myPid()} engines=${engines()}")
            main { first.finish() }
            await("Flutter teardown") { main { first.isDestroyed } && engines() == 0 }
            fun visible() = state(session) == "ready" && foregroundRenderer(runtime) == renderer
            await("independent runtime") { visible() }
            val details = "runtime=$runtime task=${renderer.task} pid=${renderer.pid} activity=${renderer.activity} backend=${renderer.backend}"
            trace("DETACHED $details engines=${engines()} holdMs=$hold")
            SystemClock.sleep(hold)
            assertEquals(0, engines())
            await("same runtime after hold") { visible() }

            val second = launch().also(homes::add)
            assertNotSame(first, second)
            await("reattached") { engines() == 1 && state(session) == "background" }
            openApps(second)
            openFixture(second, title, resume = true)
            await("original task focused") { visible() }
            trace("FOCUSED $details engines=${engines()}")
            manager.appTasks.single { it.taskInfo?.documentId() == second.taskId }.moveToFront()
            await("return to Flutter") { main { second.hasWindowFocus() } && state(session) == "background" }
            await("apps after focus") { visibleNodes(second).any { it.hasLabel(title, false) } }
            if (visibleNodes(second).any { it.hasLabel("关闭 $title", false) }) {
                click(second, "关闭 $title")
            } else {
                // The embedded download card does not expose a close button.
                main { registry.close(session.id, session.generation) }
            }
            await("session closed") {
                state(session) == "closed" && documents().none { it.documentId() == renderer.task }
            }
            owned = null
            main { second.finish() }
            await("second engine destroyed") { main { second.isDestroyed } && engines() == 0 }
            trace("CLOSED $details engines=${engines()}")
        } finally {
            main {
                owned?.let { registry.close(it.id, it.generation) }
                homes.filterNot { it.isDestroyed || it.isFinishing }.forEach { it.finish() }
            }
        }
    }

    @Test fun threeCardsWithoutAnEngine() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit sandbox test", args.getString("cards") == "3")
        check(app.packageName.endsWith(".minigametest") && BuildConfig.DEBUG)
        check(documents().isEmpty() && engines() == 0)
        inst.uiAutomation.serviceInfo
        val home = launch()
        val games = linkedMapOf<String, Renderer>()
        val names = linkedMapOf("lynx" to "ICE-X · 信号突围", "webview" to "黑猫换牌", "godot" to "点亮星环")
        fun focus(id: Int) {
            manager.appTasks.single { it.taskInfo?.documentId() == id }.moveToFront()
        }
        fun states() = main { registry.snapshot().map { it["state"] } }
        try {
            openApps(home)
            for ((runtime, title) in names) {
                await("return to app list") { main { home.hasWindowFocus() } }
                click(home, "打开 $title")
                await("$runtime ready") { foregroundRenderer(runtime) != null && states().count { it == "ready" } == 1 }
                games[runtime] = requireNotNull(foregroundRenderer(runtime))
                if (games.size < names.size) focus(home.taskId)
            }
            assertEquals(3, documents().size)
            assertEquals(3, games.values.map { it.task }.distinct().size)
            assertEquals(3, games.values.map { it.pid }.distinct().size)
            assertTrue(games.values.none { it.pid == Process.myPid() || it.task == home.taskId })
            main { home.finish() }
            await("detach with three games") { main { home.isDestroyed } && engines() == 0 }
            trace("THREE hostPid=${Process.myPid()} engines=0 games=$games")
            SystemClock.sleep((args.getString("holdMs")?.toLong() ?: 0L).coerceIn(0L, 60000L))
            // Switch through Android's native tasks while Dart is absent.
            for ((runtime, renderer) in games) {
                focus(renderer.task)
                await("resume $runtime without Flutter") {
                    foregroundRenderer(runtime) == renderer && states().count { it == "background" } == 2
                }
                assertEquals(0, engines())
                trace("SWITCH runtime=$runtime task=${renderer.task} pid=${renderer.pid} engines=0")
            }
            val second = launch()
            try {
                await("all in background") { engines() == 1 && states().count { it == "background" } == 3 }
                openApps(second)
                for ((runtime, title) in names) {
                    click(second, "关闭 $title")
                    await("only $runtime closed") {
                        documents().none { it.documentId() == games.getValue(runtime).task }
                    }
                    games.remove(runtime)
                    assertEquals(games.values.map { it.task }.toSet(), documents().map { it.documentId() }.toSet())
                }
            } finally {
                main { second.finish() }
            }
            await("all closed") { engines() == 0 && states().count { it == "closed" } == 3 }
        } finally {
            main {
                if (!home.isDestroyed) home.finish()
                for (s in registry.snapshot()) registry.close(s["sessionId"] as String, s["generation"] as Long)
            }
        }
    }
}
