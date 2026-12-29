package com.mydeepdesign.phub

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toolbar
import androidx.activity.ComponentDialog
import androidx.activity.addCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit

internal fun marketLoginEnabled(activity: HostFlutterActivity, owner: HostOwner) =
    activity.getSharedPreferences("market-auto-login", 0).getBoolean(owner.local, true)

/** One market window per process. A new window waits for cookie cleanup before loading anything. */
internal class HostWebMarket(
    private val activity: HostFlutterActivity,
    private val owner: HostOwner,
    private val auth: HostAuthClient?,
    private val current: () -> Boolean,
) {
    private val store = HostSessionStore(activity)
    private val loginId = store.load()?.loginId
    private val policy = hostClientConfig.releaseOrigin?.takeIf { it.isHttps }?.let(::WebMarketPolicy)
    private var active: ComponentDialog? = null

    fun capabilities(): List<String> = buildList {
        if (policy != null) {
            add("webMarket")
            if (login.available(activity.taskId, loginId)) add("webMarketResume")
        }
    }

    fun dispose() { active?.dismiss() }

    private fun checkAccount() {
        val live = store.load()
        if (!current() || live?.userId != owner.signedIn || live?.loginId != loginId)
            throw BusinessFailure("account_changed")
    }

    suspend fun call(args: Map<*, *>): Map<String, String> {
        checkAccount()
        if (args["action"] == "cancelLogin") {
            login.cancel(activity)
            return emptyMap()
        }
        val market = policy ?: throw BusinessFailure("unavailable")
        if (!window.tryLock()) throw BusinessFailure("busy")
        try {
            var tab = args["tab"] as? String ?: throw BusinessFailure("invalid")
            if (tab == "resume") tab = login.take(activity.taskId, loginId) ?: return emptyMap()
            while (true) {
                val url = market.page(tab)
                val signedIn = loginId != null && marketLoginEnabled(activity, owner)
                val result = show(market, tab, url, signedIn)
                checkAccount()
                if (result.isEmpty()) return result
                tab = result.getValue("tab")
                if (loginId == null) {
                    login.waitFor(activity, tab)
                    return mapOf("action" to "login", "tab" to tab)
                }
                if (!signedIn && result["action"] != "install") {
                    return mapOf("action" to "loginDisabled")
                }
                // A login prompt with an active host session also means the cookie expired.
                if (result["action"] == "install") return result
            }
        } finally {
            window.unlock()
        }
    }

    private suspend fun ticket(market: WebMarketPolicy, tab: String) = withContext(Dispatchers.IO) {
        val client = auth ?: throw BusinessFailure("unauthorized")
        fun send(session: HostSession): ByteArray? {
            ensureActive()
            checkAccount()
            if (session.userId != owner.signedIn || session.loginId != loginId)
                throw BusinessFailure("account_changed")
            return http.hostCall(market.ticketRequest(tab, session.accessToken)).execute().use {
                if (it.code == 401) return@use null
                if (!it.isSuccessful) throw BusinessFailure("unavailable")
                val source = it.body?.source() ?: throw BusinessFailure("failed")
                if (source.request(4097L)) throw BusinessFailure("failed")
                market.postBody(JSONObject(source.readUtf8()))
            }
        }
        checkAccount()
        val session = client.requireSession()
        send(session) ?: run {
            ensureActive()
            checkAccount()
            send(client.refreshAfterUnauthorized(session.accessToken)) ?: throw BusinessFailure("unauthorized")
        }
    }

    private suspend fun show(market: WebMarketPolicy, tab: String, url: String, signedIn: Boolean) = coroutineScope {
        if (activity.isFinishing || activity.isDestroyed) throw BusinessFailure("cancelled")
        val dialog = ComponentDialog(activity, android.R.style.Theme_Material_NoActionBar)
        val web = WebView(activity)
        val cookies = marketCookies(web)
        suspend fun clearCookies() {
            val cleared = market.clearCookie({ address, cookie, done ->
                cookies.setCookie(address, cookie) { done() }
            }, cookies::getCookie)
            if (!cleared) throw BusinessFailure("unavailable")
        }
        val result = CompletableDeferred<Map<String, String>>()
        val spinner = ProgressBar(dialog.context)
        val downloads = HostDownloadStore(activity)
        val client = MarketClient(market, signedIn, spinner, result) { ids ->
            // shouldInterceptRequest runs off the UI thread. Match BusinessMarket's
            // account, file-presence and release/build checks without exposing paths.
            val versions = JSONObject()
            if (signedIn && store.load()?.loginId == loginId && marketLoginEnabled(activity, owner)) {
                for (record in downloads.load(owner.local)) {
                    if (record.appId in ids && downloads.isPresent(record)) {
                        versions.put(record.appId, HostMediaFiles.digest("${record.releaseId}:${record.buildId}"))
                    }
                }
            }
            versions.toString()
        }
        try {
            configureMarket(web, cookies)
            web.setBackgroundColor(BACKGROUND)
            web.webViewClient = client
            dialog.window?.let { window ->
                WindowCompat.setDecorFitsSystemWindows(window, false)
                // On older Android versions the system otherwise paints an opaque black strip.
                @Suppress("DEPRECATION")
                window.navigationBarColor = BACKGROUND
                if (android.os.Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
            }
            dialog.setContentView(LinearLayout(dialog.context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(BACKGROUND)
                ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
                    val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                        WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
                    view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                    WindowInsetsCompat.CONSUMED
                }
                addView(Toolbar(context).apply {
                    title = tr(R.string.host_market)
                    setNavigationIcon(android.R.drawable.ic_menu_close_clear_cancel)
                    navigationContentDescription = tr(R.string.host_close)
                    setNavigationOnClickListener { dialog.dismiss() }
                }, MATCH_PARENT, WRAP_CONTENT)
                addView(FrameLayout(context).apply {
                    addView(web, MATCH_PARENT, MATCH_PARENT)
                    addView(spinner, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
                }, MATCH_PARENT, MATCH_PARENT)
            })
            dialog.onBackPressedDispatcher.addCallback(dialog) {
                val history = web.copyBackForwardList()
                if (history.currentIndex > 0 && market.tab(history.getItemAtIndex(history.currentIndex - 1)?.url) != null)
                    web.goBack()
                else dialog.dismiss()
            }
            dialog.setOnDismissListener { result.complete(emptyMap()) }
            active = dialog
            dialog.show()
            dialog.window?.setLayout(MATCH_PARENT, MATCH_PARENT)
            val load = launch {
                clearCookies()
                checkAccount()
                if (!signedIn) web.loadUrl(url)
                else {
                    val body = ticket(market, tab)
                    checkAccount()
                    web.postUrl(market.sessionUrl, body)
                }
            }
            result.await().also { load.cancel() }
        } finally {
            active = null
            result.cancel()
            dialog.dismiss()
            (web.parent as? ViewGroup)?.removeView(web)
            if (!client.rendererGone) {
                web.stopLoading()
                web.clearHistory()
            }
            web.destroy()
            withContext(NonCancellable) { clearCookies() }
        }
    }

    companion object {
        private const val BACKGROUND = 0xff140c2c.toInt()
        private val window = Mutex()
        val login = WebMarketLogin<HostFlutterActivity>(SystemClock::elapsedRealtime)
        private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(20, TimeUnit.SECONDS).build()
    }
}

internal fun marketCookies(web: WebView): CookieManager = if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
    WebViewCompat.setProfile(web, "phub-market")
    WebViewCompat.getProfile(web).cookieManager
} else CookieManager.getInstance()

