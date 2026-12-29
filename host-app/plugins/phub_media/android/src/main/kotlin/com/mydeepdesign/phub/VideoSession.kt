package com.mydeepdesign.phub

import java.util.UUID

/** Main-thread session shared by the download player and native miniapp control route. */
internal class VideoSession {
    val handle = UUID.randomUUID().toString()
    var generation = 0L
        private set
    var sequence = 0L
        private set
    var closed = false
        private set
    private val events = ArrayDeque<Map<String,Any?>>()

    fun validate(session: Map<*,*>, reading: Boolean) {
        val expected = session["generation"]
        require(session["id"] == handle && (expected is Int || expected is Long))
        val n = (expected as Number).toLong()
        require(if (reading) n in 0..generation else !closed && n == generation)
    }

    fun invalidate() { generation++ }

    fun emit(type: String, position: Long, duration: Long, playing: Boolean,
             role: String? = null, error: String? = null) {
        if (closed) return
        if (type == "progress" && events.lastOrNull()?.get("type") == type) events.removeLast()
        if (events.size == 32) events.removeFirst()
        closed = type == "closed"
        events.addLast(mapOf("type" to type, "seq" to ++sequence, "generation" to generation,
            "positionMs" to position.coerceAtLeast(0), "durationMs" to duration.coerceAtLeast(0),
            "playing" to (!closed && playing), "roleId" to role, "error" to error))
    }

    fun snapshot(after: Long = sequence): Map<String,Any?> = mapOf(
        "session" to mapOf("id" to handle, "generation" to generation),
        "player" to events.last(), "events" to events.filter { (it.getValue("seq") as Long) > after })

    companion object {
        fun authorizedId(args: Map<*,*>): String {
            require(args.keys.all { it in setOf("scope", "page", "action", "authorizedSourceId") })
            val id = requireNotNull(args["authorizedSourceId"] as? String)
            require(id.length == 36 && UUID.fromString(id).toString() == id)
            return id
        }
    }
}

internal class VideoCommand private constructor(val op: String, val position: Long = 0, val value: Float = 0f) {
    companion object {
        fun read(args: Map<*,*>): VideoCommand {
            val op = requireNotNull(args["op"] as? String)
            return when (op) {
                "play", "pause" -> VideoCommand(op)
                "seek" -> {
                    val pos = args["positionMs"]
                    require(pos is Int || pos is Long)
                    VideoCommand(op, (pos as Number).toLong().also { require(it >= 0) })
                }
                "speed", "volume" -> {
                    val number = requireNotNull(args["value"] as? Number).toDouble()
                    require(if (op == "speed") number in 0.25..4.0 else number in 0.0..1.0)
                    VideoCommand(op, value = number.toFloat())
                }
                else -> throw IllegalArgumentException()
            }
        }
    }
}
