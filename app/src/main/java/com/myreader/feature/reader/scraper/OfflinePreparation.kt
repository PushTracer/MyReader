package com.myreader.feature.reader.scraper

/** A contiguous run starts at the exact saved chapter, never after a missing/removed chapter. */
internal data class OfflinePreparation(
    val startIndex: Int,
    val lastContinuousIndex: Int?,
    val firstGapIndex: Int?,
    val missingInBatch: List<Int>
)

internal fun planOfflinePreparation(
    catalog: List<ScrapedChapter>,
    resumeUrl: String?,
    cached: Set<Int>
): OfflinePreparation? {
    if (catalog.isEmpty()) return null
    val start = if (resumeUrl.isNullOrBlank()) 0 else catalog.indexOfFirst { it.url == resumeUrl }
    if (start < 0) return null
    val gap = (start..catalog.lastIndex).firstOrNull { it !in cached }
    val last = (gap?.minus(1) ?: catalog.lastIndex).takeIf { it >= start }
    // Prepare a bounded next batch, not the entire book. If this batch is ready,
    // a gap after it is informational; a tap never downloads distant chapters.
    val batchEnd = minOf(catalog.lastIndex, start + OFFLINE_BATCH_CHAPTERS - 1)
    return OfflinePreparation(start, last, gap, (start..batchEnd).filterNot { it in cached })
}