@SuppressLint("SetJavaScriptEnabled")
internal fun configureMarket(web: WebView, cookies: CookieManager) {
    web.isSaveEnabled = false
    web.settings.apply {
        javaScriptEnabled = true
        mediaPlaybackRequiresUserGesture = false
        allowFileAccess = false
        allowContentAccess = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        javaScriptCanOpenWindowsAutomatically = false
        setSupportMultipleWindows(false)
        setGeolocationEnabled(false)
        domStorageEnabled = false
        cacheMode = WebSettings.LOAD_NO_CACHE
    }
    cookies.setAcceptThirdPartyCookies(web, false)
}

internal class MarketClient(
    private val market: WebMarketPolicy,
    signedIn: Boolean,
    private val spinner: View,
    private val result: CompletableDeferred<Map<String, String>>,
    private val installed: (Set<String>) -> String = { "{}" },
) : WebViewClient() {
    private val navigation = WebMarketNavigation(market, signedIn)
    var rendererGone = false
        private set

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val url = request.url.toString()
        if (request.isForMainFrame && request.method == "GET" && market.tab(url) != null) return false
        market.action(view.url, url, request.method, request.isForMainFrame, request.hasGesture(),
            request.isRedirect)?.let { result.complete(it) }
        return true
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        if (result.isActive && request.requestHeaders.any { it.key.equals("X-PHub-Market", true) && it.value == "android" }) {
            market.installedQuery(request.url.toString(), request.method, request.isForMainFrame)?.let { ids ->
                val body = runCatching { installed(ids) }.getOrDefault("{}")
                return WebResourceResponse("application/json", "UTF-8", 200, "OK",
                    mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(body.toByteArray()))
            }
        }
        if (result.isActive && navigation.allow(request.url.toString(), request.method, request.isForMainFrame)) return null
        return WebResourceResponse("text/plain", "UTF-8", 403, "Denied", emptyMap(), ByteArrayInputStream(ByteArray(0)))
    }

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        if (market.tab(url) == null && url != market.sessionUrl) {
            view.stopLoading()
            fail()
        }
    }

    override fun onPageFinished(view: WebView, url: String) {
        if (result.isActive && spinner.visibility == View.VISIBLE && market.tab(url) != null) {
            // Discard the POST/303 chain. Subsequent history belongs to the page's category tabs.
            view.clearHistory()
            spinner.visibility = View.GONE
        }
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (request.isForMainFrame) fail()
    }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, error: WebResourceResponse) {
        if (request.isForMainFrame) fail()
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        rendererGone = true
        fail()
        return true
    }

    private fun fail() { result.completeExceptionally(BusinessFailure("unavailable")) }
}
