package com.myreader.feature.reader.scraper

import com.myreader.core.storage.BookSourceEntity

/**
 * Curated, 100% legal, live-verified built-in Web Novel (网文) & Japanese Manga (日漫) sources.
 * Includes native official API adapters for MangaDex (日漫主力) & Zongheng (正版中文网文),
 * plus pure Legado 3.0 rules for SFACG (SF轻小说), JJWXC (晋江文学城), Wikisource, and Pepper&Carrot.
 */
object BuiltinBookSources {

    private const val APP_HEADERS =
        """{"User-Agent":"MyReader/2.8 (https://myreader.local; open-source reader)"}"""
    private const val BROWSER_HEADERS =
        """{"User-Agent":"Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"}"""

    val NOVEL_TEST_KEYWORDS = listOf("剑来", "雪中悍刀行", "异世界", "穿书", "西游记")
    val COMIC_TEST_KEYWORDS = listOf("一拳超人", "孤独摇滚", "四叶妹妹", "辉夜大小姐", "飞行魔药")

    fun all(): List<BookSourceEntity> {
        val now = System.currentTimeMillis()
        return listOf(
            // 1. Zongheng Chinese Web Novels (Official JSON search + free chapters)
            BookSourceEntity(
                id = "builtin_novel_zongheng",
                name = "纵横中文网（正版玄幻/都市网文）",
                baseUrl = "https://book.zongheng.com",
                searchUrlTemplate = "https://search.zongheng.com/search/book?keyword={{key}}&pageNo=1&pageNum=20",
                searchResultSelector = "$.data.datas.list[*]",
                titleSelector = "$.name##<[^>]+>##",
                linkSelector = "$.bookId",
                authorSelector = "$.authorName",
                tocSelector = LegadoRuleEngine.encodeTocRule("a[href*=/chapter/]", "text", "href"),
                contentSelector = "div.content@html",
                enabled = true,
                updatedAt = now,
                sourceType = BookSourceEntity.SOURCE_TYPE_NOVEL,
                groupTag = "内置推荐 · 中文网文",
                coverSelector = "$.coverUrl",
                introSelector = "$.description##<[^>]+>##",
                bookInfoTocSelector = "",
                headersJson = BROWSER_HEADERS,
                usesJs = false
            ),
            // 2. SFACG Chinese Light Novels & Web Fiction
            BookSourceEntity(
                id = "builtin_novel_sfacg",
                name = "SF轻小说（正版轻小说/异世界网文）",
                baseUrl = "https://book.sfacg.com",
                searchUrlTemplate = "https://s.sfacg.com/?Key={{key}}&S=1&SS=0",
                searchResultSelector = "ul[style*=100%]",
                titleSelector = "a.orange_link2@text",
                linkSelector = "a.orange_link2@href",
                authorSelector = "",
                tocSelector = LegadoRuleEngine.encodeTocRule("div.catalog-list li a", "text", "href"),
                contentSelector = "div#ChapterBody@html",
                enabled = true,
                updatedAt = now,
                sourceType = BookSourceEntity.SOURCE_TYPE_NOVEL,
                groupTag = "内置推荐 · 轻小说网文",
                coverSelector = "img@src",
                introSelector = "",
                bookInfoTocSelector = "a[href*=MainIndex]@href",
                headersJson = BROWSER_HEADERS,
                usesJs = false
            ),
            // 3. JJWXC Original Chinese Web Novels (Free Public Chapters, GB18030)
            BookSourceEntity(
                id = "builtin_novel_jjwxc",
                name = "晋江文学城（正版原创网文）",
                baseUrl = "https://www.jjwxc.net",
                searchUrlTemplate = """/search.php?kw={{key}}&t=1,{"charset":"gbk"}""",
                searchResultSelector = "h3.title",
                titleSelector = "a.track@text||a@text",
                linkSelector = "a.track@href||a@href",
                authorSelector = "",
                tocSelector = LegadoRuleEngine.encodeTocRule("a[itemprop=url]", "text", "href"),
                contentSelector = "div.novelbody@html",
                enabled = true,
                updatedAt = now,
                sourceType = BookSourceEntity.SOURCE_TYPE_NOVEL,
                groupTag = "内置推荐 · 原创网文",
                coverSelector = "",
                introSelector = "",
                bookInfoTocSelector = "",
                headersJson = BROWSER_HEADERS,
                usesJs = false
            ),
            // 4. Chinese Classical Literature (Wikisource ZH)
            BookSourceEntity(
                id = "builtin_novel_wikisource_zh",
                name = "维基文库（中文古典全本名著）",
                baseUrl = "https://zh.wikisource.org",
                searchUrlTemplate = "/w/index.php?search={{key}}&title=Special:%E6%90%9C%E7%B4%A2&fulltext=1",
                searchResultSelector = "li.mw-search-result",
                titleSelector = "div.mw-search-result-heading a@text",
                linkSelector = "div.mw-search-result-heading a@href",
                authorSelector = "",
                tocSelector = LegadoRuleEngine.encodeTocRule("div.mw-parser-output li a||div.mw-parser-output dd a||div.mw-parser-output p a", "text", "href"),
                contentSelector = "div.mw-parser-output@html",
                enabled = true,
                updatedAt = now,
                sourceType = BookSourceEntity.SOURCE_TYPE_NOVEL,
                groupTag = "内置推荐 · 古典名著",
                coverSelector = "",
                introSelector = "div.searchresult@text",
                bookInfoTocSelector = "",
                headersJson = APP_HEADERS,
                usesJs = false
            ),
            // 5. MangaDex Official Japanese Manga API (Chinese / Japanese / English chapters + high-res covers)
            BookSourceEntity(
                id = "builtin_comic_mangadex",
                name = "MangaDex 官方日漫源（简繁中/日/英）",
                baseUrl = "https://api.mangadex.org",
                searchUrlTemplate = "/manga?title={{key}}&limit=20&includes[]=cover_art&hasAvailableChapters=true&order[followedCount]=desc",
                searchResultSelector = "$.data[*]",
                titleSelector = "$.attributes.title.zh||$.attributes.title.en",
                linkSelector = "$.id",
                authorSelector = "",
                tocSelector = LegadoRuleEngine.encodeTocRule("mangadex", "text", "href"),
                contentSelector = "$.chapter.dataSaver[*]",
                enabled = true,
                updatedAt = now,
                sourceType = BookSourceEntity.SOURCE_TYPE_COMIC,
                groupTag = "内置推荐 · 正版日漫 API",
                coverSelector = "",
                introSelector = "",
                bookInfoTocSelector = "",
                headersJson = APP_HEADERS,
                usesJs = false
            ),
            // 6. Pepper&Carrot Simplified Chinese Full-Color Webcomic (39 episodes, 5-10 pages each)
            BookSourceEntity(
                id = "builtin_comic_peppercarrot_cn",
                name = "小辣椒与胡萝卜（全彩中文漫画）",
                baseUrl = "https://www.peppercarrot.com",
                searchUrlTemplate = "/cn/webcomics/index.html",
                searchResultSelector = "figure.thumbnail",
                titleSelector = "figcaption a@text||figcaption@text||img@alt",
                linkSelector = "a@href",
                authorSelector = "",
                tocSelector = LegadoRuleEngine.encodeTocRule("self", "本话全彩漫画", ""),
                contentSelector = "div.webcomic-page img@src",
                enabled = true,
                updatedAt = now,
                sourceType = BookSourceEntity.SOURCE_TYPE_COMIC,
                groupTag = "内置推荐 · 全彩中文漫画",
                coverSelector = "img@src",
                introSelector = "figcaption@text",
                bookInfoTocSelector = "",
                headersJson = APP_HEADERS,
                usesJs = false
            )
        )
    }
}
