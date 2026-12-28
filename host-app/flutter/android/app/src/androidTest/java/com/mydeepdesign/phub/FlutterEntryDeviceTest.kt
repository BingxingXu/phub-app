package com.mydeepdesign.phub

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.FutureTask
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Opt-in entry tests. Never clear existing tasks, change host credentials or open a device page. */
class FlutterEntryDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext
    private val flutter = "com.mydeepdesign.phub.HostFlutterActivity"
    private val nativeHome = "com.mydeepdesign.phub.NativeHomeActivity"
    private val newTask = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
    private val engineCount by lazy { Class.forName(flutter, true, app.classLoader).getMethod("liveEngines") }

    private fun <T> main(block: () -> T): T {
        val task = FutureTask<T> { block() }
        inst.runOnMainSync(task)
        return task.get()
    }

    private fun engines() = main { engineCount.invoke(null) as Int }

    @Before fun sandboxOnly() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("p2Routes") == "yes")
        check(BuildConfig.DEBUG && BuildConfig.PHUB_FLUTTER_HOST && BuildConfig.FLAVOR == "community")
        check(app.packageName in setOf("com.mydeepdesign.phub.community.minigametest",
            "com.mydeepdesign.phub.community.parity.minigametest"))
        // Do not invoke session restoration on a signed-in or previously signed-in sandbox.
        check(!app.getSharedPreferences("workbench_host_session", 0).contains("payload"))
        check(!app.getSharedPreferences("workbench_host_local_account", 0).contains("last_account_id"))
        check(engines() == 0)
    }

    private fun launcher(): Intent {
        val launch = requireNotNull(app.packageManager.getLaunchIntentForPackage(app.packageName))
        assertEquals(ComponentName(app, SplashActivity::class.java), launch.component)
        assertEquals(Intent.ACTION_MAIN, launch.action)
        assertTrue(launch.hasCategory(Intent.CATEGORY_LAUNCHER))
        return launch.addFlags(newTask)
    }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Entry lifecycle timed out" }
            SystemClock.sleep(80)
        }
    }

    @Test fun launcherStartsOnePrivateEngineWithoutForwardingExternalInput() {
        checkHostEntry(launcher().setData(Uri.parse("phub://fixture.invalid/injected")))
    }

    @Test fun explicitEntryWithoutLauncherCategoryAlsoOpensFlutter() {
        // The former host routed explicit test launches to DebugWorkbenchHome.
        checkHostEntry(Intent(app, SplashActivity::class.java).addFlags(newTask))
    }

    private fun checkHostEntry(intent: Intent) {
        val injected = listOf("page", "route", "initialRoute", "scope", "appId", "workbench_token")
        injected.forEach { intent.putExtra(it, "fixture-injected") }
        val monitor = inst.addMonitor(flutter, null, false)
        val home = try {
            app.startActivity(intent)
            requireNotNull(inst.waitForMonitorWithTimeout(monitor, 20_000)) { "Flutter did not start" }
        } finally {
            inst.removeMonitor(monitor)
        }
        try {
            await { engines() == 1 && main { home.hasWindowFocus() } }
            main {
                assertEquals(flutter, home.javaClass.name)
                assertNull(home.intent.data)
                injected.forEach { assertFalse(it, home.intent.hasExtra(it)) }
            }
        } finally {
            main { home.finish() }
            await { engines() == 0 && main { home.isDestroyed } }
        }
    }

    private fun View.shows(fragment: String): Boolean = when (this) {
        is TextView -> text.contains(fragment)
        is ViewGroup -> (0 until childCount).any { getChildAt(it).shows(fragment) }
        else -> false
    }

    @Test fun debugSourceTakesPrecedenceAndRejectsInvalidInputsBeforeSaving() {
        val prefs = app.getSharedPreferences("workbench_verifier", 0)
        val before = prefs.all
        fun rejected(intent: Intent, reason: String) {
            ActivityScenario.launch<SplashActivity>(intent).use { scenario ->
                scenario.onActivity { activity ->
                    assertTrue(activity.window.decorView.shows("无法打开页面"))
                    assertTrue(activity.window.decorView.shows(reason))
                }
                assertEquals(0, engines())
                // Don't include existing verifier URLs or tokens in test diagnostics.
                assertTrue("Unexpected debug configuration write", before == prefs.all)
            }
        }
        rejected(launcher().putExtra("workbench_bundle_url", "file:///invalid.js")
            .putExtra("workbench_manifest_url", "file:///invalid.json"), "无法确定加载源")
        // The manifest has no public VIEW filter. Exercise the explicit debug intent used by ADB.
        rejected(Intent(app, SplashActivity::class.java).addFlags(newTask)
            .setAction(Intent.ACTION_VIEW).setData(Uri.parse("phub://fixture.invalid/debug"))
            .putExtra("workbench_manifest_url", "file:///invalid.json")
            .putExtra("workbench_token", "fixture-injected"), "manifest URL 必须是绝对 HTTP(S) URL")
    }

    @Suppress("DEPRECATION")
    @Test fun onlyPrivateFlutterHostIsRegistered() {
        assertFalse(app.packageManager.getActivityInfo(ComponentName(app, flutter), 0).exported)
        // Intent.resolveActivity returns an explicit component even if it is absent.
        try {
            app.packageManager.getActivityInfo(ComponentName(app, nativeHome),
                android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS)
            throw AssertionError("Legacy Android home is still registered")
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            // Expected even when disabled components are included.
        }
        assertEquals(0, engines())
    }

    @Test fun installedGrantSurvivesReopeningAndIsRevokedOnUninstall() {
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 29)
        // Same bundled fixture as ServiceInstallInstrumentedTest. Never call chain.proceed().
        val account = UUID.randomUUID().toString()
        fun asset(path: String) = app.assets.open("example-service/$path").use { it.readBytes() }
        val manifest = HostServiceManifestParser.parse(asset("manifest.json"), "https://apk.invalid",
            androidApi = android.os.Build.VERSION.SDK_INT)
        val id = manifest.serviceId
        val dependency = ServiceDependency(id, manifest.version, manifest.apiVersion,
            listOf("getState", "stop"), listOf("stateChanged"), manifest.file(manifest.apiFile)!!.sha256)
        val local = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val file = manifest.files.single { it.url == request.url.toString() }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body(asset(file.path).toResponseBody()).build()
        }.build()
        val offline = OkHttpClient.Builder().addInterceptor { error("Unexpected download during restore") }.build()
        val installer = HostServiceInstaller(app, HostServiceRegistry(app), local)
        try {
            installer.install(account, manifest, ServiceInstallExpectation(id, manifest.version,
                manifest.apiVersion, manifest.buildId, manifest.releaseId, HostPolicyAdmission.PUBLIC))
            val restoredPolicy = HostServicePolicyMachine()
            restoredPolicy.apply(account, id, manifest.policy)
            val reopened = HostServiceInstaller(app, HostServiceRegistry(app), offline, policy = restoredPolicy)
            val restored = reopened.verifyInstalled(account, dependency)
            assertArrayEquals(asset(manifest.entrypoint), restored.code)
            val scope = HostServiceAuthorizations.scope(account, id, manifest.releaseId, restored.installationId)
            val grants = HostSecureStore(app, "workbench_service_grants", "phub-service-install-grants")
            assertNotNull(grants.readScoped(scope))
            assertNull(grants.readScoped(HostServiceAuthorizations.scope(
                UUID.randomUUID().toString(), id, manifest.releaseId, restored.installationId)))
            reopened.uninstall(account, id)
            assertNull(grants.readScoped(scope))
            assertTrue(reopened.inventory(account).isEmpty())
        } finally {
            if (installer.inventory(account).isNotEmpty()) installer.uninstall(account, id)
        }
    }
}
