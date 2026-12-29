package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Local JNI calls with controlled completions. No user media, cloud credentials or proxy. */
class DownloadWatchDeviceTest {
    @Test fun rigWatch() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val done = java.util.concurrent.CountDownLatch(1)
        val rows = VideoTracks(20000, JSONObject("""{"duration":20000,"chunks":[{"offset":0,
            "dialogue":[[300,900,"你好"]],"narration":[[500,1500,"画面资料"],[5000,6500,"未来"]]}]}"""))
        var calls = 0
        val session = DownloadWatch(rows, "小皮") { _, request ->
            calls++
            check(request.toString().contains("画面资料") && !request.toString().contains("未来"))
            JSONObject().put("local", "原来你也在呀！")
        }
        var output: String? = null
        inst.runOnMainSync {
            repeat(3) { session.tick(800, "测试") { output = it; done.countDown() } }
        }
        assertTrue(done.await(15, java.util.concurrent.TimeUnit.SECONDS))
        inst.runOnMainSync { session.close() }
        assertEquals(1, calls)
        assertEquals("原来你也在呀！", output)
    }

    @Test fun automaticWatchExpiresAndRewindDiscardsCompletedHistory() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val video = VideoTracks(60000, JSONObject("""{"duration":60000,"chunks":[{"offset":0,
            "dialogue":[],"narration":[[500,1500,"第一幕"],[15000,16500,"第二幕"],[46000,47000,"第三幕"]]}]}"""))
        val waiting = java.util.concurrent.ArrayBlockingQueue<HostChatCall>(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val replies = java.util.concurrent.LinkedBlockingQueue<String>()
        val requests = java.util.concurrent.LinkedBlockingQueue<String>()
        val session = DownloadWatch(video,"朋友") { call, request ->
            val prompt = request.toString()
            requests.add(prompt)
            val line = when {
                "第三幕" in prompt -> {
                    waiting.add(call)
                    release.await(10,java.util.concurrent.TimeUnit.SECONDS)
                    "迟到的回复"
                }
                "第二幕" in prompt -> "后面的细节"
                else -> "开头的细节"
            }
            JSONObject().put("local",line)
        }
        fun tick(ms: Long) = inst.runOnMainSync {
            session.tick(ms,"样片") { replies.add(it ?: "failed") }
        }
        try {
            tick(15100)
            assertEquals("后面的细节", replies.poll(8,java.util.concurrent.TimeUnit.SECONDS))
            tick(46100)
            val pending = requireNotNull(waiting.poll(8,java.util.concurrent.TimeUnit.SECONDS))
            tick(58100)
            assertFalse(pending.isCancelled)
            tick(58101)
            assertTrue(pending.isCancelled)
            // Deliberately deliver the new clock before any seek notification.
            tick(800)
            release.countDown()
            assertEquals("开头的细节", replies.poll(8,java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(replies.isEmpty())
            assertEquals(3,requests.size)
            val prompts = requests.toList()
            check("后面的细节" in prompts[1])
            check("第一幕" in prompts[2] && listOf("第二幕","第三幕","后面的细节","迟到的回复").none { it in prompts[2] })
            inst.sendStatus(0,android.os.Bundle().apply {
                putString("stream","Watch expiry: 12000ms active, 12001ms cancelled, rewind without seek callback discarded late reply and future history\n")
            })
        } finally {
            release.countDown()
            inst.runOnMainSync { session.close() }
        }
    }

    @Test fun seekDropsOldWatchTurn() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val started = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(1)
        val video = VideoTracks(20000, JSONObject("""{"duration":20000,"chunks":[{"offset":0,
            "dialogue":[],"narration":[[500,1500,"起点"],[15000,16500,"终点"]]}]}"""))
        val outputs = mutableListOf<String?>()
        val session = DownloadWatch(video,"朋友") { _, request ->
            if (request.toString().contains("起点")) {
                started.countDown()
                resume.await(5,java.util.concurrent.TimeUnit.SECONDS)
                JSONObject().put("local","旧回复")
            } else JSONObject().put("local","新回复")
        }
        try {
            inst.runOnMainSync { session.tick(800,"测试") { outputs.add(it) } }
            assertTrue(started.await(8,java.util.concurrent.TimeUnit.SECONDS))
            inst.runOnMainSync {
                session.interrupt()
                session.tick(15100,"测试") { outputs.add(it); done.countDown() }
                resume.countDown()
            }
            assertTrue(done.await(8,java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(listOf("新回复"), outputs)
        } finally {
            resume.countDown()
            inst.runOnMainSync { session.close() }
        }
    }
}
