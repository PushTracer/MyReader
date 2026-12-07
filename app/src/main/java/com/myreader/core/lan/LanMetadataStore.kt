package com.myreader.core.lan

import android.content.Context
import androidx.room.withTransaction
import com.myreader.core.storage.BookmarkEntity
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/** Persists an observed metadata revision for the existing Room rows. */
internal class LanMetadataStore(
    context: Context,
    private val database: MyReaderDatabase,
    private val fingerprints: LanFingerprints
) {
    private val prefs = context.getSharedPreferences("myreader_lan_metadata", Context.MODE_PRIVATE)
    private val lock = Mutex()

    fun lastObserved(item: LibraryItemEntity): Long =
        runCatching { prefs.getLong("${item.id}.revision", item.createdAt) }.getOrDefault(item.createdAt)

    suspend fun snapshot(itemId: String): LanItemMetadata? = lock.withLock {
        database.withTransaction { observe(itemId) }
    }

    suspend fun apply(itemId: String, update: LanItemMetadata): Boolean = lock.withLock {
        if (update.itemId != itemId || update.metadataUpdatedAt !in 0 until Long.MAX_VALUE ||
            update.title?.let { it.isBlank() || it.length > 500 } == true ||
            update.folderTag?.let { it.isBlank() || it.length > 200 } == true ||
            update.bookmarks?.let { marks ->
                marks.size > 10_000 || marks.any {
                    it.createdAt < 0 || it.position < 0 || maxOf(it.label.length, it.excerpt.length, it.note.length) > 65_536
                }
            } == true
        ) return@withLock false
        val updated = database.withTransaction {
            val before = observe(itemId) ?: return@withTransaction null
            if (update.metadataUpdatedAt < before.metadataUpdatedAt ||
                update.contentFingerprint.isNotEmpty() && update.contentFingerprint != before.contentFingerprint
            ) return@withTransaction null
            val title = update.title?.trim() ?: before.title
            val folder = update.folderTag?.trim() ?: before.folderTag
            val marks = update.bookmarks?.distinct() ?: before.bookmarks.orEmpty()
            if (title != before.title && title != null) database.libraryDao().updateTitle(itemId, title)
            if (folder != before.folderTag && folder != null) database.libraryDao().updateFolder(itemId, folder)
            val bookmarks = database.bookmarkDao()
            val wanted = marks.toMutableSet()
            for (bookmark in bookmarks.getForItemSnapshot(itemId)) {
                if (!wanted.remove(bookmark.toDto())) bookmarks.delete(bookmark)
            }
            for (bookmark in wanted) {
                bookmarks.insert(BookmarkEntity(itemId = itemId, label = bookmark.label,
                    position = bookmark.position, excerpt = bookmark.excerpt,
                    note = bookmark.note, createdAt = bookmark.createdAt))
            }
            before.copy(metadataUpdatedAt = update.metadataUpdatedAt, title = title, folderTag = folder, bookmarks = marks)
        } ?: return@withLock false
        remember(updated, signature(updated))
        true
    }

    private suspend fun observe(itemId: String): LanItemMetadata? {
        val item = database.libraryDao().getById(itemId)?.takeUnless { it.isPrivate } ?: return null
        val marks = database.bookmarkDao().getForItemSnapshot(itemId).map { it.toDto() }
        val metadata = LanItemMetadata(itemId, lastObserved(item), fingerprints.of(item),
            item.title, item.folderTag, marks)
        val signature = signature(metadata)
        val previous = runCatching { prefs.getString("$itemId.signature", null) }.getOrNull()
        if (previous == signature) return metadata
        val changed = if (previous == null) {
            maxOf(metadata.metadataUpdatedAt, marks.maxOfOrNull { it.createdAt } ?: 0L)
        } else {
            maxOf(System.currentTimeMillis(), metadata.metadataUpdatedAt + 1)
        }
        return metadata.copy(metadataUpdatedAt = changed).also { remember(it, signature) }
    }

    private fun signature(metadata: LanItemMetadata): String {
        val sorted = metadata.bookmarks.orEmpty().map { Json.encodeToString(it) }.sorted()
        val values = listOf(metadata.title.orEmpty(), metadata.folderTag.orEmpty()) + sorted
        return MessageDigest.getInstance("SHA-256").digest(Json.encodeToString(values).toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private fun remember(metadata: LanItemMetadata, signature: String) {
        prefs.edit().putLong("${metadata.itemId}.revision", metadata.metadataUpdatedAt)
            .putString("${metadata.itemId}.signature", signature).apply()
    }

    private fun BookmarkEntity.toDto() = LanBookmarkDto(label, position, excerpt, note, createdAt)
}
