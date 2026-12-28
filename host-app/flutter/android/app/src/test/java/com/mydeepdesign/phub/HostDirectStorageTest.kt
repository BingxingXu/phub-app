package com.mydeepdesign.phub

import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Base64
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class HostDirectStorageTest {
    @Test fun externalManifestCannotMintNetworkGrants() {
        val response = Response.Builder().request(Request.Builder().url("https://foreign.example.org/asset").build())
            .protocol(Protocol.HTTP_1_1).code(200).message("OK").header("X-Phub-Direct","1")
            .body("""{"objects":[{"url":"https://foreign.example.org/payload"}]}""".toResponseBody()).build()
        response.use {
            assertThrows(Exception::class.java) { HostDirectStorage.body(it,128).close() }
        }
    }

    @Test fun chunkedPlanCannotExceedTheMetadataBudget() {
        val valid = """{"objects":[{"key":"example"}]}"""
        assertEquals(1, HostDirectStorage.readPlan(valid.byteInputStream()).getJSONArray("objects").length())
        assertThrows(Exception::class.java) {
            HostDirectStorage.readPlan((valid + " ".repeat(1 shl 20)).byteInputStream())
        }
    }

    @Test fun decryptAuthenticatedPartAndRejectTampering() {
        val file = File.createTempFile("phub", ".bin")
        val ticket = JSONObject().put("key", "vf/user/parts/test").put("secret", Base64.getEncoder().encodeToString(ByteArray(32) { 7 }))
        val plan = JSONObject().put("objects", JSONArray().put(ticket))
        try {
            ticket.put("url","https://cdn.example.com/item").put("origin","https://cdn.example.com")
                .put("method","GET").put("path","/item").put("expires",System.currentTimeMillis()/1000+120)
            val bytes = Base64.getDecoder().decode("UEhVQk9TUzEgl8k/aZ2gbgAAAAyGYpyGFNoQRA2/mAZK9tvJ4mge5RKkokGrhW1fAAAAAOq2hDqFlfUlqW/IMXrdHEg=")
            file.writeBytes(bytes)
            assertEquals("direct-media", HostDirectStorage.stream(plan, file).use { String(it.readBytes()) })
            file.writeBytes(bytes + byteArrayOf(0))
            assertThrows(Exception::class.java) { HostDirectStorage.stream(plan, file).use { it.readBytes() } }
            file.writeBytes(bytes)
            ticket.put("expires",0)
            assertThrows(Exception::class.java) { HostDirectStorage.stream(plan, file).use { it.readBytes() } }
            ticket.put("expires",System.currentTimeMillis()/1000+120)
            assertEquals("direct-media", HostDirectStorage.stream(plan, file).use { String(it.readBytes()) })
            file.writeBytes(bytes.copyOf(bytes.size - 1))
            assertThrows(Exception::class.java) { HostDirectStorage.stream(plan, file).use { it.readBytes() } }
            file.writeBytes(bytes)
            ticket.put("key", "vf/user/parts/other")
            assertThrows(Exception::class.java) { HostDirectStorage.stream(plan, file).use { it.readBytes() } }
        } finally { file.delete() }
    }
}
