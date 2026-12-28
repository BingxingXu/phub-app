package com.mydeepdesign.phub

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.time.Instant
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

/** The real release client, installer, approval sheets, broker and isolated JS runtime.
 * Only the HTTP origin and the verified app identity are supplied by this test. */
internal class ScoreboardHost(val activity: android.app.Activity) : AutoCloseable {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun asset(name: String) = instrumentation.context.assets.open("scoreboard/$name").use { it.readBytes() }
    private val raw = JSONObject(asset("manifest.json").decodeToString())
    val id = raw.getString("serviceId")
    val release = raw.getString("releaseId")
    val digest = HostServicePolicy.sha256Hex(asset("api.json"))
    private val origin = "https://apk.invalid"
    private val path = "/distribution/v1/services/$id/$release"
    private val methods = listOf("getState", "setScore", "stop")
    private val dependency = ServiceDependency(id, raw.getString("version"), 1, methods, listOf("stateChanged"), digest)
    val app = VerifiedAppContext(uuid(), "42862002-5931-46e5-b69f-ee2370ab5e09", uuid(), uuid(), uuid(), listOf(dependency))
    val events = LinkedBlockingQueue<JSONObject>()
    val grants = AtomicInteger()
    val hardware = AtomicInteger()
    private val policy = HostServicePolicyMachine()
    private val runtime = HostServiceRuntime(context)
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        check(request.url.host == "apk.invalid")
        val bytes = payload(request)
        Response.Builder().request(request).code(200).message("OK").protocol(Protocol.HTTP_1_1)
            .body(bytes.toResponseBody()).build()
    }.build()
    val api = HostApiClient(origin.toHttpUrl(), http)
    private val installer = HostServiceInstaller(context, HostServiceRegistry(context), http, policy = policy)
    val broker = HostServiceBroker(context, installer, policy, runtime,
        readAddresses = { hardware.incrementAndGet(); emptyMap() },
        connectGatt = { _, _, _ -> hardware.incrementAndGet(); error("unexpected GATT") })
    private val scope = broker.registerPage(app, true)

    private fun uuid() = UUID.randomUUID().toString()
    private fun payload(request: Request): ByteArray {
        val metadata = JSONObject().put("serviceId",id).put("releaseId",release)
            .put("buildId",raw.getString("buildId")).put("version",dependency.versionRange).put("apiVersion",1)
        val result = when (request.url.encodedPath) {
            "/api/host/services/resolve" -> metadata.put("admission","public").put("manifestUrl","$origin$path/manifest")
            "$path/manifest" -> if (request.url.query == "sessionServiceV1=1") raw else
                JSONObject(raw.toString()).put("capabilities",JSONObject("""{"ble":{"serviceUuids":[],"writeUuids":[],"notifyUuids":[],"readUuids":[]}}"""))
            "$path/files/api.json" -> return asset("api.json")
            "$path/files/service.js" -> return asset("service.js")
            "/api/host/service-sessions/authorize-session" -> {
                val buffer = okio.Buffer()
                request.body!!.writeTo(buffer)
                val body = JSONObject(buffer.readUtf8())
                check(body.length() == 3 && body.getString("appReleaseId") == app.releaseId &&
                    body.getString("releaseId") == release && body.getString("serviceId") == id)
                grants.incrementAndGet()
                metadata.put("appId",app.appId).put("binding","session").put("schemaDigest",digest)
                    .put("methods",JSONArray(methods)).put("events",JSONArray(dependency.events))
                    .put("revision",1).put("expiresAt",Instant.now().plusSeconds(60).toString())
            }
            else -> error("unexpected request")
        }
        return result.toString().toByteArray()
    }

    init {
        HostServiceBroker::class.java.getDeclaredField("currentActivity").apply {
            isAccessible = true
            set(broker, activity)
        }
        broker.installCoordinator = HostServiceInstallPanel({ activity }, api, { "fixture" }, installer)
        broker.authorizeSessionService = { owner, service ->
            api.authorizeSessionService("fixture", owner, service) { broker.applyServicePolicy(owner.accountId, id, it) }
        }
        broker.setEventSink(scope) {
            val message = JSONObject(it)
            if (message.optString("kind") == "event") events.offer(message)
        }
    }

    private fun press(label: Int) {
        fun match(view: View): Boolean {
            if (view is Button && view.isShown && view.isEnabled && view.text.toString() == tr(label))
                return view.performClick()
            return view is ViewGroup && (0 until view.childCount).any { match(view.getChildAt(it)) }
        }
        val until = SystemClock.elapsedRealtime() + 7000
        do {
            var clicked = false
            instrumentation.runOnMainSync {
                clicked = WindowInspector.getGlobalWindowViews().asReversed()
                    .filter { it !== activity.window.decorView }.any(::match)
            }
            if (clicked) return
            SystemClock.sleep(30)
        } while (SystemClock.elapsedRealtime() < until)
        error("host approval unavailable: $label")
    }

    private fun call(op: String, params: JSONObject, button: Int? = null, page: String = scope): JSONObject {
        val replies = LinkedBlockingQueue<ServiceBridgeReply>()
        broker.dispatch(page,op,params) { replies.offer(it) }
        if (button != null) press(button)
        return when (val result = replies.poll(12, SECONDS)) {
            is ServiceBridgeReply.Success -> result.result as JSONObject
            is ServiceBridgeReply.Failure -> error("$op ${result.code}")
            null -> error("$op timeout")
        }
    }
    private fun options() = JSONObject().put("serviceId",id).put("versionRange",dependency.versionRange).put("apiVersion",1)
    fun install() { call("requestInstall", options(), R.string.host_servicepanels_install) }
    fun open() = call("openSession",options()).getString("sessionId")
    private fun ref(sid: String) = JSONObject().put("sessionId",sid)
    fun subscribe(sid: String) { call("subscribe",ref(sid).put("event","stateChanged")) }
    fun release(sid: String) { call("close",ref(sid)) }
    fun invoke(sid: String, method: String, params: JSONObject = JSONObject(), consent: Boolean = false) =
        call("invoke", ref(sid).put("method",method).put("params",params).put("requestId",uuid()),
            if (consent) R.string.host_agentexperience_confirm_and_allow else null)
    fun set(sid: String, score: Int, revision: Int, consent: Boolean = false) =
        invoke(sid,"setScore",JSONObject().put("score",score).put("expectedRevision",revision),consent)
    fun assertOtherPageDenied() {
        val other = broker.registerPage(app.copy(pageScope = uuid()), true)
        try {
            assertEquals("openSession resource_exhausted",
                runCatching { call("openSession", options(), page = other) }.exceptionOrNull()?.message)
        } finally {
            broker.closeScope(other)
        }
    }
    fun awaitClosed() {
        val until = SystemClock.elapsedRealtime() + 3000
        while (runtime.activeCount() != 0 && SystemClock.elapsedRealtime() < until) SystemClock.sleep(20)
        assertEquals(0, runtime.activeCount())
    }
    override fun close() {
        broker.closeScope(scope)
        installer.uninstall(app.accountId,id)
        assertEquals(0,hardware.get())
    }
}

