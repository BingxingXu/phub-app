package com.mydeepdesign.phub

import java.io.File
import java.security.MessageDigest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineReleaseTest {
    @get:Rule val folder = TemporaryFolder()

    private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    @Test fun onlyMatchingVerifiedPublicBundlesCanStartOffline() {
        val root = folder.newFolder()
        val id = "11111111-1111-4111-8111-111111111111"
        val url = "https://example.org/distribution/v1/apps/$id/manifest".toHttpUrl()
        val entry = File(root, "main.lynx.bundle").apply { writeText("abc") }
        val manifest = File(root, DebugBundleVerifier.OFFLINE_MANIFEST)
        val raw = """{"schemaVersion":1,"public":true,"appId":"$id","releaseId":"$id","buildId":"$id",
            "name":"本机测试","entrypoint":"${entry.name}","capabilities":{"storage":true},
            "files":[{"path":"${entry.name}","url":"https://example.org/asset","bytes":3,"sha256":"${digest("abc")}"}]}"""
        val record = HostDownloadRecord(id, "本机测试", HostAppKind.APP, null, id, id, digest(raw),
            3L, 0L, "$id/$id/$id", listOf(HostCachedFile(entry.name, 3L)))
        fun read(index: HostDownloadRecord = record) = DebugBundleVerifier.verifyOfflineSnapshot(root, url, index)
        assertNull(read())
        manifest.writeText(raw)
        assertTrue(checkNotNull(read()).storage)
        assertNull(read(record.copy(buildId = "different")))
        entry.writeText("xyz")
        assertNull(read())
        entry.writeText("abc")
        val restricted = raw.replace("true", "false")
        manifest.writeText(restricted)
        assertNull(read())
        assertNull(read(record.copy(manifestSha256 = digest(restricted))))
    }
}
