package __PACKAGE__

import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal object HostVersionPresentation {
    fun version(name: String?, buildId: String, builtAt: String?): String {
        if (!name.isNullOrBlank()) return "v$name"
        val shortId = buildId.substringBefore('-')
        val date = timestamp(builtAt) ?: return "构建 $shortId"
        val day = SimpleDateFormat("yyyy.MM.dd", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(date)
        return "v$day-$shortId"
    }

    fun time(raw: String?, zone: TimeZone = TimeZone.getDefault()): String {
        val date = timestamp(raw) ?: return "暂无记录"
        return SimpleDateFormat("yyyy年M月d日 HH:mm", Locale.getDefault()).apply { timeZone = zone }.format(date)
    }

    private fun timestamp(raw: String?): Date? {
        if (raw.isNullOrBlank()) return null
        // PostgREST may include microseconds; display is deliberately rounded to minutes.
        val normalized = raw.replace(Regex("\\.\\d+(?=Z|[+-]\\d{2}:\\d{2}$)"), "")
        val parser = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT).apply { isLenient = false }
        val position = ParsePosition(0)
        val date = parser.parse(normalized, position)
        return date?.takeIf { position.index == normalized.length }
    }
}
