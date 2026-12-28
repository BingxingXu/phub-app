package com.mydeepdesign.phub

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GroupedCookiesTest {
    private val login = "https://login.example.org/auth/start".toHttpUrl()
    private val api = "https://api.example.org/auth/user".toHttpUrl()
    private fun declare(vararg origins: String): NetworkGroup {
        val manifest = JSONObject().put("networkGroups", JSONArray().put(
            JSONObject().put("id", "login").put("origins", JSONArray(origins.toList()))))
        return NetworkGroup.resolve(manifest, "login")
    }
    private val group = declare("https://login.example.org", "https://api.example.org:443/")
    private val jar = GroupedCookies(group)
    private fun set(raw: String) = jar.save(login, listOf(requireNotNull(Cookie.parse(login, raw))))

    @Test fun usesPublicSuffixListAndExactHttpsOrigins() {
        assertTrue(group.accepts(api))
        assertFalse(group.accepts("https://x.api.example.org".toHttpUrl()))
        for (other in listOf("http://api.example.org", "https://api.example.org:444", "https://api.example.org.",
            "https://api.example.org/a", "https://user@api.example.org",
            "https://example.org.evil.net", "https://127.0.0.1", "https://com", "https://*.example.org")) {
            assertTrue(other, runCatching { declare("https://login.example.org", other) }.isFailure)
        }
        assertTrue(runCatching { declare("https://foo.github.io", "https://bar.github.io") }.isFailure)
        assertTrue(runCatching { declare("https://localhost") }.isFailure)
        assertTrue(runCatching { declare("https://127.0.0.1") }.isFailure)
        assertTrue(runCatching { declare("https://co.uk") }.isFailure)
        assertTrue(runCatching { declare("https://foo.example.org", "https://FOO.example.org:443/") }.isFailure)
    }

    @Test fun hostOnlyPathAndExpirySurviveRestoringDurableCookies() {
        set("local=secret; Path=/; Secure; Max-Age=300")
        set("session=t; Domain=example.org; HttpOnly; Secure; Path=/auth; Max-Age=300")
        set("temporary=x; Domain=example.org; Secure; Path=/")
        assertEquals("session=t; temporary=x", jar.header(api))
        val restored = GroupedCookies(group).apply { restore(jar.encode(true), true) }
        assertEquals("session=t; local=secret", restored.header(login))
        assertEquals("session=t", restored.header(api))
        assertNull(restored.header("https://api.example.org/author".toHttpUrl()))
        assertNull(restored.header(api, Long.MAX_VALUE))
        assertThrows(SecurityException::class.java) { restored.header("https://cdn.example.org/auth/".toHttpUrl()) }
        assertThrows(SecurityException::class.java) { restored.header("http://api.example.org/auth/".toHttpUrl()) }
        assertThrows(SecurityException::class.java) { restored.header("https://api.example.org:444/auth/".toHttpUrl()) }
        set("session=t; Domain=example.org; Path=/auth; Max-Age=0")
        assertEquals("temporary=x", jar.header(api))
    }

    @Test fun ignoresCookiesOutsideSourceAuthorityAndInvalidPrefixes() {
        val foreign = Cookie.Builder().name("local").value("x").hostOnlyDomain(api.host).build()
        val suffix = Cookie.Builder().name("s").value("x").domain("org").build()
        jar.save(login, listOf(foreign, suffix))
        set("__Host-test=x; Secure; Domain=example.org; Path=/")
        set("__Secure-test=x; Domain=example.org; Path=/")
        assertNull(jar.header(api))
        assertNull(jar.header(login))
        assertThrows(SecurityException::class.java) {
            jar.save("https://evil.example.org".toHttpUrl(), listOf(foreign))
        }
    }

    @Test fun temporaryCookieCanExpireADurableOneWithoutBecomingPersistent() {
        set("name=a; Domain=example.org; Path=/; Max-Age=300")
        set("name=b; Domain=example.org; Path=/")
        assertEquals("[]", jar.encode(true))
        assertEquals("name=b", jar.header(api))
    }
}
