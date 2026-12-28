package com.mydeepdesign.phub

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

/**
 * One Rig agent per turn. The native provider keeps the role prompt, approved
 * experiences, credentials, model choice and prior messages on the host.
 * Only the current prompt and the generated text cross the Rust ABI.
 */
internal class RigChatProvider(
    private val provider: ChatModelProvider,
    private val current: () -> Boolean,
) : ChatModelProvider {
    private sealed interface Packet {
        data class Text(val chunk: String) : Packet
        data class End(val result: Result<String>) : Packet
    }

    override fun generate(request: ChatRequest): String {
        val call = checkNotNull(request.call)
        val original = request.messages.last()
        require(original.role == "user")
        val packets = ArrayBlockingQueue<Packet>(16)
        val closed = AtomicBoolean(false)
        fun checkActive() {
            if (closed.get() || call.isCancelled || !current()) throw HostChatCancelledException()
        }
        fun enqueue(packet: Packet) {
            while (!closed.get() && !call.isCancelled) {
                if (packets.offer(packet, 100, TimeUnit.MILLISECONDS)) return
            }
        }

        // The platform providers push deltas; Rig pulls SSE frames. Keep the
        // producer separate so cancellation can interrupt a stalled HTTP read.
        var started = false
        var finalText: String? = null
        var finished = false
        fun start(body: JSONObject) {
            check(!started)
            val messages = body.getJSONArray("messages")
            val message = messages.getJSONObject(0)
            check(messages.length() == 1 && message.getString("role") == "user")
            val prompt = message.getString("content")
            check(prompt == original.content)
            started = true
            thread(name = "PHub-Rig-provider", isDaemon = true) {
                var streamed = false
                val result = runCatching {
                    checkActive()
                    val last = HostChatMessagePayload("user", prompt)
                    val text = provider.generate(request.copy(
                        messages = request.messages.dropLast(1) + last,
                        delta = { chunk ->
                            if (chunk.isNotEmpty()) {
                                streamed = true
                                enqueue(Packet.Text(chunk))
                            }
                        },
                    )).trim()
                    check(text.isNotEmpty())
                    // A server may answer an SSE request with a single JSON reply.
                    if (!streamed) enqueue(Packet.Text(text))
                    text
                }
                enqueue(Packet.End(result))
            }
        }

        fun next(): JSONObject {
            if (finished) return JSONObject()
            while (true) {
                checkActive()
                val packet = packets.poll(100, TimeUnit.MILLISECONDS) ?: continue
                return when (packet) {
                    is Packet.Text -> frame(packet.chunk)
                    is Packet.End -> {
                        finalText = packet.result.getOrThrow()
                        finished = true
                        frame(null)
                    }
                }
            }
        }

        try {
            checkActive()
            val result = RigTurn { event ->
                checkActive()
                when (event.getString("op")) {
                    "model" -> { start(event.getJSONObject("body")); JSONObject() }
                    "next" -> next()
                    "delta" -> {
                        request.delta?.invoke(event.getString("text"))
                        JSONObject().put("continue", true)
                    }
                    "cancel" -> { call.cancel(); JSONObject() }
                    else -> error("Unexpected Rig callback")
                }
            }.invoke(JSONObject().put("mode", "stream").put("prompt", original.content))
            checkActive()
            val reply = result.getString("text").trim()
            check(finished && reply == finalText)
            return reply
        } finally {
            closed.set(true)
            if (started && !finished) call.cancel()
        }
    }

    private fun frame(chunk: String?): JSONObject {
        val delta = JSONObject()
        if (chunk != null) delta.put("content", chunk)
        val choice = JSONObject().put("index", 0).put("delta", delta)
            .put("finish_reason", if (chunk == null) "stop" else JSONObject.NULL)
        val data = JSONObject().put("id", "phub").put("object", "chat.completion.chunk")
            .put("created", 0).put("model", "phub").put("choices", JSONArray().put(choice))
        val end = if (chunk == null) "data: [DONE]\n\n" else ""
        return JSONObject().put("sse", "data: $data\n\n$end")
    }
}
