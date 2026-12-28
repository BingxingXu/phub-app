package __PACKAGE__

import android.content.SharedPreferences
import okhttp3.Cookie
import okhttp3.HttpUrl
import org.json.JSONArray

/** One app/account preference file. Never share cookies across origins, even on the same host. */
internal class NetworkSessions(private val prefs: SharedPreferences) {
    private fun key(url: HttpUrl) = "cookies:" + ServiceOrigin.key(url)

    private fun read(url: HttpUrl): List<Cookie> {
        val rows = runCatching { JSONArray(prefs.getString(key(url), "[]")) }.getOrNull() ?: return emptyList()
        return (0 until rows.length()).mapNotNull { Cookie.parse(url, rows.optString(it)) }
            .filter { it.expiresAt > System.currentTimeMillis() }
    }

    fun header(url: HttpUrl): String? = read(url).filter { it.matches(url) }
        .sortedByDescending { it.path.length }.joinToString("; ") { "${it.name}=${it.value}" }.ifEmpty { null }

    fun save(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        synchronized(prefs) {
            val entries = read(url).toMutableList()
            for (cookie in cookies) {
                if (cookie.toString().length > 4096 || (cookie.secure && !url.isHttps)) continue
                entries.removeAll { it.name == cookie.name && it.path == cookie.path && it.domain == cookie.domain }
                if (cookie.expiresAt > System.currentTimeMillis()) entries.add(cookie)
            }
            val rows = JSONArray(entries.takeLast(32).map { it.toString() })
            prefs.edit().putString(key(url), rows.toString()).apply()
        }
    }

    fun clear(url: HttpUrl) = synchronized(prefs) { prefs.edit().remove(key(url)).apply() }
}
