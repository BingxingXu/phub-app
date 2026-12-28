package com.mydeepdesign.phub

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class HostAppAuthTest {
    private val app = "01000000-0000-0000-0000-000000000002"
    private val policy = HostAppAuthPolicy
    private fun rejects(code: String, fn: () -> Unit) {
        assertEquals(code, assertThrows(AppAuthFailure::class.java) { fn() }.code)
    }

    @Test fun hostedLoginBindsIdentityAndProjectsOnlyApprovedFields() {
        val signIn = policy.parse("""{"op":"signIn","scopes":["auth_user"]}""")
        assertEquals(listOf("auth_base", "auth_user"), signIn.scopes)
        rejects("invalid_scope") { policy.parse("""{"op":"signIn","scopes":["auth_email"]}""") }
        rejects("invalid_argument") { policy.parse("""{"op":"signIn","appId":"other","scopes":["auth_base"]}""") }
        val data = JSONObject().put("appId", app).put("openId", "open_abc")
            .put("nickname","N").put("avatarUrl","").put("access_token","private")
            .put("authSuccessScopes", JSONArray().put("auth_base")).put("authErrorScopes",JSONArray().put("auth_user"))
        val partial = policy.identity(data, app, signIn.scopes)
        assertEquals("open_abc", partial.getString("openId"))
        assertFalse(partial.has("access_token") || partial.has("nickname"))
        data.put("authSuccessScopes", JSONArray(signIn.scopes)).put("authErrorScopes", JSONArray())
        assertEquals("N", policy.identity(data, app, signIn.scopes).getString("nickname"))
        rejects("invalid_response") { policy.identity(data, app, listOf("auth_base")) }
        rejects("authorization_changed") { policy.identity(data.put("appId","other"), app, signIn.scopes) }
    }

    @Test fun exactCommandsAndTrustedOriginOnly() {
        val request = JSONObject().put("op", "authorize").put("scopes", JSONArray().put("auth_user"))
        assertEquals(listOf("auth_base", "auth_user"), policy.parse(request.toString()).scopes)
        for (key in listOf("appId", "releaseId", "userId", "url", "accessToken", "decision")) {
            rejects("invalid_argument") { policy.parse(request.put(key, "foreign").toString()) }
            request.remove(key)
        }
        for (scope in listOf("auth_phone", "auth_admin", "auth_user")) {
            val mixed = JSONArray().put("auth_user").put(scope)
            rejects("invalid_scope") { policy.parse(request.put("scopes", mixed).toString()) }
        }
        assertEquals(listOf("auth_phone"), policy.parse("""{"op":"getPhoneNumber"}""").scopes)
        for (url in listOf("http://foreign.invalid", "https://name@foreign.invalid",
            "https://foreign.invalid/path", "https://foreign.invalid/?arg", "https://foreign.invalid/#a")) {
            rejects("unsupported") { policy.origin(url.toHttpUrl()) }
        }
        assertEquals("example.org", policy.origin("https://example.org".toHttpUrl()).host)
    }

    @Test fun phoneAlwaysRequiresConfirmationAndMatchingApplication() {
        val data = JSONObject().put("appId", app).put("name", "Reviewed").put("required", JSONArray())
            .put("purpose", "Complete checkout").put("privacyUrl", "https://example.org/privacy")
            .put("revision", "challenge")
        val scopes = listOf("auth_phone")
        rejects("invalid_response") { policy.prompt(data, app, scopes) }
        data.put("required", JSONArray(scopes))
        rejects("authorization_changed") { policy.prompt(data, "other", scopes) }
        rejects("invalid_response") { policy.prompt(data, app, listOf("auth_user")) }
        assertEquals("challenge", policy.prompt(data, app, scopes)?.revision)
        data.put("privacyUrl", "javascript:alert(1)")
        rejects("invalid_response") { policy.prompt(data, app, scopes) }
    }

    @Test fun onlyTheRequestedCodeOrProfileMayReachThePage() {
        val input = JSONObject().put("appId", app).put("authCode", "one-time").put("expiresIn", 300)
            .put("authSuccessScopes", JSONArray().put("auth_base")).put("authErrorScopes", JSONArray())
            .put("accessToken", "private").put("userId", "global").put("phone", "secret")
            .put("nickname", "Test").put("avatarUrl", "").put("exchangeUrl", "https://example.org/exchange")
        val reply = policy.code(input, app, listOf("auth_base"))
        assertEquals(setOf("authCode", "expiresIn", "authSuccessScopes", "authErrorScopes"), reply.keys().asSequence().toSet())
        assertEquals(setOf("nickname", "avatarUrl"), policy.profile(input).keys().asSequence().toSet())
        rejects("invalid_response") { policy.code(input, app, listOf("auth_phone")) }
        rejects("authorization_changed") { policy.code(input, "other", listOf("auth_base")) }
    }

    @Test fun gameDeveloperPostIsExactOneUseAndExpiresWithThePageCode() {
        var clock = 0L
        val exchange = HostGameAuthExchange { clock }
        val code = JSONObject().put("authCode", "once").put("expiresIn", 300)
        for (bad in listOf("http://example.org/api", "https://127.0.0.1/api", "https://example.org:8888/",
            "https://example.org:443/path", "https://example.org/a/../b", "https://example.org/?k=v",
            "https://game.local/api", "https://example.org/%2e%2e", "https://name@example.org/api", "https://example.org/path#override", "https://[::1]/")) {
            exchange.remember(code, bad)
            rejects("invalid_code") { exchange.consume("once") }
        }
        val url = "https://example.org/exchange"
        exchange.remember(code, url)
        rejects("invalid_code") { exchange.consume("foreign") }
        val request = exchange.consume("once")
        assertEquals("POST", request.method)
        assertEquals(url, request.url.toString())
        assertNull(request.header("Authorization"))
        assertNull(request.header("Cookie"))
        val body = requireNotNull(request.body)
        assertTrue(body.isOneShot())
        assertEquals("""{"authCode":"once"}""", Buffer().also { body.writeTo(it) }.readUtf8())
        rejects("invalid_code") { exchange.consume("once") }
        exchange.remember(code, url)
        clock = 300000L
        rejects("invalid_code") { exchange.consume("once") }
        exchange.remember(code, url)
        exchange.clear()
        rejects("invalid_code") { exchange.consume("once") }
    }

    @Test fun privateOrReservedDnsAnswersRejectTheEntireSet() {
        for (bad in listOf("127.0.0.1", "10.1.1.1", "169.254.169.254", "192.0.2.42", "::1", "2001:db8::1")) {
            val resolver = object : Dns {
                override fun lookup(hostname: String) =
                    listOf(InetAddress.getByName("8.8.8.8"), InetAddress.getByName(bad))
            }
            val dns = HostGameAuthExchange.publicDns("example.org", resolver)
            assertThrows(UnknownHostException::class.java) { dns.lookup("example.org") }
            assertThrows(UnknownHostException::class.java) { dns.lookup("other.org") }
        }
    }
}
