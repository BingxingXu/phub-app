package com.mydeepdesign.phub

import okio.Buffer
import okio.Pipe
import okio.buffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import org.junit.Assert.*
import org.junit.Test

class ChatEventsTest {
    private val delta = "event: delta\ndata: {\"text\":\"你好\"}\n\n"

    @Test fun firstDeltaArrivesBeforeTerminalFrame() {
        val pipe = Pipe(4096)
        val first = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<String> {
                pipe.source.buffer().use { source ->
                    ChatEvents.read(source) { if (it == "你好") first.countDown() }
                }
            }
            pipe.sink.buffer().use { sink ->
                sink.writeUtf8(delta).flush()
                assertTrue(first.await(3, TimeUnit.SECONDS))
                assertFalse(result.isDone)
                sink.writeUtf8("event: done\n\n").flush()
                assertEquals("你好", result.get(3, TimeUnit.SECONDS))
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun consumesDeltasUntilDone() {
        val chunks = mutableListOf<String>()
        val stream = ": keepalive\n\n" + delta + delta + "event: done"
        assertEquals("你好你好", ChatEvents.read(Buffer().writeUtf8(stream)) { chunks.add(it) })
        assertEquals(listOf("你好", "你好"), chunks)
    }

    @Test fun truncatedReplyIsNotSuccessful() {
        assertThrows(HostApiProtocolException::class.java) { ChatEvents.read(Buffer().writeUtf8(delta), null) }
    }

    @Test fun excessiveFrameIsRejected() {
        val data = "data: " + "x".repeat(1024 * 1024) + "\n\n"
        val error = assertThrows(HostApiProtocolException::class.java) { ChatEvents.read(Buffer().writeUtf8(data), null) }
        assertEquals("SSE line too large", error.message)
    }

    @Test fun errorAfterDeltaFails() {
        val stream = delta + "event: error\ndata: {\"error\":\"请重试\"}\n\n"
        assertThrows(HostApiStreamException::class.java) { ChatEvents.read(Buffer().writeUtf8(stream), null) }
    }
}
