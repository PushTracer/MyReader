package com.myreader.feature.reader.scraper

import com.myreader.core.storage.BookSourceEntity
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OnlineReadingRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun unreadableRecordDoesNotEraseOtherFavoritesOnNextWrite() {
        val file = temp.newFile()
        val saved = OnlineReadingRecord("s|book", "作品", "book", sourceId = "s", isFavorite = true, updatedAt = 1L)
        file.writeText("""[{"title":42},${Json.encodeToString(saved)}]""")
        val store = OnlineReadingStore(file)
        assertEquals(saved, store.find("s", "book"))
        store.saveProgress(saved.toSearchResult(), 2, "第三章", "chapter", 3, 90)
        val restored = requireNotNull(OnlineReadingStore(file).find("s", "book"))
        assertTrue(restored.isFavorite)
        assertEquals(90, restored.lastOffset)
        assertEquals(listOf(file), temp.root.listFiles()!!.toList())
    }

    @Test
    fun sourceIdentitySurvivesLocalUpdatesLanMergeAndRestart() {
        val file = temp.newFile()
        val store = OnlineReadingStore(file)
        val novel = ScrapedSearchResult("小说", "book", sourceId = "novel")
        val comic = ScrapedSearchResult("漫画", "book", sourceId = "comic",
            sourceType = BookSourceEntity.SOURCE_TYPE_COMIC)
        store.toggleFavorite(novel)
        val progress = store.saveProgress(comic, 3, "第四话", "chapter", 10, 5)
        store.mergeFromLan(listOf(progress.copy(updatedAt = progress.updatedAt + 1, lastOffset = 6)))
        val restored = OnlineReadingStore(file)
        assertEquals(2, restored.records.value.size)
        assertTrue(requireNotNull(restored.find("novel", "book")).isFavorite)
        val saved = requireNotNull(restored.find("comic", "book"))
        assertFalse(saved.isFavorite)
        assertTrue(saved.isComic)
        assertEquals(6, saved.lastOffset)
        assertNull(restored.find("other", "book"))
    }

    @Test
    fun previousChapterAndPreSyncAnchorsPersistWithoutEnteringTheSyncRecord() {
        val file = temp.newFile()
        val book = ScrapedSearchResult("作品", "book", sourceId = "s")
        val store = OnlineReadingStore(file)
        store.saveProgress(book, 0, "第一章", "one", 3, 12)
        store.saveProgress(book, 0, "第一章", "one", 3, 45)
        val current = store.saveProgress(book, 1, "第二章", "two", 3, 9)
        store.mergeFromLan(listOf(current.copy(updatedAt = current.updatedAt + 1, lastOffset = 87)))
        val reopened = OnlineReadingStore(file)
        val anchors = reopened.anchors(current.key)
        assertEquals(listOf("sync", "chapter"), anchors.map { it.reason })
        assertEquals(listOf(9, 45), anchors.map { it.offset })
        assertEquals("one", anchors.last().restoreRequest(requireNotNull(reopened.find("s", "book"))).lastChapterUrl)
        assertFalse(file.readText().contains("savedAt"))
        reopened.remove(current.key)
        assertTrue(OnlineReadingStore(file).anchors(current.key).isEmpty())
    }

    @Test
    fun directLinkAdoptsResolvedSourceWithoutLosingProgress() {
        val file = temp.newFile()
        val store = OnlineReadingStore(file)
        val direct = ScrapedSearchResult("作品", "book")
        store.saveProgress(direct, 1, "第二话", "chapter", 4, 2)
        store.toggleFavorite(direct.copy(sourceId = "source", sourceType = BookSourceEntity.SOURCE_TYPE_COMIC))
        val saved = OnlineReadingStore(file).records.value.single()
        assertEquals("source|book", saved.key)
        assertTrue(saved.isComic)
        assertTrue(saved.isFavorite)
        assertEquals(2, saved.lastOffset)
    }
}
