package __PACKAGE__

import android.net.Uri
import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLConnection
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loopback-only HTTP server for an already verified release directory.
 *
 * Loading the cached bundle over HTTP (instead of file://) keeps Lynx's relative asset
 * resolution and exercises the same independent-resource path as a real distribution
 * host. The socket binds explicitly to 127.0.0.1; no remote interface is exposed.
 */
internal class VerifiedAssetServer private constructor(
    private val root: File,
    private val socket: ServerSocket,
    private val pathPrefix: String,
) {
    private val closed = AtomicBoolean(false)
    private val workers: ExecutorService = Executors.newFixedThreadPool(4) { runnable ->
        Thread(runnable, "workbench-verify-http").apply { isDaemon = true }
    }

    val port: Int = socket.localPort

    init {
        Thread({ acceptLoop() }, "workbench-verify-http-accept").apply { isDaemon = true }.start()
    }

    private fun acceptLoop() {
        while (!closed.get()) {
            val client = try {
                socket.accept()
            } catch (error: IOException) {
                if (closed.get()) return
                Log.w(TAG, "local asset accept failed: ${error.message}")
                try {
                    Thread.sleep(50)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
                continue
            }
            try {
                workers.execute { handle(client) }
            } catch (_: RejectedExecutionException) {
                try {
                    client.close()
                } catch (_: IOException) {
                    // The server is stopping.
                }
            }
        }
    }

    private fun handle(client: Socket) {
        client.use {
            it.soTimeout = 5000
            try {
                val input = BufferedInputStream(it.getInputStream())
                val output = it.getOutputStream()
                val requestLine = readLine(input, 8192) ?: return
                val parts = requestLine.split(' ')
                if (parts.size != 3) {
                    respond(output, 400, "bad request")
                    return
                }
                val method = parts[0]
                if (method != "GET" && method != "HEAD") {
                    respond(output, 405, "method not allowed")
                    return
                }

                var headerCount = 0
                while (true) {
                    val line = readLine(input, 8192) ?: break
                    if (line.isEmpty()) break
                    if (++headerCount > 100) {
                        respond(output, 431, "request header fields too large")
                        return
                    }
                }

                val target = parts[1]
                if (!target.startsWith("/")) {
                    respond(output, 404, "not found")
                    return
                }
                val rawPath = target.substringBefore('?')
                val decoded = try {
                    Uri.decode(rawPath)
                } catch (_: IllegalArgumentException) {
                    respond(output, 400, "bad path")
                    return
                }
                if (!decoded.startsWith(pathPrefix)) {
                    respond(output, 404, "not found")
                    return
                }
                val relative = decoded.removePrefix(pathPrefix)
                val segments = relative.split('/')
                if (relative.isEmpty() || segments.any { it.isEmpty() || it == "." || it == ".." }) {
                    respond(output, 404, "not found")
                    return
                }

                val canonicalRoot = root.canonicalFile
                val file = File(canonicalRoot, segments.joinToString(File.separator)).canonicalFile
                if (!file.path.startsWith(canonicalRoot.path + File.separator) || !file.isFile) {
                    respond(output, 404, "not found")
                    return
                }

                respondFile(output, file, method == "HEAD")
            } catch (error: IOException) {
                Log.w(TAG, "local asset request failed: ${error.message}")
            } catch (error: Throwable) {
                Log.w(TAG, "local asset server error: ${error.message}")
            }
        }
    }

    private fun respondFile(output: OutputStream, file: File, head: Boolean) {
        val length = file.length()
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ").append(contentType(file)).append("\r\n")
            append("Content-Length: ").append(length).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        if (!head) {
            FileInputStream(file).use { input -> input.copyTo(output, 64 * 1024) }
        }
        output.flush()
    }

    private fun respond(output: OutputStream, status: Int, message: String) {
        val body = message.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
            append("Content-Type: text/plain; charset=utf-8\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun readLine(input: InputStream, limit: Int): String? {
        val output = ByteArrayOutputStream()
        while (true) {
            val byte = input.read()
            if (byte < 0) {
                return if (output.size() == 0) null else output.toString("UTF-8")
            }
            if (byte == '\n'.code) break
            if (byte != '\r'.code) {
                output.write(byte)
                if (output.size() > limit) throw IOException("header line too long")
            }
        }
        return output.toString("UTF-8")
    }

    private fun contentType(file: File): String {
        if (file.name.endsWith(".bundle")) return "application/octet-stream"
        URLConnection.guessContentTypeFromName(file.name)?.let { return it }
        return when (file.extension.lowercase()) {
            "js", "mjs" -> "text/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "wasm" -> "application/wasm"
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            else -> "application/octet-stream"
        }
    }

    private fun reason(status: Int): String = when (status) {
        400 -> "Bad Request"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        431 -> "Request Header Fields Too Large"
        else -> "Error"
    }

    fun stop() {
        if (!closed.compareAndSet(false, true)) return
        try {
            socket.close()
        } catch (_: IOException) {
            // Already closed.
        }
        workers.shutdownNow()
    }

    companion object {
        private const val TAG = "WorkBenchVerify"
        private val LOCK = Any()

        @Volatile
        private var active: VerifiedAssetServer? = null

        /** Starts (or replaces) the loopback server and returns its base URL, ending in '/'. */
        fun start(root: File): String {
            if (!root.isDirectory) throw IllegalArgumentException("verified asset root is not a directory")
            val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            val prefix = "/${UUID.randomUUID()}/"
            val server = VerifiedAssetServer(root, socket, prefix)
            val previous = synchronized(LOCK) {
                val old = active
                active = server
                old
            }
            previous?.stop()
            Log.i(TAG, "verified asset server listening on 127.0.0.1:${server.port}")
            return "http://127.0.0.1:${server.port}$prefix"
        }
    }
}
