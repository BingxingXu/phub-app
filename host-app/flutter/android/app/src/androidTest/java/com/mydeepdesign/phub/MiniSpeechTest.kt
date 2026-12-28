package com.mydeepdesign.phub

import android.os.SystemClock
import com.lynx.react.bridge.Callback
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class MiniSpeechTest {
    @Test fun foregroundPlaybackAndCancellation() {
        launchRuntimeFixture().use { scenario ->
            lateinit var page: HostCapabilitySession
            val results = LinkedBlockingQueue<String>()
            fun invoke(action: String, id: String, interrupt: Boolean = false, text: String = "水晶入手，剩余三") {
                val body = JSONObject().put("id",id).put("text",text).put("fast",true).put("interrupt",interrupt)
                page.tts(action,body.toString(),Callback { args ->
                    val json = JSONObject(args.single() as String)
                    val result = json.optJSONObject("error")?.getString("code") ?: json.optString("status","ok")
                    results.add("$id:$result")
                })
            }
            scenario.onActivity {
                page = HostCapabilitySession(it,agentId(),agentId(),agentId(),agentId(),emptyList(),false,false)
            }
            try {
                val start = SystemClock.elapsedRealtime()
                scenario.onActivity {
                    invoke("speak","a")
                    invoke("speak","b")
                }
                var position = -1
                while (position <= 0 && SystemClock.elapsedRealtime()-start < 3000) {
                    SystemClock.sleep(10)
                    scenario.onActivity {
                        page.tts("position","{\"id\":\"a\"}",Callback { args ->
                            position = JSONObject(args.single() as String).getInt("position")
                        })
                    }
                }
                android.util.Log.i("MiniSpeechTest","firstProgressMs=${SystemClock.elapsedRealtime()-start} position=$position")
                assertTrue(position > 0)
                scenario.onActivity { invoke("speak","c",true,"重新出发") }
                assertEquals("a:interrupted",results.poll())
                assertEquals("b:interrupted",results.poll())
                assertEquals("c:finished",results.poll(5,TimeUnit.SECONDS))
                scenario.onActivity {
                    invoke("speak","d")
                    invoke("stop","stop")
                    invoke("speak","e")
                    page.pauseMedia()
                    invoke("speak","f")
                    page.resumeMedia()
                    invoke("speak","g",text=" ")
                    invoke("speak","h")
                    page.close()
                }
                assertEquals(listOf("d:stopped","stop:ok","e:stopped","f:background","g:invalid_argument","h:stopped"),
                    List(6) { results.poll(2,TimeUnit.SECONDS) })
                assertTrue(results.isEmpty())
            } finally { scenario.onActivity { page.close() } }
        }
    }
}
