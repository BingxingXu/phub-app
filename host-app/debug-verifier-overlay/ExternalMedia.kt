package __PACKAGE__

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import okhttp3.Request
import org.json.JSONObject

internal object ExternalMedia {
    fun hosts(config: JSONObject): Set<String> {
        val list = config.optJSONArray("mediaHosts") ?: return emptySet()
        require(list.length() <= 16)
        return List(list.length()) { list.getString(it).also { host ->
            require(PublicMedia.validHost(host))
        } }.toSet()
    }

    fun open(request: WebResourceRequest, hosts: Set<String>): WebResourceResponse? {
        val uri = request.url
        if (request.isForMainFrame || request.method != "GET" || uri.scheme != "https" ||
            uri.host !in hosts || uri.port !in listOf(-1,443) || uri.userInfo != null) return null
        return try {
            val builder = Request.Builder().url(uri.toString())
            request.requestHeaders.entries.firstOrNull { it.key.equals("range",true) }?.value
                ?.takeIf { it.matches(Regex("bytes=[0-9]*-[0-9]*")) }?.let { builder.header("Range",it) }
            val call = builder.build()
            require(call.url.host in hosts && call.url.port == 443 && call.url.isHttps)
            val res = PublicMedia.client.newCall(call).execute()
            val mime = res.header("Content-Type").orEmpty().substringBefore(';').lowercase()
            val body = res.body
            if (res.code !in listOf(200,206) || body == null ||
                !mime.matches(Regex("(image|audio|video)/[a-z0-9.+-]+")) || mime == "image/svg+xml") {
                res.close()
                return null
            }
            val headers = mutableMapOf("Access-Control-Allow-Origin" to "*", "X-Content-Type-Options" to "nosniff")
            for (key in listOf("Content-Length","Content-Range","Accept-Ranges"))
                res.header(key)?.let { headers[key] = it }
            WebResourceResponse(mime,null,res.code,if (res.code == 206) "Partial Content" else "OK",headers,body.byteStream())
        } catch (_: Exception) { null }
    }
}
