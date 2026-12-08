package com.myreader.feature.reader.scraper

import android.content.Context
import com.myreader.core.storage.BookSourceEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

@Serializable
internal data class ChapterUpdate(
    val baselineUrl: String,
    val checkedAt: Long,
    val pending: Int
)

@Serializable
private data class CachedChapter(val text: String, val pages: List<String>, val isComic: Boolean)

internal class OnlineChapterCache(private val root: File) {
    private val json = Json { ignoreUnknownKeys = true }
    private val updatesFile = File(root, "updates.json")
    private val updateLock = Mutex()
    private val cacheLock = Mutex()
    private val lastAttempt = ConcurrentHashMap<String, Long>()
    private val _updates = MutableStateFlow<Map<String, ChapterUpdate>>(emptyMap())
    val updates = _updates.asStateFlow()
    private var loaded = false

    private suspend fun loadUpdates() = updateLock.withLock {
        if (!loaded) {
            _updates.value = runCatching {
                json.decodeFromString<Map<String, ChapterUpdate>>(updatesFile.readText())
            }.getOrDefault(emptyMap())
            loaded = true
        }
    }

    private suspend fun publish(key: String, entry: ChapterUpdate) = updateLock.withLock {
        val latest = (_updates.value + (key to entry)).entries.sortedByDescending { it.value.checkedAt }
            .take(800).associate { it.toPair() }
        writeAtomic(updatesFile, json.encodeToString(latest))
        _updates.value = latest
    }

    suspend fun check(
        records: List<OnlineReadingRecord>,
        sources: Map<String, BookSourceEntity>,
        scraper: NovelScraperEngine,
        lang: String,
        force: Boolean = false
    ) = withContext(Dispatchers.IO) {
        loadUpdates()
        val now = System.currentTimeMillis()
        records.filter { record ->
            if (!record.isFavorite || (record.sourceId.isNotEmpty() && record.sourceId !in sources)) return@filter false
            val key = updateKey(record.key, lang)
            val checkedAt = _updates.value[key]?.checkedAt ?: 0L
            force || (now - checkedAt >= CHECK_INTERVAL && now - (lastAttempt[key] ?: 0L) >= RETRY_INTERVAL)
        }.sortedBy { _updates.value[updateKey(it.key, lang)]?.checkedAt ?: 0L }
            .take(if (force) 200 else 12).forEach { rec ->
                currentCoroutineContext().ensureActive()
                val key = updateKey(rec.key, lang)
                lastAttempt[key] = now
                val source = sources[rec.sourceId]
                scraper.fetchCatalog(rec.bookUrl, source, mangaDexLang = lang).getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { catalog ->
                        cacheLock.withLock {
                            val baseline = _updates.value[key]?.baselineUrl ?: initialBaseline(rec, catalog)
                            val next = chaptersAfter(catalog, baseline).size
                            publish(key, ChapterUpdate(baseline, System.currentTimeMillis(), next))
                            writeAtomic(catalogFile(rec.key, lang), json.encodeToString(catalog))
                        }
                    }
            }
    }

    suspend fun cached(book: ScrapedSearchResult, url: String, quality: String): ScrapedChapterMedia? =
        withContext(Dispatchers.IO) {
            val dir = chapterDir(book, url, quality)
            runCatching {
                val cached = json.decodeFromString<CachedChapter>(File(dir, "chapter.json").readText())
                val pages = cached.pages.map { File(dir, it) }
                if (pages.any { !it.isFile }) return@withContext null
                ScrapedChapterMedia(cached.text, pages.map { it.toURI().toString() }, url, cached.isComic)
            }.getOrNull()
        }

    suspend fun savedCatalog(key: String, lang: String): List<ScrapedChapter> = withContext(Dispatchers.IO) {
        runCatching { json.decodeFromString<List<ScrapedChapter>>(catalogFile(key, lang).readText()) }
            .getOrDefault(emptyList())
    }

