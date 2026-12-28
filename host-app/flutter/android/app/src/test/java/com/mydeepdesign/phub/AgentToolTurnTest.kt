package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentToolTurnTest {
    @Test fun plainTextNeverDispatches() {
        val text = """{"name":"score_get","arguments":{}}"""
        assertEquals(text, toolTurnReply(JSONObject().put("reply", text)))
    }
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

    private val call = """{"call":{"turnId":"t","toolCallId":"id","name":"score_set","arguments":{"score":3,"expectedRevision":0}}}"""
    private fun runTurn(session: AgentToolSession, post: (JSONObject) -> JSONObject) =
        HostAgentToolTurn(session, post, { now }, { current }).run("guide", "event", 1, 5000)

    @Test fun profileAndContextOnlyTravelOnTheStartRequest() {
        open()
        val requests = mutableListOf<JSONObject>()
        val turn = HostAgentToolTurn(attach(), { body ->
            requests += body
            if (body.has("allowed")) JSONObject(call) else JSONObject("""{"reply":"ok"}""")
        }, { now }, { current })
        val context = JSONObject().put("config", AgentConfig(rules = "开三把锁").toJson())
        assertEquals("ok", turn.run("guide", "event", 1, 5000, "先问证据🚀", context))
        assertEquals("先问证据🚀", requests.first().getString("systemPrompt"))
        assertEquals("开三把锁", requests.first().getJSONObject("agentContext").getJSONObject("config").getString("rules"))
        assertEquals(setOf("turnId", "toolCallId", "result"), requests.last().keys().asSequence().toSet())
    }

    @Test fun writeOnceProjectedOnlyAndNoReplay() {
        open()
        val session = attach()
        val requests = mutableListOf<JSONObject>()
        fun post(body: JSONObject): JSONObject {
            requests += body
            return if (body.has("allowed")) JSONObject(call) else JSONObject("""{"reply":"ok"}""")
        }
        assertEquals("ok", runTurn(session, ::post))
        assertEquals(2, requests.size)
        assertEquals(3, requests[1].length())
        assertEquals("""{"score":3}""", requests[1].getJSONObject("result").toString())
        assertThrows(IllegalStateException::class.java) { runTurn(session, ::post) }
        assertEquals(1, calls)
    }

    @Test fun expiredEventDoesNotDispatch() {
        open()
        assertThrows(IllegalStateException::class.java) {
            runTurn(attach()) { now = 5001; JSONObject(call) }
        }
        assertEquals(0, calls)
    }

    @Test fun revokedDuringDispatchNeverContinues() {
        open()
        val session = attach()
        var posts = 0
        beforeReply = { session.revoke() }
        assertThrows(IllegalStateException::class.java) {
            runTurn(session) { posts++; JSONObject(call) }
        }
        assertEquals(1, posts)
        assertEquals(1, calls)
    }

    @Test fun failedContinuationKeepsWriteAndHasFeedback() {
        open()
        var posts = 0
        val answer = runTurn(attach()) {
            if (++posts == 1) JSONObject(call) else throw java.io.IOException()
        }
        assertTrue(answer!!.contains("已执行"))
        assertEquals(1, calls)
        assertEquals(2, posts)
    }

    @Test fun unsupportedUsesText() {
        open()
        val session = attach()
        assertNull(runTurn(session) { throw HostApiException(429) })
        assertFalse(session.revoked)
        assertNull(runTurn(session) { throw HostApiException(404) })
        assertTrue(session.revoked)
        assertEquals(0, calls)
    }

    @Test fun revokeWhileWaitingForCloudDropsReply() {
        open()
        val session = attach()
        assertThrows(IllegalStateException::class.java) {
            runTurn(session) {
                if (it.has("allowed")) JSONObject(call)
                else {
                    session.revoke()
                    JSONObject("""{"reply":"stale"}""")
                }
            }
        }
        assertEquals(1, calls)
    }

    @Test fun textAndFakeJsonStayText() {
        open()
        val text = """{"name":"score_set"}"""
        assertEquals(text, runTurn(attach()) { JSONObject().put("reply", text) })
        assertEquals(0, calls)
    }
}
