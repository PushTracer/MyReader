package com.myreader.core.cloud

import com.myreader.core.storage.MediaType
import kotlinx.serialization.Serializable

@Serializable
data class SyncManifest(
    val updatedAt: Long = System.currentTimeMillis(),
    val records: List<SyncProgressRecord> = emptyList(),
    val bookmarks: List<SyncBookmarkRecord> = emptyList()
)

@Serializable
data class SyncProgressRecord(
    val title: String,
    val mediaType: String,
    val lastPosition: Long,
    val totalUnits: Long,
    val progress: Float,
    val lastOpenedAt: Long,
    val folderTag: String? = null,
    val folderUpdatedAt: Long? = null
) {
    internal val book get() = cloudBookKey(title, mediaType)
}

@Serializable
data class SyncBookmarkRecord(
    val title: String,
    val mediaType: String,
    val label: String,
    val position: Long,
    val excerpt: String = "",
    val note: String = "",
    val createdAt: Long
) {
    internal val book get() = cloudBookKey(title, mediaType)
}

internal data class CloudBookKey(val title: String, val mediaType: String)

internal fun cloudBookKey(title: String, mediaType: String): CloudBookKey =
    CloudBookKey(title, MediaType.fromWireName(mediaType).name)

// Equal timestamps resolve consistently on every device, regardless of sync order.
internal val cloudProgressOrder = compareBy<SyncProgressRecord>(
    { it.lastOpenedAt }, { it.lastPosition }, { it.totalUnits }, { it.progress }
)
private val categoryOrder = compareBy<SyncProgressRecord>({ it.folderUpdatedAt ?: 0L }, { it.folderTag })

internal fun mergeCloudMetadata(remote: SyncManifest, local: SyncManifest, now: Long): SyncManifest {
    val records = (remote.records + local.records).groupBy { it.book }.map { (key, versions) ->
        val progress = versions.maxWith(cloudProgressOrder)
        val category = versions.filter { it.folderTag != null }.maxWithOrNull(categoryOrder)
        progress.copy(mediaType = key.mediaType, folderTag = category?.folderTag, folderUpdatedAt = category?.folderUpdatedAt)
    }.sortedWith(compareBy({ it.title }, { it.mediaType }))
    val bookmarks = (remote.bookmarks + local.bookmarks).map { it.copy(mediaType = it.book.mediaType) }
        .distinct()
        .sortedWith(compareBy({ it.title }, { it.mediaType }, { it.createdAt }, { it.position }, { it.label }, { it.excerpt }, { it.note }))
    val merged = remote.copy(records = records, bookmarks = bookmarks)
    return if (merged == remote) remote else merged.copy(updatedAt = now)
}

internal fun categoryChange(
    folder: String, previouslySynced: String?, remote: SyncProgressRecord?, now: Long
): Pair<String?, Long?> = when {
    previouslySynced != null && previouslySynced != folder ->
        folder to maxOf(now, (remote?.folderUpdatedAt ?: 0L).coerceAtMost(Long.MAX_VALUE - 1) + 1)
    previouslySynced == null && remote?.folderTag == null && folder !in DEFAULT_FOLDERS -> folder to now
    else -> null to null
}

private val DEFAULT_FOLDERS = setOf("默认书架", "GitHub 云端")