internal fun withScoreboard(test: (ScoreboardHost) -> Unit) {
    assumeTrue(android.os.Build.VERSION.SDK_INT >= 29 &&
        InstrumentationRegistry.getInstrumentation().targetContext.packageName in setOf(
            "com.mydeepdesign.phub.community", "com.mydeepdesign.phub.community.minigametest"
        ))
    launchRuntimeFixture().use { scenario ->
        lateinit var activity: RuntimeFixtureActivity
        scenario.onActivity { activity = it }
        ScoreboardHost(activity).use(test)
    }
}

class ScoreboardHostTest {
    @Test fun twoHandlesWithInstallAndBusinessConsent() = withScoreboard { host ->
        host.install()
        val a = host.open()
        val b = host.open()
        assertNotEquals(a,b)
        assertEquals(2,host.grants.get())
        assertEquals(0,host.invoke(a,"getState").getInt("score"))
        host.subscribe(b)
        assertEquals(1,host.set(a,7,0,true).getInt("revision"))
        assertNotNull(host.events.poll(2,SECONDS))
        assertEquals(7,host.invoke(b,"getState").getInt("score"))
        assertEquals("invoke invalid_params", runCatching { host.set(a,8,0) }.exceptionOrNull()?.message)
        host.release(a)
        host.invoke(b,"stop",consent = true)
        assertNotNull(host.events.poll(2,SECONDS))
        host.invoke(b,"stop")
        assertNull(host.events.poll(300,java.util.concurrent.TimeUnit.MILLISECONDS))
        assertFalse(host.invoke(b,"getState").getBoolean("ready"))
        host.release(b)
        assertEquals(0,host.invoke(host.open(),"getState").getInt("score"))
    }
}
