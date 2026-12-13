package com.myreader.feature.reader.scraper

import com.myreader.core.storage.BookSourceEntity
import java.nio.charset.Charset
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class DiscoveryFlowTest {
    private val sources = BuiltinBookSources.all()
    private fun source(id: String) = sources.single { it.id == id }
    private val pepper = source(DiscoveryLinks.PEPPER)
    private val wiki = source(DiscoveryLinks.WIKI)
    private fun engine(body: (String) -> ByteArray) = NovelScraperEngine(
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body(request.url.toString()).toResponseBody()).build()
        }.build()
    )

    @Test fun classicSearchTocAndTextExcludeNavigation() = runBlocking {
        val engine = engine { url ->
            if ("001" in url) """<div class="mw-parser-output"><table><tr><td>前一页</td></tr></table>
                <p>开篇第一段。</p><p>这是第二段。</p></div>""".toByteArray()
            else """<div class="mw-parser-output"><ul>
                <li><a href="/wiki/帮助">帮助</a></li>
                <li><a href="/wiki/西遊記/第001回">第一回</a> 灵根育孕</li>
                <li><a href="/wiki/西遊記/第002回">第二回</a></li>
                </ul></div>""".toByteArray()
        }
        val result = engine.searchSite(wiki.baseUrl, "《西游记》", wiki).getOrThrow().single()
        val chapters = engine.fetchCatalog(result.bookUrl, wiki).getOrThrow()
        assertEquals(listOf("第一回 灵根育孕", "第二回"), chapters.map { it.title })
        val text = engine.fetchChapterText(chapters.first().url, wiki).getOrThrow()
        assertTrue(text.contains("开篇第一段。"))
        assertFalse(text.contains("前一页"))
    }

    @Test fun comicIsOneSeriesWithOrderedEpisodesAndNoUnrelatedHits() = runBlocking {
        val engine = engine { url ->
            if ("/webcomic/" in url) """<img src="/logo.jpg"><div class="webcomic-page">
                <img data-src="//cdn.example/one.jpg"><img src="/two.jpg"></div>""".toByteArray()
            else listOf(2, 1).joinToString("") {
                """<figure class="thumbnail"><figcaption><a href="/cn/webcomic/ep0${it}_x.html">第${it}集</a></figcaption></figure>"""
            }.toByteArray()
        }
        val book = engine.searchSite(pepper.baseUrl, "小辣椒", pepper).getOrThrow().single()
        val chapters = engine.fetchCatalog(book.bookUrl, pepper).getOrThrow()
        assertEquals(listOf("第1集","第2集"), chapters.map { it.title })
        val images = engine.fetchChapterMedia(chapters.first().url, pepper).getOrThrow()
        assertEquals(listOf("https://cdn.example/one.jpg","https://www.peppercarrot.com/two.jpg"), images.imageUrls)
        assertTrue(engine.searchSite(pepper.baseUrl, "不相关", pepper).getOrThrow().isEmpty())
        assertEquals(1, engine.searchSite(pepper.baseUrl, "第2集", pepper).getOrThrow().size)
    }

    @Test fun jjwxcUpgradesLinksAndDecodesChinese() = runBlocking {
        val source = source("builtin_novel_jjwxc")
        val engine = engine { url ->
            val html = when {
                "chapterid=" in url -> """<div class="novelbody">春日的远山。</div>"""
                "onebook.php" in url -> """<a itemprop="url" href="http://www.jjwxc.net/onebook.php?novelid=1&amp;chapterid=1">一</a>"""
                else -> """<h3 class="title"><a class="track" href="http://www.jjwxc.net/onebook.php?novelid=1">远山</a></h3>"""
            }
            ("<meta charset='gb18030'>" + html).toByteArray(Charset.forName("GB18030"))
        }
        val hit = engine.searchSite(source.baseUrl, "远山", source).getOrThrow().single()
        assertEquals("远山", hit.title)
        assertTrue(hit.bookUrl.startsWith("https://"))
        val chapter = engine.fetchCatalog(hit.bookUrl, source).getOrThrow().single()
        assertTrue(chapter.url.startsWith("https://"))
        assertEquals("春日的远山。", engine.fetchChapterText(chapter.url, source).getOrThrow())
    }

    @Test fun healthRequiresRealContent() = runBlocking {
        val engine = engine { "<img src='/advertisement.jpg'>".toByteArray() }
        assertTrue(engine.fetchChapterMedia(pepper.baseUrl, pepper).isFailure)
        assertTrue(engine.fetchChapterMedia(wiki.baseUrl, wiki).isFailure)
        val empty = source("builtin_novel_sfacg").copy(tocSelector = LegadoRuleEngine.encodeTocRule("self", "直读", ""))
        val emptyEngine = engine { """<ul style="width:100%"><a class="orange_link2" href="/book">书</a></ul>""".toByteArray() }
        val result = emptyEngine.validateSourcesBatch(listOf(empty)).single()
        assertEquals("content",result.stage)
        assertEquals("error",result.status)
    }

    @Test fun filterAndOrderingKeepOriginalChapterNumbers() {
        val chapters = listOf("第一回 晨", "第二回 夜", "第三回 晨").map { ScrapedChapter(it, it) }
        assertEquals(listOf(2, 0), chapterIndices(chapters, " 晨 ", true))
        assertEquals(listOf(1), chapterIndices(chapters, "2", true))
        assertEquals(listOf(0, 1, 2), chapterIndices(chapters, "", false))
        assertTrue(chapterIndices(chapters, "不存在", true).isEmpty())
    }

    @Test fun directUrlsDoNotBorrowRulesFromUnrelatedHosts() {
        val manga = "12345678-1234-1234-1234-1234567890ab"
        val direct = DiscoveryLinks.direct("https://mangadex.org/title/$manga/title", sources, 0)!!
        assertEquals("https://api.mangadex.org/manga/$manga", direct.bookUrl)
        assertTrue(direct.isComic)
        assertNull(DiscoveryLinks.direct("https://example.org/?next=https://www.jjwxc.net", sources, 0)!!.sourceRule)
        assertNull(DiscoveryLinks.direct("file:///not-a-book", sources, 0))
        assertTrue(DiscoveryLinks.direct("https://example.org/comic", sources, 2)!!.sourceRule!!.isComicSource)
    }

    @Test fun searchConcurrencyDoesNotTruncateSources() = runBlocking {
        val many = (1..26).map { pepper.copy(id = it.toString()) }
        val engine = engine {
            """<figure class="thumbnail"><figcaption><a href="/1">第一集</a></figcaption></figure>""".toByteArray()
        }
        val updates = mutableListOf<Int>()
        val report = engine.searchMultipleSources(many, "第一集", 2) { updates += it.results.size }
        assertEquals((1..26).toList(), updates)
        assertEquals(26, report.results.map { it.sourceId }.distinct().size)
    }
}
