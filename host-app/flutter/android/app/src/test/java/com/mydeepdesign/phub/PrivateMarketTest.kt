package com.mydeepdesign.phub

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class PrivateMarketTest {
    private val id = "11111111-1111-4111-8111-111111111111"
    private val origin = "https://market.invalid/".toHttpUrl()

    @Test fun privateRequestsAreSeparatedAndPublicRowsCannotClaimOwnerAccess() {
        val paths = mutableListOf<String>()
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            paths.add(path)
            if (path == "/api/host/market/private") {
                assertEquals("Bearer sample", request.header("Authorization"))
                assertEquals(id, request.url.queryParameter("after"))
            } else {
                assertEquals("/api/host/market", path)
                assertNull(request.header("Authorization"))
            }
            val json = """{"apps":[{"id":"$id","buildId":"$id","releaseId":"$id","kind":"app","private":true,
                "manifestUrl":"https://market.invalid/distribution/v1/apps/$id/manifest","name":"Self"}],"nextCursor":null}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(json.toResponseBody()).build()
        }.build()
        val client = HostApiClient(origin, transport, transport::newCall) { op, input ->
            if (op == "marketItems") input else org.json.JSONObject().put("path",
                if (input.getBoolean("private")) "/api/host/market/private?limit=50&after=$id"
                else "/api/host/market?limit=50")
        }
        val public = client.market().apps.single()
        val privateApp = client.privateMarket("sample", id).apps.single()
        assertFalse(public.ownerOnly)
        assertTrue(privateApp.ownerOnly)
        assertEquals(public.manifestUrl, privateApp.manifestUrl)
        assertEquals(listOf("/api/host/market", "/api/host/market/private"), paths)
    }
}
