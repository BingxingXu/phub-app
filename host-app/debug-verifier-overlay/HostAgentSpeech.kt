package __PACKAGE__

import android.content.Context
import org.json.JSONArray
import java.util.ArrayDeque

internal fun publicAgentLines(events: JSONArray): List<String> =
    (0 until events.length()).mapNotNull { index ->
        val line = events.optJSONObject(index)?.opt("line") as? String
        line?.takeIf { it.isNotBlank() && HostChatLimits.characterCount(it) <= 200 }
    }

/** Main-thread queue, independent of turn scheduling. A skip only cancels the current line. */
internal class AgentSpeech(context: Context, choice: VoiceChoice) {
    private val player = HostOfflinePlayer(context.applicationContext, choice)
    private val pending = ArrayDeque<String>()
    var busy = false
        private set
    var speed = 1f
    var onError: () -> Unit = {}
    var onStarted: () -> Unit = {}

    fun read(events: JSONArray) {
        pending.addAll(publicAgentLines(events))
        next()
    }

    private fun next() {
        if (busy) return
        val line = pending.pollFirst() ?: return
        busy = true
        player.speed = speed
        player.enqueue(line, onStarted) { ok ->
            busy = false
            if (ok) next() else {
                pending.clear()
                onError()
            }
        }
    }

    fun skip() {
        player.stop()
        busy = false
        next()
    }

    fun stop() {
        pending.clear()
        skip()
    }

    fun close() {
        stop()
        player.shutdown()
    }
}
