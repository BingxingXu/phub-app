package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.SECONDS

class ServiceToolGrantTest {
    private val api = javaClass.getResourceAsStream("/scoreboard-api.json")!!.use { it.readBytes() }
    private val id = "4080da2f-fb99-49a1-ba98-76d64eb7feb0"
    private val digest = HostServicePolicy.sha256Hex(api)
    private val methods = setOf("getState", "setScore")
    private val dep = ServiceDependency(id, "1.0.0", 1, methods.toList(), emptyList(), digest)
    private val app = VerifiedAppContext(id, id, id, id, "scope-123", listOf(dep))
    private val service = VerifiedServiceInstallation(id,id,id,id,id,"1.0.0",1,2,
        byteArrayOf(), digest, HostServiceApiContractParser.parse(api),
        HostServiceDeviceProfileParser.NO_DEVICE_PROFILE, api, byteArrayOf(), "legacy")
    private val read = ReviewedTool(id,id,digest,"getState","read","score_get","Read score",setOf("score"),id,1)
    private val write = read.copy(method="setScore",access="control",toolName="score_set")
    private var policy = ServiceToolPolicy(digest,1,1,60000,listOf(read,write))
    private var now = 0L
    private var current = true
    private var account = id
    private var checks = 0
    private var calls = 0
    private var child = ""
    private var beforeSend = {}
    private var beforeReply = {}
    private val router = SessionRouter { _,_,_ -> object : SessionEngine {
        override fun shutdown() {}
        override fun dispatch(handle: SessionRouter.Handle, operation: String, raw: String, reply: (ServiceCallResult) -> Unit) {
            if (operation == "cancel") return
            child = handle.sessionId
            beforeSend()
            val req = ServiceInvokeRequest.parse(raw)
            if (handle.guard?.invoke(req) != true) return reply(ServiceCallResult.Failed("permission_denied",""))
            calls++
            beforeReply()
            reply(ServiceCallResult.Ok("""{"score":3,"revision":1,"ready":true}"""))
        }
    } }
    private val bridge = HostServiceToolBridge(router, { now }, { account }, { _,_ -> current }, { _,_ -> checks++; policy })
    private fun open() = router.open(VerifiedSessionBinding(service,HostServiceSessionGrant(methods,emptySet(),60000),7),app)
    private fun offer() = bridge.offer(app.pageScope,"run",methods) { current }!!
    private fun attach() = offer().attach(methods)!!
    private fun AgentToolSession.begin(id: String = "t") = beginTurn(id,3,5000) { current }!!
    private val args = JSONObject("""{"score":3,"expectedRevision":0}""")

    @Test fun cannotExpandAnOfferOrReuseItAfterCancellation() {
        open()
        val readOnly = bridge.offer(app.pageScope,"run",setOf("getState")) { true }!!
        assertNull(readOnly.attach(methods))
        val cancelled = offer()
        cancelled.cancel()
        assertFalse(cancelled.pending())
        assertNull(cancelled.attach(methods))
        val stale = offer()
        current = false
        assertFalse(stale.pending())
        assertNull(stale.attach(methods))
    }

    @Test fun privateHandleAndConsent() {
        assertNull(bridge.offer(app.pageScope,"run",methods) { true })
        val sdk = open()
        assertNull(bridge.offer("other","run",methods) { true })
        assertNull(offer().attach(emptySet()))
        val session = offer().attach(setOf("getState"))!!
        assertEquals(sdk.instanceId,session.principal.instance)
        assertEquals(listOf(read),session.tools().map { it.review })
        val ctx = session.begin()
        assertTrue(session.client.call("score_set",args,ctx,2000).get().has("error"))
        val result = session.client.call("score_get",JSONObject(),ctx,2000).get().getJSONObject("result")
        assertEquals(1,result.getJSONObject("structuredContent").length())
        assertNotEquals(child,sdk.sessionId)
        assertThrows(HostServiceException::class.java) { router.resolve(app,child) }
        session.revoke()
        assertSame(sdk,router.resolve(app,sdk.sessionId))
        assertTrue(session.tools().isEmpty())
    }

