package __PACKAGE__

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/** A snapshot for a single request. Only the proxy endpoint is resolved locally. */
internal class HostNetworkProxy(val enabled: Boolean, val address: String?) {
    private val endpoint = address?.let { value ->
        val match = Regex("""(?:(http|socks5)://)?(\[[0-9a-fA-F:]+]|[a-zA-Z0-9._-]+):([0-9]{1,5})""", RegexOption.IGNORE_CASE)
            .matchEntire(value) ?: return@let null
        val url = "http://${match.groupValues[2]}:${match.groupValues[3]}".toHttpUrlOrNull() ?: return@let null
        val type = if (match.groupValues[1].equals("socks5", ignoreCase = true)) Proxy.Type.SOCKS else Proxy.Type.HTTP
        Proxy(type, InetSocketAddress.createUnresolved(url.host, url.port))
    }

    val available get() = endpoint != null

    fun requireProxy(): Proxy = if (!enabled) Proxy.NO_PROXY else endpoint
        ?: throw IOException("未找到代理，请检查「我的 → 应用代理」")

    fun newCall(client: OkHttpClient, request: okhttp3.Request): okhttp3.Call {
        val tagged = request.newBuilder().tag(HostNetworkProxy::class.java, this).build()
        return configure(client.newBuilder(), client.dns).build().newCall(tagged)
    }

    fun configure(builder: OkHttpClient.Builder, directDns: Dns): OkHttpClient.Builder {
        if (!enabled) return builder.proxy(Proxy.NO_PROXY).dns(directDns)
        // CONNECT sends the original hostname to the proxy, retaining TLS verification.
        if (endpoint == null) return builder.addInterceptor {
            throw IOException("未找到代理，请检查「我的 → 应用代理」")
        }
        return builder.proxy(endpoint).dns(Dns.SYSTEM)
    }
}
