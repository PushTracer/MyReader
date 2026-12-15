package com.myreader.feature.reader.scraper

import com.myreader.core.storage.BookSourceEntity
import java.net.ServerSocket
import java.net.InetAddress
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI
import java.util.Base64
import java.util.zip.ZipFile

class OnlineDownloadReliabilityTest {
    @get:Rule val temp = TemporaryFolder()
    private val engine = NovelScraperEngine()
    private val png = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    )

    private fun comic(base: String) = BookSourceEntity(
        id = "comic", name = "comic", baseUrl = base, searchUrlTemplate = "",
        searchResultSelector = "", titleSelector = "", linkSelector = "", tocSelector = "self",
        contentSelector = "img@src", sourceType = BookSourceEntity.SOURCE_TYPE_COMIC,
        headersJson = """{"User-Agent":"ReaderTest","X-Source":"scope"}"""
    )

    // JVM loopback only. Both page URLs deliberately have the wrong extension.
    private fun withSite(test: suspend (String) -> Unit) {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${server.localPort}"
        fun reply(path: String, headers: Map<String, String>): ByteArray? {
            return when (path) {
                "/novel" -> "<article>${"正文段落。".repeat(40)}</article>".toByteArray()
                "/external" -> if (headers["X-Source"] == null) "<img src='/page.jpg'>".toByteArray() else null
                "/empty" -> "<body></body>".toByteArray()
                "/comic" -> """<img src="/page.jpg">""".toByteArray()
                "/broken" -> """<img src="/page.jpg"><img src="/error.jpg">""".toByteArray()
                "/page.jpg" -> if (headers.get("User-Agent") == "ReaderTest" &&
                    headers.get("X-Source") == "scope" &&
                    headers.get("Referer") in listOf("$base/comic", "$base/broken")
                ) png else null
                "/error.jpg" -> "<html>${"error".repeat(60)}</html>".toByteArray()
                "/cdn.jpg" -> if (headers.get("X-Source") == null &&
                    headers.get("Referer") == "$base/comic"
                ) png else null
                else -> null
            }
        }
        val worker = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: java.net.SocketException) { break }
                socket.use {
                    it.soTimeout = 5000
                    val input = it.getInputStream().bufferedReader()
                    val path = input.readLine()?.split(" ")?.getOrNull(1) ?: return@use
                    val headers = java.util.TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
                    while (true) {
                        val line = input.readLine()?.takeIf { s -> s.isNotBlank() } ?: break
                        headers[line.substringBefore(':')] = line.substringAfter(':').trim()
                    }
                    val bytes = reply(path, headers)
                    val status = if (bytes == null) "404 Not Found" else "200 OK"
                    val out = it.getOutputStream()
                    out.write("HTTP/1.1 $status\r\nConnection: close\r\nContent-Length: ${bytes?.size ?: 0}\r\n\r\n".toByteArray())
                    if (bytes != null) out.write(bytes)
                }
            }
        }
        try {
            runBlocking { test(base) }
        } finally {
            server.close()
            worker.join(1500)
        }
    }

    @Test
    fun txtRequiresEveryChapterAndReplacesOnlyAfterSuccess() = withSite { base ->
        val output = temp.newFile("novel.txt").apply { writeText("original") }
        val chapter = ScrapedChapter("第一章", "$base/novel")
        for (path in listOf("missing", "empty")) {
            val result = engine.downloadBookToTxt("书", listOf(chapter, ScrapedChapter("第二章", "$base/$path")),
                output, requestDelayMs = 0L) { _, _, _ -> }
            assertTrue(result.isFailure)
            assertEquals("original", output.readText())
        }
        engine.downloadBookToTxt("书", listOf(chapter), output) { _, _, _ -> }.getOrThrow()
        assertTrue(output.readText().contains("正文段落"))
        assertEquals(listOf(output), temp.root.listFiles()!!.toList())
    }

    @Test
    fun cancellationPropagatesAndRemovesPartialOutput() = withSite { base ->
        val output = File(temp.root, "novel.txt")
        val failure = runCatching {
            engine.downloadBookToTxt("书", listOf(ScrapedChapter("第一章", "$base/novel")), output) { _, _, _ ->
                throw CancellationException("stop")
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test
    fun cbzRejectsHtmlAndUsesActualFormatEvenForSmallImages() = withSite { base ->
        val output = temp.newFile("comic.cbz").apply { writeText("original") }
        val good = ScrapedChapter("第一话", "$base/comic")
        val bad = ScrapedChapter("第二话", "$base/broken")
        val result = engine.downloadComicToCbz("漫画", listOf(good, bad), output, comic(base)) { _, _, _ -> }
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("第 2 页"))
        assertEquals("original", output.readText())
        engine.downloadComicToCbz("漫画", listOf(good), output, comic(base)) { _, _, _ -> }.getOrThrow()
        ZipFile(output).use { zip ->
            assertEquals(1, zip.size())
            val entry = requireNotNull(zip.getEntry("ch0001_p0001.png"))
            assertArrayEquals(png, zip.getInputStream(entry).use { it.readBytes() })
        }
        assertEquals(listOf(output), temp.root.listFiles()!!.toList())
    }

    @Test
    fun selectedCacheKeepsTrackingPositionAndSurvivesReopen() = withSite { base ->
        val cache = OnlineChapterCache(temp.root)
        val record = OnlineReadingRecord("|book", "书", "book")
        val book = record.toSearchResult()
        val chapters = listOf(ScrapedChapter("一", "$base/novel"), ScrapedChapter("二", "$base/broken"))
        cache.subscribe(record, chapters, "zh")
        val before = cache.updates.value
        assertEquals(1, cache.cacheSelected(record, book, chapters, "zh", "data", engine, listOf(0, 0)) { _, _, _ -> })
        assertEquals(before, cache.updates.value)
        assertEquals(setOf(0), OnlineChapterCache(temp.root).cachedIndices(book, chapters, "data"))
        for (invalid in listOf(emptyList(), listOf(-1), listOf(2), (0..12).toList())) {
            assertTrue(runCatching {
                cache.cacheSelected(record, book, List(13) { chapters[0] }.take(if (invalid.size > 12) 13 else 2),
                    "zh", "data", engine, invalid) { _, _, _ -> }
            }.isFailure)
        }
    }

    @Test
    fun emptyRefreshCannotReplaceSavedNovelCatalog() = withSite { base ->
        val cache = OnlineChapterCache(temp.root)
        val record = OnlineReadingRecord("|book", "书", "book")
        val book = record.toSearchResult()
        val catalog = listOf(ScrapedChapter("第一章", "$base/novel"))
        cache.cacheLatest(record, book, catalog, "zh", "data", engine) { _, _, _ -> }
        val failure = runCatching {
            cache.cacheLatest(record, book, emptyList(), "zh", "data", engine) { _, _, _ -> }
        }
        assertTrue(failure.isFailure)
        val restored = OnlineChapterCache(temp.root)
        assertEquals(catalog, restored.savedCatalog(record.key, "zh"))
        val media = requireNotNull(restored.cached(book, catalog.single().url, "data-saver"))
        assertTrue(media.text.contains("正文段落"))
    }

    @Test
    fun thirdPartyImagesKeepRefererWithoutSourceSecrets() = withSite { base ->
        assertTrue(engine.fetchChapterMedia("$base/external", comic("https://source.example")).isSuccess)
        val bytes = engine.downloadCachedPage("$base/cdn.jpg", "$base/comic", comic("https://source.example"))
        assertArrayEquals(png, requireNotNull(bytes))
        assertNull(engine.downloadCachedPage("$base/error.jpg", "$base/comic", comic(base)))
        assertNull(comicImageExtension(png.copyOf(32)))
    }

    @Test
    fun failedCacheKeepsPendingChapterAndRejectsTruncatedPages() = withSite { base ->
        val cache = OnlineChapterCache(temp.root)
        val record = OnlineReadingRecord("comic|book", "漫画", "book", sourceId = "comic",
            sourceType = BookSourceEntity.SOURCE_TYPE_COMIC, lastChapterUrl = "previous")
        val book = record.toSearchResult(comic(base))
        val good = ScrapedChapter("第一话", "$base/comic")
        val bad = ScrapedChapter("第二话", "$base/broken")
        val catalog = listOf(ScrapedChapter("序", "previous"), good, bad)
        val result = runCatching {
            cache.cacheLatest(record, book, catalog, "zh", "data", engine) { _, _, _ -> }
        }
        assertTrue(result.isFailure)
        val update = cache.updates.value.getValue(OnlineChapterCache.updateKey(record.key, "zh"))
        assertEquals(good.url, update.baselineUrl)
        assertEquals(1, update.pending)
        assertNull(cache.cached(book, bad.url, "data"))
        val saved = requireNotNull(cache.cached(book, good.url, "data"))
        assertEquals(saved, cache.cached(book, good.url, "data-saver"))
        val file = File(URI(saved.imageUrls.single()))
        assertArrayEquals(png, file.readBytes())
        assertEquals(setOf(1), cache.cachedIndices(book, catalog, "data"))
        file.writeBytes(png.copyOf(32))
        assertTrue(cache.cachedIndices(book, catalog, "data").isEmpty())
        assertNull(cache.cached(book, good.url, "data"))
        assertEquals(catalog, OnlineChapterCache(temp.root).savedCatalog(record.key, "zh"))
    }
}
