package com.mydeepdesign.phub

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Exercises WebView's own gesture detection. No real origin, account, or installer. */
class WebMarketDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val origin = "https://market.example"
    private val policy = WebMarketPolicy(origin.toHttpUrl())
    private val id = "01234567-0123-4123-8123-0123456789ab"

    @Test fun onlyATapMaySelectAnApp() = exercise(false, "apps", "app")

    // Optional Workbench dist/web files in androidTest/assets/web-market only.
    @Test fun workbenchApp() = exercise(true, "apps", "app")
    @Test fun workbenchRole() = exercise(true, "roles", "role")
    @Test fun workbenchService() = exercise(true, "devices", "service")

    @Test fun cookieCleanupPreservesOtherSessions() {
        launchRuntimeFixture().use { scenario ->
            lateinit var web: WebView
            scenario.onActivity { web = WebView(it) }
            try {
                runBlocking {
                    withContext(Dispatchers.Main) {
                        val cookies = marketCookies(web)
                        val url = "$origin/api/market"
                        suspend fun write(cookie: String) {
                            val done = CompletableDeferred<Boolean>()
                            cookies.setCookie(url, cookie) { done.complete(it) }
                            assertTrue(withTimeout(5000) { done.await() })
                        }
                        try {
                            write("other=test; Secure; Path=/; HttpOnly")
                            write("phub_market=test; Secure; Path=/api/market; HttpOnly; SameSite=Strict")
                            assertTrue(cookies.getCookie(url).contains("phub_market=test"))
                            assertTrue(policy.clearCookie({ address, cookie, done ->
                                cookies.setCookie(address, cookie) { done() }
                            }, cookies::getCookie))
                            assertEquals("other=test", cookies.getCookie(url))
                        } finally {
                            write("other=; Secure; Path=/; Max-Age=0; HttpOnly")
                        }
                    }
                }
            } finally {
                scenario.onActivity { web.destroy() }
            }
        }
    }

    private fun exercise(workbench: Boolean, tab: String, kind: String) {
        val assets = inst.context.assets
        if (workbench) assumeTrue("Provide web-market test assets",
            assets.list("web-market")?.contains("market.html") == true)
        val result = CompletableDeferred<Map<String, String>>()
        val attempts = LinkedBlockingQueue<Boolean>()
        val blocked = LinkedBlockingQueue<String>()
        val item = """{"id":"$id","kind":"app","name":"Example","description":"Test","version":"1.2.3"}"""
        val app = org.json.JSONObject(item).put("versionKey", "current").put("sizeBytes", 1536)
        fun response(path: String): WebResourceResponse {
            fun body(mime: String, text: String) =
                WebResourceResponse(mime, "utf-8", text.byteInputStream())
            if (!workbench) return body("text/html", """
                <meta name="viewport" content="width=device-width">
                <article><a style="display:block;padding:40px" href="/market/native?action=install&amp;kind=app&amp;id=$id">Go</a></article>
            """)
            val data = when (path) {
                "/api/market/session" -> """{"user":{"id":"test"},"expiresIn":1800}"""
                "/api/market/apps" -> """{"apps":[$app]}"""
                "/api/market/services" -> """{"services":[$item]}"""
                "/api/market/characters" -> """{"characters":[$item]}"""
                "/api/host/catalog/labels", "/api/market/reactions" -> """{"items":[]}"""
                else -> null
            }
            if (data != null) return body("application/json", data)
            val name = if (path == "/market") "market.html" else path.removePrefix("/")
            val mime = when (name.substringAfterLast('.')) {
                "html" -> "text/html"
                "js" -> "application/javascript"
                "css" -> "text/css"
                "svg" -> "image/svg+xml"
                else -> "image/webp"
            }
            return WebResourceResponse(mime, null, assets.open("web-market/$name"))
        }

        launchRuntimeFixture().use { scenario ->
            lateinit var web: WebView
            scenario.onActivity { activity ->
                web = WebView(activity)
                val cookies = marketCookies(web)
                configureMarket(web, cookies)
                val client = MarketClient(policy, true, View(activity), result) { ids ->
                    if (ids == setOf(id)) """{"$id":"current"}""" else "{}"
                }
                web.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val handled = client.shouldOverrideUrlLoading(view, request)
                        if (request.url.path == "/market/native") attempts.offer(request.hasGesture())
                        return handled
                    }
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                        // The production client denies even trusted resources once a selection completes.
                        val closed = !result.isActive
                        val denied = client.shouldInterceptRequest(view, request)
                        if (denied != null) {
                            val url = request.url.toString()
                            if (request.url.path == "/market/installed" && denied.statusCode == 200) return denied
                            val syntheticIcon = !workbench && url == "$origin/favicon.ico"
                            val late = !result.isActive && !request.isForMainFrame &&
                                policy.resource(url, request.method)
                            if (!syntheticIcon && !late) blocked.offer("$url ${request.method} closed=$closed")
                            return denied
                        }
                        if (closed) blocked.offer("accepted after completion: ${request.url}")
                        return response(requireNotNull(request.url.path))
                    }
                    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) =
                        client.onPageStarted(view, url, favicon)
                    override fun onPageFinished(view: WebView, url: String) = client.onPageFinished(view, url)
                }
                activity.setContentView(web)
                web.loadUrl(policy.page(tab))
            }
            try {
                fun evaluate(js: String): String {
                    val queue = LinkedBlockingQueue<String>()
                    scenario.onActivity { web.evaluateJavascript(js) { queue.offer(it) } }
                    return queue.poll(3, TimeUnit.SECONDS) ?: error("WebView timeout")
                }
                val link = """document.querySelector('article a[href*="action=install"]')"""
                val deadline = SystemClock.elapsedRealtime() + 12000
                while (evaluate("!!$link") != "true") {
                    check(SystemClock.elapsedRealtime() < deadline) {
                        "No install action, blocked=$blocked, page=" + evaluate("document.body?.innerText")
                    }
                    SystemClock.sleep(100)
                }
                if (workbench && kind == "app") {
                    assertEquals("\"已安装\"", evaluate("$link.innerText.trim()"))
                    assertEquals("true", evaluate("document.body.innerText.includes('1.5 KB · 所有平台')"))
                }
                evaluate("$link.click()")
                assertEquals(false, attempts.poll(3, TimeUnit.SECONDS))
                assertTrue(result.isActive)
                val point = JSONArray(evaluate("""(() => {
                    const r = $link.getBoundingClientRect();
                    return [(r.x+r.width/2)/innerWidth, (r.y+r.height/2)/innerHeight];
                })()"""))
                val x = point.getDouble(0).toFloat()
                val y = point.getDouble(1).toFloat()
                check(x in 0f..1f && y in 0f..1f)
                val down = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    scenario.onActivity {
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                            x * web.width, y * web.height, 0)
                        event.source = InputDevice.SOURCE_TOUCHSCREEN
                        try { web.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                    SystemClock.sleep(70)
                }
                assertEquals(true, attempts.poll(5, TimeUnit.SECONDS))
                val expected = mutableMapOf("action" to "install", "tab" to tab, "kind" to kind, "id" to id)
                if (kind == "service") expected["version"] = "1.2.3"
                assertEquals(expected, runBlocking { withTimeout(3000) { result.await() } })
                assertTrue(blocked.toString(), blocked.isEmpty())
            } finally {
                scenario.onActivity {
                    it.setContentView(View(it))
                    web.destroy()
                }
            }
        }
    }
}
