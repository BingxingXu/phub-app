package __PACKAGE__

import android.os.SystemClock
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One-use routes live only in the issuing WebView page. No URL, headers or free-form body from the game. */
internal class HostGameAuthExchange(private val now: () -> Long = SystemClock::elapsedRealtime) {
    private class Route(val url: HttpUrl, val expiry: Long)
    private val routes = linkedMapOf<String, Route>()

    fun clear() = routes.clear()

    fun remember(code: JSONObject, endpoint: String?) {
        if (endpoint.isNullOrEmpty() || endpoint.length > 2048) return
        val uri = runCatching { java.net.URI(endpoint) }.getOrNull() ?: return
        if (uri.port != -1 || uri.rawQuery != null || uri.rawFragment != null ||
            uri.path.orEmpty().split('/').any { it == "." || it == ".." || '*' in it || '\\' in it }) return
        val url = runCatching { ServiceOrigin.parse(endpoint) }.getOrNull() ?: return
        if (!url.isHttps || url.port != 443 || !url.host.matches(domain) ||
            localSuffixes.any { url.host.endsWith(it) }) return
        val value = code.getString("authCode")
        val ttl = code.getInt("expiresIn")
        if (ttl !in 1..300 || value.length !in 1..256) return
        if (routes.size >= 16) routes.remove(routes.keys.first())
        routes[value] = Route(url, now() + ttl * 1000L)
    }

    fun consume(code: String): Request {
        val route = routes.remove(code)?.takeIf { it.expiry > now() } ?: throw AppAuthFailure("invalid_code")
        val bytes = JSONObject().put("authCode", code).toString().toByteArray()
        val body = object : RequestBody() {
            override fun contentType() = json
            override fun contentLength() = bytes.size.toLong()
            override fun isOneShot() = true
            override fun writeTo(sink: okio.BufferedSink) { sink.write(bytes) }
        }
        return Request.Builder().url(route.url).post(body).header("Accept", "application/json")
            .header("Cache-Control", "no-store").build()
    }

    suspend fun send(code: String): JSONObject = suspendCancellableCoroutine { pending ->
        val request = consume(code)
        // Separate transport with direct, verified TLS. Never attach the Workbench token or a proxy session.
        val call = http.newBuilder().dns(publicDns(request.url.host)).build().newCall(request)
        pending.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = pending.resumeWithException(AppAuthFailure("offline"))
            override fun onResponse(call: Call, response: Response) {
                val raw = try {
                    response.use {
                        val body = requireNotNull(it.body)
                        val media = body.contentType()
                        require(it.isSuccessful && media?.type == "application" && media.subtype == "json")
                        val source = body.source()
                        require(!source.request(65_537))
                        source.readUtf8()
                    }
                } catch (_: Exception) {
                    return pending.resumeWithException(AppAuthFailure("exchange_failed"))
                }
                // Keep untrusted, potentially deeply nested JSON out of the native parser.
                pending.resume(JSONObject().put("json", raw))
            }
        })
    }

    companion object {
        private val localSuffixes = listOf(".localhost", ".local", ".localdomain", ".lan", ".internal", ".home.arpa")
        private val domain = Regex("""(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?""")
        private val json = "application/json; charset=utf-8".toMediaType()
        private val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(8, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).build()

        fun publicDns(host: String, resolver: Dns = Dns.SYSTEM) = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (hostname != host) throw UnknownHostException()
                val addresses = resolver.lookup(hostname)
                if (addresses.isEmpty() || !addresses.all(::isGlobalAddress)) throw UnknownHostException()
                return addresses
            }
        }
    }
}
