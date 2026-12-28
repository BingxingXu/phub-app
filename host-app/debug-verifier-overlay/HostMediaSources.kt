package __PACKAGE__

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** URLs, native session handles and request headers are never diagnostic strings. */
internal data class HostMediaSource(
    val src: String, val headers: Map<String, String>, val sessionId: String?
) {
    override fun toString() = "HostMediaSource(redacted)"
}

/** A player owns its source list and cursor. Backups don't inherit any primary credentials. */
internal class HostMediaSources private constructor(
    private val entries: List<HostMediaSource>,
    val audio: HostMediaSource? = null,
) {
    var index = 0
        private set
    val current get() = entries[index]

    // Only a standalone public file may leave the player. Never borrow a session or a split leg.
    val downloadable: HostMediaSource? get() = current.takeIf {
        val url = https(it.src)
        audio == null && it.sessionId == null && !ServiceOrigin.scoped(url) && url.encodedPath.endsWith(".mp4", true)
    }

    fun checkAll(check: (HostMediaSource) -> Unit) {
        entries.forEach(check)
        audio?.let(check)
    }

    /** Bounded, monotonic failover. Re-authorize before changing the active source. */
    fun advance(check: (HostMediaSource) -> Unit): Boolean {
        val next = entries.getOrNull(index + 1) ?: return false
        check(current)
        check(next)
        index++
        return true
    }

    companion object {
        private val sessionPattern = Regex("ng:[A-Za-z0-9_-]{1,125}")

        private fun https(value: String) = requireNotNull(value.toHttpUrlOrNull()).also {
            require(value.length in 1..4096 && value.startsWith("https://", ignoreCase = true))
            require(value.none { ch -> ch.code <= 32 || ch.code == 127 || ch == '\\' })
            require(it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
                it.fragment == null && !it.host.endsWith('.'))
            // Refuse even empty userinfo, which HttpUrl otherwise normalizes away.
            val authority = value.substring(8).substringBefore('/').substringBefore('?')
            require(authority.isNotBlank() && '@' !in authority)
        }

        internal fun parseHeaders(json: JSONObject): Map<String, String> = buildMap {
            for (name in json.keys()) {
                require(name == "Referer" || name == "User-Agent")
                val value = json.get(name)
                require(value is String && value.isNotBlank() && value.length <= 1024 &&
                    value.all { it.code in 32..126 })
                if (name == "Referer") require(https(value).query == null)
                put(name, value)
            }
        }

        private fun source(item: JSONObject, seen: MutableSet<String>): HostMediaSource {
            require(item.keys().asSequence().all { it == "src" || it == "headers" || it == "sessionId" })
            val src = item.get("src")
            require(src is String)
            val url = https(src)
            val path = url.pathSegments.last().lowercase()
            require(!path.endsWith(".m3u8") && !path.endsWith(".mpd") && seen.add(url.toString()))
            val headers = if (item.has("headers")) parseHeaders(item.getJSONObject("headers")) else emptyMap()
            val sessionId = if (item.has("sessionId")) {
                val id = item.get("sessionId")
                require(id is String && sessionPattern.matches(id))
                id
            } else null
            return HostMediaSource(src, headers, sessionId)
        }

        private fun value(raw: String): Any {
            require(raw.length in 1..32768)
            val tokener = JSONTokener(raw)
            val value = tokener.nextValue()
            require(tokener.nextClean() == 0.toChar())
            return value
        }

        fun playbackIdentity(value: String?): String? = value?.takeIf {
            it.length in 1..128 && it.isNotBlank() && it.none(Char::isISOControl)
        }

        fun forPlayer(raw: String?, tracks: String?, primarySrc: String): HostMediaSources {
            require((raw != null) xor (tracks != null))
            return if (raw != null) parse(raw, primarySrc) else parseTracks(requireNotNull(tracks), primarySrc)
        }

        fun parse(raw: String, primarySrc: String): HostMediaSources {
            val array = value(raw)
            require(array is JSONArray && array.length() in 1..4)
            val seen = mutableSetOf<String>()
            val entries = List(array.length()) { source(array.getJSONObject(it), seen) }
            require(entries.first().src == primarySrc)
            return HostMediaSources(entries)
        }

        /** One progressive video/audio pair. Never try an audio leg as a fallback video. */
        fun parseTracks(raw: String, primarySrc: String): HostMediaSources {
            val obj = value(raw)
            require(obj is JSONObject && obj.length() == 2)
            val seen = mutableSetOf<String>()
            val video = source(obj.getJSONObject("videoSrc"), seen)
            require(video.src == primarySrc)
            val audio = source(obj.getJSONObject("audioSrc"), seen)
            return HostMediaSources(listOf(video), audio)
        }
    }
}
