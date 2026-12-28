package com.mydeepdesign.phub

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Exercise shared request/Promise references across Binder dispatch and the native pump. */
class SessionDispatchStressTest {
    @Test fun pumpAndDispatchRetainTheirValues() {
        val runtime = HostServiceRuntime(InstrumentationRegistry.getInstrumentation().targetContext)
        val replies = LinkedBlockingQueue<JSONObject>()
        val sid = UUID.randomUUID().toString()
        val code = """export function createService() {
            return {methods: {echo(input) {return Promise.resolve(input)}}}
        }""".toByteArray()
        val worker = runtime.start(ServiceInstanceSpec("promise_test", restricted = true), code,
            object : ServiceHostPort {
                override fun onEvent(eventJson: String) {
                    JSONObject(eventJson).optJSONObject("response")?.let { replies.offer(it) }
                }
                override fun onFailure(code: String, message: String) { replies.offer(JSONObject().put("failure", code)) }
            })
        try {
            repeat(256) { index ->
                val rid = UUID.randomUUID().toString()
                val payload = JSONObject().put("index", index).put("text", rid)
                val reply = worker.dispatch(ServiceWireRequest(rid, sid, "echo",
                    SystemClock.elapsedRealtime() + 3000, payload.toString()))
                assertTrue(reply is ServiceWireResponse.Pending)
                val event = replies.poll(3, TimeUnit.SECONDS) ?: error("No reply at $index")
                assertEquals(event.toString(), rid, event.optString("requestId"))
                assertEquals(sid, event.getString("sessionId"))
                val result = event.getJSONObject("result")
                assertEquals(index, result.getInt("index"))
                assertEquals(rid, result.getString("text"))
            }
        } finally { worker.kill() }
    }
}
