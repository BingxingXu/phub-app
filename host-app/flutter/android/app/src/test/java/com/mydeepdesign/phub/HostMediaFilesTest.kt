package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HostMediaFilesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun selectiveClearPreservesOtherMediaAndUnrelatedFiles() {
        val root = temp.newFolder()
        val cache = HostMediaFiles(root, "test")
        val cover = cache.store("cover", 12) { it.writeText("RIFF1234WEBP") }!!
        val clip = cache.store("video", 12) { it.writeText("0000ftypisom") }!!
        val unrelated = root.resolve("other").apply { writeText("keep") }
        assertEquals(HostMediaFiles.Sizes(12, 12), HostMediaFiles.sizes(root))
        HostMediaFiles.clear(root, images = true)
        assertFalse(cover.exists())
        assertTrue(clip.exists())
        HostMediaFiles.clear(root, images = false)
        assertEquals(0L, HostMediaFiles.bytes(root))
        assertTrue(unrelated.exists())
    }
}
