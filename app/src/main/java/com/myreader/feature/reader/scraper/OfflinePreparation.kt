package com.myreader.feature.reader.scraper

internal const val OFFLINE_PREPARE_LIMIT_MB = 128
internal const val OFFLINE_DISK_RESERVE_MB = 96

/** Count prepared files only; never evict anything already available offline. */
internal class OfflinePreparationBudget(
    private var remaining: Long = OFFLINE_PREPARE_LIMIT_MB * 1024L * 1024L,
    private val reserve: Long = OFFLINE_DISK_RESERVE_MB * 1024L * 1024L
) {
    fun account(bytes: Long, available: Long) {
        require(bytes >= 0 && available >= reserve && bytes <= available - reserve) {
            "剩余空间不足，已完成的缓存保留"
        }
        require(bytes <= remaining) { "本次补齐达到 $OFFLINE_PREPARE_LIMIT_MB MiB，已完成的缓存保留" }
        remaining -= bytes
    }
}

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
