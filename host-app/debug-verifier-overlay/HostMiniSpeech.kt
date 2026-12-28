package __PACKAGE__

import android.content.Context
import java.util.ArrayDeque

/** Owned by one foreground page. All calls and completions run on the main thread. */
internal class HostMiniSpeech(private val context: Context, private val onStart: () -> Unit = {}) {
    private class Request(val id: String, val text: String, val choice: VoiceChoice, val done: (String) -> Unit)
    private val queue = ArrayDeque<Request>()
    private var active: Request? = null
    private var player: HostOfflinePlayer? = null
    val busy get() = active != null
    fun position(id: String): Int =
        if (active?.id == id) player?.positionPermille() ?: -1 else -1

    fun speak(id: String, text: String, interrupt: Boolean, fast: Boolean, done: (String) -> Unit) {
        if (id.length !in 1..64 || text.isBlank() || text.length > 200) return done("invalid_argument")
        if (!interrupt && queue.size >= 8) return done("busy")
        val choice = if (fast) VoiceChoice(VoiceStyle.LTVOX) else VoiceChoice.saved(context)
        if (choice.mode == VoiceStyle.CLOUD) return done("offline_required")
        if (interrupt) stop("interrupted")
        queue.add(Request(id, text, choice, done))
        advance()
    }

    private fun advance() {
        if (active != null) return
        val item = queue.poll() ?: return
        active = item
        onStart()
        if (player?.choice != item.choice) {
            player?.shutdown()
            player = HostOfflinePlayer(context.applicationContext, item.choice)
        }
        val output = checkNotNull(player)
        output.stop() // Invalidate the previous playback position before exposing this request.
        output.enqueue(item.text, {}) { ok ->
            if (active !== item) return@enqueue
            active = null
            item.done(if (ok) "finished" else "synthesis_failed")
            advance()
        }
    }

    fun stop(status: String = "stopped") {
        player?.stop()
        val cancelled = listOfNotNull(active) + queue
        active = null
        queue.clear()
        cancelled.forEach { it.done(status) }
    }

    fun close() {
        stop()
        player?.shutdown()
        player = null
    }
}
