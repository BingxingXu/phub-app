package __PACKAGE__

import java.io.File
import java.io.IOException
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.json.JSONTokener

/** Version 1 is additive. Old hosts and unknown versions do not satisfy required features. */
internal object HostDirectPolicy {
    val capabilities = mapOf("networkGroups" to 1, "securePersistence" to 1,
        "mediaHeaders" to 1, "backupSources" to 1, "splitTracks" to 1) +
        (if (HostClearKeySession.supported) mapOf("clearKey" to 1, "clearKeyQuality" to 1) else emptyMap())
    val missingReasons = emptyMap<String, String>()

    fun read(root: File, paths: Collection<String>): JSONObject? {
        if ("app.json" !in paths) return null
        val file = File(root, "app.json")
        require(file.canonicalFile == File(root.canonicalFile, "app.json") && file.length() in 1..1048576)
        return JSONObject(file.readText())
    }

    fun features(manifest: JSONObject?, kind: String): List<String> {
        if (manifest?.has("hostCapabilities") != true) return emptyList()
        val block = manifest.getJSONObject("hostCapabilities")
        if (!block.has(kind)) return emptyList()
        val requested = block.getJSONArray(kind)
        require(requested.length() <= 32)
        return List(requested.length()) {
            val value = requested.get(it)
            require(value is String && value.matches(Regex("[a-zA-Z][a-zA-Z0-9]{0,47}")))
            value
        }.distinct()
    }

    /** mediaDomains can only narrow the network permission, never grant a new origin. */
    fun mediaAllowed(manifest: JSONObject?, url: HttpUrl): Boolean {
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.fragment != null || url.host.endsWith(".") || url.topPrivateDomain() == null) return false
        if (manifest?.has("mediaDomains") != true) return true
        val domains = manifest.optJSONArray("mediaDomains") ?: return false
        if (domains.length() !in 1..64) return false
        return (0 until domains.length()).any { i ->
            val pattern = (domains.opt(i) as? String)?.lowercase(Locale.ROOT) ?: return@any false
            val name = pattern.removePrefix("*.")
            if (pattern == name) return@any url.host == name
            val base = "https://$name/".toHttpUrlOrNull() ?: return@any false
            base.host == name && base.topPrivateDomain() != null && url.host.endsWith(".$name") &&
                url.topPrivateDomain() == base.topPrivateDomain()
        }
    }

    fun redirect(from: HttpUrl, location: String?, hops: Int): HttpUrl {
        if (hops >= 4 || location == null || location.length !in 1..4096 ||
            location.any { it <= ' ' || it == '\\' }) throw IOException("invalid_url: 无效媒体跳转")
        val target = from.resolve(location) ?: throw IOException("invalid_url: 无效媒体地址")
        if (!target.isHttps || target.port != 443 || target.fragment != null || target.username.isNotEmpty() ||
            target.password.isNotEmpty()) throw IOException("invalid_url: 禁止媒体跳转")
        return target
    }

    // Credentials in a login exchange must not reach JS, even in base64 or URL parameters.
    private val sensitive = Regex("""(?i)(?:^|[?&#;\s"'])(?:[\w.-]*token|authorization|cookie|set-cookie|password|session[_-]?(?:id|key)|secret|ticket|credential|auth[_-]?key)["']?\s*[:=]""")
    // A profile API can return its public numeric user ID as both a JSON integer
    // and a UserID cookie. Only the typed ID field is public. Opaque cookies,
    // credential names, arbitrary numbers, strings and URL echoes stay protected.
    private val userIdCookie = Regex("""(?i)[a-z0-9_.-]*user_?id""")
    private val numericId = Regex("""[1-9][0-9]{7,15}""")
    private val idField = Regex("""("(?:mid|uid|userId|user_id)"\s*:\s*)([1-9][0-9]{7,15})(?=\s*[,}])""")

    // Keep original names and nesting so selection cannot rename a protected key.
    // Never expose the input, including on parse or validation failure.
    fun projectResponse(text: String, fields: List<String>, cookies: List<Pair<String, String>>,
                        resourceField: String? = null, bind: (HttpUrl) -> String? = { null }): String {
        fun resource(raw: String): JSONObject? {
            if (raw.length !in 1..4096 || raw.any { it <= ' ' || it == '\\' }) return null
            val url = (if (raw.startsWith("//")) "https:$raw" else raw).toHttpUrlOrNull() ?: return null
            if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
                url.fragment != null) return null
            // A signed resource must never forward session values to another origin.
            val decoded = java.net.URLDecoder.decode(raw, "UTF-8")
            require(cookies.none { (_, v) -> v.length >= 8 && (raw.contains(v) || decoded.contains(v)) })
            val ref = bind(url) ?: return null
            return JSONObject().put("origin", "https://${url.host}/").put("ref", ref)
        }
        fun select(source: JSONObject, paths: List<String>, prefix: String): JSONObject {
            val output = JSONObject()
            for ((key, group) in paths.groupBy { it.substringBefore('.') }) {
                if (!source.has(key)) continue
                val value = source.get(key)
                val path = prefix + key
                val nested = group.map { it.substringAfter('.') }
                when {
                    path == resourceField -> if (value is String) output.put(key, resource(value))
                    key in group -> output.put(key, value)
                    value is JSONObject -> output.put(key, select(value, nested, "$path."))
                    value is org.json.JSONArray -> {
                        require(value.length() <= 256)
                        val items = org.json.JSONArray()
                        for (i in 0 until value.length()) items.put(select(value.getJSONObject(i), nested, "$path."))
                        output.put(key, items)
                    }
                    else -> require(value == JSONObject.NULL)
                }
            }
            return output
        }
        return checkedResponse(select(JSONObject(text), fields, "").toString(), false, cookies)
    }

    fun checkedResponse(text: String, statusOnly: Boolean, cookies: List<Pair<String, String>>): String {
        if (statusOnly) return safeBody(text, true, emptyList())
        val (ids, confidential) = cookies.partition { (name, value) ->
            userIdCookie.matches(name) && numericId.matches(value)
        }
        val body = safeBody(text, false, confidential.map { it.second })
        if (ids.isNotEmpty()) {
            val publicIds = ids.map { it.second }.toSet()
            fun checkEchoes(value: String) {
                val rest = idField.replace(value) { match ->
                    if (match.groupValues[2] in publicIds) match.groupValues[1] + "0" else match.value
                }
                require(publicIds.none { rest.contains(it) })
            }
            checkEchoes(text)
            if (publicIds.any { text.contains(it) } || text.contains("\\u")) {
                val parsed = JSONTokener(text).nextValue()
                require(parsed is JSONObject || parsed is org.json.JSONArray)
                checkEchoes(parsed.toString())
            }
        }
        return body
    }

    fun safeBody(text: String, statusOnly: Boolean, secrets: List<String>): String {
        if (statusOnly) {
            val source = JSONObject(text)
            fun number(obj: JSONObject): Long {
                val code = obj.get("code")
                require(code is Int || code is Long)
                return (code as Number).toLong()
            }
            val clean = JSONObject().put("code", number(source))
            val data = source.optJSONObject("data")
            if (data?.has("code") == true) clean.put("data", JSONObject().put("code", number(data)))
            return clean.toString()
        }
        fun checkValue(value: String) {
            require(!sensitive.containsMatchIn(value) && secrets.none { it.length >= 8 && value.contains(it) })
        }
        checkValue(text)
        val trimmed = text.trimStart()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            // Also inspect decoded keys and escaped string values.
            val parsed = JSONTokener(text).nextValue()
            checkValue(parsed.toString())
        }
        return text
    }
}
