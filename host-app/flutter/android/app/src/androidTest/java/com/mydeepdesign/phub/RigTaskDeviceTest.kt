package com.mydeepdesign.phub

import android.os.SystemClock
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercises real Rust via JNI with no Activity, Flutter engine, account, or external network. */
class RigTaskDeviceTest {
    private val doc = "---\nname: demo\n---\n请回答问题。"

    private fun isolated(test: (File) -> Unit) {
        check(BuildConfig.DEBUG && BuildConfig.PHUB_RIG)
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = File(cache, "rig-task-" + UUID.randomUUID())
        check(root.mkdirs())
        try {
            test(root)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun RigTaskClient.send(op: String, body: JSONObject = JSONObject()): JSONObject {
        val result = ArrayBlockingQueue<JSONObject>(1)
        request(body.put("op", op).toString()) { result.add(it) }
        return checkNotNull(result.poll(10, TimeUnit.SECONDS)) { "Timed out: $op" }
    }

    private fun RigTaskClient.success(op: String, body: JSONObject = JSONObject()): JSONObject {
        val result = send(op, body)
        assertTrue("$op failed: $result", result.optBoolean("ok"))
        return result
    }

    private fun RigTaskClient.install() {
        success("install", JSONObject().put("id", "demo").put("files", JSONObject().put("SKILL.md", doc)))
    }

    private fun RigTaskClient.start(mcp: Boolean = false, stream: Boolean = false): String {
        val request = JSONObject().put("skill", "demo").put("prompt", "开始").put("stream", stream)
        if (mcp) request.put("mcp", true).put("tools", JSONArray().put("palette"))
        return success("run", request).getString("task")
    }

    private fun RigTaskClient.events(task: String, until: String): List<JSONObject> {
        val seen = mutableListOf<JSONObject>()
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val batch = success("poll", JSONObject().put("task", task)).getJSONArray("events")
            for (index in 0 until batch.length()) {
                val event = batch.getJSONObject(index)
                seen.add(event)
                val type = event.getString("type")
                if (type == until) return seen
                check(type !in listOf("done", "error")) { "Unexpected event: $event" }
            }
            Thread.sleep(10)
        }
        error("Missing $until event: $seen")
    }

    @Test fun rustTasksWithoutFlutter() = isolated { root ->
        fun page(owner: String, app: String) = RigTaskClient(root.absolutePath, owner, app) { _, _, _ ->
            error("MCP discovery must precede HTTP")
        }
        page("owner", "game").use { client ->
            client.install()
            val task = client.start(mcp = true)
            val event = client.events(task, "call").last()
            assertEquals("mcp", event.getString("name"))
            assertEquals("initialize", event.getJSONObject("args").getString("method"))
            val scope = JSONObject().put("task", task)
            for ((owner, app) in listOf("other" to "game", "owner" to "other", "owner" to "game")) {
                page(owner, app).use { other ->
                    val forged = JSONObject().put("cmd", "pump").put("owner", "owner").put("app", "game")
                        .put("instance", "forged").put("root", root.absolutePath)
                    val list = other.success("list", forged)
                    assertFalse(list.has("job") || list.has("busy"))
                    val same = owner == "owner" && app == "game"
                    assertEquals(if (same) 1 else 0, list.getJSONArray("skills").length())
                    assertEquals("missing_task", other.send("poll", scope).getString("error"))
                }
            }
            for (op in listOf("pump", "close", "reply", "chunk")) {
                val response = client.send(op, JSONObject().put("task", task))
                assertFalse(response.optBoolean("ok"))
                assertFalse(response.has("job"))
            }
            client.success("cancel", scope)
            assertEquals("stale_call", client.send("resolve", scope.put("call", event.getString("call"))
                .put("result", JSONObject())).getString("error"))
            assertEquals("cancelled", client.events(task, "error").last().getString("code"))
            val file = client.success("read", JSONObject().put("id", "demo").put("path", "SKILL.md"))
            assertEquals(doc, Base64.decode(file.getString("data"), Base64.DEFAULT).decodeToString())
        }
    }

    @Test fun completionStreamCancellationAndClose() = isolated { root ->
        val entered = ArrayBlockingQueue<HostChatCall>(2)
        val stopped = CountDownLatch(2)
        var blocking = false
        val client = RigTaskClient(root.absolutePath, "test", "app") { job, call, chunk ->
            val op = job.getString("op")
            val data = JSONObject(Base64.decode(job.getString("body"), Base64.DEFAULT).decodeToString())
            check(data.has("messages"))
            if (blocking) {
                entered.add(call)
                val deadline = SystemClock.elapsedRealtime() + 10_000
                while (!call.isCancelled && SystemClock.elapsedRealtime() < deadline) Thread.sleep(10)
                if (call.isCancelled) stopped.countDown()
                throw RigTaskFailure("cancelled")
            } else if (op == "stream") {
                check(data.getBoolean("stream"))
                fun emit(delta: String, finish: String) {
                    val choice = """{"index":0,"delta":$delta,"finish_reason":$finish}"""
                    chunk("""data: {"id":"x","created":0,"object":"chat.completion.chunk","model":"m","choices":[$choice]}""" + "\n\n")
                }
                emit("""{"role":"assistant","content":"你好"}""", "null")
                emit("{}", "\"stop\"")
                chunk("data: [DONE]\n\n")
                RigTaskReply()
            } else {
                check(op == "chat")
                val answer = """{"id":"x","created":0,"object":"chat.completion","model":"m","choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"完成"}}]}"""
                RigTaskReply(bytes = answer.toByteArray())
            }
        }
        client.use {
            client.install()
            assertEquals("完成", client.events(client.start(), "done").last().getString("text"))
            val stream = client.events(client.start(stream = true), "done")
            assertEquals("你好", stream.last().getString("text"))
            assertEquals("你好", stream.filter { it.optString("type") == "delta" }
                .joinToString("") { it.getString("text") })
            blocking = true
            val task = client.start()
            val first = requireNotNull(entered.poll(5, TimeUnit.SECONDS))
            client.start()
            val second = requireNotNull(entered.poll(5, TimeUnit.SECONDS))
            client.success("cancel", JSONObject().put("task", task))
            assertEquals("cancelled", client.events(task, "error").last().getString("code"))
            val deadline = SystemClock.elapsedRealtime() + 3000
            while (!first.isCancelled && SystemClock.elapsedRealtime() < deadline) Thread.sleep(10)
            assertTrue(first.isCancelled)
            assertFalse(second.isCancelled)
        }
        assertTrue(stopped.await(5, TimeUnit.SECONDS))
        assertEquals("closed", client.send("list").getString("error"))
    }

    @Test fun downloadOriginRequiresSignedR2WithoutCredentialsOrFragments() {
        val domain = "a".repeat(32) + ".r2.cloudflarestorage.com"
        val signed = "https://$domain/image.png?X-Amz-Signature=sample"
        assertNotNull(RigTaskDownload.allowed(signed))
        for (url in listOf(signed.replace("https:", "http:"), signed.replace(domain, "evil.com"),
            signed.replace(domain, "$domain.evil.com"), signed.replace(domain, "user@$domain"),
            signed.replace(domain, "$domain:8443"), signed.substringBefore('?'), signed + "#fragment",
            signed + "a".repeat(8192))) assertNull(RigTaskDownload.allowed(url))
    }
}
