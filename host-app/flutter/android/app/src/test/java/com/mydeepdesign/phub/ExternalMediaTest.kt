package com.mydeepdesign.phub

import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class ExternalMediaTest {
    @Test fun exactHosts() {
        fun read(host:String) = ExternalMedia.hosts(JSONObject().put("mediaHosts",JSONArray().put(host)))
        assertEquals(setOf("cdn.example.com"),read("cdn.example.com"))
        for (host in listOf("localhost","evil.local","*.example.com","x.org;","192.168.0.1"))
            assertTrue(runCatching { read(host) }.isFailure)
    }
    @Test fun historicalPolicyIsReadOnlyAndCannotOverrideExplicitGrants() {
        val hash = "e".repeat(64)
        val bucket = "https://minx.oss-cn-shanghai.aliyuncs.com/videoforge/"
        val address = bucket+"interactive-games/g/releases/v/assets/$hash.mp4"
        val sealed = bucket+"phub/vf-direct/$hash/$hash"
        val signed = "https://0123456789abcdef0123456789abcdef.r2.cloudflarestorage.com/private/videoforge/phub/file?sig=1"
        val installed = javaClass.getResource("/legacy-storage.json") != null
        fun legacy(url: String, method: String) =
            runCatching { ResourceGrant.authorize(JSONObject().put("url",url),method) }.isSuccess
        assertEquals(installed,runCatching { ResourceGrant.external(null,address,hash,9) }.isSuccess)
        assertEquals(installed, legacy(sealed, "GET"))
        assertEquals(installed, legacy(signed, "PUT"))
        for (other in listOf(sealed+"?token=x",sealed.replace("minx","other"),signed.replace("phub","other")))
            assertFalse(legacy(other,"GET"))
        assertFalse(legacy(sealed,"PUT"))
        assertFalse(legacy(address,"GET"))
        assertTrue(runCatching {
            ResourceGrant.authorize(JSONObject().put("url",signed).put("expires",0),"GET")
        }.isFailure)
    }
    @Test fun exactPlatformGrantOnly() {
        val hash = "a".repeat(64)
        val path = "/approved/v1/$hash.mp4"
        val url = "https://cdn.example.com$path"
        val now = System.currentTimeMillis()/1000
        fun grant() = JSONObject().put("origin","https://cdn.example.com").put("path",path)
            .put("method","GET").put("expires",now+120).put("bytes",123)
        fun accepts(address:String=url, scope:JSONObject=grant(), digest:String=hash) =
            runCatching { ResourceGrant.external(scope,address,digest,123) }.isSuccess
        assertTrue(accepts())
        for (other in listOf(url+"?token=x",url.replace("cdn","other"),url.replace("v1",".."),
            url.replace("https","http"),url+"#fragment",url.replace("cdn","user@cdn"),url.replace(".com/",".com:443/")))
            assertFalse(accepts(other))
        assertFalse(accepts(digest="b".repeat(64)))
        for (bad in listOf(grant().put("expires",now-1),grant().put("expires",now+600),
            grant().put("method","PUT"),grant().put("bytes",124),JSONObject()))
            assertFalse(accepts(scope=bad))
        assertFalse(accepts("https://127.0.0.1$path",grant().put("origin","https://127.0.0.1")))
        val upload = grant().put("method","PUT").put("url",url+"?sig=1")
        ResourceGrant.authorize(upload, "PUT", 123)
        assertTrue(runCatching { ResourceGrant.authorize(upload, "PUT", 124) }.isFailure)
        assertTrue(runCatching { ResourceGrant.authorize(upload, "GET") }.isFailure)
    }
}
