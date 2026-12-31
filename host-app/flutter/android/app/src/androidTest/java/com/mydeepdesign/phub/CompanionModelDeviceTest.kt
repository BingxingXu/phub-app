package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class CompanionModelDeviceTest {
    @Test fun concurrentRefreshJoinsAndSameUserReloginRejectsLateResults() {
        HostNetworkSettings.initialize(InstrumentationRegistry.getInstrumentation().targetContext)
        val first = HostSession("old", "rotate", 0L, UUID.randomUUID().toString(), "", "test")
        val store = object : SessionStorage {
            @Volatile var value: HostSession? = first
            override fun load() = value
            override fun save(session: HostSession) { value = session }
            override fun clear() { value = null }
        }
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val started = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        val http = OkHttpClient.Builder().addInterceptor { call ->
            requests.incrementAndGet()
            started.countDown()
            check(resume.await(5, java.util.concurrent.TimeUnit.SECONDS))
            Response.Builder().request(call.request()).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                .body("""{"access_token":"fresh","refresh_token":"second","expires_in":3600}""".toResponseBody()).build()
        }.build()
        fun client() = HostAuthClient("https://auth.invalid".toHttpUrl(), "fixture", store, http).apply { restore() }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val jobs = List(4) {
                val auth = client()
                pool.submit<HostSession> { auth.requireSession() }
            }
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            resume.countDown()
            jobs.forEach { assertEquals("fresh", it.get(5, java.util.concurrent.TimeUnit.SECONDS).accessToken) }
            assertEquals(1, requests.get())
            val stale = client()
            val newLogin = first.copy(loginId = UUID.randomUUID().toString())
            assertThrows(HostAuthMissingException::class.java) {
                stale.authorized { store.save(newLogin) }
            }
            assertThrows(HostAuthMissingException::class.java) { stale.signOut() }
            assertEquals(newLogin, store.load())
        } finally {
            resume.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun gameUsesSelectedCloudModelWithoutLocalWeights() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && app.packageName.endsWith(".minigametest"))
        HostNetworkSettings.initialize(app)
        val user = UUID.randomUUID().toString()
        val settings = app.getSharedPreferences("chat-settings", 0)
        val role = HostCharacter("fixture", "角色", "", "一起玩", "", "natural", false)
        val prompt = gameRequest(PromptRole.from(role, null), "破纪录了")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val data = when (request.url.encodedPath) {
                "/functions/v1/newapi-credentials" -> """{"baseUrl":"https://model.invalid/v1","apiKey":"fixture-key"}"""
                "/v1/chat/completions" -> {
                    val buf = Buffer()
                    requireNotNull(request.body).writeTo(buf)
                    val payload = JSONObject(buf.readUtf8())
                    assertEquals("dialogue-id", payload.getString("model"))
                    assertTrue(payload.getJSONArray("messages").getJSONObject(1).getString("content").contains("破纪录了"))
                    """{"choices":[{"message":{"content":"新纪录！"}}]}"""
                }
                else -> error("Unexpected request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body(data.toResponseBody()).build()
        }.build()
        val api = HostNewApi("https://auth.invalid".toHttpUrl(), "public", client)
        try {
            check(settings.edit().putString("rig-engine-$user", "cloud").putString("model-$user", "dialogue-id").commit())
            val selection = app.gameSelection(user)
            for (runtime in CompanionRuntime.values()) {
                val route = CompanionRoute(runtime, user, user, { error("local selection") },
                    DirectGameInference({ error("local IPC") }), selection = selection)
                assertNull(route.local)
                assertEquals(role, route.cards({ listOf(role) }).single())
                val call = HostChatCall()
                val answer = route.generate(prompt, call) {
                    RigGame(call) { api.game("fixture", selection.cloudModel, it, call) }
                        .turn(JSONObject(prompt.toString()).put("engine", selection.engine))
                }
                assertEquals("新纪录！", answer)
            }
            settings.edit().remove("model-$user").apply()
            assertEquals(GameModelSelection("cloud"), app.gameSelection(user))
            settings.edit().putString("rig-engine-$user", "custom").apply()
            assertEquals(GameModelSelection("custom"), app.gameSelection(user))
        } finally {
            settings.edit().remove("model-$user").remove("rig-engine-$user").commit()
        }
    }

    @Test fun gameProviderRefreshesOnlyRejectedCloudKeys() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && app.packageName.endsWith(".minigametest"))
        HostNetworkSettings.initialize(app)
        var credentials = 0
        var sends = 0
        var status = 200
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val reply = when (request.url.encodedPath) {
                "/functions/v1/newapi-credentials" -> {
                    assertEquals("Bearer session", request.header("Authorization"))
                    credentials++
                    200 to """{"baseUrl":"https://model.invalid/v1","apiKey":"key-$credentials"}"""
                }
                "/v1/chat/completions" -> {
                    sends++
                    assertEquals("Bearer key-$credentials", request.header("Authorization"))
                    if (sends == 1) 401 to "{}"
                    else status to """{"choices":[{"message":{"content":"ok"}}]}"""
                }
                else -> error("unexpected request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(reply.first)
                .message("fixture").body(reply.second.toResponseBody()).build()
        }.build()
        val api = HostNewApi("https://auth.invalid".toHttpUrl(), "public", client)
        fun play() = api.game("session", "fixture", GameMessage("角色", "游戏状态"), HostChatCall())
        assertEquals("ok", play())
        assertEquals(2, credentials)
        assertEquals(2, sends)
        for (failure in listOf(429, 503)) {
            status = failure
            val error = runCatching { play() }.exceptionOrNull()
            assertEquals(failure, (error as HostApiException).status)
        }
        assertEquals(2, credentials)
        assertEquals(4, sends)
    }

    @Test fun cloudRefreshCannotRedirectAnExistingTurn() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && app.packageName.endsWith(".minigametest"))
        var sends = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            sends++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(401).message("fixture").body("{}".toResponseBody()).build()
        }.build()
        val result = runCatching {
            RigGameProvider.send("cloud", GameMessage("角色", "游戏状态"), HostChatCall(), transport = client) { refresh ->
                val host = if (refresh) "changed.invalid" else "original.invalid"
                requireNotNull(HostCustomModel.Endpoint.parse("https://$host/v1", "fixture", "test-key"))
            }
        }
        assertTrue(result.exceptionOrNull() is HostChatCancelledException)
        assertEquals(1, sends)
    }

    @Test fun gameProviderCustomJsonSseCancellationAndRejection() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && app.packageName.endsWith(".minigametest"))
        val endpoint = requireNotNull(HostCustomModel.Endpoint.parse("https://custom.invalid/v1", "custom-id", "fixture-secret"))
        val message = GameMessage("小雨", "第一颗星星！")
        var status = 200
        var sends = 0
        var response = """{"choices":[{"message":{"content":"继续！"}}]}"""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            sends++
            val request = chain.request()
            assertEquals("Bearer fixture-secret", request.header("Authorization"))
            assertEquals("https://custom.invalid/v1/chat/completions", request.url.toString())
            val bytes = Buffer()
            requireNotNull(request.body).writeTo(bytes)
            val raw = bytes.readUtf8()
            assertFalse(raw.contains("fixture-secret"))
            val body = JSONObject(raw)
            assertEquals("custom-id", body.getString("model"))
            assertFalse(body.getBoolean("stream"))
            val messages = body.getJSONArray("messages")
            assertEquals(2, messages.length())
            assertEquals(message.system, messages.getJSONObject(0).getString("content"))
            assertEquals(message.input, messages.getJSONObject(1).getString("content"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
                .body(response.toResponseBody()).build()
        }.build()
        fun play(call: HostChatCall = HostChatCall()) =
            RigGameProvider.send("custom", message, call, transport = client) { endpoint }
        assertEquals("继续！", play())
        val delta = """data: {"choices":[{"delta":{"content":"加油"}}]}"""
        response = "$delta\n\ndata: [DONE]\n\n"
        assertEquals("加油", play())
        response = "$delta\n\n"
        assertEquals("incomplete_stream", (runCatching { play() }.exceptionOrNull() as HostChatException).code)
        status = 401
        assertEquals("custom_http", (runCatching { play() }.exceptionOrNull() as HostChatException).code)
        assertTrue(runCatching { play(HostChatCall().apply { cancel() }) }.exceptionOrNull() is HostChatCancelledException)
        assertEquals(4, sends)
    }
}
