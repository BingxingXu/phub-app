package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class LocalReplyTest {
    private fun request(q: String) = ChatRequest("你是游戏陪玩。", "",
        listOf(HostChatMessagePayload("user", q)), emptyList(), null, null)

    @Test fun routesByTask() {
        assertEquals(LocalReplyPolicy.CHAT, LocalReplyPolicy.forRequest(request("你好呀")))
        assertEquals(LocalReplyPolicy.GENERAL, LocalReplyPolicy.forRequest(request("请详细介绍这款游戏")))
        assertEquals(LocalReplyPolicy.PRECISE, LocalReplyPolicy.forRequest(request("选项：是/否")))
        assertEquals(LocalReplyPolicy.GAME, LocalReplyPolicy.forRequest(request("玩家只剩一点生命，走哪边？")))
        assertEquals(LocalReplyPolicy.PRECISE, LocalReplyPolicy.forRequest(request("什么颜色？").copy(image = { error("unused") })))
    }

    @Test fun repeatedHistoryOnlyChangesAssistantPromptCopy() {
        val line = "先给我看看这局到底是个什么坑，别急着走。"
        val bad = "刚开始玩呢。\n\n" + (line + "\n").repeat(3)
        assertEquals("刚开始玩呢。", compactReply(bad))
        assertEquals(line, compactReply(line))
        val r = request("继续")
        val reply = HostChatMessagePayload("assistant", bad)
        val prompt = LocalEngine.format(r.copy(messages = listOf(HostChatMessagePayload("user", bad), reply) + r.messages))
        assertEquals(3, prompt.split(line).size - 1)
        assertEquals(bad, reply.content)
    }

    @Test fun duplicateNeverReachesTts() {
        val line = "这次先躲开右边的陷阱。"
        val spoken = StringBuilder()
        val sink = LocalSink(request("继续").copy(delta = { spoken.append(it) }))
        for (b in (line + line).toByteArray()) if (!sink.accept(byteArrayOf(b))) break
        sink.finish()
        assertEquals(line, spoken.toString())
        assertEquals(line, sink.result.toString())
    }

    @Test fun similarSentencesSurviveAndFlush() {
        val text = "这次先躲开右边的陷阱。这次先躲开左边的陷阱。这次"
        val stream = LocalReplyStream(null)
        for (c in text) assertTrue(stream.append(c.toString()))
        stream.finish()
        assertEquals(text, stream.result.toString())
    }

    @Test fun stopsUnpunctuatedLoops() {
        val stream = LocalReplyStream(null)
        assertFalse(stream.append("一直往左".repeat(10)))
    }
}
