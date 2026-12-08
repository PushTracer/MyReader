package com.myreader.feature.reader.scraper

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LegadoDiscoveryTest {
    @Test
    fun xpathFindsRowsRelativeAttributesAndScalarValues() {
        val doc = Jsoup.parse(
            """<main><a class="chapter" href="/1">第一话</a><a class="chapter" href="/2">第二话</a></main>"""
        )
        val chapters = LegadoRuleEngine.evalList(doc, "@XPath://main/a[@class='chapter']")
        assertEquals(2, chapters.size)
        assertEquals("/1", LegadoRuleEngine.evalString(chapters.first(), "@XPath:./@href"))
        assertEquals("第一话", LegadoRuleEngine.evalString(chapters.first(), "@XPath:normalize-space(.)"))
        assertEquals("2", LegadoRuleEngine.evalString(doc, "@XPath:count(//a)"))
    }

    @Test
    fun javaScriptRunsTransformationsAndSearchTemplatesWithoutHostObjects() {
        val doc = Jsoup.parse("<p>one</p>")
        assertEquals("ONE", LegadoRuleEngine.evalString(doc, "p@text<js>result.toUpperCase()</js>"))
        val search = LegadoRuleEngine.parseSearchUrlSpec(
            "https://source.example", "@js:'/query?word=' + encodeURIComponent(key) + '&p=' + page", "甲乙", 2
        )
        assertEquals("https://source.example/query?word=%E7%94%B2%E4%B9%99&p=2", search?.url)
        assertEquals("undefined|undefined|undefined", LegadoRuleEngine.evalString(
            doc, "@js:[typeof java, typeof Packages, typeof fetch].join('|')"
        ))
        assertEquals("", LegadoRuleEngine.evalString(doc, "@js:while(true) {}"))
    }

    @Test
    fun cookiesRestorePersistentEntriesWithNormalDomainAndPathMatching() {
        var persisted = emptySet<String>()
        val home = "https://example.org/library".toHttpUrl()
        val jar = DiscoveryCookies({ persisted }, { persisted = it })
        val values = listOf(
            "token=example; Path=/library; Secure; HttpOnly; Max-Age=3600",
            "session=temporary; Path=/"
        ).map { Cookie.parse(home, it)!! }
        jar.saveFromResponse(home, values)
        val restored = DiscoveryCookies({ persisted }, {})
        assertEquals(listOf("token"), restored.loadForRequest(home).map { it.name })
        assertTrue(restored.loadForRequest("https://sub.example.org/library".toHttpUrl()).isEmpty())
        assertTrue(restored.loadForRequest("https://example.org/elsewhere".toHttpUrl()).isEmpty())
        assertTrue(restored.loadForRequest("http://example.org/library".toHttpUrl()).isEmpty())
        val expired = Cookie.parse(home, "token=deleted; Path=/library; Secure; Max-Age=0")!!
        jar.saveFromResponse(home, listOf(expired))
        assertTrue(persisted.isEmpty())
    }

    @Test
    fun updatesFollowStableChapterUrlsThroughCatalogReorderingAndCacheBatches() {
        val parts = (1..18).map { ScrapedChapter("Chapter $it", "/$it") }
        val record = OnlineReadingRecord("source|book", "Title", "book", lastChapterUrl = "/3")
        val initial = OnlineChapterCache.initialBaseline(record, parts)
        assertEquals("/3", initial)
        val firstBatch = OnlineChapterCache.chaptersAfter(parts, initial).take(12)
        assertEquals("/15", firstBatch.last().url)
        val updated = listOf(ScrapedChapter("Preface", "/0")) + parts
        assertEquals(listOf("/16", "/17", "/18"), OnlineChapterCache.chaptersAfter(updated, "/15").map { it.url })
        assertTrue(OnlineChapterCache.chaptersAfter(updated, "/missing").isEmpty())
        assertEquals("/18", OnlineChapterCache.initialBaseline(record.copy(lastChapterUrl = ""), parts))
    }
}
