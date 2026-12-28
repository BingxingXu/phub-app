package __PACKAGE__

import java.net.Proxy
import java.net.UnknownHostException
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.URI
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONObject
import org.json.JSONArray

internal object PublicMedia {
    private val name = Regex("""(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}""")
    private val local = Regex("""\.(localhost|local|internal|invalid|home|lan|test|arpa)$""")

    fun validHost(host: String) = host.length <= 253 && name.matches(host) && !local.containsMatchIn(host)

    // Isolated media transport. Never forward cookies, session tokens, bridge
    // headers or redirects. Filter the actual addresses used by OkHttp.
    val client by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).proxy(Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String) = Dns.SYSTEM.lookup(hostname).filter { ip ->
                    val bytes = ip.address
                    val first = bytes[0].toInt() and 255
                    val second = bytes[1].toInt() and 255
                    !ip.isAnyLocalAddress && !ip.isLoopbackAddress && !ip.isLinkLocalAddress &&
                        !ip.isSiteLocalAddress && !ip.isMulticastAddress &&
                        (if (bytes.size == 16) first in 32..63 else first in 1..223 &&
                            !(first == 100 && second in 64..127) && !(first == 198 && second in 18..19))
                }.ifEmpty { throw UnknownHostException() }
            }).build()
    }
}

// Only trusted platform responses supply grants. Never expose this API or
// accept a scope, an object URL or a decryption key from a miniapp bridge.
internal object ResourceGrant {
    const val HEADER = "X-Phub-Resource"
    private val client by lazy {
        PublicMedia.client.newBuilder().readTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false).build()
    }

    // Historical policy comes only from the installed app. Never use it to
    // recover from malformed, mismatched or expired explicit grants.
    private val legacy by lazy {
        val rules = ResourceGrant::class.java.getResourceAsStream("/legacy-storage.json")
            ?.bufferedReader()?.use { JSONArray(it.readText()) } ?: JSONArray()
        List(rules.length()) { i ->
            val rule = rules.getJSONObject(i)
            rule.getString("operation") to Regex(rule.getString("pattern"))
        }
    }

    private fun checked(raw: String): HttpUrl {
        val uri = URI(raw)
        val url = raw.toHttpUrl()
        require(uri.scheme == "https" && uri.rawAuthority == url.host && uri.rawFragment == null)
        require(PublicMedia.validHost(url.host) && uri.rawPath == url.encodedPath)
        require(url.encodedPath != "/" && !url.encodedPath.startsWith("//"))
        return url
    }

    private fun historical(raw: String, operation: String): HttpUrl {
        val url = checked(raw)
        require(legacy.any { (op, pattern) -> op == operation && pattern.matches(raw) })
        return url
    }

    private fun scoped(ticket: JSONObject, raw: String, method: String, bytes: Long?): HttpUrl {
        require(ticket.getString("method") == method)
        val now = System.currentTimeMillis() / 1000
        require(ticket.getLong("expires") in (now + 1)..(now + 300))
        if (bytes != null) require(bytes > 0 && ticket.getLong("bytes") == bytes)
        val url = checked(raw)
        require(ticket.getString("origin") == "https://${url.host}")
        require(ticket.getString("path") == url.encodedPath)
        return url
    }

    fun authorize(ticket: JSONObject, method: String, bytes: Long? = null): HttpUrl {
        val raw = ticket.getString("url")
        require(method == "GET" || method == "PUT")
        if (listOf("method", "expires", "origin", "path", "bytes").none(ticket::has))
            return historical(raw, method)
        return scoped(ticket, raw, method, bytes)
    }

    fun external(scope: JSONObject?, address: String, digest: String, size: Long): HttpUrl {
        val url = if (scope == null) historical(address, "MEDIA") else scoped(scope, address, "GET", size)
        require(url.query == null && digest.matches(Regex("[a-f0-9]{64}")))
        require(url.pathSegments.last().substringBefore('.') == digest)
        return url
    }

    fun fetch(url: HttpUrl, size: Long? = null): java.io.InputStream {
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity").build()
        val response = client.hostCall(request).execute()
        try {
            val body = checkNotNull(response.body)
            check(response.code == 200 && (size == null || body.contentLength() == size))
            return body.byteStream()
        } catch (error: Exception) {
            response.close()
            throw error
        }
    }

    fun put(request: Request) {
        client.hostCall(request).execute().use { check(it.isSuccessful) }
    }
}
