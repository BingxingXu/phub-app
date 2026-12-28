package __PACKAGE__

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.*
import com.lynx.tasm.behavior.LynxContext
import com.lynx.tasm.behavior.ui.LynxUI
import com.lynx.tasm.event.LynxDetailEvent
import org.json.JSONObject
import java.io.ByteArrayInputStream

/** Browser pages never receive a JS interface, app credentials or an arbitrary script API. */
internal class HostWebUI(context:LynxContext, private val scope:HostCapabilitySession) :
    LynxUI<WebView>(context), HostMediaPlayback {
    private val handler = Handler(Looper.getMainLooper())
    private val analysis = HostAudioSession(context.applicationContext,scope)
    private var media = ""
    private var token = ""
    private var page = ""
    private var generation = 0
    private var disposed = false
    private var observing = false
    private var previous = ""
    private var retryOnResume = false

    init { scope.registerMedia(this) }

    private fun allowed(url:String):Boolean = scope.unrestrictedNetwork && runCatching {
        scope.requireMediaPlayback()
        scope.validateMediaUrl(url)
    }.isSuccess

    @SuppressLint("SetJavaScriptEnabled")
    override fun createView(context:android.content.Context):WebView = WebView(context).apply {
        settings.apply {
            allowFileAccess=false
            allowContentAccess=false
            mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptEnabled=true
            domStorageEnabled=true
            mediaPlaybackRequiresUserGesture=true
            javaScriptCanOpenWindowsAutomatically=false
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(this,false)
        webViewClient=object:WebViewClient() {
            override fun shouldOverrideUrlLoading(view:WebView,request:WebResourceRequest):Boolean {
                val blocked=!allowed(request.url.toString())
                if(blocked && request.isForMainFrame) report("blocked")
                return blocked
            }
            override fun shouldInterceptRequest(view:WebView,request:WebResourceRequest):WebResourceResponse? {
                if(allowed(request.url.toString())) return null
                return WebResourceResponse("text/plain","UTF-8",403,"Denied",emptyMap(),ByteArrayInputStream(ByteArray(0)))
            }
            override fun onPageStarted(view:WebView,url:String,icon:Bitmap?) {
                clearMedia()
                if(!allowed(url)) { view.stopLoading(); report("blocked"); return }
                report("loading")
            }
            override fun onPageFinished(view:WebView,url:String) {
                if(disposed || !allowed(url)) return
                report("idle")
                schedule()
            }
            override fun onReceivedError(view:WebView,request:WebResourceRequest,error:WebResourceError) {
                if(request.isForMainFrame) { clearMedia(); report("load_error") }
            }
        }
    }
    fun navigate(url:String?) {
        clearMedia()
        page=url.orEmpty()
        if(!allowed(page)) { report("blocked"); return }
        mView.loadUrl(page)
    }
    fun observe(value:Boolean) {
        observing=value
        if(value) schedule() else clearMedia()
    }
    private fun clearMedia() {
        generation++
        handler.removeCallbacks(poll)
        analysis.reset()
        media=""
        token=""
        retryOnResume=false
    }
    private fun report(state:String, sample:JSONObject?=null) {
        if(disposed) return
        val value=JSONObject().put("state",state).put("sample",sample).toString()
        if(previous==value) return
        previous=value
        val event=LynxDetailEvent(sign,"mediastate")
        event.addDetail("json",value)
        mContext?.eventEmitter?.sendCustomEvent(event)
    }
    private fun schedule() {
        handler.removeCallbacks(poll)
        if(observing && !disposed) handler.postDelayed(poll,250)
    }
    private val poll=Runnable { readPlayer() }
    private fun readPlayer() {
        if(disposed || !observing || !allowed(page)) return
        val version=generation
        mView.evaluateJavascript(PLAYER) { raw ->
            if(disposed || version!=generation || !observing) return@evaluateJavascript
            val info=runCatching { JSONObject(raw) }.getOrNull()
            try {
                if(info==null) report("idle")
                else process(info)
            } catch(_:Exception) { report("unsupported") }
            schedule()
        }
    }
    private fun process(info:JSONObject) {
        val src=info.optString("src")
        val playing=info.optBoolean("playing")
        if(media!=src) clearMedia()
        if(!playing) {
            if(retryOnResume) clearMedia()
            report("paused")
            return
        }
        if(!allowed(src) || src.substringBefore('?').endsWith(".m3u8",true)) {
            report("unsupported")
            return
        }
        val ms=info.getLong("ms")
        val speed=info.getDouble("rate").toFloat()
        if(token.isEmpty()) {
            analysis.source(src)
            token=analysis.command(JSONObject().put("op","open").put("overlay","off"),ms,speed,"playing").getString("sourceId")
            media=src
        }
        val snapshot=analysis.command(JSONObject().put("op","snapshot").put("sourceId",token),ms,speed,"playing")
        val state=snapshot.getJSONObject("status").getString("state")
        retryOnResume=state=="failed" && snapshot.getJSONObject("status").optString("errorCode")=="analysis_failed"
        report(when {
            state=="failed" -> "unsupported"
            snapshot.isNull("frame") -> "analyzing"
            else -> "playing"
        },snapshot)
    }
    override fun onHostForeground() {
        handler.post {
            if(!disposed && allowed(page)) { mView.onResume(); schedule() }
        }
    }
    override fun onHostBackground() {
        handler.post {
            if(!disposed) {
                clearMedia()
                mView.evaluateJavascript("document.querySelectorAll('video,audio').forEach(v=>v.pause())",null)
                mView.onPause()
                report("paused")
            }
        }
    }
    override fun onNetworkRevoked() {
        handler.post {
            if(!disposed) {
                clearMedia()
                mView.stopLoading()
                mView.loadUrl("about:blank")
                report("blocked")
            }
        }
    }
    override fun destroy() {
        disposed=true
        scope.unregisterMedia(this)
        clearMedia()
        mView.stopLoading()
        mView.destroy()
        super.destroy()
    }
    companion object {
        private const val PLAYER="""(function(){
          var list=document.querySelectorAll('video'), v=list[0];
          for(var i=0;i<list.length;i++){if(!list[i].paused&&!list[i].ended){v=list[i];break}}
          if(!v)return null;
          return {src:String(v.currentSrc||v.src||'').slice(0,4097),
            playing:!v.paused&&!v.ended&&!v.seeking&&v.readyState>=3,
            ms:Math.round(v.currentTime*1000),rate:v.playbackRate};
        })()"""
    }
}

class `HostWebUI$$PropsSetter` : com.lynx.tasm.behavior.ui.`LynxUI$$PropsSetter`() {
    override fun setProperty(ui:com.lynx.tasm.behavior.ui.LynxBaseUI,name:String,
                             props:com.lynx.tasm.behavior.StylesDiffMap) {
        when(name) {
            "phub-src" -> (ui as HostWebUI).navigate(props.getString(name))
            "observe-media" -> (ui as HostWebUI).observe(props.getBoolean(name,false))
            else -> super.setProperty(ui,name,props)
        }
    }
}

// Offline canvas documents have an opaque origin and no native JS interface.
@androidx.annotation.Keep
internal class GameCanvasUI(context:LynxContext, private val session:HostCapabilitySession) :
    LynxUI<WebView>(context), HostMediaPlayback {
    private var closed = false
    private var active = true
    private var ready = false
    private var loaded = false
    private var last = ""
    init { session.registerMedia(this) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun createView(context:android.content.Context) = WebView(context).apply {
        settings.apply {
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
            javaScriptEnabled = true
            setSupportMultipleWindows(true)
            mediaPlaybackRequiresUserGesture = true
        }
        webViewClient = object:WebViewClient() {
            override fun shouldOverrideUrlLoading(view:WebView,request:WebResourceRequest) = true
            override fun shouldInterceptRequest(view:WebView,request:WebResourceRequest):WebResourceResponse? {
                // Chromium also intercepts the top-level data URL created by loadData.
                if (request.isForMainFrame && request.url.scheme == "data") return null
                return WebResourceResponse("text/plain","UTF-8",403,"Denied",emptyMap(),ByteArrayInputStream(ByteArray(0)))
            }
            override fun onPageFinished(view:WebView,url:String) {
                if (closed || !loaded) return
                ready = true
                if (active) schedule() else onHostBackground()
            }
        }
    }

    fun load(document:String?) {
        if (closed || loaded || document.isNullOrBlank() || document.length > 512000) return
        loaded = true
        val policy = """<!doctype html><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">"""
        val encoded = android.util.Base64.encodeToString((policy+document).toByteArray(),android.util.Base64.NO_WRAP)
        mView.loadData(encoded,"text/html","base64")
    }

    private val poll = Runnable {
        if (!closed && active && ready) {
            mView.evaluateJavascript("window.phubSnapshot || null") { json ->
                if (!closed && active && json != null && json.length in 2..2048 && json.startsWith("{") && json != last) {
                    last = json
                    val event = LynxDetailEvent(sign,"snapshot")
                    event.addDetail("json",json)
                    mContext?.eventEmitter?.sendCustomEvent(event)
                }
                schedule()
            }
        }
    }
    private fun schedule() {
        if (closed || !active || !ready) return
        mView.removeCallbacks(poll)
        mView.postDelayed(poll,250)
    }
    override fun onHostForeground() {
        mView.post {
            if (!closed) {
                active = true
                mView.onResume()
                schedule()
            }
        }
    }
    override fun onHostBackground() {
        mView.post {
            if (!closed) {
                active = false
                mView.removeCallbacks(poll)
                mView.evaluateJavascript("window.dispatchEvent(new Event('phubpause'))",null)
                mView.onPause()
            }
        }
    }
    override fun onNetworkRevoked() {}
    override fun destroy() {
        closed = true
        session.unregisterMedia(this)
        mView.removeCallbacks(poll)
        mView.destroy()
        super.destroy()
    }
}

@androidx.annotation.Keep
class `GameCanvasUI$$PropsSetter` : com.lynx.tasm.behavior.ui.`LynxUI$$PropsSetter`() {
    override fun setProperty(ui:com.lynx.tasm.behavior.ui.LynxBaseUI,name:String,
                             props:com.lynx.tasm.behavior.StylesDiffMap) {
        if (name=="document-html") (ui as GameCanvasUI).load(props.getString(name))
        else super.setProperty(ui,name,props)
    }
}
