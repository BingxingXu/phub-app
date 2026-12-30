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
    @Test fun gameUsesSelectedCloudModelWithoutLocalWeights() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && app.packageName.endsWith(".minigametest"))
        HostNetworkSettings.initialize(app)
        val user = UUID.randomUUID().toString()
        val settings = app.getSharedPreferences("chat-settings", 0)
        val role = HostCharacter("fixture", "角色", "", "一起玩", "", "natural", false)
        val prompt = HostPromptComposer.compose(PromptRole.from(role, null), PromptTask.COMPANION,
            AgentFrame(AgentConfig(), emptyMap(), emptyList(), "破纪录了"))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val data = when (request.url.encodedPath) {
                "/functions/v1/newapi-credentials" -> """{"baseUrl":"https://model.invalid/v1","apiKey":"fixture-key"}"""
                "/v1/chat/completions" -> {
                    val buf = Buffer()
                    requireNotNull(request.body).writeTo(buf)
                    val payload = JSONObject(buf.readUtf8())
                    assertEquals("dialogue-id", payload.getString("model"))
                    assertEquals("破纪录了", payload.getJSONArray("messages").getJSONObject(1).getString("content"))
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
                val answer = RigGameExchange(prompt, call) {
                    route.generate(it, call) { selection.chat(api, "fixture", GameMessage(it.system, "破纪录了"), call) }
                }.run()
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
}
