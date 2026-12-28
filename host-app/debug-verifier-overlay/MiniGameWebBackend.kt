package __PACKAGE__

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import org.json.JSONObject

internal class MiniGameWebBackend(
    private val container: ViewGroup,
    private val script: String,
    private val ready: () -> Unit,
    private val fail: (String) -> Unit,
    private val snapshot: (JSONObject) -> Unit,
    private val preview: Boolean,
    private val avatar: (String,String) -> JSONObject?,
    private val agent: AgentContextBridge,
) : MiniGameBackend {
    override val id = "webview"
    private var browser: WebView? = null
    private var bridge: MiniGameBridge? = null
    private var session: MiniGameSession? = null

    override fun supports(spec: MiniGameSpec) = spec.protocol == 1 && PHASER_NATIVE !in spec.requires &&
        WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
        WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)

    @SuppressLint("SetJavaScriptEnabled")
    override fun mount(session: MiniGameSession) {
        check(browser == null && PHASER_NATIVE !in session.spec.requires)
        this.session = session
        val assets = MiniGameAssets(session)
        val hosts = ExternalMedia.hosts(JSONObject(session.read("game.json").decodeToString()))
        val media = hosts.joinToString(" ") { "https://$it" }
        val view = WebView(container.context)
        if (BuildConfig.DEBUG) PhaserNativeStats.webViewCreates.incrementAndGet()
        browser = view
        view.isSaveEnabled = false
        view.settings.apply {
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            blockNetworkLoads = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            javaScriptEnabled = true
            domStorageEnabled = false
            mediaPlaybackRequiresUserGesture = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(true) // no WebChromeClient to create one
            setGeolocationEnabled(false)
        }
        view.setDownloadListener { _, _, _, _, _ -> }
        view.setOnLongClickListener { true }
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, false)
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val asset = if (request.method == "GET") assets.response(request.url.toString(), request.isForMainFrame) else null
                if (asset == null) {
                    ExternalMedia.open(request,hosts)?.let { return it }
                    if (request.isForMainFrame) view.post { fail("小游戏入口加载失败") }
                    return WebResourceResponse("text/plain", "UTF-8", 403, "Denied", emptyMap(),
                        ByteArrayInputStream(ByteArray(0)))
                }
                val headers = mapOf(
                    "X-Content-Type-Options" to "nosniff",
                    "Cache-Control" to "no-store",
                    "Referrer-Policy" to "no-referrer",
                    "X-DNS-Prefetch-Control" to "off",
                    "Content-Security-Policy" to "default-src 'none'; base-uri 'self'; form-action 'none'; " +
                        "frame-ancestors 'none'; worker-src 'none'; script-src 'self' 'unsafe-inline'; " +
                        "style-src 'self' 'unsafe-inline'; img-src 'self' data: blob: $media; font-src 'self' data:; " +
                        "media-src 'self' data: blob: $media; connect-src ${assets.origin}",
                )
                val encoding = if (asset.mime.startsWith("text/") || asset.mime == "application/json") "UTF-8" else null
                return WebResourceResponse(asset.mime, encoding, 200, "OK", headers, ByteArrayInputStream(asset.bytes))
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (url != assets.base) {
                    view.stopLoading()
                    fail("禁止离开小游戏页面")
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) fail("小游戏加载失败")
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                fail("系统 WebView 已停止")
                return true
            }
        }
        bridge = MiniGameBridge(session, assets.origin, ready, fail, snapshot, avatar, agent, preview).also { it.install(view) }
        WebViewCompat.addDocumentStartJavaScript(view, script, setOf(assets.origin))
        container.addView(view, ViewGroup.LayoutParams(-1, -1))
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            resize(view.width, view.height, view.resources.displayMetrics.density)
        }
        view.loadUrl(assets.base)
    }

    override fun onShow() {
        browser?.onResume()
        bridge?.visibility(true)
    }

    override fun onHide() {
        bridge?.visibility(false)
        browser?.onPause()
    }

    override fun resize(width: Int, height: Int, pixelRatio: Float) {
        if (width <= 0 || height <= 0 || pixelRatio <= 0) return
        bridge?.send(JSONObject().put("type", "resize").put("width", width / pixelRatio)
            .put("height", height / pixelRatio).put("dpr", pixelRatio))
    }

    override fun flush(done: () -> Unit) {
        bridge?.flush(done) ?: done()
    }

    override fun close() {
        session?.close()
        val view = browser ?: return
        browser = null
        try { bridge?.close(view) } catch (_: IllegalStateException) { /* renderer already gone */ }
        bridge = null
        container.removeView(view)
        view.destroy()
    }
}
