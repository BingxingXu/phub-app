package com.mydeepdesign.phub

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class HostProxyTest {
    @Test fun largePublicDnsAnswersStayBoundedAndUnsafeTailsFailClosed() {
        val host = "api.example.com"
        val addresses = (1..20).map { InetAddress.getByName("120.240.224.$it") }
        fun resolve(answers: List<InetAddress>) = AllowlistDns(setOf(host), resolver = object : Dns {
            override fun lookup(hostname: String) = answers
        }).lookup(host)
        assertEquals(addresses.take(16), resolve(addresses))
        assertThrows(java.net.UnknownHostException::class.java) {
            resolve(addresses + InetAddress.getByName("127.0.0.1"))
        }
    }

    @Test fun proxySchemesAndInvalidEndpoints() {
        assertEquals(java.net.Proxy.Type.HTTP, HostNetworkProxy(true, "127.0.0.1:7890").requireProxy().type())
        assertEquals(java.net.Proxy.Type.SOCKS, HostNetworkProxy(true, "socks5://localhost:1080").requireProxy().type())
        for (address in listOf("proxy:0", "host:65536", "http://user@host:123", "http://host:88/path", "file://host:80")) {
            assertFalse(HostNetworkProxy(true, address).available)
        }
    }

    @Test fun existingClientsFollowTheSwitchOnEachNewCall() {
        val loopback = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 3, loopback).use { server ->
            server.soTimeout = 5000
            val lines = FutureTask {
                List(3) {
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        val first = socket.getInputStream().bufferedReader().readLine()
                        socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        first
                    }
                }
            }
            Thread(lines).start()
            val client = OkHttpClient.Builder().dns(object : Dns {
                override fun lookup(hostname: String) = listOf(loopback)
            }).build()
            val address = "127.0.0.1:${server.localPort}"
            val url = "http://example.invalid:${server.localPort}/test"
            val request = Request.Builder().url(url).build()
            for (enabled in listOf(false, true, false)) {
                val config = HostNetworkProxy(enabled, address)
                val call = config.newCall(client, request)
                assertSame(config, call.request().tag(HostNetworkProxy::class.java))
                call.execute().use { assertTrue(it.isSuccessful) }
            }
            val direct = "GET /test HTTP/1.1"
            assertEquals(listOf(direct, "GET $url HTTP/1.1", direct), lines.get())
            assertThrows(IOException::class.java) {
                HostNetworkProxy(true, null).newCall(client, request).execute().close()
            }
        }
    }
}
