package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class MarketSelectionTest {
    private data class Entry(val id: String, val handle: String)

    @Test fun selectsTheExactAuthorizedRowAndStopsAtThatPage() {
        val seen = mutableListOf<String?>()
        val item = marketItemById("selected", Entry::id) { cursor ->
            seen.add(cursor)
            when (cursor) {
                null -> listOf(Entry("other", "selected")) to "next"
                "next" -> listOf(Entry("selected", "verified")) to "more"
                else -> error("must stop after selection")
            }
        }
        assertEquals("verified", item?.handle)
        assertEquals(listOf(null, "next"), seen)
    }

    @Test fun aMissingOrAmbiguousIdNeverBecomesAnInstallation() {
        assertNull(marketItemById("retired", Entry::id) { listOf(Entry("live", "one")) to null })
        assertNull(marketItemById("same", Entry::id) {
            listOf(Entry("same", "one"), Entry("same", "two")) to null
        })
    }

    @Test fun repeatedOrUnboundedCursorsAreRejected() {
        var pages = 0
        assertNull(marketItemById("missing", Entry::id) {
            check(++pages < 4)
            emptyList<Entry>() to "cycle"
        })
        assertEquals(2, pages)
        pages = 0
        assertNull(marketItemById("missing", Entry::id) {
            check(++pages <= 100)
            emptyList<Entry>() to "page-$pages"
        })
        assertEquals(100, pages)
    }
}
