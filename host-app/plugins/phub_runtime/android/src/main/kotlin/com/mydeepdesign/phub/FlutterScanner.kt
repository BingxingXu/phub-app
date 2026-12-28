package com.mydeepdesign.phub

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import java.util.UUID
import java.util.WeakHashMap

/** Only decoded native images reach the verifier. There is no URL or token argument on this channel. */
internal class FlutterScanner(
    private val activity: HostFlutterActivity,
    private val owner: HostOwner,
    private val auth: HostAuthClient?,
    private val current: () -> Boolean,
) : DefaultLifecycleObserver {
    private val launcher = FlutterScannerLaunch(activity, owner, auth, current)
    private var preview: Preview? = null
    private var closed = false
    private var capture: CompletableDeferred<String>? = null
    private var pending: CompletableDeferred<*>? = null
    private var serial = 0

    private inner class Preview(context: Context, val id: Int) : PlatformView {
        var running = false
        val camera = DecoratedBarcodeView(context).apply {
            statusView.visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
            barcodeView.addStateListener(object : CameraPreview.StateListener {
                override fun previewSized() = Unit
                override fun previewStarted() = Unit
                override fun previewStopped() = Unit
                override fun cameraClosed() = Unit
                override fun cameraError(error: Exception) {
                    if (preview === this@Preview && running) {
                        capture?.completeExceptionally(BusinessFailure("camera_unavailable"))
                    }
                }
            })
        }
        override fun getView(): View = camera

        fun resume() {
            val waiter = capture ?: return
            if (running || !waiter.isActive || !foreground() || !current()) return
            if (!permitted()) {
                waiter.completeExceptionally(BusinessFailure("camera_denied"))
                return
            }
            try {
                running = true
                camera.decodeSingle { result ->
                    if (running && foreground() && preview === this && capture === waiter) {
                        waiter.complete(result.text)
                    }
                }
                camera.resume()
            } catch (_: Exception) {
                waiter.completeExceptionally(BusinessFailure("camera_unavailable"))
            }
        }

        fun pause() {
            if (!running) return
            running = false
            camera.pause()
        }

        override fun dispose() {
            if (preview === this) {
                stop()
                preview = null
            }
        }
    }

    fun registerPreview(engine: FlutterEngine) {
        activity.lifecycle.addObserver(this)
        engine.platformViewsController.registry.registerViewFactory("phub/qr-preview",
            object : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
                override fun create(context: Context, viewId: Int, args: Any?): PlatformView {
                    preview?.dispose()
                    return Preview(context, viewId).also { preview = it }
                }
            })
    }

    private fun permitted() =
        activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun foreground() = !closed && !activity.isFinishing && !activity.isDestroyed &&
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    override fun onPause(owner: LifecycleOwner) { preview?.pause() }

    override fun onResume(owner: LifecycleOwner) {
        preview?.resume()
        val user = this.owner.signedIn ?: return
        val url = takeContinuation(activity.taskId, user) ?: return
        activity.lifecycleScope.launch {
            if (foreground() && current()) runCatching { launcher.open(url) }
        }
    }

    private fun stop() {
        serial++
        capture?.cancel()
        capture = null
        preview?.pause()
        pending?.cancel()
        pending = null
    }

    fun dispose() {
        closed = true
        activity.lifecycle.removeObserver(this)
        preview?.dispose()
        stop()
    }

    private suspend fun <I, O> request(contract: ActivityResultContract<I, O>, input: I): O {
        val result = CompletableDeferred<O>()
        pending = result
        val picker = activity.activityResultRegistry.register("scan-" + UUID.randomUUID(), contract) {
            result.complete(it)
        }
        try {
            picker.launch(input)
            return result.await()
        } finally {
            picker.unregister()
            if (pending === result) pending = null
        }
    }

    private fun checkAttempt(attempt: Int) {
        if (closed || !current()) throw BusinessFailure("account_changed")
        if (serial != attempt) throw BusinessFailure("cancelled")
    }

    private suspend fun camera(attempt: Int, viewId: Any?): String {
        val view = preview?.takeIf { it.id == viewId } ?: throw BusinessFailure("camera_unavailable")
        if (!permitted() && !request(ActivityResultContracts.RequestPermission(), Manifest.permission.CAMERA)) {
            throw BusinessFailure("camera_denied")
        }
        checkAttempt(attempt)
        val waiter = CompletableDeferred<String>()
        capture = waiter
        try {
            view.resume()
            return waiter.await()
        } finally {
            if (capture === waiter) {
                capture = null
                view.pause()
            }
        }
    }

    private suspend fun album(attempt: Int): String {
        val uri = request(ActivityResultContracts.PickVisualMedia(),
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            ?: throw BusinessFailure("cancelled")
        checkAttempt(attempt)
        return withContext(Dispatchers.IO) {
            try { decodeImage(uri) }
            catch (_: Exception) { throw BusinessFailure("qr_missing") }
        }
    }

    private fun decodeImage(uri: Uri): String {
        require(uri.scheme == "content")
        val resolver = activity.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        require(bounds.outWidth > 0 && bounds.outHeight > 0)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
        val image = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: error("image")
        try {
            require(image.width in 1..2049 && image.height in 1..2049)
            val pixels = IntArray(image.width * image.height)
            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            return MultiFormatReader().decode(
                BinaryBitmap(HybridBinarizer(RGBLuminanceSource(image.width, image.height, pixels))),
                mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                    DecodeHintType.TRY_HARDER to true),
            ).text
        } finally {
            image.recycle()
        }
    }

    suspend fun call(args: Map<*, *>): Map<String, Any?> {
        val action = args["action"]
        if (action == "stop") {
            stop()
            clearLogin(activity)
            return emptyMap()
        }
        if (!foreground() || !current() || auth == null) throw BusinessFailure("unavailable")
        if (action != "camera" && action != "album") throw BusinessFailure("invalid")
        stop()
        val attempt = serial
        val raw = if (action == "camera") camera(attempt, args["view"]) else album(attempt)
        checkAttempt(attempt)
        val url = scanManifest(raw, hostClientConfig.releaseOrigin ?: throw BusinessFailure("unavailable"))
        if (!foreground()) throw BusinessFailure("foreground_required")
        val signIn = if (DebugBundleVerifier.isDevelopmentManifest(url) && owner.signedIn == null) true
            else launcher.open(url)
        checkAttempt(attempt)
        if (signIn) {
            if (owner.signedIn != null) throw BusinessFailure("session_expired")
            waitForLogin(activity, url)
        }
        return mapOf("state" to if (signIn) "login" else "opened")
    }

    // A scoped login replaces the Flutter engine. Retain only one pending native
    // request for that task and that successful login, in memory for two minutes.
    companion object {
        private class Pending(val url: HttpUrl, val expiry: Long, val user: String? = null)
        private val waiting = WeakHashMap<HostFlutterActivity, Pending>()
        private val ready = mutableMapOf<Int, Pending>()
        private const val LIFETIME = 120_000L

        @Synchronized private fun waitForLogin(activity: HostFlutterActivity, url: HttpUrl) {
            waiting[activity] = Pending(url, SystemClock.elapsedRealtime() + LIFETIME)
        }

        @Synchronized private fun clearLogin(activity: HostFlutterActivity) { waiting.remove(activity) }

        @Synchronized fun signedIn(activity: HostFlutterActivity, task: Int, user: String) {
            val pending = waiting.remove(activity) ?: return
            if (pending.expiry <= SystemClock.elapsedRealtime()) return
            val entry = Pending(pending.url, pending.expiry, user)
            ready[task] = entry
            Handler(Looper.getMainLooper()).postDelayed({
                synchronized(this) { if (ready[task] === entry) ready.remove(task) }
            }, LIFETIME)
        }

        @Synchronized private fun takeContinuation(task: Int, user: String): HttpUrl? =
            ready.remove(task)?.takeIf { it.user == user && it.expiry > SystemClock.elapsedRealtime() }?.url
    }
}
