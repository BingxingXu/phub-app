// Copyright (c) 2026 TikTok Pte. Ltd.
// Licensed under the Apache License, Version 2.0.
package __PACKAGE__

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

internal class HostNativeImageException(val code: String, message: String) : IOException(message)

internal data class HostNativeImageDecryption(val algorithm: String, val key: String, val iv: String) {
    init {
        if (algorithm != "aes-128-cbc" || key.length != 16 || iv.length != 16 ||
            key.any { it.code > 127 } || iv.any { it.code > 127 }) {
            throw HostNativeImageException("invalid_options", "Expected aes-128-cbc with 16-byte ASCII key and IV")
        }
    }
}

internal data class HostNativeImageOptions(val headers: Map<String, String>, val decrypt: HostNativeImageDecryption?, val session:String? = null) {
    companion object {
        fun parse(raw: String?, validateReferer: (String) -> Any = { referer ->
            val url = HostMediaUrlPolicy.validate(referer, emptySet(), true)
            // Without a scoped session resolver, literal-address referers are not accepted.
            require(':' !in url.host && !url.host.all { it.isDigit() || it == '.' })
            url
        }): HostNativeImageOptions {
            if (raw == null) return HostNativeImageOptions(emptyMap(), null)
            try {
                require(raw.length <= 8192 && raw.toByteArray(Charsets.UTF_8).size <= 8192)
                val options = JSONObject(raw)
                require(options.keys().asSequence().all { it in setOf("headers","decrypt","sessionId") })
                val network = JSONObject()
                if (options.has("headers")) network.put("headers", options.get("headers"))
                val headers = HostNetworkOptions.parse(network.toString(), validateReferer).headers
                val decrypt = if (options.has("decrypt")) {
                    val value = options.getJSONObject("decrypt")
                    require(value.keys().asSequence().all { it == "algorithm" || it == "key" || it == "iv" })
                    val algorithm = value.get("algorithm")
                    val key = value.get("key")
                    val iv = value.get("iv")
                    require(algorithm is String && key is String && iv is String)
                    HostNativeImageDecryption(algorithm, key, iv)
                } else null
                return HostNativeImageOptions(headers, decrypt,options.optString("sessionId").ifEmpty { null })
            } catch (failure: Exception) {
                if (failure is HostNativeImageException) throw failure
                throw HostNativeImageException("invalid_options", "Invalid native image options")
            }
        }
    }
}

/** Pure streaming policy; the Android caller probes dimensions before allocating a bitmap. */
internal object HostNativeImagePolicy {
    const val MAX_DOWNLOAD_BYTES = 200L * 1024 * 1024
    const val MAX_CACHE_BYTES = 256L * 1024 * 1024
    const val MAX_SOURCE_PIXELS = 100_000_000L
    const val MAX_DISPLAY_PIXELS = 4_194_304L
    const val MAX_DISPLAY_SIDE = 4096

    fun copyBounded(input: InputStream, output: OutputStream, limit: Long = MAX_DOWNLOAD_BYTES,
                    checkActive: () -> Unit = {}): Long {
        require(limit >= 0)
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            checkActive()
            val remaining = limit - total
            // Read at most one extra byte, including when the limit is already reached.
            val count = input.read(buffer, 0, if (remaining < buffer.size) remaining.toInt() + 1 else buffer.size)
            if (count < 0) return total
            if (count == 0) continue
            checkActive()
            if (count.toLong() > remaining) throw HostNativeImageException("image_too_large", "Image exceeds byte limit")
            output.write(buffer, 0, count)
            total += count
        }
    }

    fun decodeFile(source: File, target: File, options: HostNativeImageOptions,
                   checkActive: () -> Unit = {}): Long {
        require(source.canonicalFile != target.canonicalFile) { "Image source and target must differ" }
        try {
            checkActive()
            val direct = hasImageHeader(source)
            val decryption = options.decrypt
            if (!direct && decryption == null) {
                throw HostNativeImageException("image_invalid_format", "Unsupported image format")
            }
            val cipher = if (!direct) Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(decryption!!.key.toByteArray(Charsets.US_ASCII), "AES"),
                    IvParameterSpec(decryption.iv.toByteArray(Charsets.US_ASCII)))
            } else null
            val count = source.inputStream().use { sourceInput ->
                val input = if (cipher == null) sourceInput else CipherInputStream(sourceInput, cipher)
                input.use { decoded ->
                    target.outputStream().use { output -> copyBounded(decoded, output, checkActive = checkActive) }
                }
            }
            checkActive()
            if (!hasImageHeader(target)) throw HostNativeImageException("image_invalid_format", "Unsupported decrypted image format")
            return count
        } catch (failure: Exception) {
            target.delete()
            if (failure is GeneralSecurityException || failure is IOException && failure.cause is GeneralSecurityException) {
                throw HostNativeImageException("image_decryption_failed", "Image decryption failed")
            }
            throw failure
        }
    }

    private fun hasImageHeader(file: File): Boolean {
        val header = ByteArray(12)
        val count = file.inputStream().use { input ->
            var total = 0
            while (total < header.size) {
                val read = input.read(header, total, header.size - total)
                if (read < 0) break
                total += read
            }
            total
        }
        fun matches(offset: Int, vararg bytes: Int): Boolean = count >= offset + bytes.size &&
            bytes.indices.all { header[offset + it].toInt() and 255 == bytes[it] }
        return matches(0, 0xff, 0xd8, 0xff) ||
            matches(0, 137, 80, 78, 71, 13, 10, 26, 10) ||
            (matches(0, 82, 73, 70, 70) && matches(8, 87, 69, 66, 80)) ||
            matches(0, 71, 73, 70, 56, 55, 97) || matches(0, 71, 73, 70, 56, 57, 97)
    }

    fun sampleSize(width: Int, height: Int): Int {
        if (width <= 0 || height <= 0 || width.toLong() * height > MAX_SOURCE_PIXELS) {
            throw HostNativeImageException("image_dimensions_invalid", "Invalid or excessive source image dimensions")
        }
        var sample = 1
        while (true) {
            val sampledWidth = (width.toLong() + sample - 1) / sample
            val sampledHeight = (height.toLong() + sample - 1) / sample
            if (sampledWidth <= MAX_DISPLAY_SIDE && sampledHeight <= MAX_DISPLAY_SIDE &&
                sampledWidth * sampledHeight <= MAX_DISPLAY_PIXELS) return sample
            sample *= 2
        }
    }
}
