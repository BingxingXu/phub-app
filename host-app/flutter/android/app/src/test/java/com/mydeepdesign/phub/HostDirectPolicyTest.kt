package com.mydeepdesign.phub

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HostDirectPolicyTest {
    private val policy = HostDirectPolicy
    private val stream = "https://cdn.example.org/file.mp4".toHttpUrl()

    @Test fun statusHasOnlyIntegerCodesAndRejectsCredentials() {
        val payload = """{"code":0,"data":{"code":1,"url":"https://api.example.org?a=1&token=PRIVATE","refresh_token":"PRIVATE"}}"""
        val safe = JSONObject(policy.safeBody(payload, true, emptyList()))
        assertEquals(2, safe.length())
        assertEquals(1, safe.getJSONObject("data").length())
        assertEquals(1, safe.getJSONObject("data").getInt("code"))
        assertTrue(runCatching { policy.safeBody(payload, false, emptyList()) }.isFailure)
        assertTrue(runCatching { policy.safeBody("""{"code":"SECRET"}""", true, emptyList()) }.isFailure)
        assertTrue(runCatching { policy.safeBody("echo: testing1234", false, listOf("testing1234")) }.isFailure)
    }

    @Test fun numericUserIdIsPublicOnlyInTypedIdentityFields() {
        val cookie = listOf("ExampleUserID" to "123456789")
        val profile = """{"data":{"mid":123456789,"isLogin":true}}"""
        assertEquals(profile, policy.checkedResponse(profile, false, cookie))
        for (body in listOf("""{"mid":"123456789"}""", """{"other":123456789}""",
                """{"refresh_token":123456789}""", """{"url":"?x=123456789"}""", "123456789")) {
            assertThrows(IllegalArgumentException::class.java) { policy.checkedResponse(body, false, cookie) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            policy.checkedResponse(profile, false, cookie + ("session" to "123456789"))
        }
    }

    @Test fun projectedResponseNeverExposesCredentialFieldsOrCookieEchoes() {
        val credentials = listOf("ExampleUserID" to "123456789", "session" to "private-value")
        val raw = """{"code":0,"data":{"profile_id":123456789,"text":"private-value","token":"secret","items":[{"name":"ok"}]}}"""
        assertThrows(IllegalArgumentException::class.java) { policy.checkedResponse(raw,false,credentials) }
        val clean = JSONObject(policy.projectResponse(raw,listOf("code","data.items"),credentials))
        assertEquals(1,clean.getJSONObject("data").length())
        assertEquals("ok",clean.getJSONObject("data").getJSONArray("items").getJSONObject(0).getString("name"))
        for (path in listOf("data.profile_id","data.text","data.token","data")) {
            assertThrows(IllegalArgumentException::class.java) { policy.projectResponse(raw,listOf(path),credentials) }
        }
    }

    @Test fun signedLinkBecomesOpaqueWithoutExportingItsQueryOrSiblingFields() {
        val raw = """{"data":{"id":123456789,"items":[{"name":"one","token":"hidden","link":"//cdn.example.org/a?auth_key=signed-value"}]}}"""
        val fields = listOf("data.items.name","data.items.link")
        val cookies = listOf("ExampleUserID" to "123456789")
        val clean = policy.projectResponse(raw, fields, cookies, fields.last()) { url ->
            assertEquals("cdn.example.org",url.host)
            "opaque"
        }
        assertTrue(clean.contains("opaque") && clean.contains("one"))
        assertFalse(clean.contains("signed-value") || clean.contains("hidden") || clean.contains("123456789"))
        assertThrows(IllegalArgumentException::class.java) {
            policy.projectResponse(raw.replace("signed-value","123456789"), fields, cookies, fields.last()) { "bad" }
        }
        assertFalse(policy.projectResponse(raw.replace("//cdn","http://cdn"), fields, cookies, fields.last()) { "bad" }.contains("bad"))
    }

    @Test fun projectionRequiresTextGroupAndBoundedPaths() {
        fun options(extra:String) = HostNetworkOptions.parse("""{"sessionId":"ng:test","responseFields":["data.items"]$extra}""") {}
        assertEquals(listOf("data.items"),options("").responseFields)
        assertThrows(IllegalArgumentException::class.java) { options(""","responseType":"base64"""") }
        assertThrows(IllegalArgumentException::class.java) { HostNetworkOptions.parse("""{"responseFields":["a"]}""") {} }
        assertThrows(IllegalArgumentException::class.java) { HostNetworkOptions.parse("""{"sessionId":"ng:test","responseFields":["data.*"]}""") {} }
    }

    @Test fun mediaScopeNeverTreatsSuffixAsAUserGrant() {
        val manifest = JSONObject("""{"mediaDomains":["*.example.org"]}""")
        assertTrue(policy.mediaAllowed(manifest, stream))
        for (host in listOf("example.org", "badexample.org", "cdn.example.org.evil.net", "127.0.0.1", "cdn.example.org:444")) {
            assertFalse(policy.mediaAllowed(manifest, "https://$host".toHttpUrl()))
        }
        assertFalse(policy.mediaAllowed(JSONObject("""{"mediaDomains":["*.org"]}"""), stream))
        assertFalse(policy.mediaAllowed(null, "https://user@example.org".toHttpUrl()))
    }

    @Test fun rotatingMediaNodesStayScopedAcrossRedirects() {
        val manifest = JSONObject("""{"mediaDomains":["*.bilivideo.com"]}""")
        val source = "https://cn-gdjm-cm-01-01.bilivideo.com/file.mp4".toHttpUrl()
        val mirror = policy.redirect(source, "//cn-gdjm-cm-01-03.bilivideo.com/other", 0)
        assertTrue(policy.mediaAllowed(manifest, source))
        assertTrue(policy.mediaAllowed(manifest, mirror))
        for (host in listOf("cdn.example.org", "cdn.bilivideo.com.example.org", "bilivideo.com")) {
            assertFalse(policy.mediaAllowed(manifest, policy.redirect(mirror, "https://$host/file", 1)))
        }
    }

    @Test fun relativeRedirectsKeepOriginAndAreBounded() {
        assertEquals(stream.host, policy.redirect(stream, "/other", 3).host)
        assertThrows(java.io.IOException::class.java) { policy.redirect(stream, "/other", 4) }
        assertThrows(java.io.IOException::class.java) { policy.redirect(stream, "http://cdn.example.org", 0) }
        assertThrows(java.io.IOException::class.java) { policy.redirect(stream, "//cdn.example.org:8443/", 0) }
    }

    @Test fun preservesLegacyAndRejectsMistypedRequiredFeatures() {
        assertTrue(policy.features(null, "required").isEmpty())
        assertEquals(1, policy.capabilities["splitTracks"])
        assertFalse("splitTracks" in policy.missingReasons)
        val invalid = JSONObject("""{"hostCapabilities":{"required":[true]}}""")
        assertThrows(IllegalArgumentException::class.java) { policy.features(invalid,"required") }
    }
}
