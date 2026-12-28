package __PACKAGE__

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import androidx.activity.ComponentActivity

internal fun readHostAvatar(activity: ComponentActivity, uri: Uri): Bitmap {
    require(uri.scheme == "content")
    val resolver = activity.contentResolver
    val bitmap = if (Build.VERSION.SDK_INT >= 28) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize((maxOf(info.size.width, info.size.height) / 768).coerceAtLeast(1))
        }
    } else {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize > 1024) opts.inSampleSize *= 2
        opts.inJustDecodeBounds = false
        requireNotNull(resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) })
    }
    return ThumbnailUtils.extractThumbnail(bitmap, 256, 256)
}
