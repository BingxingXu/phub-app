package com.mydeepdesign.phub

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WebMarketPolicyTest {
    private val origin = "https://market.example:8443"
    private val policy = WebMarketPolicy(origin.toHttpUrl())
    private val page = "$origin/market?host=android&tab=devices"
    private val native = "$origin/market/native?"
    private val id = "fef430bc-40be-4e4e-bef2-161e5732f5ac"

    @Test fun destinationsRequireATrustedHttpsOriginAndFixedTab() {
        for (invalid in listOf("http://a", "https://user@a", "https://a/path", "https://a/?tab=apps", "https://a/#frag")) {
            assertThrows(IllegalArgumentException::class.java) { WebMarketPolicy(invalid.toHttpUrl()) }
        }
        for (tab in listOf("roles", "apps", "devices")) {
            assertEquals("$origin/market?tab=$tab&host=android", policy.page(tab))
            assertEquals(tab, policy.tab(policy.page(tab)))
        }
        assertThrows(IllegalArgumentException::class.java) { policy.page("apps&url=https://evil.test") }
        assertEquals("devices", policy.tab(page))
        assertEquals("apps", policy.tab("$origin/market?host=android"))
        assertEquals("apps", policy.tab("$origin/market?host=android&tab=all"))
        assertEquals("apps", policy.tab("$origin/market/?kind=game&tab=apps&host=android&item=$id"))
        for (invalid in listOf("$page&tab=apps", "$page#secret", "$page&ticket=secret",
            "$origin/market?tab=apps", "$origin/market?tab=other&host=android", "$origin/login",
            page.replace(":8443", ""), page.replace("https://", "https://guest@"))) {
            assertNull(invalid, policy.tab(invalid))
        }
    }

    @Test fun bearerOnlyGoesToTheNativeTicketRequestAndPostContainsOnlyTicket() {
        val request = policy.ticketRequest("roles", "native-only")
        assertEquals("POST", request.method)
        assertEquals("$origin/api/host/market/ticket", request.url.toString())
        assertEquals("Bearer native-only", request.header("Authorization"))
        assertEquals("no-store", request.header("Cache-Control"))
        assertEquals("""{"tab":"roles"}""", Buffer().apply { request.body!!.writeTo(this) }.readUtf8())
        assertEquals("$origin/market/session", policy.sessionUrl)
        val ticket = "Zh_oYl_Ro76rm-xq2a49LxOt9pHQgcie4lH10-AgSVw"
        fun response(value: String, ttl: Int = 60) = JSONObject().put("ticket", value).put("expiresIn", ttl)
        assertEquals("ticket=$ticket", policy.postBody(response(ticket).put("token", "never")).decodeToString())
        for (bad in listOf(response(""), response("$ticket&other=a"), response(ticket, 0),
            response(ticket, 61), response("a".repeat(32)), response("a".repeat(1024)), JSONObject().put("ticket", ticket))) {
            assertThrows(IllegalArgumentException::class.java) { policy.postBody(bad) }
        }
    }

    @Test fun actionRequiresGestureFromMarketMainFrameWithoutRedirect() {
        val login = native + "action=login"
        assertEquals(mapOf("action" to "login", "tab" to "devices"), action(login))
        assertEquals(mapOf("action" to "renew", "tab" to "devices"), action(native + "action=renew"))
        assertNull(action(login, from = "$origin/other"))
        assertNull(action(login, from = page.replace("market.example", "other.example")))
        assertNull(action(login, gesture = false))
        assertNull(action(login, main = false))
        assertNull(action(login, redirect = true))
        assertNull(action(login, method = "POST"))
        for (url in listOf(login.replace("https:", "http:"), login.replace(":8443", ""),
            login.replace("market.example", "market.example.evil"), login.replace("market.example", "bad@market.example"),
            login.replace("/market/", "/other/../market/"), login.replace("/native", "/%6eative"),
            "$login&action=renew", "$login&tab=apps", "$login#x", native + "action=download", "javascript:void(0)")) {
            assertNull(url, action(url))
        }
    }

    @Test fun installOnlyAllowsValidatedIdentifiersAndServiceVersions() {
        val install = native + "action=install&kind="
        assertEquals(mapOf("action" to "install", "tab" to "devices", "kind" to "service",
            "id" to id, "version" to "1.10.0"), action(install + "service&id=$id&version=1.10.0"))
        assertEquals("test.role-1", action(install + "role&id=test.role-1")?.get("id"))
        assertEquals(id, action(install + "app&id=$id")?.get("id"))
        for (tail in listOf("service&id=$id&version=1.01.0", "service&id=$id&version=latest",
            "app&id=x", "app&id=$id&version=1.2.3", "app&id=$id&id=$id", "app&id=$id&url=https://evil",
            "role&id=../x", "role&id=%2Fx", "role&id=", "role&id=" + "a".repeat(81), "game&id=$id")) {
            assertNull(tail, action(install + tail))
        }
    }

    @Test fun workbenchMarketContract() {
        val contract = JSONObject(requireNotNull(javaClass.getResourceAsStream("/web-market.json"))
            .bufferedReader().use { it.readText() })
        val installs = contract.getJSONObject("install")
        for (kind in listOf("app", "game", "role", "service")) {
            val tab = when (kind) {
                "role" -> "roles"
                "service" -> "devices"
                else -> "apps"
            }
            val link = origin + installs.getString(kind)
            val choice = requireNotNull(action(link, from = policy.page(tab))) { link }
            assertEquals("install", choice["action"])
            assertEquals(if (kind == "game") "app" else kind, choice["kind"])
            assertEquals(if (kind == "service") "1.2.3" else null, choice["version"])
            assertNull(action(link, gesture = false))
        }
        val resources = contract.getJSONObject("resources")
        for (method in listOf("GET", "POST")) {
            val paths = resources.getJSONArray(method)
            for (index in 0 until paths.length()) {
                val url = origin + paths.getString(index)
                assertTrue(url, policy.resource(url, method))
                assertFalse(url, policy.resource(url, if (method == "GET") "POST" else "GET"))
            }
        }
    }

    @Test fun installedVersionsStayLocalAndCoverTypesAreScoped() {
        val query = "$origin/market/installed?ids=$id"
        assertEquals(setOf(id), policy.installedQuery(query, "GET", false))
        assertFalse(policy.resource(query, "GET"))
        assertNull(policy.installedQuery(query, "GET", true))
        assertNull(policy.installedQuery(query, "POST", false))
        for (url in listOf(query.replace(origin, "https://other.test"), "$query&x=1", "$query,role", query + ",$id".repeat(50))) {
            assertNull(policy.installedQuery(url, "GET", false))
        }
        for (ext in listOf("webp", "mp4")) {
            assertTrue(policy.resource("$origin/market-covers/$id/42.$ext", "GET"))
            assertFalse(policy.resource("$origin/market-icons/$id/42.$ext", "GET"))
        }
    }

    @Test fun subresourcesCannotStartActionsOrTouchOtherHostApis() {
        for (path in listOf("/market.js", "/landing.css", "/api/market/session", "/api/market/characters?limit=10",
            "/api/host/characters/role-A/portrait", "/market-icons/$id/42.jpg")) {
            assertTrue(path, policy.resource("$origin$path", "GET"))
        }
        assertTrue(policy.resource("$origin/api/market/reactions", "POST"))
        assertFalse(policy.resource("$origin/api/market/apps", "POST"))
        for (url in listOf(page, native + "action=login", "$origin/market/session",
            "$origin/api/host/market/ticket", "$origin/api/market/role/test/download",
            "https://evil/market.js", "file:///market.js", "content://a/market.js")) {
            assertFalse(url, policy.resource(url, "GET"))
        }
    }

    @Test fun cleanupWaitsForTheMarketCookieWithoutRemovingOtherLogins() = runBlocking {
        var done: (() -> Unit)? = null
        var cookies = "website_session=keep; phub_market=old"
        val clear = async(start = CoroutineStart.UNDISPATCHED) {
            policy.clearCookie({ url, header, finish ->
                assertEquals("$origin/api/market", url)
                assertTrue(header.startsWith("phub_market=;"))
                assertTrue(header.contains("Path=/api/market;"))
                assertTrue(header.contains("Max-Age=0;"))
                done = finish
            }, { cookies })
        }
        assertFalse(clear.isCompleted)
        cookies = "website_session=keep; phub_market_other=keep"
        requireNotNull(done).invoke()
        assertTrue(clear.await())
        assertFalse(policy.clearCookie({ _, _, finish -> finish() }, { "other=x; phub_market=stale" }))
    }

    @Test fun loginOnlyResumesInTheSameTaskAndLoginOnce() {
        var now = 0L
        val login = WebMarketLogin<Any> { now }
        val guest = Any()
        login.waitFor(guest, "roles")
        login.signedIn(Any(), 1, "other")
        assertFalse(login.available(1, "other"))
        login.signedIn(guest, 1, "first")
        assertTrue(login.available(1, "first"))
        assertFalse(login.available(2, "first"))
        assertNull(login.take(1, "second"))
        assertEquals("roles", login.take(1, "first"))
        assertNull(login.take(1, "first"))

        login.waitFor(guest, "apps")
        login.cancel(guest)
        login.signedIn(guest, 1, "first")
        assertNull(login.take(1, "first"))

        login.waitFor(guest, "devices")
        login.signedIn(guest, 1, "second")
        now = 120_001
        assertFalse(login.available(1, "second"))
        assertNull(login.take(1, "second"))
    }

    @Test fun onlyTheHostMayPostOneSessionExchangePerPage() {
        val loggedIn = WebMarketNavigation(policy, true)
        val guest = WebMarketNavigation(policy, false)
        val session = "$origin/market/session"
        assertFalse(guest.allow(session, "POST", true))
        assertFalse(loggedIn.allow(session, "POST", false))
        assertFalse(loggedIn.allow(session, "GET", true))
        assertTrue(loggedIn.allow(session, "POST", true))
        assertFalse(loggedIn.allow(session, "POST", true))
        assertTrue(loggedIn.allow(page, "GET", true))
        assertTrue(guest.allow(page, "GET", true))
        assertFalse(guest.allow("$origin/market.js", "GET", true))
        assertFalse(guest.allow("$origin/api/market/reactions", "POST", true))
        assertFalse(guest.allow(page, "POST", true))
    }

    private fun action(url: String, from: String = page, main: Boolean = true, gesture: Boolean = true,
                       redirect: Boolean = false, method: String = "GET") =
        policy.action(from, url, method, main, gesture, redirect)
}
