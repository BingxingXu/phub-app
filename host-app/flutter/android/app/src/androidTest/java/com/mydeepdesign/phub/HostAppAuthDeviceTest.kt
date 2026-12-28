package com.mydeepdesign.phub

import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Local-only fixture. Never sign into the device or contact a Workbench or developer server. */
class HostAppAuthDeviceTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val context = instrument.targetContext
    private val app = UUID.randomUUID().toString()
    private val release = UUID.randomUUID().toString()

    @Before fun isolatedGuestOnly() {
        assumeTrue(context.packageName.endsWith(".minigametest"))
        check(HostSessionStore(context).load() == null) { "Use a signed-out instrumentation sandbox" }
        HostLanguage.initialize(context)
    }

    private fun find(view: View, label: String): TextView? {
        if (view is TextView && view.text.toString() == label) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            find(view.getChildAt(index), label)?.let { return it }
        }
        return null
    }

    @Test fun nativeConsentShowsReviewedDetailsAndReturnsTheUsersChoice() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        // Invoke just the presentation step using a local authorization challenge. No production
        // injection hooks and no credentials, stored grants, HTTP requests or fake host session.
        val present = HostAppAuth::class.java.getDeclaredMethod(
            "consent", AppAuthPrompt::class.java, Continuation::class.java,
        ).apply { isAccessible = true }
        launchRuntimeFixture().use { scenario ->
            lateinit var auth: HostAppAuth
            scenario.onActivity { activity ->
                auth = HostAppAuth(activity, HOST_GUEST, app, release, false, active = { true }, emit = {})
            }
            try {
                for (allow in listOf(false, true)) {
                    val scope = if (allow) "auth_phone" else "auth_user"
                    val detail = tr(if (allow) R.string.auth_phone else R.string.auth_user)
                    val action = tr(if (allow) R.string.auth_once else R.string.host_servicepanels_deny)
                    val data = JSONObject().put("appId", app).put("name", "PHub QA")
                        .put("purpose", "Confirm test profile").put("required", JSONArray().put(scope))
                        .put("privacyUrl", "https://example.org/privacy").put("revision", "local")
                    val prompt = requireNotNull(HostAppAuthPolicy.prompt(data, app, listOf(scope)))
                    val result = LinkedBlockingQueue<Result<Boolean>>()
                    scenario.onActivity {
                        val completion = Continuation<Boolean>(Dispatchers.Main.immediate) { result.add(it) }
                        val pending = present.invoke(auth, prompt, completion)
                        check(pending === COROUTINE_SUSPENDED)
                    }
                    val deadline = SystemClock.elapsedRealtime() + 10000
                    var clicked = false
                    while (!clicked && SystemClock.elapsedRealtime() < deadline) {
                        instrument.runOnMainSync {
                            val window = WindowInspector.getGlobalWindowViews()
                                .firstOrNull { find(it, detail) != null } ?: return@runOnMainSync
                            val button = find(window, action) as? Button ?: return@runOnMainSync
                            if (!button.isShown || !button.isEnabled || button.width == 0) return@runOnMainSync
                            assertNotNull(find(window, "PHub QA"))
                            assertNotNull(find(window, "Confirm test profile"))
                            if (allow) {
                                assertNotNull(find(window, tr(R.string.auth_phone_once)))
                                assertTrue(button.filterTouchesWhenObscured)
                            }
                            clicked = button.performClick()
                        }
                        if (!clicked) SystemClock.sleep(60)
                    }
                    assertTrue("Missing consent action", clicked)
                    assertEquals(allow, requireNotNull(result.poll(4, TimeUnit.SECONDS)).getOrThrow())
                    instrument.waitForIdleSync()
                }
            } finally {
                scenario.onActivity { auth.close() }
            }
        }
    }

    @Test fun guestAndPreviewCannotIssueAccountCodesOrReuseAnOldPage() {
        launchRuntimeFixture().use { scenario ->
            val replies = LinkedBlockingQueue<String>()
            lateinit var auth: HostAppAuth
            val events = mutableListOf<String>()
            fun send(raw: String): JSONObject {
                scenario.onActivity { auth.request(raw) { replies.add(it) } }
                val data = JSONObject(requireNotNull(replies.poll(5, TimeUnit.SECONDS)))
                for (field in listOf("authCode", "openId", "userId", "accessToken", "installation")) assertFalse(data.has(field))
                return data
            }
            for (preview in listOf(false, true)) {
                scenario.onActivity { host ->
                    auth = HostAppAuth(host, HOST_GUEST, app, release, preview, active = { true }) { events.add(it) }
                }
                try {
                    for (op in listOf("authorize", "signIn")) {
                        val reply = send("""{"op":"$op","scopes":["auth_base"]}""")
                        assertEquals(if (preview) "app_unavailable" else "account_required",
                            reply.getJSONObject("error").getString("code"))
                    }
                    if (!preview) {
                        assertFalse(send("""{"op":"checkSession"}""").getBoolean("valid"))
                        assertEquals("invalid_argument", send("""{"op":"getUserInfo","appId":"other"}""")
                            .getJSONObject("error").getString("code"))
                        scenario.onActivity { auth.accountChanged() }
                        assertEquals(listOf("account_changed"), events)
                        assertEquals("closed", send("""{"op":"checkSession"}""").getJSONObject("error").getString("code"))
                    }
                } finally {
                    scenario.onActivity { auth.close() }
                }
            }
        }
    }

    @Test fun guestCredentialsSurviveRereadButCannotCrossApplications() {
        val other = UUID.randomUUID().toString()
        val secure = HostSecureStore(context, "phub_guest_installations", "phub_guest_installations_key")
        try {
            val value = AppGuestInstallation.read(context, app)
            assertTrue(value.matches(Regex("[a-zA-Z0-9_-]{43}")))
            assertTrue(value == AppGuestInstallation.read(context, app))
            assertTrue(value != AppGuestInstallation.read(context, other))
        } finally {
            secure.clearScoped(app)
            secure.clearScoped(other)
        }
    }

    @Test fun webViewGameUsesNativeGuestBoundaryAndBlocksPreview() {
        val spec = MiniGameSpec("index.html", 1, "html", "none", null, "web", "portrait", emptySet(), true)
        val root = File(context.cacheDir, "auth-test-$app")
        val dir = File(root, "$app/$release/$release")
        check(dir.mkdirs())
        try {
            val files = mapOf("index.html" to "<!DOCTYPE html><title>Auth fixture</title>",
                "game.json" to """{"deviceOrientation":"portrait"}""",
                "phub-game.json" to spec.encode().toString()).map { (path, text) ->
                val bytes = text.toByteArray()
                File(dir, path).writeBytes(bytes)
                MiniGameFile(path, bytes.size.toLong(), MessageDigest.getInstance("SHA-256")
                    .digest(bytes).joinToString("") { "%02x".format(it) })
            }
            val game = MiniGamePackage(app, release, release, spec, files)
            val sdk = context.assets.open("minigame.js").bufferedReader().use { it.readText() }
            for (preview in listOf(false, true)) {
                val session = MiniGameSession(root, HOST_GUEST, app, release, release, game, false)
                val boot = JSONObject().put("spec", spec.encode()).put("sessionId", session.sessionId)
                    .put("safeTop", 0).put("storage", JSONObject()).put("authV1", true)
                val script = "(()=>{const boot=JSON.parse(${JSONObject.quote(boot.toString())});\n$sdk\n})();"
                launchRuntimeFixture().use { scenario ->
                    lateinit var backend: MiniGameWebBackend
                    lateinit var view: WebView
                    val loaded = LinkedBlockingQueue<String>()
                    val response = LinkedBlockingQueue<String>()
                    scenario.onActivity { activity ->
                        val frame = FrameLayout(activity)
                        activity.setContentView(frame)
                        backend = MiniGameWebBackend(frame, script, { loaded.offer("ready") }, { loaded.offer("error") },
                            {}, preview, { _, _ -> null }, AgentContextBridge(null))
                        backend.mount(session)
                        backend.onShow()
                        view = frame.getChildAt(0) as WebView
                    }
                    try {
                        assertEquals("ready", loaded.poll(15, TimeUnit.SECONDS))
                        scenario.onActivity {
                            view.evaluateJavascript(
                                "phub.auth.login().then(()=>window.authResult='unexpected', e=>window.authResult=e.code)", null)
                        }
                        val deadline = SystemClock.elapsedRealtime() + 8000
                        var actual = "null"
                        while (actual == "null" && SystemClock.elapsedRealtime() < deadline) {
                            SystemClock.sleep(80)
                            scenario.onActivity { view.evaluateJavascript("window.authResult || null") { response.offer(it) } }
                            actual = requireNotNull(response.poll(2, TimeUnit.SECONDS))
                        }
                        assertEquals(JSONObject.quote(if (preview) "app_unavailable" else "account_required"), actual)
                    } finally {
                        scenario.onActivity { backend.close() }
                    }
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
