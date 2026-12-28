package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class HostClientConfigTest {
    private val release = "https://studio.example.org:8443"
    private val auth = "https://auth.example.org"
    private val key = "sb_publishable_fixture"
    private val google = "123-test.apps.googleusercontent.com"

    @Test fun noPlatformHasNoLoginOrProxyProbe() {
        for (id in listOf("", google)) {
            val config = HostClientConfig("", "", "", id)
            assertFalse(config.configured)
            assertNull(config.googleWebClientId)
            assertNull(config.proxyTestRequest())
        }
    }

    @Test fun googleIsOptionalForEmailLogin() {
        val emailOnly = HostClientConfig(release, auth, key, "")
        assertTrue(emailOnly.configured)
        assertNull(emailOnly.googleWebClientId)
        assertEquals(google, HostClientConfig(release, auth, key, google).googleWebClientId)
    }

    @Test fun proxyProbeUsesReleaseOriginAndNoCredentials() {
        val request = requireNotNull(HostClientConfig(release, auth, key, google).proxyTestRequest())
        assertEquals("$release/workspace", request.url.toString())
        assertEquals("HEAD", request.method)
        assertEquals(0, request.headers.size)
        assertNull(request.body)
    }
}
