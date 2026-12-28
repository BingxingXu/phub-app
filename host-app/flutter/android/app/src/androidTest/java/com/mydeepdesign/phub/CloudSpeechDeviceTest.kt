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
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("Bearer fixture", request.header("Authorization"))
            val response = when (request.url.encodedPath) {
                "/api/models" -> {
                    val kind = request.url.queryParameter("type") ?: "chat"
                    """[{"type":"$kind","model_id":"$kind"},{"type":"tts","model_id":"off","enabled":false}]""".toResponseBody()
                }
                "/api/host/speech" -> {
                    val buffer = Buffer()
                    requireNotNull(request.body).writeTo(buffer)
                    val payload = JSONObject(buffer.readUtf8())
                    assertEquals("tts",payload.getString("model"))
                    assertEquals("preview",payload.getString("input"))
                    wav.toResponseBody()
                }
                else -> error("unexpected request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(response).build()
        }.build()
        val api = HostApiClient("https://example.invalid".toHttpUrl(), client)
        assertEquals(listOf("chat" to "chat"),api.chatModels("fixture"))
        assertEquals(listOf("tts" to "tts"),api.cloudModels("fixture",true))
        val tmp = File.createTempFile("fixture-", ".audio", context.cacheDir)
        try {
            val call = HostChatCall()
            api.speech("fixture","tts","preview",call,tmp)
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
