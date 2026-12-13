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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
private data class CachedChapter(
    val text: String,
    val pages: List<String>,
    val isComic: Boolean,
    val pageSizes: List<Long> = emptyList()
)

internal const val MAX_COMIC_PAGE_BYTES = 20L * 1024 * 1024

internal fun isCacheableProse(text: String): Boolean =
    text.isNotBlank() && !text.trimStart().startsWith("该章节可能为官网 VIP 付费章节或彩插页")

// Match formats supported by ComicArchiveEngine even when the CDN URL has no extension.
internal fun comicImageExtension(bytes: ByteArray): String? {
    if (bytes.size < 24) return null
    fun matches(offset: Int, signature: String) = signature.indices.all {
        bytes[offset + it] == signature[it].code.toByte()
    }
    return when {
        matches(0, "\u00ff\u00d8\u00ff") && matches(bytes.size - 2, "\u00ff\u00d9") -> "jpg"
        matches(0, "\u0089PNG\r\n\u001a\n") && matches(bytes.size - 8, "IEND") -> "png"
        matches(0, "RIFF") && matches(8, "WEBP") &&
            java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(4) == bytes.size - 8 -> "webp"
        (matches(0, "GIF87a") || matches(0, "GIF89a")) && matches(bytes.lastIndex, ";") -> "gif"
        matches(0, "BM") &&
            java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(2) == bytes.size -> "bmp"
        else -> null
    }
}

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
                            writeAtomic(catalogFile(rec.key, lang), json.encodeToString(catalog))
                            publish(key, ChapterUpdate(baseline, System.currentTimeMillis(), next))
                        }
                    }
            }
    }

    suspend fun cached(book: ScrapedSearchResult, url: String, quality: String): ScrapedChapterMedia? =
        withContext(Dispatchers.IO) {
            val dir = chapterDir(book, url, quality)
            runCatching {
                val cached = json.decodeFromString<CachedChapter>(File(dir, "chapter.json").readText())
                if (cached.isComic != book.isComic) return@withContext null
                if (cached.isComic && cached.pages.isEmpty()) return@withContext null
                if (!cached.isComic && !isCacheableProse(cached.text)) return@withContext null
                if (cached.pageSizes.isNotEmpty() && cached.pageSizes.size != cached.pages.size) return@withContext null
                val pages = cached.pages.mapIndexed { index, name ->
                    if (name != "page-${index + 1}") return@withContext null
                    val file = File(dir, name)
                    val size = file.length()
                    if (!file.isFile || size !in 24L..MAX_COMIC_PAGE_BYTES) return@withContext null
                    // Legacy manifests predate image validation and may contain HTML error pages.
                    if (cached.pageSizes.isEmpty()) {
                        if (comicImageExtension(file.readBytes()) == null) return@withContext null
                    } else if (size != cached.pageSizes[index]) return@withContext null
                    file
                }
                val referer = url.toHttpUrlOrNull()?.toString().orEmpty()
                ScrapedChapterMedia(cached.text, pages.map { it.toURI().toString() }, referer, cached.isComic)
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
                writeAtomic(catalogFile(record.key, lang), json.encodeToString(catalog))
                if (_updates.value[key] == null) {
                    val baseline = initialBaseline(record, catalog)
                    publish(key, ChapterUpdate(baseline, System.currentTimeMillis(), chaptersAfter(catalog, baseline).size))
                }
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
        require(catalog.isNotEmpty()) { "没有可缓存的章节目录" }
        cacheLock.withLock {
            loadUpdates()
            val key = updateKey(record.key, lang)
            val baseline = _updates.value[key]?.baselineUrl ?: initialBaseline(record, catalog)
            val latest = chaptersAfter(catalog, baseline).ifEmpty { listOf(catalog.last()) }
            val batch = latest.take(12)
            writeAtomic(catalogFile(record.key, lang), json.encodeToString(catalog))
            batch.forEachIndexed { idx, chapter ->
                currentCoroutineContext().ensureActive()
                if (cached(book, chapter.url, quality) == null) {
                    val media = scraper.fetchChapterMedia(chapter.url, book.sourceRule, mangaDexQuality = quality).getOrThrow()
                    require(media.isComic == book.isComic &&
                        (if (media.isComic) media.imageUrls.isNotEmpty() else isCacheableProse(media.text))) {
                        "《${chapter.title}》没有可缓存内容"
                    }
                    val dir = chapterDir(book, chapter.url, quality)
                    val manifest = File(dir, "chapter.json")
                    dir.mkdirs()
                    // An invalid old manifest must never expose partially rewritten pages.
                    Files.deleteIfExists(manifest.toPath())
                    val pages = mutableListOf<String>()
                    val sizes = mutableListOf<Long>()
                    try {
                        var imageBytes = 0L
                        for ((page, url) in media.imageUrls.withIndex()) {
                            currentCoroutineContext().ensureActive()
                            val bytes = scraper.downloadCachedPage(url, media.referer.ifBlank { chapter.url }, book.sourceRule)
                                ?: error("无法缓存第 ${page + 1} 页")
                            currentCoroutineContext().ensureActive()
                            imageBytes += bytes.size
                            require(imageBytes <= 96L * 1024 * 1024) { "单话缓存超过 96 MB" }
                            val name = "page-${page + 1}"
                            File(dir, name).writeBytes(bytes)
                            pages.add(name)
                            sizes.add(bytes.size.toLong())
                        }
                        currentCoroutineContext().ensureActive()
                        writeAtomic(manifest, json.encodeToString(CachedChapter(media.text, pages, media.isComic, sizes)))
                    } catch (error: Exception) {
                        dir.deleteRecursively()
                        throw error
                    }
                }
                currentCoroutineContext().ensureActive()
                publish(key, ChapterUpdate(chapter.url, System.currentTimeMillis(), latest.size - idx - 1))
                progress(idx + 1, batch.size, chapter.title)
            }
            batch.size
        }
    }

    private fun chapterDir(book: ScrapedSearchResult, url: String, quality: String): File {
        val chapters = File(root, "chapters")
        fun directory(variant: String) =
            File(chapters, digest(listOf(book.sourceId, book.bookUrl, url, variant).joinToString("\u0000")))
        if (book.sourceId == "builtin_comic_mangadex" || url.toHttpUrlOrNull()?.host == "api.mangadex.org") {
            return directory(quality)
        }
        // MangaDex quality changes must not hide novels or single-quality comics cached previously.
        val standard = directory("data-saver")
        if (File(standard, "chapter.json").isFile) return standard
        return directory("data").takeIf { File(it, "chapter.json").isFile } ?: standard
    }

    private fun catalogFile(key: String, lang: String) =
        File(File(root, "catalogs"), "${digest(updateKey(key, lang))}.json")

    private fun writeAtomic(file: File, content: String) {
        file.parentFile?.mkdirs()
        val temporary = File.createTempFile("chapter-", ".tmp", file.parentFile)
        try {
            temporary.writeText(content)
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temporary.delete()
        }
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
