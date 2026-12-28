package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class CompanionUpdatesTest {
    private val v2 = LocalFiles.phub
    private val v4 = LocalFiles.phubV4
    private val base = LocalFiles.bundledCatalog
    private val entry = """{"version":4,"revision":"${v4.url.split("/").dropLast(1).last()}","size":${v4.size},"sha256":"${v4.sha}"}"""
    private val future = """{"version":5,"revision":"${"b".repeat(40)}","size":547313999,"sha256":"${"a".repeat(64)}"}"""
    private fun catalog(entries: String) = """{"schema":1,"models":[$entries]}"""

    @Test fun olderInstallAndRollback() {
        assertSame(v2, CompanionUpdates.upgradeFrom(base, v2) { it == v2 })
        assertSame(v2, CompanionUpdates.upgradeFrom(base, null) { it == v2 })
        assertSame(v2, CompanionUpdates.upgradeFrom(base, v2) { true })
        assertNull(CompanionUpdates.upgradeFrom(base, v4) { true })
        assertNull(CompanionUpdates.upgradeFrom(base, null) { false })
    }

    @Test fun futureVersionWithStableSelection() {
        val text = catalog("$entry,$future")
        val next = CompanionUpdates.parse(text, base)
        val latest = CompanionUpdates.latest(next)
        assertEquals(5, latest.companionVersion)
        assertTrue(latest.url.endsWith("/${"b".repeat(40)}/phub-qwen35-08b-v5-Q4_K_M.gguf"))
        assertTrue(latest.isCompanion)
        assertNull(latest.projector)
        assertSame(v4, CompanionUpdates.upgradeFrom(next, v4) { it != latest })
        assertSame(latest, CompanionUpdates.latest(CompanionUpdates.parse(text, next)))
        assertThrows(IllegalArgumentException::class.java) { CompanionUpdates.parse(catalog(entry), next) }
    }

    @Test fun rejectRewritesInvalidSizesPathsAndDuplicates() {
        for (bad in listOf(entry.replace(v4.sha, "0".repeat(64)), "$entry,$entry",
            "$entry," + future.replace("547313999", "0"), "$entry," + future.replace("b".repeat(40), "../x"),
            "$entry," + future.replace("a".repeat(64), "bad"), future)) {
            assertThrows(IllegalArgumentException::class.java) { CompanionUpdates.parse(catalog(bad), base) }
        }
    }
}
