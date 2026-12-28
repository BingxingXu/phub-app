package com.mydeepdesign.phub

import android.app.ActivityManager
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import org.junit.Rule
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class MiniSlotsDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun retry(view: View): Boolean {
        if (view is Button && view.text == "重新打开") return view.performClick()
        return view is ViewGroup && (0 until view.childCount).any { retry(view.getChildAt(it)) }
    }

    private fun game(dir: File, id: String): DebugBundleVerifier.VerifiedRelease {
        val spec = MiniGameSpec("index.html",1,"html","none",null,"web","portrait",emptySet(),true)
        val files = mapOf(
            "index.html" to "<!DOCTYPE html><title>slot</title><p>slot</p>",
            "game.json" to """{"deviceOrientation":"portrait","showStatusBar":true}""",
            "phub-game.json" to spec.encode().toString()
        ).map { (path,text) ->
            val entry = File(dir,path).apply { writeText(text) }
            MiniGameFile(path,entry.length(),HostMediaFiles.checksum(entry))
        }
        return DebugBundleVerifier.VerifiedRelease(id,id,id,"Web 游戏",HostAppKind.GAME,dir,
            files.map { it.path },emptyList(),true,false,false,miniGame=MiniGamePackage(id,id,id,spec,files))
    }

    @Test fun nativeAndWebSlots() {
        val preview = NativeGamePreview()
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext
        val manager = app.getSystemService(ActivityManager::class.java)
        val diagnostics = app.getSharedPreferences("mini-runtime-errors", 0)
        val webId = UUID.randomUUID().toString()
        val webRoot = File(app.cacheDir, "${DebugBundleVerifier.cacheDirectory(false)}/$webId")
        val own = setOf(preview.appId, webId)
        fun tasks() = manager.appTasks.filter {
            it.taskInfo?.baseIntent?.component?.className == MiniTaskActivity::class.java.name
        }
        val signedIn = HostSessionStore(app).load()?.userId
        fun task(id: String) = tasks().singleOrNull {
            it.taskInfo?.baseIntent?.let(MiniTasks::descriptor)?.key ==
                MiniTasks.identity(preview.owner, signedIn, id, id == preview.appId)
        }
        fun pid(index: Int) = manager.runningAppProcesses.orEmpty().singleOrNull {
            it.uid == Process.myUid() && it.processName == "${app.packageName}:miniapp$index"
        }?.pid
        fun ready(index: Int, id: String) = pid(index)?.let {
            diagnostics.getString("ready:$index", null) == "$id:$it"
        } == true && task(id) != null
        fun await(label: String, condition: () -> Boolean) {
            repeat(300) {
                preview.failure?.let { error(it) }
                if (condition()) return
                SystemClock.sleep(100)
            }
            error("Timed out: $label, tasks=${tasks().size}, pids=${pid(0)},${pid(1)}")
        }
        fun control(label: String) = inst.uiAutomation.rootInActiveWindow
            ?.takeIf { it.packageName == app.packageName }
            ?.findAccessibilityNodeInfosByText(label)?.firstOrNull {
                it.contentDescription == label && it.isVisibleToUser && it.isClickable
            }
        val close = HostEnvironment.themedContext(app).getString(R.string.host_close_app, HostAppKind.GAME.label)
        check(tasks().isEmpty()) { "Close other sandbox slots first" }
        launchRuntimeFixture().use { scenario ->
            try {
                scenario.onActivity { preview.open(it, isolated = true) }
                await("native slot") { ready(0, preview.appId) && control(close) != null }
                val nativePid = requireNotNull(pid(0))
                val dir = File(webRoot, "$webId/$webId").apply { check(mkdirs()) }
                val release = game(dir, webId)
                scenario.onActivity { host ->
                    host.startActivity(HostMiniappActivity.launchIntent(host, release.name, release.kind) { reply ->
                        reply(HostMiniappActivity.LaunchResult.Ready(release, preview.owner, ""))
                    })
                }
                await("Web slot") { ready(1, webId) && control(close) != null }
                assertEquals(2, tasks().size)
                assertEquals(3, setOf(Process.myPid(), nativePid, requireNotNull(pid(1))).size)
                assertTrue(requireNotNull(control(close)).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                await("independent Web exit") { task(webId) == null }
                requireNotNull(task(preview.appId)).moveToFront()
                await("native slot resumed") { ready(0, preview.appId) && control(close) != null }
                assertEquals(nativePid, pid(0))
                assertEquals(1, tasks().size)
                assertTrue(requireNotNull(control(close)).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                await("native exit") { task(preview.appId) == null }
            } finally {
                for (id in own) task(id)?.finishAndRemoveTask()
                webRoot.deleteRecursively()
            }
        }
    }

    @Test fun twoDocumentsSurviveIndependentRendererDeath() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext
        val fixture = File(app.cacheDir,"video-app.bundle")
        assumeTrue(app.packageName.endsWith(".videotest") && fixture.isFile)
        val am = app.getSystemService(ActivityManager::class.java)
        val prefs = app.getSharedPreferences("mini-runtime-errors",0)
        val ids = List(3) { UUID.randomUUID().toString() }
        val owner = HostSessionStore(app).let { it.load()?.userId ?: it.lastLocalAccountId() ?: HOST_GUEST }
        val home = Process.myPid()
        fun roots() = am.appTasks.filter { it.taskInfo?.baseIntent?.component?.className == MiniTaskActivity::class.java.name }
        fun pid(slot: Int) = am.runningAppProcesses.orEmpty().firstOrNull {
            it.processName == "${app.packageName}:miniapp$slot" && it.uid == Process.myUid()
        }?.pid
        fun waitFor(label: String, check: () -> Boolean) {
            repeat(150) { if (check()) return; SystemClock.sleep(100) }
            fail("$label; tasks=${roots().size}, runtime=${prefs.all}")
        }
        fun trace(message: String) = inst.sendStatus(0,android.os.Bundle().apply { putString("stream","$message\n") })
        val cache = File(app.cacheDir, DebugBundleVerifier.cacheDirectory(false))
        assumeTrue(roots().isEmpty())
        launchRuntimeFixture().use { scenario ->
            fun launch(index: Int) {
                val id = ids[index]
                val dir = File(cache,"$id/$id/$id").apply { mkdirs() }
                fixture.copyTo(File(dir,"main.lynx.bundle"),overwrite=true)
                val release = if (index == 2) game(dir,id) else DebugBundleVerifier.VerifiedRelease(id,id,id,"槽位 $index",HostAppKind.APP,dir,
                    listOf("main.lynx.bundle"),emptyList(),true,false,false).apply { unrestrictedNetwork=true }
                val monitor = inst.addMonitor(HostMiniappActivity::class.java.name,null,false)
                try {
                    scenario.onActivity { host ->
                        host.startActivity(HostMiniappActivity.launchIntent(host,release.name,release.kind) { done ->
                            done(HostMiniappActivity.LaunchResult.Ready(release,owner,""))
                        })
                    }
                    val loader = checkNotNull(inst.waitForMonitorWithTimeout(monitor,5000))
                    if (index == 2) {
                        compose.waitUntil(6000) { compose.onAllNodesWithText("关闭 槽位 0").fetchSemanticsNodes().isNotEmpty() }
                        assertEquals(2,roots().size)
                        compose.onNodeWithText("关闭 槽位 0").performClick()
                    }
                    waitFor("verification handoff $index") { loader.isFinishing || loader.isDestroyed }
                } finally { inst.removeMonitor(monitor) }
            }
            try {
                for (i in 0..1) {
                    launch(i)
                    waitFor("first screen $i") { prefs.getString("ready:$i","") == "${ids[i]}:${pid(i)}" }
                }
                val left = requireNotNull(pid(0))
                val right = requireNotNull(pid(1))
                assertEquals(3,setOf(home,left,right).size)
                assertEquals(2,roots().size)
                trace("main=$home slots=$left,$right tasks=${roots().size}")
                launch(0)
                assertEquals(2,roots().size)
                assertEquals(left,pid(0))
                check(pid(0) == left && left != home && left > 0)
                Process.killProcess(left)
                waitFor("renderer exited") { pid(0) != left }
                waitFor("death reported") { prefs.all.values.any { it.toString().contains(ids[0]) && it.toString().contains("fatal=true") } }
                assertEquals(home,Process.myPid())
                assertEquals(right,pid(1))
                trace("isolated exit; main and second renderer survived")
                waitFor("retry after renderer exit") {
                    var clicked = false
                    inst.runOnMainSync {
                        clicked = android.view.inspector.WindowInspector.getGlobalWindowViews().any(::retry)
                    }
                    clicked
                }
                waitFor("restored first screen") { pid(0) != left && prefs.getString("ready:0","") == "${ids[0]}:${pid(0)}" }
                trace("restored renderer=${pid(0)}")
                launch(2)
                waitFor("WebView ready after explicit replacement") { prefs.getString("ready:0","") == "${ids[2]}:${pid(0)}" }
                assertEquals(2,roots().size)
                assertEquals(right,pid(1))
                trace("WebView replacement ready in slot 0, slot 1 still alive")
            } finally {
                roots().forEach { it.finishAndRemoveTask() }
                ids.forEach { File(cache,it).deleteRecursively() }
            }
        }
    }
}
