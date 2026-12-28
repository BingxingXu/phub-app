package __PACKAGE__

import java.util.Locale
import kotlin.math.ceil

/** Uses monotonic milliseconds supplied by the activity; no UI or wall clock dependency. */
internal class HostLoadingState(private val startedAt: Long) {
    var message = "正在检查本机资源…"
        private set
    var loaded = 0L
        private set
    var total = 0L
        private set
    private val samples = ArrayDeque<Pair<Long, Long>>()

    fun update(message: String, loaded: Long, total: Long, now: Long) {
        this.message = message
        if (total != this.total || loaded < this.loaded) samples.clear()
        this.loaded = loaded
        this.total = total
        sample(now)
    }

    private fun sample(now: Long) {
        samples.addLast(now to loaded)
        while (samples.size > 2 && samples.elementAt(1).first <= now - 3000L) samples.removeFirst()
    }

    fun details(now: Long): String {
        sample(now)
        val elapsed = ((now - startedAt) / 1000L).coerceAtLeast(0)
        if (total <= 0L) return "已用时 ${elapsed} 秒"
        val first = samples.first()
        val seconds = (now - first.first) / 1000.0
        val speed = if (seconds > 0) (loaded - first.second) / seconds else 0.0
        val progress = "${(loaded * 100 / total).coerceIn(0, 100)}% · ${bytes(loaded.toDouble())} / ${bytes(total.toDouble())}"
        val remaining = if (loaded < total && speed > 0) " · 预计剩余 ${ceil((total - loaded) / speed).toLong()} 秒" else ""
        val rate = if (loaded < total) " · ${bytes(speed)}/s" else ""
        return "$progress\n已用时 ${elapsed} 秒$rate$remaining"
    }

    private fun bytes(value: Double): String = when {
        value >= 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MiB", value / (1024 * 1024))
        value >= 1024 -> String.format(Locale.ROOT, "%.1f KiB", value / 1024)
        else -> "${value.toLong()} B"
    }
}
