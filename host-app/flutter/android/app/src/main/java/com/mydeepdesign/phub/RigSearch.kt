package com.mydeepdesign.phub

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Per-account host permission. No model credentials, cookies or page headers. */
internal class RigSearch(context: Context, private val owner: String) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("rig-search", 0)
    private val address get() = prefs.getString("address:$owner", "").orEmpty()
    private val revision get() = prefs.getString("revision:$owner", "").orEmpty()
    val enabled get() = BuildConfig.PHUB_RIG && prefs.getBoolean("enabled:$owner", false)
    private fun endpoint(raw: String) = raw.trimEnd('/').toHttpUrlOrNull()?.takeIf {
        (it.isHttps || (BuildConfig.DEBUG && it.scheme == "http" && it.host == "127.0.0.1")) &&
            it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
    }?.let { if (it.pathSegments.last() == "search") it else it.newBuilder().addPathSegment("search").build() }

    fun searchUrl() = if (enabled) endpoint(address)?.toString().orEmpty() else ""

    fun settings() = mapOf("searchAvailable" to BuildConfig.PHUB_RIG, "searchAddress" to address,
        "searchEnabled" to enabled)

    fun save(raw: String, on: Boolean): String? {
        val value = raw.trim()
        if (value.length > 512 || (on || value.isNotEmpty()) && endpoint(value) == null)
            return "请填写 SearXNG 的 HTTPS 地址，不含凭据、查询参数或片段"
        check(prefs.edit().putString("address:$owner", value).putBoolean("enabled:$owner", on)
            .putString("revision:$owner", java.util.UUID.randomUUID().toString()).commit())
        return null
    }

    // Only automatic title lookups are cached, in memory for this job/session.
    private var last: Triple<String,String,String>? = null
    private var cached = ""

    @Synchronized fun lookup(kind: String, text: String, call: HostChatCall): String {
        if (!enabled || text.isBlank() || call.isCancelled) return ""
        val grant = revision
        val url = endpoint(address) ?: return ""
        fun permitted() = !call.isCancelled && enabled && revision == grant && endpoint(address) == url && HostOwner.read(app).local == owner
        if (!permitted()) return ""
        val key = if (kind == "chat") null else Triple(grant, kind, text)
        if (key != null && key == last) return cached
        val result = runCatching {
            RigTurn { event ->
                require(event.getString("op") == "web_search" && permitted())
                val target = url.newBuilder().addQueryParameter("format", "json")
                    .addQueryParameter("q", event.getString("query")).build()
                val pending = client.hostCall(Request.Builder().url(target).header("Accept","application/json").build())
                call.attach(pending)
                try {
                    pending.execute().use { response ->
                        check(response.isSuccessful)
                        val body = checkNotNull(response.body)
                        check(!body.source().request(256 * 1024L + 1))
                        JSONObject(body.string())
                    }
                } finally { call.detach(pending) }
            }.invoke(JSONObject().put("mode","search").put("kind",kind).put("text",text)
                .put("enabled",true)).optString("context")
        }.getOrDefault("")
        if (!permitted()) return ""
        if (key != null) { last = key; cached = result }
        return result
    }

    fun game(config: AgentConfig, title: String, call: HostChatCall): AgentConfig {
        val data = lookup("game", title, call)
        if (data.isBlank()) return config
        val used = listOfNotNull(config.rules, config.description, config.instructions).sumOf { it.length }
        val remaining = 200 - used
        if (remaining < 50) return config
        return config.copy(description = config.description.orEmpty() + "\n" + data.take(remaining - 1))
    }

    companion object {
        private val client by lazy { OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(3,TimeUnit.SECONDS).build() }
    }
}
