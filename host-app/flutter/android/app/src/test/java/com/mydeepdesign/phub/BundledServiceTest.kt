package com.mydeepdesign.phub

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class BundledServiceTest {
    @Test fun serviceManifestCompatibility() {
        val demo = File("../../../../shared/fixtures/android/example-service/manifest.json")
        fun parse(file: File) = HostServiceManifestParser.parse(file.readBytes(), "https://apk.invalid", androidApi = 36)
        assertEquals("11111111-1111-4111-8111-111111111111", parse(demo).serviceId)
    }

    @Test fun repeatedInstallsShowOneReleaseAndKeepPinnedSessions() {
        fun release(id: String, version: String) = ServiceInstalledRecord(
            id, "account", "retired", id, "build", version, 1, 1L, "installed",
            "", "", "", "", "", "", "", "", 0, emptyMap(), emptyMap())
        val releases = listOf(release("one", "1.0.0"), release("two", "1.0.0"),
            release("three", "1.2.0"), release("four", "1.11.0"))
        assertEquals("four", inventoryRelease(releases, null).releaseId)
        assertEquals("two", inventoryRelease(releases, "two").releaseId)
        assertEquals(4, releases.size)
    }

    @Test fun pairAfterVerificationAndDoNotTransferAuthorization() {
        val old = ServiceInstalledRecord(
            "local", "account", "retired", "r1", "build", "1.0.0", 1, 1L, "installed",
            "", "", "api", "profile", "", "", "device-profile.json", "", 0, emptyMap(), emptyMap())
        val market = old.copy(serviceId = "market", installationId = "download")
        val other = market.copy(accountId = "other", installationId = "foreign")
        fun candidates(enabled: Boolean, valid: Boolean) = devicePairingOptions(
            "account", listOf(old to true, market to enabled, other to true),
            retiredId = "retired",
        ) { row ->
            check(row.accountId == "account")
            if (row == market && !valid) null else row.installationId to row.serviceId
        }
        assertEquals(mapOf("download" to "market"), candidates(true, true))
        assertEquals(mapOf("local" to "retired"), candidates(true, false))
        assertEquals(mapOf("local" to "retired"), candidates(false, true))
        assertEquals(mapOf("local" to "retired"), candidates(false, false))
        val duplicate = market.copy(serviceId = "duplicate", installationId = "another")
        val ambiguous = devicePairingOptions(
            "account", listOf(old to true, market to true, duplicate to true),
            retiredId = "retired",
        ) { row -> if (row == duplicate) null else row.installationId to row.serviceId }
        assertEquals(mapOf("local" to "retired", "download" to "market"), ambiguous)
        val offline = devicePairingOptions(
            "account", listOf(old to false, market to false),
            retiredId = "retired",
        ) { row -> row.installationId to row.serviceId }
        assertEquals(mapOf("download" to "market"), offline)
        val missingLocal = devicePairingOptions(
            "account", listOf(old to true, market to true),
            retiredId = "retired",
        ) { row -> if (row == old) null else row.installationId to row.serviceId }
        assertEquals(mapOf("download" to "market"), missingLocal)
    }

    @Test fun onlyIdenticalLegacyContractsAreGroupedAcrossServiceIds() {
        val old = ServiceInstalledRecord(
            "local", "account", "retired", "r1", "build", "1.0.0", 1, 1L, "installed",
            "", "", "api", "profile", "", "", "device-profile.json", "", 0, emptyMap(), emptyMap())
        val online = old.copy(serviceId = "market", installationId = "download")
        assertEquals(LegacyDevicePair(old, online), legacyDevicePair(retiredId = "retired", records = listOf(old, online)))
        assertEquals(null, legacyDevicePair(retiredId = "retired", records = listOf(old, online.copy(apiDigest = "different"))))
        assertEquals(null, legacyDevicePair(retiredId = "retired", records = listOf(old, online.copy(accountId = "other"))))
        assertEquals(null, legacyDevicePair(retiredId = "retired", records = listOf(online, online.copy(serviceId = "other"))))
        assertEquals(null, legacyDevicePair(retiredId = "retired", records = listOf(old, online, online.copy(serviceId = "other"))))
    }
}
