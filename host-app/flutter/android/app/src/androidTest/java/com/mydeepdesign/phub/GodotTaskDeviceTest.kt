package com.mydeepdesign.phub

import android.app.ActivityManager
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

/** Use only the test APK's trusted PCK. Never remove unrelated documents or user saves. */
class GodotTaskDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext
    private val manager = app.getSystemService(ActivityManager::class.java)
    private fun tasks(type: Class<*>) = manager.appTasks.filter {
        runCatching { it.taskInfo?.baseIntent?.component?.className == type.name }.getOrDefault(false)
    }
    private fun pid(name: String) = manager.runningAppProcesses.orEmpty().singleOrNull {
        it.uid == Process.myUid() && it.processName == "${app.packageName}:$name"
    }?.pid
    private fun await(label: String, test: () -> Boolean) {
        repeat(300) { if (test()) return; SystemClock.sleep(100) }
        error("Timed out: $label")
    }
    // Compose exposes virtual children and the clickable parent can be separate from its label.
    private fun AccessibilityNodeInfo.nodes(): Sequence<AccessibilityNodeInfo> = sequence {
        yield(this@nodes)
        for (i in 0 until childCount) getChild(i)?.let { yieldAll(it.nodes()) }
    }
    private fun dialogNodes() = inst.uiAutomation.rootInActiveWindow
        ?.takeIf { it.packageName == app.packageName }?.nodes().orEmpty()

    private fun clickDialog(text: String = tr(R.string.host_open)) {
        await("confirmation: $text") {
            val label = dialogNodes().firstOrNull { it.isVisibleToUser && it.text?.toString() == text }
            generateSequence(label) { it.parent }.firstOrNull { it.isEnabled && it.isClickable }
                ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
    }

    @Test fun cloudCompanionEnablesWithoutDownloadedModel() {
        // Never replace an existing login or start a paid turn. Keep the menu open while checking activation.
        org.junit.Assume.assumeTrue(BuildConfig.DEBUG && app.packageName.endsWith(".minigametest") &&
            InstrumentationRegistry.getArguments().getString("companionFixture") == "1")
        val sessions = HostSessionStore(app)
        check(sessions.load() == null && sessions.lastLocalAccountId() == null)
        check(pid("godot") == null && tasks(GodotSessionActivity::class.java).isEmpty())
        val user = UUID.randomUUID().toString()
        val settings = app.getSharedPreferences("chat-settings", 0)
        fun AccessibilityNodeInfo.hasLabel(label: String) =
            text?.contains(label) == true || contentDescription?.contains(label) == true
        fun click(label: String) {
            await(label) {
                val node = dialogNodes().firstOrNull { it.isVisibleToUser && it.hasLabel(label) }
                generateSequence(node) { it.parent }.firstOrNull { it.isEnabled && it.isClickable }
                    ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            }
        }
        try {
            sessions.save(HostSession("fixture", "fixture", System.currentTimeMillis()/1000 + 3600, user, "", null))
            check(settings.edit().putString("rig-engine-$user", "cloud").putString("model-$user", "fixture-id").commit())
            launchRuntimeFixture().use { scenario ->
                scenario.onActivity { host ->
                    check(host.dialogueLocalModel() == null)
                    assertTrue(GodotTasks.openBundled(host, "orbit-tap", user))
                }
                click(if (BuildConfig.RUNTIME_OVERLAY) "陪玩" else "角色陪伴")
                await("cloud disclosure") { dialogNodes().any { it.hasLabel("PHub 云端") } }
                click("开启陪伴")
                await("active companion controls") { dialogNodes().any { it.hasLabel("语音播报") } }
                val hold = InstrumentationRegistry.getArguments().getString("holdMs")?.toLongOrNull() ?: 0L
                SystemClock.sleep(hold.coerceIn(0L, 10000L))
                click("开启陪伴")
                await("disabled") { dialogNodes().none { it.hasLabel("语音播报") } }
            }
        } finally {
            tasks(GodotSessionActivity::class.java).forEach { it.finishAndRemoveTask() }
            if (sessions.load()?.userId == user) sessions.clear()
            if (sessions.lastLocalAccountId() == user) {
                app.getSharedPreferences("workbench_host_local_account", 0).edit().remove("last_account_id").commit()
            }
            settings.edit().remove("rig-engine-$user").remove("model-$user").commit()
        }
    }

    @Test fun downloadedWarningUsesCurrentLanguageAndCancelClosesTask() {
        check(app.packageName.endsWith(".minigametest"))
        check(tasks(GodotSessionActivity::class.java).isEmpty() && pid("godot") == null)
        val prefs = app.getSharedPreferences("host-language", 0)
        val original = prefs.getString("language", null)
        val appearance = HostEnvironment.appearance(app)
        val hold = InstrumentationRegistry.getArguments().getString("holdMs")?.toLongOrNull() ?: 0L
        launchRuntimeFixture().use { scenario ->
            try {
                for ((language, mode) in listOf("zh" to "light", "en" to "dark")) {
                    // Change the saved choice while the previous language is still cached.
                    check(prefs.edit().putString("language", language).commit())
                    HostEnvironment.saveAppearance(app, mode)
                    val id = UUID.randomUUID().toString()
                    val info = HostGameInfo("秘境珠链", id, id, id, null, null, null, false)
                    val spec = MiniGameSpec("game.pck", 1, "godot", "godot", GODOT_VERSION,
                        "native", "landscape", emptySet(), false)
                    val files = listOf("game.pck", "game.json", "phub-game.json").map {
                        MiniGameFile(it, 1, "0".repeat(64))
                    }
                    scenario.onActivity { host ->
                        val owner = HostSessionStore(host).load()?.userId ?: HOST_GUEST
                        assertTrue(GodotTasks.open(host, GodotRequest(GodotTasks.identity(host, owner, info),
                            id, info, MiniGamePackage(id, id, id, spec, files))))
                    }
                    val config = android.content.res.Configuration().apply { setLocale(java.util.Locale.forLanguageTag(language)) }
                    val expected = app.createConfigurationContext(config)
                    val labels = listOf(info.name, expected.getString(R.string.host_godot_warning),
                        expected.getString(R.string.host_godot_risk), expected.getString(R.string.host_godot_trust),
                        expected.getString(R.string.host_open))
                    await("localized warning ($language)") {
                        dialogNodes().mapNotNull { it.text?.toString() }.toSet().containsAll(labels)
                    }
                    assertNull(pid("godot"))
                    SystemClock.sleep(hold.coerceIn(0L, 30_000L))
                    clickDialog(expected.getString(R.string.host_cancel))
                    await("cancelled") { tasks(GodotSessionActivity::class.java).isEmpty() }
                    assertNull(pid("godot"))
                }
            } finally {
                tasks(GodotSessionActivity::class.java).forEach { it.finishAndRemoveTask() }
                prefs.edit().putString("language", original).commit()
                HostLanguage.initialize(app)
                HostEnvironment.saveAppearance(app, appearance)
            }
        }
    }

    @Test fun twoSlotsAndOneGodotDocument() {
        check(app.packageName.endsWith(".minigametest"))
        check(tasks(MiniTaskActivity::class.java).isEmpty() && tasks(GodotSessionActivity::class.java).isEmpty())
        val owner = HostSessionStore(app).let { it.load()?.userId ?: it.lastLocalAccountId() ?: HOST_GUEST }
        val ids = List(3) { UUID.randomUUID().toString() }
        val cache = File(app.cacheDir, DebugBundleVerifier.cacheDirectory(false))
        val errors = app.getSharedPreferences("mini-runtime-errors", 0)
        launchRuntimeFixture().use { scenario ->
            lateinit var bundled: String
            scenario.onActivity { activity ->
                bundled = InstrumentationRegistry.getArguments().getString("godot") ?: godotGames(activity).first()
                check(bundled in godotGames(activity))
            }
            fun open(index: Int) {
                val id = ids[index]
                val dir = File(cache, "$id/$id/$id").apply { check(mkdirs()) }
                val spec = if (index == 2) MiniGameSpec("game.pck", 1, "godot", "godot", GODOT_VERSION,
                    "native", "landscape", emptySet(), false)
                else MiniGameSpec("index.html", 1, "html", "none", null, "web", "portrait", emptySet(), true)
                val entry = File(dir, spec.entrypoint)
                if (index == 2) app.assets.open("godot/$bundled.pck").use { input ->
                    entry.outputStream().use { input.copyTo(it) }
                } else entry.writeText("<!DOCTYPE html><title>slot</title><p>slot</p>")
                File(dir, "game.json").writeText("""{"deviceOrientation":"${spec.deviceOrientation}"}""")
                File(dir, "phub-game.json").writeText(spec.encode().toString())
                val files = dir.listFiles()!!.map { MiniGameFile(it.name, it.length(), HostMediaFiles.checksum(it)) }
                val release = DebugBundleVerifier.VerifiedRelease(id, id, id, "Game $index", HostAppKind.GAME,
                    dir, files.map { it.path }, emptyList(), false, false, false,
                    miniGame = MiniGamePackage(id, id, id, spec, files))
                scenario.onActivity { host ->
                    host.startActivity(HostMiniappActivity.launchIntent(host, release.name, release.kind, isolated = true) {
                        it(HostMiniappActivity.LaunchResult.Ready(release, owner, ""))
                    })
                }
            }
            fun checkGodot(): Int {
                await("Godot ready") { tasks(GodotSessionActivity::class.java).size == 1 &&
                    pid("godot") != null && errors.getString("godot-ready", "") == pid("godot").toString() }
                val base = tasks(GodotSessionActivity::class.java).single().taskInfo!!.baseIntent
                assertTrue(base.flags and Intent.FLAG_ACTIVITY_NEW_DOCUMENT != 0)
                assertTrue(base.extras?.keySet().orEmpty().all { it == "name" })
                assertFalse(base.toUri(0).contains(owner))
                assertEquals(2, tasks(MiniTaskActivity::class.java).size)
                return requireNotNull(pid("godot"))
            }
            try {
                for (i in 0..1) {
                    open(i)
                    await("Web $i ready") { errors.getString("ready:$i", "") == "${ids[i]}:${pid("miniapp$i")}" }
                }
                val slots = listOf(pid("miniapp0"), pid("miniapp1"))
                assertEquals(2, slots.filterNotNull().toSet().size)
                scenario.onActivity { assertTrue(GodotTasks.openBundled(it, bundled, owner)) }
                val first = checkGodot()
                assertFalse(first in slots)
                scenario.onActivity { assertTrue(GodotTasks.openBundled(it, bundled, owner)) }
                assertEquals(first, checkGodot())
                open(2)
                clickDialog() // Replace built-in
                clickDialog() // Downloaded game warning
                await("previous engine exited") { pid("godot") != first }
                val next = checkGodot()
                assertNotEquals(first, next)
                assertEquals(slots, listOf(pid("miniapp0"), pid("miniapp1")))
                val hold = InstrumentationRegistry.getArguments().getString("holdMs")?.toLongOrNull() ?: 0L
                SystemClock.sleep(hold.coerceIn(0L, 120_000L))
                tasks(GodotSessionActivity::class.java).single().finishAndRemoveTask()
                await("Godot task and engine exited") { tasks(GodotSessionActivity::class.java).isEmpty() && pid("godot") == null }
                assertEquals(slots, listOf(pid("miniapp0"), pid("miniapp1")))
                assertEquals(2, tasks(MiniTaskActivity::class.java).size)
            } finally {
                tasks(GodotSessionActivity::class.java).forEach { it.finishAndRemoveTask() }
                tasks(MiniTaskActivity::class.java).forEach { it.finishAndRemoveTask() }
                ids.forEach { File(cache, it).deleteRecursively() }
            }
        }
    }
}