    @Test fun onceAndOnlyInCurrentTurn() {
        val sdk = open()
        val s = attach()
        val ctx = s.begin()
        val tool = s.tools().last()
        for (bad in listOf(ctx.copy(eventVersion=9),ctx.copy(scopeGeneration=0),
            ctx.copy(principal=ctx.principal.copy(agentRun="other"))))
            assertTrue(s.call(tool,args,bad) is ToolResult.Failure)
        assertTrue(s.call(tool,args,ctx) is ToolResult.Success)
        assertTrue(s.call(tool,args,ctx.copy(requestId="duplicate")) is ToolResult.Success)
        assertTrue(s.call(tool,args,ctx.copy(toolCallId="other")) is ToolResult.Failure)
        assertTrue(s.call(tool,JSONObject(args.toString()).put("score",4),ctx) is ToolResult.Failure)
        assertEquals(1,calls)
        assertEquals(2,checks)
        s.endTurn(ctx.turnId)
        assertNull(s.beginTurn(ctx.turnId,3,5000) { true })
        assertTrue(s.call(tool,args,ctx) is ToolResult.Failure)
        sdk.close()
        assertTrue(s.tools().isEmpty())
    }

    @Test fun revalidateAndDropStale() {
        open()
        val s = attach()
        val tool = s.tools().last()
        policy = policy.copy(grantRevision=2)
        assertTrue(s.call(tool,args,s.begin()) is ToolResult.Failure)
        assertEquals(0,calls)
        val other = attach()
        account = "other"
        assertTrue(other.tools().isEmpty())
        account = id
        router.endAll()
        assertTrue(other.tools().isEmpty())
    }

    @Test fun concurrentRequestsShareOneSettlement() {
        open()
        val s = attach()
        val ctx = s.begin()
        val tool = s.tools().last()
        val started = java.util.concurrent.CountDownLatch(1)
        val allow = java.util.concurrent.CountDownLatch(1)
        beforeReply = { started.countDown(); check(allow.await(2,SECONDS)) }
        val first = CompletableFuture.supplyAsync { s.call(tool,args,ctx) }
        assertTrue(started.await(2,SECONDS))
        val duplicate = CompletableFuture.supplyAsync { s.call(tool,args,ctx.copy(requestId="duplicate")) }
        allow.countDown()
        assertTrue(first.get(2,SECONDS) is ToolResult.Success)
        assertSame(first.get(),duplicate.get(2,SECONDS))
        assertEquals(1,calls)
    }

    @Test fun cancelledBeforeDispatch() {
        open()
        val s = attach()
        val ctx = s.begin()
        beforeSend = { s.cancel(ctx) }
        assertEquals(ToolOutcome.NOT_SENT,(s.call(s.tools().last(),args,ctx) as ToolResult.Failure).outcome)
        assertEquals(0,calls)
    }

    @Test fun crossThreadCancellationAfterDispatchRemainsUnknownOnReplay() {
        open()
        val s = attach()
        val ctx = s.begin()
        val tool = s.tools().last()
        val dispatched = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        beforeReply = { dispatched.countDown(); check(resume.await(2,SECONDS)) }
        val pending = CompletableFuture.supplyAsync { s.call(tool,args,ctx) }
        try {
            assertTrue(dispatched.await(2,SECONDS))
            s.cancel(ctx)
            val failure = pending.get(2,SECONDS) as ToolResult.Failure
            assertEquals(ToolOutcome.UNKNOWN,failure.outcome)
            assertSame(failure,s.call(tool,args,ctx.copy(requestId="duplicate")))
            assertEquals(1,calls)
        } finally { resume.countDown() }
    }

    @Test fun lateReplyUnknown() {
        open()
        val s = attach()
        beforeReply = { s.revoke() }
        assertEquals(ToolOutcome.UNKNOWN,(s.call(s.tools().last(),args,s.begin()) as ToolResult.Failure).outcome)
        assertEquals(1,calls)
    }

