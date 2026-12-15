package com.myreader.feature.reader.scraper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OfflinePreparationTest {
    private val catalog = List(25) { ScrapedChapter(title = "第 ${it + 1} 章", url = "https://book.example/$it") }

    @Test fun aGapStopsOfflineProgressEvenWhenLaterChaptersAreCached() {
        val plan = planOfflinePreparation(catalog, catalog[11].url, setOf(11, 12, 14))!!
        assertEquals(11, plan.startIndex)
        assertEquals(12, plan.lastContinuousIndex)
        assertEquals(13, plan.firstGapIndex)
        assertEquals(listOf(13) + (15..22).toList(), plan.missingInBatch)
    }

    @Test fun anchorsAreExactAndRemovedChapterNeverFallsBackToIndex() {
        assertNull(planOfflinePreparation(catalog, "https://book.example/old", catalog.indices.toSet()))
        assertNull(planOfflinePreparation(emptyList(), "", emptySet()))
        val reordered = catalog.reversed()
        val plan = planOfflinePreparation(reordered, catalog[11].url, emptySet())!!
        assertEquals(13, plan.startIndex)
        assertNull(plan.lastContinuousIndex)
        assertEquals(13, plan.firstGapIndex)
    }

    @Test fun preparationIsBoundedAndAnAlreadyPreparedBatchIsNotDownloaded() {
        val first = planOfflinePreparation(catalog, null, emptySet())!!
        assertEquals((0..11).toList(), first.missingInBatch)
        val ready = planOfflinePreparation(catalog, null, (0..11).toSet())!!
        assertEquals(11, ready.lastContinuousIndex)
        assertEquals(emptyList<Int>(), ready.missingInBatch)
    }
}
