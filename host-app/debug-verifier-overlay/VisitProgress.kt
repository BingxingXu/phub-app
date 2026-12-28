package __PACKAGE__

import android.os.SystemClock
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors

/** Only public, numeric game counters may leave the page. Never store an observation,
 * an action, a custom label or the contents of an agent snapshot. */
internal object VisitProgress {
    private val counters = mapOf(
        "level" to listOf("level", "关卡", "关", "第几关", "stage"),
        "wave" to listOf("wave", "波次"),
        "day" to listOf("day", "第几天"),
        "turn" to listOf("turn", "回合"),
        "score" to listOf("score", "得分", "分数"),
    )

    private fun number(value: Any?, min: Int = 1): Int? {
        val n = (value as? Number)?.toDouble() ?: return null
        return n.toInt().takeIf { it >= min && it.toDouble() == n }
    }

    fun context(data: Map<String, Any>): Map<String, Int> = buildMap {
        for ((field, names) in counters) {
            names.firstNotNullOfOrNull { number(data[it], if (field == "score") 0 else 1) }
                ?.let { put(field, it) }
        }
    }

    fun game(state: JSONObject): Map<String, Int> = buildMap {
        val phase = state.optString("phase")
        if (phase != "playing" && phase != "play" && phase != "end") return@buildMap
        number(state.opt("score"), 0)?.let { put("score", it) }
        number(state.opt("turn"))?.let { put("turn", it) }
        if (phase == "end") put("ended", 1)
    }

    // Explicit progress replaces legacy inference for this launch. An empty
    // result clears the row's detail. Null denotes malformed input.
    fun explicit(data: JSONObject): Map<String, Int>? {
        if (data.length() == 1) {
            if (data.opt("clear") == true) return emptyMap()
            val percent = number(data.opt("percent"), 0) ?: return null
            return if (percent <= 100) mapOf("percent" to percent) else null
        }
        if (data.length() != 2) return null
        val current = number(data.opt("current"), 0) ?: return null
        val total = number(data.opt("total")) ?: return null
        return if (current <= total) mapOf("current" to current, "total" to total) else null
    }

    fun decode(raw: String?): Map<String, Int> {
        if (raw == null || raw.length > 256) return emptyMap()
        val data = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        if (data.has("percent") || data.has("current") || data.has("total"))
            return explicit(data).orEmpty()
        return buildMap {
            for (field in counters.keys) {
                number(data.opt(field), if (field == "score") 0 else 1)?.let { put(field, it) }
            }
            if (number(data.opt("ended")) == 1) put("ended", 1)
        }
    }
}

/** Progress-only SDK wire format for pages without an agent bridge. */
internal class RecentProgressPort(private val current: () -> GameVisit?) {
    fun receive(frame: String): String {
        val visit = current() ?: return """{"ok":false,"error":{"code":"closed"}}"""
        val progress = decode(frame) ?: return """{"ok":false,"error":{"code":"invalid_argument"}}"""
        visit.report(progress)
        return """{"ok":true}"""
    }

    private fun decode(frame: String): Map<String, Int>? {
        if (frame == "c") return emptyMap()
        if (frame.length !in 2..22) return null
        fun decimal(text: String) = text.toIntOrNull()?.takeIf { it >= 0 && it.toString() == text }
        val data = JSONObject()
        when (frame[0]) {
            'p' -> data.put("percent", decimal(frame.substring(1)) ?: return null)
            'r' -> {
                val divider = frame.indexOf('/')
                if (divider < 2) return null
                data.put("current", decimal(frame.substring(1, divider)) ?: return null)
                data.put("total", decimal(frame.substring(divider + 1)) ?: return null)
            }
            else -> return null
        }
        return VisitProgress.explicit(data)
    }
}

/** One recorder per page. A game may report before the first screen is ready.
 * Serialize writes off the UI thread, coalescing frequent score updates. */
internal class GameVisit {
    private val token = UUID.randomUUID().toString()
    private var store: HostAgentStore? = null
    private var counters = emptyMap<String, Int>()
    private var state = emptyMap<String, Int>()
    private var explicit: Map<String, Int>? = null
    private var saved = emptyMap<String, Int>()
    private var lastWrite = 0L
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val pending = Runnable { flush() }
    private var scheduled = false

    fun start(db: HostAgentStore) {
        store = db
        val initial = progress()
        if (initial.isNotEmpty()) lastWrite = SystemClock.elapsedRealtime()
        saved = initial
        write { db.visit(token, initial) }
    }

    fun progress(): Map<String, Int> = explicit ?: (counters + state)

    fun report(data: Map<String, Int>) {
        explicit = data
        update()
    }

    fun context(data: Map<String, Any>) {
        if (explicit != null) return
        counters = VisitProgress.context(data)
        update()
    }

    fun game(data: JSONObject) {
        if (explicit != null || data.opt("phase") == "menu") return
        state = VisitProgress.game(data)
        update()
    }

    private fun update() {
        if (store == null) return
        if (explicit != null) {
            val delay = 1500L - (SystemClock.elapsedRealtime() - lastWrite)
            if (lastWrite == 0L || delay <= 0) flush()
            else if (!scheduled && saved != explicit) scheduled = main.postDelayed(pending, delay)
        } else if (saved.isEmpty() || SystemClock.elapsedRealtime() - lastWrite >= 1500 ||
            state["ended"] != saved["ended"]) flush()
    }

    fun flush() {
        if (scheduled) {
            main.removeCallbacks(pending)
            scheduled = false
        }
        val db = store ?: return
        val next = progress()
        if (next == saved) return
        lastWrite = SystemClock.elapsedRealtime()
        saved = next
        write { db.updateVisit(token, next) }
    }

    companion object {
        private val io = Executors.newSingleThreadExecutor()
        private fun write(block: () -> Unit) = io.execute {
            runCatching(block).onFailure { android.util.Log.w("HostApps", "Could not record app progress") }
        }
    }
}
