package com.myreader.feature.reader.scraper

import com.myreader.core.storage.BookSourceEntity
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

/** The public site and its API may use different addresses for the same work. */
internal object DiscoveryLinks {
    const val PEPPER = "builtin_comic_peppercarrot_cn"
    const val WIKI = "builtin_novel_wikisource_zh"
    const val PEPPER_URL = "https://www.peppercarrot.com/cn/webcomics/peppercarrot.html"
    const val PEPPER_TITLE = "小辣椒与胡萝卜"
    private val mangaId = Regex("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")
    private val classics = listOf(
        Triple("西游记", "西遊記", "吴承恩"),
        Triple("红楼梦", "紅樓夢", "曹雪芹"),
        Triple("三国演义", "三國演義", "罗贯中"),
        Triple("水浒传", "水滸傳", "施耐庵")
    )

    fun direct(input: String, sources: List<BookSourceEntity>, type: Int): ScrapedSearchResult? {
        val url = input.trim().toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        val parts = url.pathSegments
        val id = parts.getOrNull(1).orEmpty()
        val address = when {
            url.host in setOf("mangadex.org", "www.mangadex.org") && mangaId.matches(id) -> when (parts.first()) {
                "title" -> "https://api.mangadex.org/manga/$id"
                "chapter" -> "https://api.mangadex.org/at-home/server/$id"
                else -> return null
            }
            url.host == "book.zongheng.com" && parts.first() in setOf("book", "info") &&
                id.matches(Regex("\\d+\\.html")) -> "https://book.zongheng.com/showchapter/$id"
            else -> httpsForPublisher(url.toString())
        }
        val target = address.toHttpUrlOrNull() ?: return null
        val rule = sources.filter { source ->
            val base = source.baseUrl.toHttpUrlOrNull()
            source.enabled && base != null && base.scheme == target.scheme && base.host == target.host &&
                base.port == target.port && (base.encodedPath == target.encodedPath ||
                target.encodedPath.startsWith(base.encodedPath.trimEnd('/') + "/"))
        }.maxByOrNull { (if (it.sourceType == type) 10000 else 0) + it.baseUrl.length }
        val comic = target.host == "api.mangadex.org"
        val effective = rule ?: if (type == BookSourceEntity.SOURCE_TYPE_COMIC || comic) {
            BookSourceEntity(
                id = "", name = target.host, baseUrl = target.resolve("/")!!.toString(),
                searchUrlTemplate = "", searchResultSelector = "", titleSelector = "", linkSelector = "",
                tocSelector = "", contentSelector = "", sourceType = BookSourceEntity.SOURCE_TYPE_COMIC
            )
        } else null
        val title = target.pathSegments.lastOrNull { it.isNotBlank() }?.substringBeforeLast('.')
            ?.takeUnless { it.isBlank() || mangaId.matches(it) || it.all(Char::isDigit) }
            ?: target.host
        return ScrapedSearchResult(
            title, address, sourceRule = effective, sourceId = rule?.id.orEmpty(),
            sourceName = rule?.name ?: target.host,
            sourceType = if (comic) BookSourceEntity.SOURCE_TYPE_COMIC else rule?.sourceType ?: type
        )
    }

    fun httpsForPublisher(raw: String): String {
        val url = raw.toHttpUrlOrNull() ?: return raw
        return if (url.scheme == "http" && url.port == 80 &&
            url.host in setOf("www.jjwxc.net", "book.zongheng.com", "book.sfacg.com")) {
            url.newBuilder().scheme("https").port(443).build().toString()
        } else raw
    }

    fun preset(source: BookSourceEntity, query: String): List<ScrapedSearchResult> {
        val keyword = query.trim().removeSurrounding("《", "》").trim()
        if (keyword.isEmpty()) return emptyList()
        fun work(name: String, url: String, author: String, info: String) = ScrapedSearchResult(
            name, url, author, info, sourceId = source.id, sourceName = source.name,
            sourceType = source.sourceType, sourceRule = source
        )
        return when (source.id) {
            WIKI -> classics.filter { (name, traditional, author) -> keyword in listOf(name, traditional, author, "四大名著") }
                .map { (name, traditional, author) ->
                    val page = if (traditional == "水滸傳") "水滸傳_(120回本)" else traditional
                    val url = "https://zh.wikisource.org/wiki/$page".toHttpUrlOrNull()!!
                    work(name, url.toString(), author, "维基文库 · 原文回目")
                }
            PEPPER -> if (listOf(PEPPER_TITLE, "Pepper&Carrot", "Pepper and Carrot", "David Revoy")
                    .any { it.contains(keyword, ignoreCase = true) })
                listOf(work(PEPPER_TITLE, PEPPER_URL, "David Revoy", "中文全彩漫画 · 按发布顺序阅读"))
            else emptyList()
            else -> emptyList()
        }
    }

    fun pepperCatalog(doc: Document): List<ScrapedChapter> {
        val number = Regex("/ep(\\d+)[_.]")
        return doc.select("figure.thumbnail").mapNotNull { figure ->
            val title = figure.selectFirst("figcaption a")?.text()?.trim().orEmpty()
            val url = figure.selectFirst("a[href]")?.absUrl("href")?.toHttpUrlOrNull() ?: return@mapNotNull null
            if (title.isBlank() || url.host != "www.peppercarrot.com") return@mapNotNull null
            val episode = number.find(url.encodedPath)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            episode to ScrapedChapter(title, url.toString())
        }.distinctBy { it.first }.sortedBy { it.first }.map { it.second }
            .also { check(it.isNotEmpty()) { "未找到漫画目录，请稍后重试" } }
    }

    fun wikiCatalog(doc: Document, url: HttpUrl): List<ScrapedChapter> {
        val name = url.pathSegments.last()
        if (name != "水滸傳_(120回本)" && classics.none { it.second == name }) return emptyList()
        return doc.select(".mw-parser-output a[href]").mapNotNull { a ->
            val target = a.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
            if (target.host != url.host || target.pathSegments.size != 3 ||
                target.pathSegments[1] != name || !target.pathSegments.last().matches(Regex("第\\d+回"))) return@mapNotNull null
            val label = a.parent()?.takeIf { it.tagName() == "li" && it.select("a").size == 1 }?.text() ?: a.text()
            ScrapedChapter(label.replace(Regex("[\\s　]+"), " ").trim(), target.toString())
        }.distinctBy { it.url }.sortedBy { it.url.toHttpUrlOrNull()?.pathSegments?.last()?.drop(1)?.dropLast(1)?.toIntOrNull() }.also { check(it.isNotEmpty()) { "未找到回目，请稍后重试或改用其他版本" } }
    }
}
