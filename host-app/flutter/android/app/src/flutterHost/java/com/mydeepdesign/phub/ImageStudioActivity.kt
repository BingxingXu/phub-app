package com.mydeepdesign.phub

import android.app.Activity
import androidx.lifecycle.lifecycleScope
import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Runs only in the main process. No caller-supplied URI, credential or photo crosses this Intent. */
class ImageStudioActivity : FlutterFragmentActivity() {
    private var stopWatching: (() -> Unit)? = null
    private var pending: HostChatCall? = null
    override fun getDartEntrypointFunctionName() = "imageStudioMain"
    override fun configureFlutterEngine(engine: FlutterEngine) {
        super.configureFlutterEngine(engine)
        val store = HostSessionStore(this)
        val user = store.load()?.userId
        if (intent.getStringExtra("owner") != user) { finish(); return }
        stopWatching = store.watchAccount(user) { pending?.cancel(); finish() }
        val auth = hostClientConfig.takeIf { it.configured && user != null }?.let {
            HostAuthClient(requireNotNull(it.authOrigin), it.authKey, store).apply { restore() }
        }
        MethodChannel(engine.dartExecutor.binaryMessenger, "phub/image-studio/v1").setMethodCallHandler { call, reply ->
            when (call.method) {
                "request" -> reply.success(mapOf("source" to intent.getStringExtra("source"),
                    "request" to intent.getStringExtra("request"), "cloud" to (auth != null)))
                "close" -> {
                    if (call.arguments == true) setResult(Activity.RESULT_OK)
                    reply.success(null)
                    finish()
                }
                "submit" -> {
                    if (user == null || auth == null || user != store.load()?.userId) {
                        reply.error("unauthorized",null,null)
                        return@setMethodCallHandler
                    }
                    if (pending != null || isFinishing || !hasWindowFocus()) {
                        reply.error("busy",null,null)
                        return@setMethodCallHandler
                    }
                    val op = call.argument<String>("action")
                    val mime = call.argument<String>("contentType")
                    val body = call.argument<ByteArray>("body")
                    if (op == null || mime == null || body == null) {
                        reply.error("invalid",null,null)
                        return@setMethodCallHandler
                    }
                    val task = HostChatCall()
                    pending = task
                    lifecycleScope.launch {
                        try {
                            val data = withContext(Dispatchers.IO) {
                                auth.forUser(user) { jwt ->
                                    check(store.load()?.userId == user)
                                    HostNewApi.shared.studio(jwt,task,op,mime,body)
                                }
                            }
                            if (!isFinishing && user == store.load()?.userId) reply.success(data)
                            else reply.error("closed",null,null)
                        } catch (e: Exception) {
                            val code = when (e) {
                                is java.io.InterruptedIOException -> "timeout"
                                is HostNewApi.StudioRejected -> "http_${e.status}"
                                else -> "model_failed"
                            }
                            if (!isDestroyed) reply.error(code,null,null)
                        } finally { pending = null }
                    }
                }
                else -> reply.notImplemented()
            }
        }
    }
    override fun onDestroy() {
        pending?.cancel()
        stopWatching?.invoke()
        super.onDestroy()
    }
}
