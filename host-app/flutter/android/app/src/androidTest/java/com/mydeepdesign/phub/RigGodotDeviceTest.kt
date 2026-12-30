package com.mydeepdesign.phub

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in only. The actual user must grant the launch and start the paid turn. */
class RigGodotDeviceTest {
    @Test fun launchProbe() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(BuildConfig.DEBUG && InstrumentationRegistry.getArguments().getString("rigProbe") == "1")
        val owner = requireNotNull(HostSessionStore(app).load()?.userId) { "Sign in to the development host first" }
        launchRuntimeFixture().use { scenario ->
            scenario.onActivity { check(GodotTasks.openBundled(it, "rig-probe", owner)) }
            val pack = File(app.filesDir, "godot/${HostServicePolicy.sha256Hex(owner.toByteArray())}/rig-probe/game.pck")
            val deadline = SystemClock.elapsedRealtime() + 30000L
            while (!pack.isFile && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
            check(pack.isFile) { "Godot did not mount the test PCK" }
            // Keep the parent process and the real session broker alive until manual exit.
            val end = SystemClock.elapsedRealtime() + 1500000L
            while (pack.exists() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(300)
            check(!pack.exists()) { "Close the Godot probe after verification" }
        }
    }
}
