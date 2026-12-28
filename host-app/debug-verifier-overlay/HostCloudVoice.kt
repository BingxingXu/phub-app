package __PACKAGE__

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener

/** Only explicit network voices are eligible. Never send text while probing capabilities. */
internal class HostCloudVoice(context: Context, private val ready: (Boolean) -> Unit = {}) {
    private val main = Handler(Looper.getMainLooper())
    private class Request(val text: String, val speed: Float, val started: () -> Unit, val done: (Boolean) -> Unit)
    private val queue = linkedMapOf<String, Request>()
    private var sequence = 0L
    private var available: Boolean? = null
    private var closed = false
    private val engine = TextToSpeech(context.applicationContext) { status ->
        main.post { initialize(status) }
    }

    private fun initialize(status: Int) {
        if (closed) return
        val ok = runCatching {
            check(status == TextToSpeech.SUCCESS)
            val language = HostLanguage.locale().language
            val voice = engine.voices.filter { it.isNetworkConnectionRequired && it.locale.language == language }
                .maxByOrNull { it.quality } ?: return@runCatching false
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String) { main.post { queue[id]?.started?.invoke() } }
                override fun onDone(id: String) = finish(id, true)
                override fun onError(id: String) = finish(id, false)
                override fun onStop(id: String, interrupted: Boolean) = finish(id, false)
            })
            engine.setVoice(voice) == TextToSpeech.SUCCESS
        }.getOrDefault(false)
        available = ok
        ready(ok)
        queue.toMap().forEach { (id, request) -> submit(id, request) }
    }

    private fun finish(id: String, ok: Boolean) {
        main.post { queue.remove(id)?.done?.invoke(ok) }
    }

    private fun submit(id: String, request: Request) {
        if (available == null) return
        if (available != true || !runCatching {
            engine.setSpeechRate(request.speed)
            engine.speak(request.text, TextToSpeech.QUEUE_ADD, null, id) == TextToSpeech.SUCCESS
        }.getOrDefault(false)) finish(id, false)
    }

    fun enqueue(text: String, speed: Float, started: () -> Unit, done: (Boolean) -> Unit) {
        val id = (++sequence).toString()
        val request = Request(text, speed, started, done)
        queue[id] = request
        submit(id, request)
    }

    fun stop() {
        queue.clear()
        if (available == true) engine.stop()
    }

    fun shutdown() {
        closed = true
        stop()
        engine.shutdown()
    }
}
