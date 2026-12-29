package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VideoClearKeyTest {
    @Test fun absentNativeBackendDoesNotAdvertiseAnyDecryption() {
        assertFalse(HostClearKeySession.supported)
        assertFalse("mediaDecrypt" in HostDirectPolicy.capabilities)
        assertFalse("clearKey" in HostDirectPolicy.capabilities)
    }

    @Test fun boundedRequestHeadersRemainSeparateFromMediaAndCredentials() {
        fun options(headers:Map<String,Any>) = HostNetworkOptions.parse(
            JSONObject().put("headers",JSONObject(headers)).toString()) { require(it == "https://example.org/") }
        val headers = listOf("Accept","Accept-Language","User-Agent","X-Requested-With","Content-Type",
            "X-Khronos","X-Helios","X-Medusa","X-SS-Stub","X-SS-Req-Ticket","X-Gorgon",
            "X-Argus","X-Ladon","X-XS-From-Web","X-SS-DP","X-Tt-Request-Tag","X-Tt-Store-Region",
            "X-Tt-Store-Region-Src","X-VC-BDturing-Sdk-Version","Lc","Sdk-Version","X-Reading-Request",
            "Content-Encoding").associateWith { "unit" } + ("Referer" to "https://example.org/")
        assertEquals(24,options(headers + ("X-Medusa" to "a".repeat(4096))).headers.size)
        for (name in listOf("Cookie","Authorization","Host","Range","Connection","X-Unknown","X-Helios\r","X-Helioſ")) {
            assertThrows(IllegalArgumentException::class.java) { options(mapOf(name to "text")) }
        }
        for (bad in listOf(mapOf("LC" to "1","Lc" to "2"),mapOf("LC" to "a".repeat(4097)),
            mapOf("LC" to "a\nb"),mapOf("Lc" to 9),mapOf("Referer" to "https://bad.org/"),
            headers.keys.take(4).associateWith { "A".repeat(4096) })) {
            assertThrows(IllegalArgumentException::class.java) { options(bad) }
        }
    }
}
