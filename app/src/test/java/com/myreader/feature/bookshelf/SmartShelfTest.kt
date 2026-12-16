package com.myreader.feature.bookshelf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartShelfTest {
    @Test fun shelvesUseActualProgressAndDownloadFolderWithoutRenamingAnything() {
        val now = 2_000_000_000L
        assertTrue(SmartShelf.ACTIVE.matches(0f, 1L, 2L, "小说", now))
        assertFalse(SmartShelf.ACTIVE.matches(1f, 1L, 2L, "小说", now))
        assertTrue(SmartShelf.DOWNLOADED.matches(0f, 1L, 1L, "漫画订阅", now))
        assertFalse(SmartShelf.DOWNLOADED.matches(0f, 1L, 1L, "普通文件夹", now))
        assertTrue(SmartShelf.NEW.matches(0f, now - 1000L, now - 1000L, "", now))
        assertFalse(SmartShelf.NEW.matches(0f, now + 10L, now + 10L, "", now))
    }

    @Test fun onlyExplicitVolumeSuffixesAreGrouped() {
        assertEquals(SeriesVolume("算法", 12), seriesVolume("算法 第十二卷"))
        assertEquals(SeriesVolume("Atlas", 2), seriesVolume("Atlas Vol. 2"))
        assertEquals(SeriesVolume("Atlas", 3), seriesVolume("Atlas Part 3"))
        assertNull(seriesVolume("年度总结 2026"))
        assertNull(seriesVolume("算法 第零卷"))
    }
}
