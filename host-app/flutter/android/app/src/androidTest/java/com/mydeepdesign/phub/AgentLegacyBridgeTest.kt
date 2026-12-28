package com.mydeepdesign.phub

import androidx.activity.ComponentActivity
import com.lynx.react.bridge.Callback
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Exercise the real native bridge without using account data or a live provider. */
class AgentLegacyBridgeTest {
    @Test fun eachLegacyPlayGetsOnlyItsOwnConfirmedReply() {
        launchRuntimeFixture().use { scenario ->
            scenario.onActivity { activity ->
                val prompts = mutableListOf<String>()
                val confirmations = mutableListOf<(Result<String>) -> Unit>()
                val replies = mutableListOf<JSONObject>()
                val callback = Callback { args -> replies.add(JSONObject(args.single() as String)) }
                var cancelled = false
                val playback = object : HostAgentPlayback {
                    override fun play(activity: ComponentActivity, userId: String, appId: String,
                                      releaseId: String, scenario: String,
                                      onFinished: (Result<String>) -> Unit): HostAgentTurn {
                        prompts.add(scenario)
                        confirmations.add(onFinished)
                        return object : HostAgentTurn { override fun cancel() { cancelled = true } }
                    }
                }
                val page = HostCapabilitySession(activity,agentId(),agentId(),agentId(),agentId(),
                    emptyList(),false,false,playback)
                try {
                    val chapters = listOf("没有终点的车票","无线电里的脚步","把光交给谁")
                    chapters.forEachIndexed { index, chapter ->
                        page.agentPlay(chapter,callback)
                        assertEquals(index+1,confirmations.size)
                        assertTrue(replies.isEmpty())
                        page.agentPlay("重复",callback)
                        assertEquals("busy",replies.removeAt(0).getJSONObject("error").getString("code"))
                        confirmations[index](Result.success("公开回复$index"))
                        confirmations[index](Result.success("late"))
                        val response = replies.single()
                        assertEquals(setOf("ok","reply"),response.keys().asSequence().toSet())
                        assertEquals("公开回复$index",response.getString("reply"))
                        replies.clear()
                    }
                    assertEquals(chapters,prompts)
                    page.agentPlay("离开",callback)
                    page.close()
                    confirmations.last()(Result.success("late"))
                    assertTrue(cancelled)
                    assertEquals("closed",replies.single().getJSONObject("error").getString("code"))
                } finally { page.close() }
            }
        }
    }
}
