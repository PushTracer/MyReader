package com.myreader.feature.reader.scraper

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Only included with -PliveDiscovery=true. No real library, accounts or retained content. */
class LiveDiscoveryTest {
    @Test fun readAndSavePublicNovel() = runBlocking {
        verify("builtin_novel_sfacg", "异世界")
    }

    @Test fun readAndSavePublicComic() = runBlocking {
        verify(DiscoveryLinks.PEPPER, DiscoveryLinks.PEPPER_TITLE)
    }

    private suspend fun verify(id: String, query: String) {
        val scraper = NovelScraperEngine()
        val source = BuiltinBookSources.all().single { it.id == id }
        val hits = scraper.searchSite(source.baseUrl, query, source).getOrThrow()
        val book = hits.first()
        val catalog = scraper.fetchCatalog(book.bookUrl, source).getOrThrow()
        assertTrue(catalog.size > 1)
        val sample = catalog.first { !it.title.contains("封面") && !it.title.contains("彩插") }
        val dir = Files.createTempDirectory("discovery-live").toFile()
        try {
            val saved = if (book.isComic) {
                scraper.downloadComicToCbz(book.title, listOf(sample), File(dir,"chapter.cbz"), source) { _,_,_ -> }.getOrThrow()
            } else {
                scraper.downloadBookToTxt(book.title, listOf(sample), File(dir,"chapter.txt"), source) { _,_,_ -> }.getOrThrow()
            }
            val units = if (book.isComic) ZipFile(saved).use { zip ->
                zip.entries().asSequence().count { entry ->
                    zip.getInputStream(entry).use { comicImageExtension(it.readBytes()) != null }
                }.also { assertEquals(zip.size(), it); assertTrue(it > 1) }
            } else saved.readText().also { assertFalse(it.contains('�')); assertTrue(it.length > 150) }.length
            println("LIVE $id hits=${hits.size} chapters=${catalog.size} units=$units bytes=${saved.length()}")
        } finally {
            dir.deleteRecursively()
        }
    }
}
