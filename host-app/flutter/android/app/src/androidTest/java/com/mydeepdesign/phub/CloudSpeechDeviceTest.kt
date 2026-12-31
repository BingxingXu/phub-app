package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CloudSpeechDeviceTest {
    @Test fun separateCatalogsAndDecodeAuthenticatedWaveWithoutNetwork() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        HostNetworkSettings.initialize(context)
        val bytes = 4800
        val wav = ByteBuffer.allocate(bytes + 44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(bytes + 36); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(1); putInt(24000); putInt(48000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(bytes)
            repeat(bytes/2) { putShort(1024) }
        }.array()
        var credentials = 0
        var clock = 0L
        var rejectKey = false
        var session = "fixture"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (request.url.host == "auth.invalid") {
                assertEquals("Bearer $session", request.header("Authorization"))
                assertEquals("publishable", request.header("apikey"))
            } else {
                assertEquals("model.invalid", request.url.host)
                assertNull(request.header("apikey"))
                assertEquals("Bearer key-$credentials", request.header("Authorization"))
            }
            var status = 200
            val response = when (request.url.encodedPath) {
                "/functions/v1/newapi-credentials" -> {
                    credentials++
                    val suffix = if (credentials % 2 == 0) "/v1/" else ""
                    """{"baseUrl":"https://model.invalid$suffix","apiKey":"key-$credentials"}""".toResponseBody()
                }
                "/rest/v1/ai_models" -> {
                    if (request.url.queryParameter("model_id") == "eq.tts")
                        """[{"tags":["auto-register"]}]""".toResponseBody()
                    else """[{"type":"vision","model_id":"vision"},{"type":"tts","model_id":"tts"},
                        {"type":"tts","model_id":"off","enabled":false}]""".toResponseBody()
                }
                "/rest/v1/voices" -> """[{"voice_id":"speaker"}]""".toResponseBody()
                "/functions/v1/tts-voices" -> """{"voiceId":"bound"}""".toResponseBody()
                "/v1/chat/completions" -> {
                    val buffer = Buffer()
                    requireNotNull(request.body).writeTo(buffer)
                    val payload = JSONObject(buffer.readUtf8())
                    assertEquals("vision", payload.getString("model"))
                    val messages = payload.getJSONArray("messages")
                    assertEquals("persona", messages.getJSONObject(0).getString("content"))
                    assertEquals("看图", messages.getJSONObject(messages.length()-1).getJSONArray("content")
                        .getJSONObject(0).getString("text"))
                    assertTrue(payload.toString().contains("base64,"))
                    if (rejectKey) { status = 401; rejectKey = false }
                    """{"choices":[{"message":{"content":"看到了"}}]}""".toResponseBody()
                }
                "/v1/audio/speech" -> {
                    val buffer = Buffer()
                    requireNotNull(request.body).writeTo(buffer)
                    val payload = JSONObject(buffer.readUtf8())
                    assertEquals("tts",payload.getString("model"))
                    assertEquals("bound",payload.getString("voice"))
                    assertEquals("preview",payload.getString("input"))
                    wav.toResponseBody()
                }
                else -> error("unexpected request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("OK").body(response).build()
        }.build()
        val api = HostNewApi("https://auth.invalid".toHttpUrl(), "publishable", client) { clock }
        assertEquals(listOf("vision" to "vision"),api.cloudModels(session,false))
        assertEquals(listOf("tts" to "tts"),api.cloudModels("fixture",true))
        val tmp = File.createTempFile("fixture-", ".audio", context.cacheDir)
        try {
            val call = HostChatCall()
            api.speech("user",session,"tts","preview",call,tmp)
            val image = chatImage(android.graphics.Bitmap.createBitmap(64, 48, android.graphics.Bitmap.Config.ARGB_8888))
            fun access(refresh: Boolean = false) {
                val endpoint = api.modelAccess(session, null, call, refresh)
                assertEquals("https://model.invalid/v1/chat/completions", endpoint.url.toString())
                assertEquals("vision", endpoint.model)
                assertEquals("key-$credentials", endpoint.key)
            }
            access()
            assertEquals(1, credentials)
            access(refresh = true)
            assertEquals(2, credentials)
            clock += 300_000
            access()
            assertEquals(3, credentials)
            session = "account-b"
            access()
            assertEquals(4, credentials)
            // Standalone miniapp sheets retain their native cloud transport.
            val parts = org.json.JSONArray().put(JSONObject().put("type","text").put("text","看图"))
                .put(JSONObject().put("type","image_url").put("image_url", JSONObject().put("url",
                    "data:image/jpeg;base64," + android.util.Base64.encodeToString(image.jpeg, android.util.Base64.NO_WRAP))))
            rejectKey = true
            assertEquals("看到了", api.chat(session, listOf(HostChatMessagePayload("user", "看图", rigParts = parts)),
                null, call, "persona"))
            assertEquals(5, credentials)
            val decoded = decodeCloudSpeech(tmp,call)
            assertEquals(24000,decoded.sampleRate)
            assertEquals(bytes/2,decoded.samples.size)
            assertTrue(decoded.samples.any { it > 0f })
            // Preserve the provider's rate and mix both PCM channels before playback.
            val stereo = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
            stereo.position(22)
            stereo.putShort(2).putInt(22050).putInt(88200).putShort(4)
            stereo.position(44)
            repeat(bytes / 4) { stereo.putShort(8192).putShort(0) }
            tmp.writeBytes(wav)
            val mixed = decodeCloudSpeech(tmp, call)
            assertEquals(22050, mixed.sampleRate)
            assertEquals(bytes / 4, mixed.samples.size)
            assertEquals(.125f, mixed.samples.first(), .0001f)
            call.cancel()
            assertTrue(runCatching { decodeCloudSpeech(tmp,call) }.isFailure)
        } finally { tmp.delete() }
    }
}
