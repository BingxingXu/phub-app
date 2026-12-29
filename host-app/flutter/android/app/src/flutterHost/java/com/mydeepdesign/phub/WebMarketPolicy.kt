package com.mydeepdesign.phub

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** Only the APK supplies an origin. Web content can select a tab or a catalog ID. */
internal class WebMarketPolicy(origin: HttpUrl) {
    init {
        require(origin.isHttps && origin.username.isEmpty() && origin.password.isEmpty() &&
            origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
    }

    private val base = origin.toString().removeSuffix("/")
    val sessionUrl = "$base/market/session"
    private val cookieUrl = "$base/api/market"
    private val tabs = setOf("roles", "apps", "devices")
    private val role = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,79}")
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val version = Regex("""1\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})""")

    // CookieManager is asynchronous. A timeout must fail the load, not just cancel a child job.
    suspend fun clearCookie(expire: (String, String, () -> Unit) -> Unit, read: (String) -> String?): Boolean =
        withTimeoutOrNull(5_000L) {
            suspendCancellableCoroutine<Unit> { pending ->
                expire(cookieUrl, "phub_market=; Path=/api/market; Max-Age=0; Secure; HttpOnly; SameSite=Strict") {
                    pending.resume(Unit)
                }
            }
            read(cookieUrl).orEmpty().split(';').none { it.trimStart().startsWith("phub_market=") }
        } == true

    fun page(tab: String): String {
        require(tab in tabs)
        return "$base/market?tab=$tab&host=android"
    }

    fun ticketRequest(tab: String, token: String): Request {
        require(tab in tabs && token.isNotBlank())
        val json = JSONObject().put("tab", tab).toString()
        return Request.Builder().url("$base/api/host/market/ticket")
            .header("Authorization", "Bearer $token")
            .header("Cache-Control", "no-store")
            .post(json.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
    }

    fun postBody(result: JSONObject): ByteArray {
        val ticket = result.opt("ticket") as? String
        require(ticket != null && ticket.matches(Regex("[A-Za-z0-9_-]{43}")) &&
            (result.opt("expiresIn") as? Int ?: 0) in 1..60)
        return "ticket=$ticket".toByteArray(Charsets.US_ASCII)
    }

    // These fields are all URL-safe ASCII. Check the raw path and names before any
    // decoding or dot-segment normalization, and reject duplicate keys.
    private fun fields(url: String): Map<String, String>? {
        if (url.length > 1024 || '#' in url || '?' !in url) return null
        val result = mutableMapOf<String, String>()
        for (part in url.substringAfter('?').split('&')) {
            if ('=' !in part || result.put(part.substringBefore('='), part.substringAfter('=')) != null) return null
        }
        return result
    }

    fun tab(url: String?): String? {
        if (url == null || url.substringBefore('?').removeSuffix("/") != "$base/market") return null
        val values = fields(url) ?: return null
        if (values["host"] != "android" || values.keys.any { it !in setOf("host", "tab", "kind", "item") }) return null
        if (values["kind"]?.let { it != "app" && it != "game" } == true) return null
        if (values["item"]?.matches(role) == false) return null
        // The web-only recommendations and all-items views share the apps entry point.
        val tab = values["tab"] ?: return "apps"
        return if (tab == "all") "apps" else tab.takeIf { it in tabs }
    }

    fun action(from: String?, url: String, method: String, main: Boolean, gesture: Boolean,
               redirect: Boolean): Map<String, String>? {
        if (!main || !gesture || redirect || method != "GET" || !url.startsWith("$base/market/native?")) return null
        val current = tab(from) ?: return null
        val args = fields(url) ?: return null
        when (args["action"]) {
            "login", "renew" -> if (args.size != 1) return null
            "install" -> {
                if (args.keys.any { it !in setOf("action", "kind", "id", "version") }) return null
                val kind = args["kind"]
                val pattern = when (kind) {
                    "role" -> role
                    "service", "app" -> uuid
                    else -> return null
                }
                if (args["id"]?.matches(pattern) != true) return null
                if ("version" in args && (kind != "service" || !version.matches(args.getValue("version")))) return null
            }
            else -> return null
        }
        return args + ("tab" to current)
    }

    // This subrequest is answered locally only. Never allow network fallback.
    fun installedQuery(url: String, method: String, main: Boolean): Set<String>? {
        val prefix = "$base/market/installed?ids="
        if (main || method != "GET" || !url.startsWith(prefix) || url.length > prefix.length + 50 * 37) return null
        val ids = url.removePrefix(prefix).split(',')
        return ids.takeIf { it.size <= 50 && it.all(uuid::matches) }?.toSet()
    }

    private val resources = setOf("/market.js", "/market.css", "/landing.css", "/phub.svg", "/scenes/twilight.webp",
        "/api/market/session", "/api/market/apps", "/api/market/services", "/api/market/characters",
        "/api/host/characters/catalog", "/api/host/catalog/labels")
    private val image = Regex("""/market-(icons/$uuid/[0-9]+\.jpg|covers/$uuid/[0-9]+\.(jpg|webp|mp4))""")
    private val portrait = Regex("/api/host/characters/$role/portrait")

    fun resource(url: String, method: String): Boolean {
        if (!url.startsWith("$base/")) return false
        val path = url.substringBefore('?').removePrefix(base)
        if (path == "/api/market/reactions") return method == "POST"
        return method == "GET" && (path in resources || image.matches(path) || portrait.matches(path))
    }
}

/** Only the tab survives Flutter engine recreation. No URL, ticket or installation request. */
internal class WebMarketLogin<T : Any>(private val now: () -> Long) {
    private class Pending<T : Any>(source: T, val tab: String, val expiry: Long) {
        val guest = WeakReference(source)
        var task: Int? = null
        var loginId: String? = null
    }
    private var pending: Pending<T>? = null

    @Synchronized fun waitFor(activity: T, tab: String) {
        pending = Pending(activity, tab, now() + 120_000L)
    }

    @Synchronized fun signedIn(activity: T, task: Int, loginId: String) {
        val entry = pending?.takeIf { it.guest.get() === activity && now() < it.expiry } ?: return
        entry.guest.clear()
        entry.task = task
        entry.loginId = loginId
    }

    @Synchronized fun cancel(activity: T) {
        if (pending?.guest?.get() === activity) pending = null
    }

    @Synchronized fun available(task: Int, loginId: String?): Boolean =
        pending?.let { now() < it.expiry && it.task == task && it.loginId == loginId } == true

    @Synchronized fun take(task: Int, loginId: String?): String? =
        if (available(task, loginId)) pending?.tab.also { pending = null } else null
}

internal class WebMarketNavigation(private val policy: WebMarketPolicy, loggedIn: Boolean) {
    private val exchange = AtomicBoolean(loggedIn)

    fun allow(url: String, method: String, main: Boolean): Boolean {
        if (!main) return policy.resource(url, method)
        if (method == "POST" && url == policy.sessionUrl) return exchange.compareAndSet(true, false)
        return method == "GET" && policy.tab(url) != null
    }
}
