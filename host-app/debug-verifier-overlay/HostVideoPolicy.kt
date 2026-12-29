// Copyright (c) 2026 TikTok Pte. Ltd.
// Licensed under the Apache License, Version 2.0.
package __PACKAGE__

import java.io.ByteArrayOutputStream

import org.json.JSONObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.Locale

/** Player registrations live only as long as the release's native capability session. */
internal interface HostMediaPlayback {
    fun onHostForeground() {}
    fun onHostBackground()
    fun onNetworkRevoked()
}

internal data class HostNetworkOptions(val headers: Map<String, String>, val base64: Boolean,
    val method: String = "GET", val body: String? = null, val session: String? = null,
    val timeout: Long = 15000, val requestId: String? = null, val statusOnly: Boolean = false,
    val responseFields: List<String> = emptyList(),
    val resourceField: String? = null, val resourceRef: String? = null) {
    companion object {
        private val allowedHeaders = setOf(
            "accept", "accept-language", "user-agent", "x-requested-with", "referer", "content-type",
            "x-khronos", "x-helios", "x-medusa", "x-ss-stub", "x-ss-req-ticket", "x-gorgon",
            "x-argus", "x-ladon", "x-xs-from-web", "x-ss-dp", "x-tt-request-tag", "x-tt-store-region",
            "x-tt-store-region-src", "x-vc-bdturing-sdk-version", "lc", "sdk-version", "x-reading-request",
            "content-encoding"
        )

        fun parse(raw: String?, validateReferer: (String) -> Any): HostNetworkOptions {
            if (raw == null) return HostNetworkOptions(emptyMap(), false)
            require(raw.toByteArray(Charsets.UTF_8).size <= 1024 * 1024)
            val options = JSONObject(raw)
            require(options.keys().asSequence().all { it in setOf("headers","responseType","method","body","sessionId","timeout","requestId","responseFields","resourceField","resourceRef") })
            val responseType = if (options.has("responseType")) options.get("responseType") else "text"
            require(responseType in setOf("text", "base64", "status"))
            val headers = linkedMapOf<String, String>()
            if (options.has("headers")) {
                val source = options.getJSONObject("headers")
                require(source.length() <= 24)
                var bytes = 0
                for (name in source.keys()) {
                    val normalized = name.lowercase(Locale.ROOT)
                    require(normalized in allowedHeaders && normalized !in headers)
                    val value = source.get(name)
                    require(value is String && value.length <= 4096 && value.all { it.code in 32..126 })
                    bytes += name.length + value.toByteArray(Charsets.UTF_8).size
                    require(bytes <= 16384)
                    if (normalized == "referer") validateReferer(value)
                    headers[normalized] = value
                }
            }
            fun string(key:String) = if (options.has(key)) options.get(key) as String else null
            val method = string("method") ?: "GET"
            require(method in setOf("GET","POST","PUT","PATCH","DELETE"))
            val body = string("body")
            require(method != "GET" || body == null)
            val timeout = if (options.has("timeout")) options.getLong("timeout") else 15000L
            require(timeout in 1L..120000L)
            val id = string("requestId")
            require(id == null || id.length in 1..100)
            val fields = if (!options.has("responseFields")) emptyList() else {
                require(responseType == "text" && string("sessionId")?.startsWith("ng:") == true)
                val list = options.getJSONArray("responseFields")
                require(list.length() in 1..16)
                val path = Regex("""[a-zA-Z][a-zA-Z0-9_]{0,47}(?:\.[a-zA-Z][a-zA-Z0-9_]{0,47}){0,5}""")
                List(list.length()) { (list.get(it) as String).also { key -> require(path.matches(key)) } }
            }
            val field = string("resourceField")
            val ref = string("resourceRef")
            if (field != null) require(field in fields && method == "GET")
            if (ref != null) require(string("sessionId") == null && responseType == "text" &&
                method == "GET" && ref.matches(Regex("[a-f0-9-]{36}")))
            return HostNetworkOptions(headers, responseType == "base64", method, body, string("sessionId"), timeout, id, responseType == "status", fields, field, ref)
        }
    }
}

/** Bound decompressed bytes as well as declared lengths; images keep their tighter cap. */
internal object HostNetworkResponseBody {
    fun read(body: okhttp3.ResponseBody?, base64: Boolean): ByteArray? {
        if (body == null) return ByteArray(0)
        val limit = if (base64) 256L * 1024L else 2L * 1024L * 1024L
        if (body.contentLength() > limit) return null
        val output = ByteArrayOutputStream()
        body.byteStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (output.size().toLong() + read > limit) return null
                output.write(buffer, 0, read)
            }
        }
        return output.toByteArray()
    }
}

/** Only the scoped OkHttp factory consumes these URLs; no file/data/RTSP fallback is installed. */
internal object HostMediaUrlPolicy {
    fun validate(raw: String, allowed: Set<String>, skipDomainCheck: Boolean = false): HttpUrl {
        if (raw.length !in 1..4096) throw IOException("invalid_url: 请求地址无效")
        val url = raw.toHttpUrlOrNull() ?: throw IOException("invalid_url: 请求地址无效")
        if (url.scheme != "https" || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw IOException("invalid_url: 只允许无凭据的 HTTPS 默认端口")
        }
        if (!skipDomainCheck && url.host.trimEnd('.').lowercase(Locale.ROOT) !in allowed) {
            throw IOException("host_not_allowed: 主机 ${url.host} 未被当前小程序声明，请将该域名加入网络权限")
        }
        return url
    }
}
