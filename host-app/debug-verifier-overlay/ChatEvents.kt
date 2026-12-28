package __PACKAGE__

import okio.BufferedSource
import org.json.JSONObject

internal object ChatEvents {
    private const val MAX_EVENT_BYTES = 1024L * 1024
    const val MAX_REPLY_CHARS = 200_000
    const val MAX_STREAM_ERROR = 200
    const val STREAM_ERROR_FALLBACK = "角色暂时没有回应，请重试。"

    /**
     * UTF-8 SSE reader for the negotiated contract: `delta` appends text, `done` is the only
     * success terminal, and `error` carries a safe user message. EOF without `done`, or a
     * `done` with no text, is a protocol failure so a truncated stream never looks persisted.
     */
    fun read(source: BufferedSource, onDelta: ((String) -> Unit)?): String {
        val reply = StringBuilder()
        var event = ""
        val data = StringBuilder()
        var completed = false

        fun dispatch() {
            val name = event.ifBlank { "message" }
            val payload = data.toString()
            when (name) {
                "delta" -> {
                    val chunk = try {
                        JSONObject(payload).optString("text")
                    } catch (_: Exception) {
                        throw HostApiProtocolException("invalid delta")
                    }
                    if (chunk.isNotEmpty()) {
                        reply.append(chunk)
                        if (reply.length > MAX_REPLY_CHARS) {
                            throw HostApiProtocolException("reply too large")
                        }
                        onDelta?.invoke(chunk)
                    }
                }

                "done" -> completed = true

                "error" -> {
                    val message = try {
                        JSONObject(payload).optString("error").trim()
                    } catch (_: Exception) {
                        ""
                    }
                    throw HostApiStreamException(
                        message.take(MAX_STREAM_ERROR).ifBlank { STREAM_ERROR_FALLBACK },
                    )
                }

                else -> Unit
            }
        }

        while (!completed) {
            if (source.exhausted()) break
            val line = try {
                source.readUtf8LineStrict(MAX_EVENT_BYTES)
            } catch (_: java.io.EOFException) {
                // Some servers omit the final newline after "done".
                if (source.buffer.size > MAX_EVENT_BYTES) throw HostApiProtocolException("SSE line too large")
                source.buffer.readUtf8()
            }
            if (line.isEmpty()) {
                dispatch()
                event = ""
                data.setLength(0)
                continue
            }
            if (line.startsWith(":")) continue
            val colon = line.indexOf(':')
            val field = if (colon < 0) line else line.substring(0, colon)
            var value = if (colon < 0) "" else line.substring(colon + 1)
            if (value.startsWith(" ")) value = value.substring(1)
            when (field) {
                "event" -> event = value
                "data" -> {
                    if (data.isNotEmpty()) data.append('\n')
                    if (data.length + value.length > MAX_EVENT_BYTES) throw HostApiProtocolException("SSE event too large")
                    data.append(value)
                }
            }
        }
        if (!completed && (event.isNotEmpty() || data.isNotEmpty())) dispatch()
        if (!completed) throw HostApiProtocolException("stream ended before done")
        if (reply.isBlank()) throw HostApiProtocolException("missing reply")
        return reply.toString()
    }
}
