package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class HostVideoQualityTest {
    private val menu = """{"current":"sd","options":[{"id":"sd","label":"360P"},{"id":"hd","label":"720P"}]}"""
    @Test fun rejectsMalformedAndDuplicateChoices() {
        assertNull(VideoQualityMenu.parse(null))
        assertNull(VideoQualityMenu.parse(menu.replace("hd","sd")))
        assertNull(VideoQualityMenu.parse(menu.replace("hd","auto")))
        assertNull(VideoQualityMenu.parse(menu.replace("720P","")))
        assertNull(VideoQualityMenu.parse(menu.replaceFirst("sd","missing")))
        val model = requireNotNull(VideoQualityMenu.parse(menu))
        assertEquals("sd",model.current)
        assertEquals("720P",model.options["hd"])
        assertEquals(2,model.json().getJSONArray("options").length())
    }

    @Test fun onlyTheLatestRequestCanCommitAndOnlyOnce() {
        val pending = QualityRequests()
        val first = pending.begin("hd")
        val second = pending.begin("sd")
        assertNull(pending.take(first))
        assertEquals("sd",pending.take(second))
        assertNull(pending.take(second))
        val old = pending.begin("hd")
        pending.cancel()
        assertNull(pending.take(old))
        assertNull(QualityRequests().take(old))
    }

    @Test fun protectedMenusContainOnlyIdsAndLabels() {
        assertNull(VideoQualityMenu.parse(menu.replace("\"360P\"", "\"360P\",\"key\":\"secret\"")))
        assertNull(VideoQualityMenu.parse(menu.replace("\"options\"", "\"src\":\"secret\",\"options\"")))
    }

    @Test fun qualityAuthorizationCannotBeInheritedOrMixedWithPlainRequests() {
        val pair = org.json.JSONObject().put("kid", "a".repeat(32)).put("key", "b".repeat(32))
        val request = org.json.JSONObject().put("src","https://example.org/a.mp4")
        fun invalid() {
            assertThrows(IllegalArgumentException::class.java) { qualityAuthorization(request, true) }
        }
        invalid()
        request.put("clearKey", pair)
        assertThrows(IllegalArgumentException::class.java) { qualityAuthorization(request, false) }
        val auth = requireNotNull(qualityAuthorization(request, true))
        assertEquals("a".repeat(32), auth.kid)
        assertFalse(auth.toString().contains("b".repeat(32)))
        request.put("mediaSources","[]")
        invalid()
        request.remove("mediaSources")
        pair.put("kid", "bad")
        invalid()
    }
}
