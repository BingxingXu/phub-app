package __PACKAGE__

import android.graphics.BitmapFactory
import android.view.View
import android.widget.ImageView
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Only trusted market metadata reaches this loader; no cookies or account token are sent. */
internal object HostCoverImages {
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()

    fun clear(view: ImageView) {
        (view.tag as? Call)?.cancel()
        view.tag = null
    }

    fun load(view: ImageView, url: String, onLoaded: (() -> Unit)? = null) {
        val call = client.hostCall(Request.Builder().url(url).get().build())
        view.tag = call
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                view.post { if (view.tag === call && view.drawable == null) view.visibility = View.GONE }
            }
            override fun onResponse(call: Call, response: Response) {
                val bitmap = runCatching { response.use {
                    val body = it.body ?: return@use null
                    if (!it.isSuccessful || body.contentLength() > 4 * 1024 * 1024) return@use null
                    val bytes = body.byteStream().use streamUse@ { stream ->
                        val out = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            if (out.size() + count > 4 * 1024 * 1024) return@streamUse null
                            out.write(buffer, 0, count)
                        }
                        out.toByteArray()
                    } ?: return@use null
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    if (bounds.outWidth !in 1..2400 || bounds.outHeight !in 1..2400 ||
                        bounds.outWidth.toLong() * bounds.outHeight > 3_000_000) return@use null
                    val options = BitmapFactory.Options().apply { inSampleSize = if (bounds.outWidth > 1200) 2 else 1 }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                } }.getOrNull()
                view.post {
                    if (view.tag === call && bitmap != null) {
                        view.setImageBitmap(bitmap)
                        view.visibility = View.VISIBLE
                        onLoaded?.invoke()
                    }
                }
            }
        })
    }
}
