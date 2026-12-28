package com.mydeepdesign.phub

import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** Guest playback only. Tunnel encrypted bytes without inspecting or logging TLS. */
internal class PlaybackProxy(private val socks: Boolean) : Closeable {
    private val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val destinations = ConcurrentHashMap.newKeySet<String>()
    val address = (if (socks) "socks5://" else "http://") + "127.0.0.1:${server.localPort}"

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val client = try { server.accept() } catch (_: IOException) { break }
                thread(isDaemon = true) {
                    client.use {
                        Socket().use { upstream ->
                            sockets.add(client)
                            sockets.add(upstream)
                            try {
                                if (!server.isClosed) tunnel(client, upstream)
                            } catch (_: IOException) {
                                // Player cancellation also closes an active tunnel.
                            } finally {
                                sockets.remove(client)
                                sockets.remove(upstream)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun tunnel(client: Socket, upstream: Socket) {
        client.soTimeout = 15000
        val input = DataInputStream(client.getInputStream())
        val output = client.getOutputStream()
        val host = if (socks) {
            if (input.read() != 5 || 0 !in List(input.readUnsignedByte()) { input.read() }) return
            output.write(byteArrayOf(5, 0))
            if (input.readInt() != 0x05010003) return // CONNECT with remote hostname
            val name = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
            if (input.readUnsignedShort() != 443) return
            name.toString(Charsets.US_ASCII)
        } else {
            val header = StringBuilder()
            while (!header.endsWith("\r\n\r\n")) {
                if (header.length >= 8192) return
                header.append(input.readUnsignedByte().toChar())
            }
            Regex("""CONNECT ([a-z0-9.-]+):443 HTTP/1\.1""")
                .matchEntire(header.toString().substringBefore("\r\n"))?.groupValues?.get(1) ?: return
        }
        if (host !in setOf("api.bilibili.com", "www.bilibili.com", "i0.hdslb.com", "i1.hdslb.com", "i2.hdslb.com") &&
            !Regex("""[a-z0-9.-]+\.bilivideo\.com""").matches(host)) return
        upstream.connect(InetSocketAddress(host, 443), 10000)
        destinations.add(host)
        output.write(if (socks) byteArrayOf(5,0,0,1,127,0,0,1,0,0)
            else "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
        client.soTimeout = 0
        thread(isDaemon = true) {
            try { input.copyTo(upstream.getOutputStream()) } catch (_: IOException) { }
            finally { upstream.close() }
        }
        upstream.getInputStream().copyTo(output)
    }

    fun verify() {
        check("api.bilibili.com" in destinations)
        check(destinations.any { it.endsWith(".bilivideo.com") })
    }

    override fun close() {
        server.close()
        sockets.forEach { it.close() }
    }
}
