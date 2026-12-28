package com.mydeepdesign.phub

import android.content.pm.ServiceInfo
import android.content.ComponentName
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.datasource.DefaultDataSource
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

/** Device checks with no network requests, account changes or media permissions. */
class HostRuntimeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun nativeBridgeMatchesPinnedRuntime() {
        assertEquals("quickjs-2026-06-04/phub-service-js-v1", HostQuickJs.nativeVersion())
    }

    @Test fun missingWorkerReturnsStructuredErrors() {
        val load = JSONObject(HostQuickJs.nativeLoad(0L, -1, 0, ""))
        val dispatch = JSONObject(HostQuickJs.nativeDispatch(0L, "{}"))
        for (result in listOf(load, dispatch)) {
            assertFalse(result.getBoolean("ok"))
            assertEquals("runtime_failed", result.getJSONObject("error").getString("code"))
        }
    }

    @Test fun isolatedWorkerLoadsModuleFromPipeAndResolvesPromise() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 29)
        val runtime = HostServiceRuntime(context)
        val events = java.util.concurrent.LinkedBlockingQueue<JSONObject>()
        val session = java.util.UUID.randomUUID().toString()
        val request = java.util.UUID.randomUUID().toString()
        val code = """export function createService() {
            return {methods:{getState(){return Promise.resolve({ready:true});}}};
        }""".toByteArray()
        val worker = runtime.start(ServiceInstanceSpec("module_test", bootstrapSessionId = session), code,
            object : ServiceHostPort {
                override fun onEvent(eventJson: String) {
                    JSONObject(eventJson).optJSONObject("response")?.let { events.offer(it) }
                }
                override fun onFailure(code: String, message: String) {
                    events.offer(JSONObject().put("failure", code + " " + message))
                }
            })
        try {
            worker.setSession(session, request)
            val reply = worker.dispatch(ServiceWireRequest(request, session, "getState",
                android.os.SystemClock.elapsedRealtime() + 3000, "{}"))
            val event = events.poll(3, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue("$reply / $event", reply is ServiceWireResponse.Pending)
            assertNotNull("Missing worker response", event)
            assertEquals(session, event!!.getString("sessionId"))
            assertEquals(request, event.getString("requestId"))
            assertTrue(event.getBoolean("ok") && event.getJSONObject("result").getBoolean("ready"))
        } finally { worker.close("test_complete") }
        assertEquals(0, runtime.activeCount())
    }

    @Test fun workerIsIsolated() {
        val worker = context.packageManager.getServiceInfo(ComponentName(context, HostServiceWorker::class.java), 0)
        assertFalse(worker.exported)
        assertTrue(worker.flags and ServiceInfo.FLAG_ISOLATED_PROCESS != 0)
    }

    @Test fun mediaPlayerAcceptsHlsSourceAndReleases() {
        instrumentation.runOnMainSync {
            val player = ExoPlayer.Builder(context).build()
            try {
                val factory = HlsMediaSource.Factory(DefaultDataSource.Factory(context))
                val media = MediaItem.fromUri("https://example.invalid/offline.m3u8")
                player.setMediaSource(factory.createMediaSource(media))
                assertEquals(1, player.mediaItemCount)
                player.stop()
            } finally {
                player.release()
            }
        }
    }
}