    @Test fun realQueueKeepsSdkApprovalsAndEventsPrivate() {
        val approvals = mutableListOf<String>()
        val events = mutableListOf<String>()
        val sent = mutableListOf<ServiceWireRequest>()
        val worker = object : ServiceWorkerHandle {
            override val instanceName = "test"
            override val isAlive = true
            override fun dispatch(request: ServiceWireRequest): ServiceWireResponse {
                sent.add(request)
                return ServiceWireResponse.Ok(request.requestId,request.sessionId,
                    """{"score":3,"revision":1,"ready":true}""")
            }
            override fun setSession(sessionId: String, requestId: String) {}
            override fun hostResolve(payloadJson: String) = error("unexpected port")
            override fun hostEvent(payloadJson: String) = error("unexpected port")
            override fun close(reason: String) {}
            override fun kill() {}
        }
        var invalidate = false
        val real = SessionRouter { key, _, _ ->
            HostSessionService(key,service,{now},{true},{error("unexpected renewal")},
                { _, method, valid, done -> approvals.add(method); done(valid()) },
                { events.add(it) }, { error("unexpected shutdown") },
                verifyFiles = { if (invalidate) current = false }).bind(worker)
        }
        try {
            val sdk = real.open(VerifiedSessionBinding(service,
                HostServiceSessionGrant(methods,emptySet(),60000),7),app)
            val native = HostServiceToolBridge(real,{now},{id},{_,_->true},{_,_->policy})
            val s = native.offer(app.pageScope,"run",methods) { current }!!.attach(methods)!!
            val ctx = s.beginTurn("t",2,500) { true }!!
            val tool = s.tools().last()
            assertTrue(s.call(tool,args,ctx) is ToolResult.Success)
            assertEquals(500L,sent.single().deadlineMs)
            assertNotEquals(sdk.sessionId,sent.single().sessionId)
            assertTrue(approvals.isEmpty())
            s.endTurn("t")
            invalidate = true
            assertEquals(ToolOutcome.NOT_SENT,(s.call(tool,args,s.begin("next")) as ToolResult.Failure).outcome)
            assertEquals(1,sent.size)
            s.revoke()
            assertTrue(events.isEmpty())
            for (method in methods) {
                val reply = CompletableFuture<ServiceCallResult>()
                val raw = JSONObject().put("sessionId",sdk.sessionId).put("requestId",java.util.UUID.randomUUID().toString())
                    .put("method",method).put("params",if (method == "setScore") args else JSONObject())
                sdk.engine.dispatch(sdk,"invoke",raw.toString()) { reply.complete(it) }
                assertTrue(reply.get(2,SECONDS) is ServiceCallResult.Ok)
            }
            assertEquals(listOf("setScore"),approvals)
            assertEquals(3,sent.size)
        } finally { real.endAll() }
    }

    @Test fun limitSharedAcrossReattachmentAndPolicyExpires() {
        open()
        repeat(7) {
            val s = attach()
            val result = s.call(s.tools().first(),JSONObject(),s.begin("t$it"))
            assertEquals(it < 6,result is ToolResult.Success)
            s.revoke()
        }
        assertEquals(6,calls)
        val s = attach()
        now = 60000
        assertTrue(s.tools().isEmpty())
        assertNull(bridge.offer(app.pageScope,"run",methods) { true })
    }

    @Test fun malformedOrExpiredGrantFailsClosed() {
        val json = JSONObject("""{"binding":"session","revision":3,"grantRevision":1,
            "schemaDigest":"$digest","tools":[],"expiresAt":"1970-01-01T00:02:00Z"}""")
        assertEquals(60003L,parseServiceTools(json,0,3).expiresAt)
        assertThrows(IllegalArgumentException::class.java) { parseServiceTools(json,120000,3) }
        assertThrows(IllegalArgumentException::class.java) { parseServiceTools(json.put("revision","3"),0,3) }
        assertThrows(IllegalArgumentException::class.java) { parseServiceTools(json.put("revision",3).put("deviceId",id),0,3) }
    }
}
