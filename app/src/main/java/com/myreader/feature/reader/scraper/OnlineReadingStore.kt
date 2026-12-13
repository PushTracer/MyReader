package com.myreader.feature.reader.scraper

import android.content.Context
import com.myreader.core.storage.BookSourceEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
data class OnlineReadingRecord(
    val key: String,
    val title: String,
    val bookUrl: String,
    val author: String = "",
    val summary: String = "",
    val coverUrl: String = "",
    val sourceId: String = "",
    val sourceName: String = "",
    val sourceType: Int = BookSourceEntity.SOURCE_TYPE_NOVEL,
    val isFavorite: Boolean = false,
    val lastChapterUrl: String = "",
    val lastChapterTitle: String = "",
    val lastChapterIndex: Int = 0,
    val totalChapters: Int = 0,
    val lastOffset: Int = 0,
    val updatedAt: Long = System.currentTimeMillis()
) {
    val isComic: Boolean get() = sourceType == BookSourceEntity.SOURCE_TYPE_COMIC

    fun toSearchResult(sourceRule: BookSourceEntity? = null): ScrapedSearchResult = ScrapedSearchResult(
        title = title,
        bookUrl = bookUrl,
        author = author,
        summary = summary,
        coverUrl = coverUrl,
        sourceId = sourceId,
        sourceName = sourceName.ifBlank { sourceRule?.name ?: "在线书源" },
        sourceType = sourceType,
        sourceRule = sourceRule
    )
}

/**
 * Crash-safe JSON persistence for Discovery online favorites ("追更书架") and reading progress
 * (last chapter URL/index + novel scroll or comic page offset), plus online reader preferences.
 */
class OnlineReadingStore(private val storageFile: File) {

    constructor(context: Context) : this(File(context.applicationContext.filesDir, "online_reading_list.json"))

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    private val _records = MutableStateFlow(loadFromDisk())
    val records: StateFlow<List<OnlineReadingRecord>> = _records.asStateFlow()

