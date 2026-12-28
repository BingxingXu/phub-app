package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class MarketDirectoryTest {
    @Test fun columnCountFollowsAvailableWidth() {
        assertEquals(1, marketColumns(360f))
        assertEquals(2, marketColumns(820f))
        assertEquals(3, marketColumns(1200f))
    }

    @Test fun tagsContainContentOnly() {
        val tags = cleanMarketTags(listOf("#闯关", "已下载", "未下载", "可更新", " #RPG ", "rpg", "Downloaded", ""))
        assertEquals(listOf("闯关", "RPG"), tags)
        val item = DirectoryItem("id", "Test", "", "游戏", tags)
        assertTrue(item.matches("rpg", "游戏", "闯关"))
        assertFalse(item.matches("", "游戏", "已下载"))
        assertFalse(item.matches("", "应用", null))
    }
}
