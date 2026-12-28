package com.mydeepdesign.phub

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.ParcelFileDescriptor
import com.mydeepdesign.phub.service.IHostServiceWorker
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import android.os.Binder
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionServiceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val runtime = HostServiceRuntime(context)
    private fun uuid() = UUID.randomUUID().toString()
    private val code = """export function createService(ctx) {
        let starts=0;
        return {
          async onStart() {
            if ('ble' in ctx || 'storage' in ctx || typeof globalThis.__phubNativeCall !== 'undefined')
              throw Error('privileged ports');
            await Promise.resolve();
            starts++;
          },
          methods: {
            inspect() { ctx.emit('changed',{starts}); return Promise.resolve({starts}); },
            stop() { return {business:true}; }
          }
        };
    }""".toByteArray()

    @Test fun disconnectReleasesBeforeBlockedPort() = exerciseWorkerLoss(true)
    @Test fun binderFailureReleasesWithoutPortCleanup() = exerciseWorkerLoss(false)

    private fun exerciseWorkerLoss(disconnect: Boolean) {
        val unbound = AtomicInteger()
        val notifications = AtomicInteger()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val destroying = CountDownLatch(1)
        val stub = object : IHostServiceWorker.Stub() {
            override fun start(name: String, heap: Int, stack: Int, slice: Int, restricted: Boolean) {}
            override fun loadService(code: ParcelFileDescriptor, length: Int, digest: String): Boolean =
                ParcelFileDescriptor.AutoCloseInputStream(code).use { it.readBytes().size == length }
            override fun dispatch(request: String): String = throw android.os.DeadObjectException()
            override fun hostResolve(payload: String) {}
            override fun hostEvent(payload: String) {}
            override fun setSession(sessionId: String, requestId: String) {}
            override fun close(reason: String) {}
            override fun destroy() {
                destroying.countDown()
                resume.await(5, SECONDS)
            }
        }
        val transport = object : ContextWrapper(context) {
            lateinit var connection: ServiceConnection
            override fun bindIsolatedService(intent: Intent, flags: Int, name: String, executor: Executor,
                                             conn: ServiceConnection): Boolean {
                connection = conn
                conn.onServiceConnected(null, stub)
                return true
            }
            override fun unbindService(conn: ServiceConnection) { unbound.incrementAndGet() }
        }
        val isolated = HostServiceRuntime(transport)
        val port = object : ServiceHostPort {
            override fun onEvent(eventJson: String) {}
            override fun onFailure(code: String, message: String) {
                entered.countDown()
                resume.await(5, SECONDS)
                error("failed listener")
            }
            override fun onTerminated(code: String, message: String) { notifications.incrementAndGet() }
        }
        val spec = ServiceInstanceSpec("loss_test", restricted = true)
        val old = isolated.start(spec, code, port)
        val original = transport.connection
        val loss = Thread { runCatching { original.onServiceDisconnected(null) } }
        try {
            if (disconnect) {
                loss.start()
                assertTrue(entered.await(3, SECONDS))
            } else {
                val failure = runCatching {
                    old.dispatch(ServiceWireRequest(uuid(), uuid(), "inspect", SystemClock.elapsedRealtime()+3000, "{}"))
                }.exceptionOrNull()
                assertEquals("service_unavailable", (failure as? HostServiceException)?.code)
                assertTrue(destroying.await(3, SECONDS))
                assertEquals(1, isolated.activeCount())
                assertEquals(0, unbound.get())
                resume.countDown()
                val deadline = SystemClock.elapsedRealtime() + 3000
                while (isolated.activeCount() != 0 && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10)
            }
            assertEquals(0, isolated.activeCount())
            assertEquals(1, unbound.get())
            val replacement = isolated.start(spec, code, port)
            try {
                resume.countDown()
                loss.join(3000)
                original.onBindingDied(null)
                old.kill()
                assertEquals(1, notifications.get())
                assertEquals(1, unbound.get())
                assertEquals(1, isolated.activeCount())
                assertTrue(replacement.isAlive)
            } finally { replacement.kill() }
        } finally {
            resume.countDown()
            loss.join(3000)
            old.kill()
        }
    }

    @Test fun idleWorkerStillDeliversTimerAndWakesOnDispatch() {
        val events = LinkedBlockingQueue<String>()
        val port = object : ServiceHostPort {
            override fun onFailure(code: String, message: String) { events.offer("failed") }
            override fun onEvent(eventJson: String) {
                for (key in listOf("afterIdle", "afterTimer")) if (eventJson.contains(key)) events.offer(key)
            }
        }
        val js = """export function createService(ctx) {
            return {methods:{
                arm() { ctx.timers.after(120, () => ctx.emit('afterTimer', {})); return {}; },
                send() { ctx.emit('afterIdle', {}); return {}; }
            }};
        }""".toByteArray()
        val worker = runtime.start(ServiceInstanceSpec("idle_wake", restricted = true), js, port)
        try {
            val sid = uuid()
            fun invoke(name: String) {
                val request = ServiceWireRequest(uuid(), sid, name, SystemClock.elapsedRealtime()+3000, "{}")
                assertTrue(worker.dispatch(request) is ServiceWireResponse.Ok)
            }
            invoke("arm")
            assertEquals("afterTimer", events.poll(3, SECONDS))
            SystemClock.sleep(80)
            invoke("send")
            assertEquals("afterIdle", events.poll(3, SECONDS))
        } finally { worker.kill() }
    }

    @Test fun restrictedStartupAndIsolatedPid() {
        val pids = LinkedBlockingQueue<Int>()
        val host = object : ServiceHostPort {
            override fun onFailure(code: String, message: String) {}
            override fun onEvent(eventJson: String) { pids.offer(Binder.getCallingPid()) }
        }
        val spec = ServiceInstanceSpec("device_named_worker", restricted = true)
        val pending = """export function createService(){return {methods:{},onStart(){return new Promise(()=>{});}}}"""
        val error = runCatching { runtime.start(spec, pending.toByteArray(), host) }.exceptionOrNull()
        assertEquals("runtime_failed", (error as? HostServiceException)?.code)
        assertEquals(0, runtime.activeCount())
        val worker = runtime.start(spec.copy(instanceName = "untrusted_name"), code, host)
        try {
            val sid = uuid()
            val stop = worker.dispatch(ServiceWireRequest(uuid(), sid, "stop", SystemClock.elapsedRealtime()+3000, "{}"))
            assertTrue(JSONObject((stop as ServiceWireResponse.Ok).resultJson).getBoolean("business"))
            worker.dispatch(ServiceWireRequest(uuid(), sid, "inspect", SystemClock.elapsedRealtime()+3000, "{}"))
            val pid = pids.poll(4, SECONDS) ?: error("missing isolated event")
            assertTrue(pid > 0 && pid != Process.myPid())
            android.util.Log.i("SessionServiceTest", "host=${Process.myPid()} worker=$pid")
        } finally { worker.kill() }
        // When Binder death races destroy, the death recipient finishes permit cleanup.
        val deadline = SystemClock.elapsedRealtime() + 3000
        while (runtime.activeCount() > 0 && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10)
        assertEquals(0, runtime.activeCount())
    }

    @Test fun installedSessionThroughBrokerNeverUsesDevice() = exerciseBroker(Exit.HIDDEN)
    @Test fun reaffirmedPolicyAndBluetoothOffKeepSessionUntilRevocation() = exerciseBroker(Exit.REVOKED)
    @Test fun accountSwitchClosesInstalledSession() = exerciseBroker(Exit.ACCOUNT)
    @Test fun policyExpiryClosesInstalledSession() = exerciseBroker(Exit.EXPIRED)
    @Test fun narrowerAdmissionClosesInstalledSession() = exerciseBroker(Exit.NARROWED)

    @Test fun withdrawnPolicyBlocksOpenButRetainsExistingLease() = exerciseBroker(Exit.WITHDRAWN)
    @Test fun withdrawalDuringRenewalRetainsOnlyOriginalGrant() = exerciseBroker(Exit.RENEWAL)

    @Test fun grantOnlyRenewalCannotOutlivePolicy() = exerciseBroker(Exit.GRANT_ONLY)

    @Test fun freshActiveManifestRenewsIndependentPolicyAndRejectsReplay() = exerciseBroker(Exit.ONLINE)
    @Test fun freshSameRevisionOpenAfterIdleCannotRevivePreviousHandle() = exerciseBroker(Exit.REOPEN)

    @Test fun secondDeviceReclaimsOnlyTheSession() = exerciseBroker(Exit.RECLAIM)

    @Test fun cancelOpenIsPageBoundAndKeepsNeighbour() = exerciseBroker(Exit.CANCEL)

    private enum class Exit { CANCEL, RECLAIM, ONLINE, REOPEN, GRANT_ONLY, HIDDEN, REVOKED, ACCOUNT, EXPIRED, NARROWED, WITHDRAWN, RENEWAL }

    private fun exerciseBroker(exit: Exit) {
        val account = uuid()
        val id = uuid()
        val release = uuid()
        val build = uuid()
        val api = """{"schemaVersion":1,"methods":{"inspect":{"access":"read"},"stop":{"access":"stop"}},
          "events":{"changed":{"payload":{"type":"object","properties":{"starts":{"type":"integer"}},
          "required":["starts"],"additionalProperties":false}}}}""".toByteArray()
        val files = mapOf("api.json" to api, "service.js" to code)
        val entries = JSONArray()
        files.forEach { (name, bytes) ->
            entries.put(JSONObject().put("path", name).put("bytes", bytes.size)
                .put("sha256", HostServicePolicy.sha256Hex(bytes))
                .put("url", "https://apk.invalid/distribution/v1/services/$id/$release/files/$name"))
        }
        val raw = """{"schemaVersion":1,"artifactType":"miniservice","serviceId":"$id","version":"1.0.0",
          "apiVersion":1,"runtime":{"abi":"phub-service-js-v1","minHostServiceProtocol":1,"minAndroidApi":29},
          "entrypoint":"service.js","files":$entries,"buildId":"$build","releaseId":"$release","apiFile":"api.json",
          "policy":{"revision":1,"state":"active","admission":"public","validUntil":null}}"""
        val manifest = HostServiceManifestParser.parse(raw.toByteArray(), "https://apk.invalid", androidApi = 36)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().protocol(Protocol.HTTP_1_1).request(request).code(200).message("OK")
                .body(files.getValue(request.url.pathSegments.last()).toResponseBody()).build()
        }.build()
        val policy = HostServicePolicyMachine()
        val installer = HostServiceInstaller(context, HostServiceRegistry(context), http, policy = policy)
        var reads = 0
        var connects = 0
        val offset = java.util.concurrent.atomic.AtomicLong()
        val broker = HostServiceBroker(context, installer, policy, runtime,
            wallClock = { System.currentTimeMillis() + offset.get() },
            readAddresses = { reads++; mapOf(uuid() to "01:02:03:04:05:06") },
            connectGatt = { _,_,_ -> connects++; error("unexpected GATT") })
        val dep = ServiceDependency(id, "1.0.0", 1, listOf("inspect","stop"), listOf("changed"), HostServicePolicy.sha256Hex(api))
        val app = VerifiedAppContext(account, uuid(), uuid(), uuid(), uuid(), listOf(dep))
        val scope = broker.registerPage(app, true)
        instrumentation.runOnMainSync {
            HostServiceBroker::class.java.getDeclaredField("currentActivity").apply {
                isAccessible = true
                set(broker, Activity())
            }
        }
        val grantCount = AtomicInteger()
        val renewal = LinkedBlockingQueue<Boolean>()
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        broker.authorizeSessionService = { _, _ ->
            val grants = grantCount.incrementAndGet()
            if (exit == Exit.CANCEL && grants == 3) {
                entered.countDown()
                check(resume.await(5, SECONDS))
            }
            if (exit == Exit.RENEWAL && grants > 2) {
                broker.applyServicePolicy(account, id, manifest.policy.copy(
                    revision = 2, state = HostServicePolicyState.WITHDRAWN))
                renewal.offer(true)
                throw HostServiceException("policy_expired", "no renewal")
            }
            if (exit == Exit.GRANT_ONLY && grants > 2) offset.set(61000)
            val ttl = if (exit in setOf(Exit.RENEWAL, Exit.GRANT_ONLY, Exit.ONLINE) && grants == 2) 3000L else 60000L
            val canonical = when {
                exit == Exit.REOPEN && grants > 3 -> manifest.policy
                exit == Exit.ONLINE && grants == 3 -> {
                    offset.set(30000)
                    manifest.policy.copy(revision = 2)
                }
                exit == Exit.ONLINE && grants == 5 -> manifest.policy.copy(revision = 2,
                    admission = HostPolicyAdmission.OWNER_ONLY)
                exit == Exit.ONLINE -> manifest.policy
                else -> null
            }
            HostServiceSessionGrant(dep.methods.toSet(), dep.events.toSet(), SystemClock.elapsedRealtime()+ttl, canonical)
        }
        val events = LinkedBlockingQueue<String>()
        broker.setEventSink(scope) { if (JSONObject(it).optString("kind") == "event") events.offer(it) }
        fun call(op: String, request: JSONObject): JSONObject {
            val replies = LinkedBlockingQueue<ServiceBridgeReply>()
            broker.dispatch(scope, op, request) { replies.offer(it) }
            return when (val reply = replies.poll(12, SECONDS)) {
                is ServiceBridgeReply.Success -> reply.result as JSONObject
                is ServiceBridgeReply.Failure -> error("$op ${reply.code} ${reply.message}")
                null -> error("$op timed out")
            }
        }
        try {
            installer.install(account, manifest, ServiceInstallExpectation(id, "1.0.0", 1, build, release, HostPolicyAdmission.PUBLIC))
            fun open() = call("openSession", JSONObject().put("serviceId",id).put("versionRange","1.0.0").put("apiVersion",1))
            val a = open()
            val b = open()
            assertEquals(2, grantCount.get())
            assertEquals(a.getString("instanceId"), b.getString("instanceId"))
            assertNotEquals(a.getString("sessionId"), b.getString("sessionId"))
            assertEquals(1, runtime.activeCount())
            assertEquals(0, reads)
            assertEquals(0, connects)
            fun ref() = JSONObject().put("sessionId",b.getString("sessionId"))
            val sub = call("subscribe", ref().put("event","changed")).getString("subscriptionId")
            fun inspect() = call("invoke", ref().put("method","inspect").put("requestId",uuid()).put("params",JSONObject()))
            assertEquals(1, inspect().getInt("starts"))
            assertNotNull(events.poll(2, SECONDS))
            call("unsubscribe", ref().put("subscriptionId",sub))
            call("close", JSONObject().put("sessionId",a.getString("sessionId")))
            assertEquals(1, inspect().getInt("starts"))
            when (exit) {
                Exit.RECLAIM -> {
                    val port = object : ServiceHostPort {
                        override fun onFailure(code: String, message: String) {}
                        override fun onEvent(eventJson: String) {}
                    }
                    // Isolated workers with no transport or physical device commands.
                    val inert = "export function createService(){return {methods:{}}}".toByteArray()
                    val first = runtime.start(ServiceInstanceSpec("device_one"), inert, port)
                    try {
                        assertEquals(2, runtime.activeCount())
                        assertTrue(runCatching {
                            runtime.start(ServiceInstanceSpec("device_two", heapBytes = -1), inert, port)
                        }.isFailure)
                        assertEquals(1, inspect().getInt("starts"))
                        val second = runtime.start(ServiceInstanceSpec("device_two"), inert, port)
                        try {
                            assertEquals(setOf("device_one", "device_two"), runtime.activeInstanceNames())
                            assertTrue(first.isAlive && second.isAlive)
                            val anotherRuntime = HostServiceRuntime(context)
                            val failure = runCatching {
                                anotherRuntime.start(ServiceInstanceSpec("device_three"), inert, port)
                            }.onSuccess { it.kill() }.exceptionOrNull()
                            assertEquals("resource_exhausted", (failure as? HostServiceException)?.code)
                            assertTrue(runCatching { open() }.exceptionOrNull()?.message?.contains("resource_exhausted") == true)
                        } finally { second.kill() }
                    } finally { first.kill() }
                }
                Exit.ONLINE -> {
                    // Grant #3 is constructed before the broker commits the refreshed policy.
                    // Advancing the test clock during that gap would expire the old lease.
                    val until = SystemClock.elapsedRealtime() + 5000
                    while (broker.sessionPolicyRevision(account, id) != 2L && SystemClock.elapsedRealtime() < until) {
                        SystemClock.sleep(10)
                    }
                    assertEquals(2L, broker.sessionPolicyRevision(account, id))
                    assertEquals(3, grantCount.get())
                    offset.set(61000)
                    assertFalse(policy.decision(account, id, System.currentTimeMillis() + offset.get()).allowsInvoke)
                    assertEquals(1, inspect().getInt("starts"))
                    repeat(2) {
                        val error = runCatching { open() }.exceptionOrNull()
                        assertTrue(error?.message?.contains("permission_denied") == true)
                    }
                    assertEquals(1, inspect().getInt("starts"))
                    broker.onPageVisibility(scope, false)
                }
                Exit.REOPEN -> {
                    offset.set(61000)
                    assertTrue(runCatching { inspect() }.isFailure)
                    assertTrue(runCatching { open() }.isFailure)
                    val until = SystemClock.elapsedRealtime() + 3000
                    while (runtime.activeCount() > 0 && SystemClock.elapsedRealtime() < until) SystemClock.sleep(20)
                    val fresh = open()
                    assertNotEquals(b.getString("instanceId"), fresh.getString("instanceId"))
                    assertTrue(runCatching { inspect() }.isFailure)
                    val freshResult = call("invoke", JSONObject().put("sessionId",fresh.getString("sessionId"))
                        .put("method","inspect").put("requestId",uuid()).put("params",JSONObject()))
                    assertEquals(1, freshResult.getInt("starts"))
                    broker.onPageVisibility(scope, false)
                }
                Exit.GRANT_ONLY -> {
                    val until = SystemClock.elapsedRealtime() + 2800
                    while (offset.get() == 0L && SystemClock.elapsedRealtime() < until) SystemClock.sleep(20)
                    assertEquals(61000L, offset.get())
                    assertTrue(runCatching { inspect() }.isFailure)
                }
                Exit.WITHDRAWN -> {
                    broker.applyServicePolicy(account, id, manifest.policy.copy(revision = 2,
                        state = HostServicePolicyState.WITHDRAWN, validUntilEpochMs = System.currentTimeMillis() + 1500))
                    assertEquals(1, inspect().getInt("starts"))
                    val blocked = runCatching { open() }.exceptionOrNull()
                    assertTrue(blocked?.message?.contains("policy_expired") == true)
                    assertEquals(2, grantCount.get())
                    assertEquals(1, inspect().getInt("starts"))
                }
                Exit.RENEWAL -> {
                    assertNotNull(renewal.poll(3, SECONDS))
                    SystemClock.sleep(100)
                    assertEquals(1, inspect().getInt("starts"))
                }
                Exit.CANCEL -> {
                    val rid = uuid()
                    val replies = LinkedBlockingQueue<ServiceBridgeReply>()
                    broker.dispatch(scope, "openSession", JSONObject().put("requestId", rid)
                        .put("serviceId", id).put("versionRange", "1.0.0").put("apiVersion", 1)) { replies.offer(it) }
                    val other = broker.registerPage(app.copy(pageScope = uuid()), true)
                    val cancel = JSONObject().put("sessionId", "").put("requestId", rid)
                    try {
                        assertTrue(entered.await(3, SECONDS))
                        val foreign = LinkedBlockingQueue<ServiceBridgeReply>()
                        broker.dispatch(other, "cancel", cancel) { foreign.offer(it) }
                        assertTrue(foreign.poll(1, SECONDS) is ServiceBridgeReply.Failure)
                        call("cancel", cancel)
                    } finally {
                        resume.countDown()
                        broker.closeScope(other)
                    }
                    assertEquals("cancelled", (replies.poll(3, SECONDS) as ServiceBridgeReply.Failure).code)
                    assertEquals(1, inspect().getInt("starts"))
                    call("close", ref())
                    assertNull(replies.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS))
                }
                Exit.HIDDEN -> broker.onPageVisibility(scope, false)
                Exit.REVOKED -> {
                    broker.applyServicePolicy(account, id, manifest.policy)
                    assertEquals(1, inspect().getInt("starts"))
                    broker.onBluetoothOff()
                    assertEquals(1, inspect().getInt("starts"))
                    assertEquals(2, grantCount.get())
                    broker.applyServicePolicy(account, id, manifest.policy.copy(
                        revision = 2, state = HostServicePolicyState.REVOKED))
                }
                Exit.ACCOUNT -> broker.onAccountChanged(uuid())
                Exit.EXPIRED -> broker.applyServicePolicy(account, id, manifest.policy.copy(
                    revision = 2, validUntilEpochMs = System.currentTimeMillis() + 300))
                Exit.NARROWED -> broker.applyServicePolicy(account, id, manifest.policy.copy(
                    revision = 2, admission = HostPolicyAdmission.OWNER_ONLY))
            }
            val deadline = SystemClock.elapsedRealtime() + 3500
            while (runtime.activeCount() != 0 && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20)
            val rejected = LinkedBlockingQueue<ServiceBridgeReply>()
            broker.dispatch(scope, "invoke", ref().put("method","inspect")
                .put("requestId",uuid()).put("params", JSONObject())) { rejected.offer(it) }
            assertTrue(rejected.poll(2, SECONDS) is ServiceBridgeReply.Failure)
            assertNull(events.poll(1, SECONDS))
            assertEquals(0, runtime.activeCount())
            assertEquals(0, reads + connects)
        } finally {
            broker.closeScope(scope)
            installer.uninstall(account,id)
        }
    }
}