    private fun loadFromDisk(): List<OnlineReadingRecord> {
        return runCatching {
            if (!storageFile.exists()) return emptyList()
            val raw = storageFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) return emptyList()
            // A single incompatible record must not erase the rest on the next progress save.
            json.parseToJsonElement(raw).jsonArray.mapNotNull { entry ->
                runCatching { json.decodeFromJsonElement<OnlineReadingRecord>(entry) }.getOrNull()
            }
                .sortedWith(compareByDescending<OnlineReadingRecord> { it.isFavorite }.thenByDescending { it.updatedAt })
        }.getOrDefault(emptyList())
    }

    private fun persistLocked(list: List<OnlineReadingRecord>) {
        val sorted = list
            .sortedWith(compareByDescending<OnlineReadingRecord> { it.isFavorite }.thenByDescending { it.updatedAt })
            .take(200)
        runCatching {
            val parent = storageFile.absoluteFile.parentFile
            parent?.mkdirs()
            val tmp = File.createTempFile("reading-", ".tmp", parent)
            try {
                tmp.writeText(json.encodeToString(sorted), Charsets.UTF_8)
                Files.move(tmp.toPath(), storageFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                tmp.delete()
            }
        }
        _records.value = sorted
    }

    private fun List<OnlineReadingRecord>.indexOfBook(sourceId: String, bookUrl: String): Int {
        val key = buildKey(sourceId, bookUrl)
        val exact = indexOfFirst { it.key == key }
        if (exact >= 0) return exact
        // Older direct links have no source. Never merge two distinct named sources by URL.
        return indexOfFirst { it.bookUrl == bookUrl && (it.sourceId.isBlank() || sourceId.isBlank()) }
    }

    fun find(sourceId: String, bookUrl: String): OnlineReadingRecord? {
        val current = _records.value
        return current.getOrNull(current.indexOfBook(sourceId, bookUrl))
    }

    private fun OnlineReadingRecord.withSource(book: ScrapedSearchResult): OnlineReadingRecord {
        if (book.sourceId.isBlank()) return this
        return copy(
            key = buildKey(book.sourceId, book.bookUrl),
            sourceId = book.sourceId,
            sourceName = book.sourceName,
            sourceType = book.sourceType
        )
    }

    fun toggleFavorite(book: ScrapedSearchResult): OnlineReadingRecord {
        synchronized(lock) {
            val key = buildKey(book.sourceId, book.bookUrl)
            val current = _records.value.toMutableList()
            val idx = current.indexOfBook(book.sourceId, book.bookUrl)
            val updated = if (idx >= 0) {
                val old = current[idx].withSource(book)
                val next = old.copy(
                    title = book.title.ifBlank { old.title },
                    author = book.author.ifBlank { old.author },
                    coverUrl = book.coverUrl.ifBlank { old.coverUrl },
                    summary = book.summary.ifBlank { old.summary },
                    isFavorite = !old.isFavorite,
                    updatedAt = System.currentTimeMillis()
                )
                current[idx] = next
                next
            } else {
                val created = OnlineReadingRecord(
                    key = key,
                    title = book.title,
                    bookUrl = book.bookUrl,
                    author = book.author,
                    summary = book.summary,
                    coverUrl = book.coverUrl,
                    sourceId = book.sourceId,
                    sourceName = book.sourceName,
                    sourceType = book.sourceType,
                    isFavorite = true,
                    updatedAt = System.currentTimeMillis()
                )
                current.add(0, created)
                created
            }
            persistLocked(current)
            return updated
        }
    }

    fun saveProgress(
        book: ScrapedSearchResult,
        chapterIndex: Int,
        chapterTitle: String,
        chapterUrl: String,
        totalChapters: Int,
        offset: Int = 0
    ): OnlineReadingRecord {
        synchronized(lock) {
            val key = buildKey(book.sourceId, book.bookUrl)
            val current = _records.value.toMutableList()
            val idx = current.indexOfBook(book.sourceId, book.bookUrl)
            val updated = if (idx >= 0) {
                val old = current[idx].withSource(book)
                val next = old.copy(
                    title = book.title.ifBlank { old.title },
                    author = book.author.ifBlank { old.author },
                    coverUrl = book.coverUrl.ifBlank { old.coverUrl },
                    summary = book.summary.ifBlank { old.summary },
                    lastChapterUrl = chapterUrl,
                    lastChapterTitle = chapterTitle,
                    lastChapterIndex = chapterIndex.coerceAtLeast(0),
                    totalChapters = totalChapters.coerceAtLeast(old.totalChapters),
                    lastOffset = offset.coerceAtLeast(0),
                    updatedAt = System.currentTimeMillis()
                )
                current[idx] = next
                next
            } else {
                val created = OnlineReadingRecord(
                    key = key,
                    title = book.title,
                    bookUrl = book.bookUrl,
                    author = book.author,
                    summary = book.summary,
                    coverUrl = book.coverUrl,
                    sourceId = book.sourceId,
                    sourceName = book.sourceName,
                    sourceType = book.sourceType,
                    isFavorite = false,
                    lastChapterUrl = chapterUrl,
                    lastChapterTitle = chapterTitle,
                    lastChapterIndex = chapterIndex.coerceAtLeast(0),
                    totalChapters = totalChapters.coerceAtLeast(0),
                    lastOffset = offset.coerceAtLeast(0),
                    updatedAt = System.currentTimeMillis()
                )
                current.add(0, created)
                created
            }
            persistLocked(current)
            return updated
        }
    }

    fun remove(key: String) {
        synchronized(lock) {
            persistLocked(_records.value.filterNot { it.key == key })
        }
    }

    internal fun mergeFromLan(incoming: List<OnlineReadingRecord>) {
        synchronized(lock) {
            val local = _records.value.associateBy { it.key }.toMutableMap()
            var changed = false
            for (record in incoming) {
                val previous = local[record.key]
                if (previous == null || record.updatedAt > previous.updatedAt) {
                    local[record.key] = record
                    changed = true
                }
            }
            if (changed) persistLocked(local.values.toList())
        }
    }

    companion object {
        @Volatile private var instance: OnlineReadingStore? = null

        internal fun shared(context: Context): OnlineReadingStore = instance ?: synchronized(this) {
            instance ?: OnlineReadingStore(context.applicationContext).also { instance = it }
        }

        fun buildKey(sourceId: String, bookUrl: String): String = "${sourceId.trim()}|${bookUrl.trim()}"
    }
}
