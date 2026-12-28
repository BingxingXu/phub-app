package com.mydeepdesign.phub

import java.io.File
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionRouterTest {
    private val dir = File("../../../../shared/fixtures/android/example-service")
    private val raw = File(dir, "manifest.json").readBytes()
    private val manifest = HostServiceManifestParser.parse(raw, "https://apk.invalid", androidApi = 36)
    private val api = File(dir, "api.json").readBytes()
    private val id = manifest.serviceId
    private val dep = ServiceDependency(id, "1.0.0", 1, listOf("getState"), emptyList(), HostServicePolicy.sha256Hex(api))
    private val app = VerifiedAppContext(id, id, id, id, "scope-123", listOf(dep))
    private val installation = install(2)
    private fun install(generation: Long) = VerifiedServiceInstallation(
        id, id, id, manifest.releaseId, manifest.buildId, manifest.version, 1, generation,
        File(dir, "service.js").readBytes(), manifest.file("service.js")!!.sha256,
        HostServiceApiContractParser.parse(api), HostServiceDeviceProfileParser.NO_DEVICE_PROFILE,
        api, byteArrayOf(), "legacy", manifest.files.associate { it.path to it.sha256 },
        manifest.entrypoint, manifest.apiFile,
    )
    private val binding = VerifiedSessionBinding(installation,
        HostServiceSessionGrant(setOf("getState","stop"), setOf("stateChanged"), Long.MAX_VALUE), 1)
    private var starts = 0
    private var ends = 0
    private val router = SessionRouter { _, _, _ ->
        starts++
        object : SessionEngine {
            override fun shutdown() { ends++ }
        }
    }

    @Test fun identicalAdmissionPreservesSessionAndNarrowingIsScoped() {
        val a = router.open(app, 1, id, HostPolicyAdmission.ALLOWLIST) { binding }
        router.restrictAdmission(id, id, HostPolicyAdmission.ALLOWLIST)
        router.restrictAdmission("other", id, HostPolicyAdmission.OWNER_ONLY)
        assertSame(a, router.resolve(app, a.sessionId))
        router.restrictAdmission(id, id, HostPolicyAdmission.OWNER_ONLY)
        assertEquals(1, ends)
    }

    @Test fun expiredPolicyNeedsFreshOpenAndRejectsRevisionAndAdmissionReplay() {
        val state = HostServicePolicyMachine()
        val initial = manifest.policy.copy(revision = 5)
        assertTrue(state.applySessionSnapshot(id, id, initial, 100))
        assertFalse(state.applySessionSnapshot(id, id, initial, 61000))
        assertFalse(state.applySessionSnapshot(id, id, initial.copy(revision = 4), 61000, authenticatedOpen = true))
        assertFalse(state.applySessionSnapshot(id, id,
            initial.copy(admission = HostPolicyAdmission.OWNER_ONLY), 61000, authenticatedOpen = true))
        assertTrue(state.applySessionSnapshot(id, id, initial, 61000, authenticatedOpen = true))
        assertTrue(state.decision(id, id, 61001).allowsInvoke)
        assertTrue(state.applySessionSnapshot(id, id, initial.copy(revision = 6, validUntilEpochMs = 62000), 61500))
        assertFalse(state.decision(id, id, 62001).allowsInvoke)
    }

    @Test fun canonicalPolicyDeadlineCapsGrant() {
        val response = JSONObject().put("binding", "session").put("appId", id).put("serviceId", id)
            .put("releaseId", manifest.releaseId).put("buildId", manifest.buildId)
            .put("version", manifest.version).put("apiVersion", 1).put("schemaDigest", dep.digest)
            .put("revision", 1).put("expiresAt", "1970-01-01T00:01:30Z")
            .put("methods", org.json.JSONArray().put("getState")).put("events", org.json.JSONArray())
        assertEquals(2200L, HostSessionBinding.grant(app, installation, response, 100, 300,
            validUntilEpochMs = 2000).expiresAtMs)
        assertThrows(HostServiceException::class.java) {
            HostSessionBinding.grant(app, installation, response, 2000, 300, validUntilEpochMs = 2000)
        }
    }

    @Test fun sharedInstanceAndPrivateHandles() {
        val a = router.open(binding, app)
        val b = router.open(binding, app)
        assertEquals(a.instanceId, b.instanceId)
        assertNotEquals(a.sessionId, b.sessionId)
        assertEquals(1, starts)
        assertSame(a, router.resolve(app, a.sessionId))
        assertThrows(HostServiceException::class.java) {
            router.resolve(app.copy(pageScope = "other"), a.sessionId)
        }
        a.close()
        assertEquals(0, ends)
        b.close()
        b.close()
        assertEquals(1, ends)
    }

    @Test fun lateStartupDiscarded() {
        lateinit var pending: SessionRouter
        pending = SessionRouter { _, _, _ ->
            pending.endScope(app.pageScope, 1)
            object : SessionEngine { override fun shutdown() { ends++ } }
        }
        assertThrows(HostServiceException::class.java) { pending.open(binding, app) }
        assertEquals(1, ends)
    }

    @Test fun strictValues() {
        val view = HostServiceValueValidator(api)
        assertTrue(view.output("getState", """{"ready":true}"""))
        assertFalse(view.input("getState", """{"extra":true}"""))
        assertFalse(view.event("stateChanged", """{"ready":"true"}"""))
    }

    @Test fun conflictingGenerationAndWrongScope() {
        val a = router.open(binding, app)
        val e = assertThrows(HostServiceException::class.java) {
            router.open(binding.copy(installation = install(3)), app)
        }
        assertEquals("version_conflict", e.code)
        router.endScope(app.pageScope, 0)
        assertSame(a, router.resolve(app, a.sessionId))
        router.endScope(app.pageScope, 1)
        assertEquals(1, ends)
    }

    @Test fun concurrentWaitersAuthorizeSeparately() {
        val barrier = java.util.concurrent.CyclicBarrier(2)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val opens = (1..2).map { pool.submit<SessionRouter.Handle> {
                router.open(app, 1, id) { barrier.await(2, SECONDS); binding }
            } }
            val handles = opens.map { it.get(3, SECONDS) }
            assertEquals(1, starts)
            assertNotEquals(handles.first().sessionId, handles.last().sessionId)
        } finally { pool.shutdownNow(); router.endAll() }
    }

    private class Worker : ServiceWorkerHandle {
        val calls = LinkedBlockingQueue<ServiceWireRequest>()
        override val instanceName = "test"
        override val isAlive = true
        override fun dispatch(request: ServiceWireRequest): ServiceWireResponse {
            calls.offer(request)
            return ServiceWireResponse.Pending(request.requestId, request.sessionId)
        }
        override fun setSession(sessionId: String, requestId: String) {}
        override fun hostResolve(payloadJson: String) = error("unexpected port")
        override fun hostEvent(payloadJson: String) = error("unexpected port")
        override fun close(reason: String) {}
        override fun kill() {}
    }

    private inner class Fixture(private val ttl: Long? = null) {
        val worker = Worker()
        val events = mutableListOf<String>()
        val replies = LinkedBlockingQueue<ServiceCallResult>()
        val approvals = mutableListOf<String>()
        lateinit var engine: HostSessionService
        val owner: SessionRouter = SessionRouter { key, _, _ ->
            HostSessionService(key, installation, { System.nanoTime()/1000000 }, { true }, { binding.grant.copy(methods = emptySet()) },
                { _, method, valid, done -> approvals.add(method); done(valid()) },
                { events.add(it) }, { stop(key) }).bind(worker).also { engine = it }
        }
        fun stop(key: String) { owner.endInstance(key) }
        val a = owner.open(if (ttl == null) binding else binding.copy(
            grant = binding.grant.copy(expiresAtMs = System.nanoTime()/1000000 + ttl)), app)
        fun send(op: String, fields: JSONObject = JSONObject()) = engine.dispatch(a, op,
            fields.put("sessionId", a.sessionId).toString()) { if (op == "invoke") replies.offer(it) }
        fun invoke(method: String = "getState", ms: Int = 10000): String {
            val rid = UUID.randomUUID().toString()
            send("invoke", JSONObject().put("requestId",rid).put("method",method).put("params",JSONObject()).put("timeoutMs",ms))
            return rid
        }
        fun respond(call: ServiceWireRequest, value: JSONObject) {
            engine.onEvent(JSONObject().put("port","response").put("response",JSONObject()
                .put("sessionId",a.sessionId).put("requestId",call.requestId).put("ok",true).put("result",value)).toString())
        }
    }

    @Test fun serialQueueCancellationAndLateResponse() = with(Fixture()) {
        try {
            val rid = invoke()
            val call = worker.calls.poll(2, SECONDS)!!
            invoke("stop")
            repeat(2) { send("cancel", JSONObject().put("requestId",rid)) }
            assertEquals("unknown", (replies.take() as ServiceCallResult.Failed).outcome)
            assertTrue(worker.calls.isEmpty())
            respond(call, JSONObject().put("ready",true))
            val stop = worker.calls.poll(2, SECONDS)!!
            assertEquals("stop", stop.method)
            respond(call, JSONObject())
            respond(stop, JSONObject())
            assertTrue(replies.poll(2, SECONDS) is ServiceCallResult.Ok)
            assertTrue(replies.isEmpty())
            assertEquals(listOf("stop"), approvals)
            invoke()
            respond(worker.calls.poll(2, SECONDS)!!, JSONObject().put("ready",1))
            assertEquals("runtime_failed", (replies.take() as ServiceCallResult.Failed).code)
        } finally { owner.endAll() }
    }

    @Test fun queueTimeoutAndLimits() = with(Fixture()) {
        try {
            invoke()
            assertNotNull(worker.calls.poll(2, SECONDS))
            invoke(ms = 120)
            repeat(14) { invoke() }
            assertEquals("resource_exhausted", assertThrows(HostServiceException::class.java) { invoke() }.code)
            assertEquals("not_sent", (replies.poll(2, SECONDS) as ServiceCallResult.Failed).outcome)
            engine.onTerminated("service_unavailable","dead")
            assertEquals(15, replies.size)
            assertTrue(worker.calls.isEmpty())
        } finally { owner.endAll() }
    }

    @Test fun replayUnsubscribeAndForgedPorts() {
        for (bad in listOf("""{"port":"ble"}""", """{"port":"storage"}""",
            """{"port":"event","name":"stateChanged","data":{"ready":"true"}}""")) with(Fixture()) {
            val event = """{"port":"event","name":"stateChanged","data":{"ready":true}}"""
            engine.onEvent(event)
            val sub = UUID.randomUUID().toString()
            send("subscribe",JSONObject().put("subscriptionId",sub).put("event","stateChanged").put("replayLatest",true))
            assertEquals(1, events.size)
            send("unsubscribe",JSONObject().put("subscriptionId",sub))
            engine.onEvent(event)
            assertEquals(1, events.size)
            engine.onEvent(bad)
            assertThrows(HostServiceException::class.java) { owner.resolve(app,a.sessionId) }
            engine.onEvent(event)
            assertEquals(2, events.size)
        }
    }

    @Test fun runningTimeoutDestroysAndDropsLateReplies() = with(Fixture()) {
        invoke(ms = 250)
        val pending = worker.calls.poll(2, SECONDS)!!
        invoke()
        val first = replies.poll(2, SECONDS) as ServiceCallResult.Failed
        assertEquals("timeout", first.code)
        assertEquals("unknown", first.outcome)
        assertEquals("not_sent", (replies.poll(2, SECONDS) as ServiceCallResult.Failed).outcome)
        respond(pending, JSONObject().put("ready",true))
        assertTrue(replies.isEmpty())
        assertTrue(worker.calls.isEmpty())
    }

    @Test fun narrowedRenewalClosesBeforeExpiry() = with(Fixture(ttl = 3000)) {
        try {
            invoke()
            assertNotNull(worker.calls.poll(1, SECONDS))
            assertEquals("cancelled", (replies.poll(2, SECONDS) as ServiceCallResult.Failed).code)
            assertThrows(HostServiceException::class.java) { owner.resolve(app, a.sessionId) }
            Unit
        } finally { owner.endAll() }
    }
}
