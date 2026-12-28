package com.mydeepdesign.phub

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlutterScannerTest {
    private val origin = "https://workbench.example:8443".toHttpUrl()
    private val id = "00000000-0000-0000-0000-000000000001"
    private val release = "${origin}distribution/v1/apps/$id/manifest"
    private val preview = "${origin}development/v2/apps/$id/$id/$id.123.${"A".repeat(43)}.4/manifest"

    @Test fun releaseAndProofUseTheExistingManifestValidator() {
        assertEquals(release.toHttpUrl(), scanManifest("  $release\n", origin))
        assertFalse(DebugBundleVerifier.isDevelopmentManifest(scanManifest(release, origin)))
        assertTrue(DebugBundleVerifier.isDevelopmentManifest(scanManifest(preview, origin)))
    }

    @Test fun rejectForeignOriginsIncludingPortAndDowngrade() {
        for (address in listOf(release, preview)) {
            for (foreign in listOf("http://workbench.example:8443/", "https://workbench.example/",
                    "https://workbench.example.invalid:8443/")) {
                val failure = runCatching { scanManifest(address.replace(origin.toString(), foreign), origin) }
                    .exceptionOrNull() as BusinessFailure
                assertEquals("wrong_origin", failure.code)
                assertEquals("wrong_origin", failure.message)
            }
        }
    }

    @Test fun rejectOrdinaryUrlsCredentialsQueriesAndMalformedProofs() {
        for (address in listOf("not a url", origin.toString(), "$release?token=value", "$release#test",
                release.replace("https://", "https://user@"), release.replace(id, "other"),
                preview.replace(".123.", ".bad."), preview.replace(".4/", ".16/"))) {
            val failure = runCatching { scanManifest(address, origin) }.exceptionOrNull() as BusinessFailure
            assertEquals("invalid_qr", failure.code)
            assertEquals("invalid_qr", failure.message)
        }
    }
}
