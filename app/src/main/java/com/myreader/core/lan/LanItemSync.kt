package com.myreader.core.lan

import androidx.room.withTransaction
import com.myreader.core.storage.BookmarkEntity
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest

internal class LanFingerprints {
    private data class Entry(val size: Long, val modified: Long, val value: String)

    private val cache = object : LinkedHashMap<String, Entry>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>): Boolean =
            size > 4096
    }

    fun of(item: LibraryItemEntity): String = of(File(item.filePath))

    fun of(file: File): String {
        if (!file.isFile) return ""
        val size = file.length()
        val modified = file.lastModified()
        synchronized(cache) {
            cache[file.path]?.let { if (it.size == size && it.modified == modified) return it.value }
        }
        val fingerprint = runCatching {
            RandomAccessFile(file, "r").use { input ->
                val digest = MessageDigest.getInstance("SHA-256")
                val sample = ByteArray(minOf(65536L, size).toInt())
                input.readFully(sample)
                digest.update(sample)
                input.seek(size - sample.size)
                input.readFully(sample)
                digest.update(sample)
                digest.digest(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(size).array())
                    .joinToString("") { "%02x".format(it) }
            }
        }.getOrDefault("")
        if (fingerprint.isNotEmpty() && size == file.length() && modified == file.lastModified()) {
            synchronized(cache) { cache[file.path] = Entry(size, modified, fingerprint) }
            return fingerprint
        }
        return ""
    }

    fun matches(item: LibraryItemEntity, fingerprint: String, title: String, mediaType: String, size: Long): Boolean =
        !item.isPrivate && item.fileSizeBytes == size &&
            MediaType.fromWireName(item.mediaType) == MediaType.fromWireName(mediaType) &&
            if (fingerprint.isNotEmpty()) of(item) == fingerprint else item.title == title
}

internal fun compareLanProgress(
    incoming: Float,
    incomingTime: Long,
    current: Float,
    currentTime: Long,
    preferFurthest: Boolean
): Int = if (preferFurthest && incoming != current) {
    incoming.compareTo(current)
} else {
    incomingTime.compareTo(currentTime).takeIf { it != 0 } ?: incoming.compareTo(current)
}

private val contentRange = Regex("bytes (\\d+)-(\\d+)/(\\d+)")

internal fun parseDownloadRange(raw: String?, requestedOffset: Long, expectedTotal: Long): Long? {
    val groups = raw?.let(contentRange::matchEntire)?.groupValues ?: return null
    val start = groups[1].toLongOrNull() ?: return null
    val end = groups[2].toLongOrNull() ?: return null
    val total = groups[3].toLongOrNull() ?: return null
    return total.takeIf { start == requestedOffset && end == total - 1 && total > start && total == expectedTotal }
}

internal suspend fun MyReaderDatabase.mergeLanItem(
    itemId: String,
    update: LanProgressUpdate,
    onProgressReplaced: (suspend (LibraryItemEntity, LibraryItemEntity) -> Unit)? = null
): Boolean {
    var replacement: Pair<LibraryItemEntity, LibraryItemEntity>? = null
    val ok = withTransaction {
        val library = libraryDao()
        val item = library.getById(itemId)?.takeUnless { it.isPrivate } ?: return@withTransaction false
        if (!update.progress.isFinite() || update.progress !in 0f..1f || update.lastPosition < 0 ||
            update.totalUnits < 0 || update.lastOpenedAt < 0
        ) return@withTransaction false

        val order = compareLanProgress(
            update.progress, update.lastOpenedAt, item.progress, item.lastOpenedAt, update.preferFurthest
        )
        if (order > 0) {
            library.updateProgress(item.id, update.lastPosition, update.totalUnits, update.progress, update.lastOpenedAt)
            if (onProgressReplaced != null) {
                replacement = item to item.copy(lastPosition = update.lastPosition, totalUnits = update.totalUnits,
                    progress = update.progress, lastOpenedAt = update.lastOpenedAt)
            }
        }
        val folder = update.folderTag?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 }
        if (folder != null && (update.lastOpenedAt > item.lastOpenedAt ||
                (update.lastOpenedAt == item.lastOpenedAt && folder > item.folderTag))
        ) {
            library.updateFolder(item.id, folder)
        }
        if (update.bookmarks.isNotEmpty()) {
            val bookmarks = bookmarkDao()
            val existing = bookmarks.getForItemSnapshot(itemId)
                .mapTo(hashSetOf()) { LanBookmarkDto(it.label, it.position, it.excerpt, it.note, it.createdAt) }
            for (bookmark in update.bookmarks) {
                if (!existing.add(bookmark)) continue
                bookmarks.insert(BookmarkEntity(itemId = itemId, label = bookmark.label, position = bookmark.position,
                    excerpt = bookmark.excerpt, note = bookmark.note, createdAt = bookmark.createdAt))
            }
        }
        true
    }
    if (ok && onProgressReplaced != null) {
        replacement?.let { (before, after) -> onProgressReplaced(before, after) }
    }
    return ok
}

internal fun recoveryKey(deviceId: String, item: LanCatalogItem): String? {
    if (deviceId.isBlank() || item.id.isBlank() || item.contentFingerprint.isBlank() || item.fileSizeBytes <= 0) return null
    val identity = listOf(deviceId, item.id, item.contentFingerprint, item.fileSizeBytes.toString())
        .joinToString("") { "${it.length}:$it" }
    return java.util.UUID.nameUUIDFromBytes(identity.toByteArray()).toString()
}
