package __PACKAGE__

import java.io.*
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.nio.ByteBuffer
import okio.buffer
import okio.source
import okio.ByteString.Companion.decodeBase64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import okhttp3.Response
import org.json.JSONObject

/** The signed URL is the only credential on the second connection. */
internal object HostDirectStorage {
    const val HEADER = "X-Phub-Direct"
    private val magic = "PHUBOSS1".toByteArray()

    // Verify each 64 KiB record before exposing its plaintext. Mandatory empty
    // final record prevents truncation. A cached episode concatenates objects.
    private fun plain(ticket: JSONObject, input: DataInputStream, shared: Boolean): InputStream {
        val key = SecretKeySpec(requireNotNull(ticket.getString("secret").decodeBase64()).toByteArray(), "AES")
        val path = (ticket.getString("key") + "\u0000").toByteArray()
        require(ByteArray(8).also(input::readFully).contentEquals(magic))
        val nonce = ByteArray(12)
        input.readFully(nonce, 0, 8)
        return object : InputStream() {
            var counter = 0
            var chunk = ByteArrayInputStream(ByteArray(0))
            var finished = false
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (finished) return -1
                if (chunk.available() == 0) {
                    val n = input.readInt()
                    require(n in 0..65536)
                    ByteBuffer.wrap(nonce).putInt(8, counter)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
                    cipher.updateAAD(path)
                    cipher.updateAAD(ByteBuffer.allocate(8).putInt(counter++).putInt(n).array())
                    val bytes = cipher.doFinal(ByteArray(n + 16).also(input::readFully))
                    if (n == 0) {
                        require(shared || input.read() == -1)
                        finished = true
                        return -1
                    }
                    chunk = ByteArrayInputStream(bytes)
                }
                return chunk.read(b, off, len)
            }
            override fun close() { if (!shared) input.close() }
        }
    }

    fun stream(plan: JSONObject, cached: File? = null): InputStream {
        val items = plan.getJSONArray("objects")
        require(items.length() in 1..256)
        val local = cached?.let { DataInputStream(it.inputStream().buffered()) }
        return object : InputStream() {
            var index = 0
            var current: InputStream? = null
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                while (true) {
                    if (current == null) {
                        if (index == items.length()) {
                            require(local == null || local.read() == -1)
                            return -1
                        }
                        val ticket = items.getJSONObject(index++)
                        val url = ResourceGrant.authorize(ticket, "GET")
                        val bytes = if (ticket.has("bytes")) ticket.getLong("bytes").also { require(it > 0) } else null
                        val input = local ?: DataInputStream(ResourceGrant.fetch(url, bytes).buffered())
                        try {
                            current = if (ticket.has("secret")) plain(ticket, input, local != null) else input
                        } catch (error: Exception) {
                            input.close()
                            throw error
                        }
                    }
                    val n = checkNotNull(current).read(b, off, len)
                    if (n >= 0) return n
                    current?.close()
                    current = null
                }
            }
            override fun close() {
                try { current?.close() } finally { local?.close() }
            }
        }
    }

    fun upload(ticket: JSONObject, data: ByteArray) {
        val key = SecretKeySpec(requireNotNull(ticket.getString("secret").decodeBase64()).toByteArray(), "AES")
        val nonce = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
        val path = (ticket.getString("key") + "\u0000").toByteArray()
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.write(magic)
            out.write(nonce, 0, 8)
            var i = 0
            while (true) {
                val offset = minOf(i * 65536, data.size)
                val n = minOf(65536, data.size - offset)
                ByteBuffer.wrap(nonce).putInt(8, i)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
                cipher.updateAAD(path)
                cipher.updateAAD(ByteBuffer.allocate(8).putInt(i++).putInt(n).array())
                out.writeInt(n)
                out.write(cipher.doFinal(data, offset, n))
                if (n == 0) break
            }
        }
        val url = ResourceGrant.authorize(ticket, "PUT", bytes.size().toLong())
        ResourceGrant.put(Request.Builder().url(url).header("If-None-Match", "*")
            .put(bytes.toByteArray().toRequestBody()).build())
    }

    // Chunked responses have no declared size. Bound the actual bytes too.
    fun readPlan(input: InputStream): JSONObject = input.source().buffer().use { source ->
        require(!source.request((1L shl 20) + 1))
        JSONObject(source.readUtf8())
    }

    fun body(response: Response, limit: Long): InputStream {
        val body = checkNotNull(response.body)
        if (response.header(HEADER) == "1") {
            val issuer = response.request.url
            val platform = requireNotNull(hostClientConfig.releaseOrigin)
            require(issuer.isHttps && issuer.host == platform.host && issuer.port == platform.port)
            require(body.contentLength() <= 1024 * 1024)
            return stream(readPlan(body.byteStream()))
        }
        require(body.contentLength() <= limit)
        return body.byteStream()
    }
}