    suspend fun subscribe(record: OnlineReadingRecord, catalog: List<ScrapedChapter>, lang: String) =
        withContext(Dispatchers.IO) {
            if (catalog.isEmpty()) return@withContext
            cacheLock.withLock {
                loadUpdates()
                val key = updateKey(record.key, lang)
                if (_updates.value[key] == null) {
                    val baseline = initialBaseline(record, catalog)
                    publish(key, ChapterUpdate(baseline, System.currentTimeMillis(), chaptersAfter(catalog, baseline).size))
                }
                writeAtomic(catalogFile(record.key, lang), json.encodeToString(catalog))
            }
        }

    suspend fun cacheLatest(
        record: OnlineReadingRecord,
        book: ScrapedSearchResult,
        catalog: List<ScrapedChapter>,
        lang: String,
        quality: String,
        scraper: NovelScraperEngine,
        progress: (Int, Int, String) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        cacheLock.withLock {
            loadUpdates()
            val key = updateKey(record.key, lang)
            val baseline = _updates.value[key]?.baselineUrl ?: initialBaseline(record, catalog)
            val latest = chaptersAfter(catalog, baseline).ifEmpty {
                catalog.lastOrNull()?.let(::listOf).orEmpty()
            }
            val batch = latest.take(12)
            writeAtomic(catalogFile(record.key, lang), json.encodeToString(catalog))
            batch.forEachIndexed { idx, chapter ->
                currentCoroutineContext().ensureActive()
                if (cached(book, chapter.url, quality) == null) {
                    val media = scraper.fetchChapterMedia(chapter.url, book.sourceRule, mangaDexQuality = quality).getOrThrow()
                    val dir = chapterDir(book, chapter.url, quality)
                    dir.mkdirs()
                    val pages = mutableListOf<String>()
                    try {
                        require(media.imageUrls.isNotEmpty() || media.text.isNotBlank()) { "章节没有可缓存内容" }
                        var imageBytes = 0L
                        for ((page, url) in media.imageUrls.withIndex()) {
                            currentCoroutineContext().ensureActive()
                            val bytes = scraper.downloadCachedPage(url, media.referer, book.sourceRule)
                                ?: error("无法缓存第 ${page + 1} 页")
                            imageBytes += bytes.size
                            require(imageBytes <= 96L * 1024 * 1024) { "单话缓存超过 96 MB" }
                            val name = "page-${page + 1}"
                            File(dir, name).writeBytes(bytes)
                            pages.add(name)
                        }
                        writeAtomic(File(dir, "chapter.json"), json.encodeToString(CachedChapter(media.text, pages, media.isComic)))
                    } catch (error: Exception) {
                        dir.deleteRecursively()
                        throw error
                    }
                }
                publish(key, ChapterUpdate(chapter.url, System.currentTimeMillis(), latest.size - idx - 1))
                progress(idx + 1, batch.size, chapter.title)
            }
            batch.size
        }
    }

    private fun chapterDir(book: ScrapedSearchResult, url: String, quality: String) =
        File(File(root, "chapters"), digest(listOf(book.sourceId, book.bookUrl, url, quality).joinToString("\u0000")))

    private fun catalogFile(key: String, lang: String) =
        File(File(root, "catalogs"), "${digest(updateKey(key, lang))}.json")

    private fun writeAtomic(file: File, content: String) {
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, "${file.name}.tmp")
        temporary.writeText(content)
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        private const val CHECK_INTERVAL = 6L * 60 * 60 * 1_000
        private const val RETRY_INTERVAL = 60L * 60 * 1_000
        @Volatile private var instance: OnlineChapterCache? = null

        fun shared(context: Context): OnlineChapterCache = instance ?: synchronized(this) {
            instance ?: OnlineChapterCache(File(context.applicationContext.cacheDir, "online-chapters"))
                .also { instance = it }
        }

        fun updateKey(key: String, lang: String): String = "$lang|$key"

        internal fun initialBaseline(record: OnlineReadingRecord, catalog: List<ScrapedChapter>): String =
            record.lastChapterUrl.takeIf { last -> catalog.any { it.url == last } }
                ?: catalog.lastOrNull()?.url.orEmpty()

        internal fun chaptersAfter(catalog: List<ScrapedChapter>, baselineUrl: String): List<ScrapedChapter> {
            val previous = catalog.indexOfLast { it.url == baselineUrl }
            return if (previous >= 0) catalog.drop(previous + 1) else emptyList()
        }

        private fun digest(input: String): String = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
