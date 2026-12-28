package com.mydeepdesign.phub

import org.junit.Assert.assertEquals
import org.junit.Test

class HostVersionPresentationTest {
    @Test fun versionUsesUtcBuildDayWhenReleaseNameIsMissing() {
        assertEquals("v2026.12.15-abcd1234", HostVersionPresentation.version(
            null, "abcd1234-other", "2026-12-16T01:30:00+08:00"
        ))
    }

    @Test fun invalidBuildDateFallsBackToShortId() {
        assertEquals("构建 abcd1234", HostVersionPresentation.version(
            null, "abcd1234-other", "2026-02-30T12:59:01Z"
        ))
    }
}
