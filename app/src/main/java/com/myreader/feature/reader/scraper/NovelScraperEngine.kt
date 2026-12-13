package com.myreader.feature.reader.scraper

import android.content.Context
import coil.ImageLoader
import com.myreader.core.storage.BookSourceEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import com.myreader.core.storage.readBoundedBytes
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class ScrapedSearchResult(
    val title: String,
    val bookUrl: String,
    val author: String = "",
    val summary: String = "",
    val coverUrl: String = "",
    val sourceId: String = "",
    val sourceName: String = "直连站点",
    val sourceType: Int = BookSourceEntity.SOURCE_TYPE_NOVEL,
    val sourceRule: BookSourceEntity? = null
) {
    val isComic: Boolean get() = sourceType == BookSourceEntity.SOURCE_TYPE_COMIC
}

data class MultiSourceSearchReport(
    val results: List<ScrapedSearchResult>,
    val succeededSources: Int,
    val failedSources: List<Pair<String, String>>
)

@Serializable
data class ScrapedChapter(
    val title: String,
    val url: String
)

data class ScrapedChapterMedia(
    val text: String = "",
    val imageUrls: List<String> = emptyList(),
    val referer: String = "",
    val isComic: Boolean = false
)

data class SourceHealthDiagnostic(
    val sourceId: String,
    val sourceName: String,
    val sourceType: Int,
    val status: String, // "ok" | "empty" | "timeout" | "error"
    val stage: String,  // "search" | "toc" | "content"
    val resultCount: Int = 0,
    val latencyMs: Long = 0L,
    val message: String = ""
)

/**
 * Unified Legado 3.0 + Heuristic Discovery Scraper Engine for BOTH Web Novels (type=0) and Web Comics/Manga (type=2).
 */
class NovelScraperEngine private constructor(
    cookies: CookieJar,
    private val webLogin: DiscoveryWebLogin?,
    baseClient: OkHttpClient = OkHttpClient()
) {
    constructor() : this(CookieJar.NO_COOKIES, null)

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    internal constructor(transport: OkHttpClient) : this(CookieJar.NO_COOKIES, null, transport)

    private data class SourceHeaders(val origin: HttpUrl, val headers: Map<String, String>)

    private val client = baseClient.newBuilder()
        .callTimeout(30, TimeUnit.SECONDS)
        .cookieJar(cookies)
        .addNetworkInterceptor { chain ->
            val original = chain.request()
            val pageHeaders = original.tag(SourceHeaders::class.java)
            val request = if (pageHeaders == null) original else {
                val url = original.url
                val home = pageHeaders.origin
                val same = url.host == home.host && url.port == home.port && url.scheme == home.scheme
                val builder = original.newBuilder()
                pageHeaders.headers.forEach { (key, value) ->
                    if (same || key.equals("User-Agent", true) || key.equals("Accept", true) || key.equals("Referer", true)) {
                        builder.header(key, value)
                    }
                }
                builder.build()
            }
            val browserCookies = webLogin?.cookiesFor(request.url, request.tag(HttpUrl::class.java))
            if (browserCookies.isNullOrBlank()) chain.proceed(request)
            else {
                val pairs = (browserCookies.split(';') + request.header("Cookie").orEmpty().split(';'))
                    .map(String::trim).filter { '=' in it }.distinctBy { it.substringBefore('=') }
                chain.proceed(request.newBuilder().header("Cookie", pairs.joinToString("; ")).build())
            }
        }
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(22, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"

    internal fun comicImageLoader(context: Context, source: BookSourceEntity?): ImageLoader {
        return ImageLoader.Builder(context.applicationContext)
            .okHttpClient(comicImageClient(source)).diskCache(null).build()
    }

    private fun comicImageClient(source: BookSourceEntity?): OkHttpClient {
        val origin = source?.baseUrl?.toHttpUrlOrNull()
        val headers = source?.headersJson?.let(LegadoRuleEngine::parseHeadersJson).orEmpty()
        // A large page can be progressing normally long after a search request would time out.
        // Retain the idle read timeout and the per-image byte limit for unresponsive hosts.
        return client.newBuilder().callTimeout(150, TimeUnit.SECONDS).addInterceptor { chain ->
            val request = chain.request().newBuilder().tag(HttpUrl::class.java, origin).build()
            try {
                chain.proceed(request)
            } catch (error: java.io.IOException) {
                if (chain.call().isCanceled()) throw error
                chain.proceed(request)
            }
        }.addNetworkInterceptor { chain ->
            // Apply source credentials per hop so redirects cannot forward them to a CDN.
            val request = chain.request()
            val url = request.url
            val sameOrigin = origin != null && origin.scheme == url.scheme &&
                origin.host == url.host && origin.port == url.port
            val builder = request.newBuilder().header("User-Agent", userAgent)
            if (request.header("Referer").isNullOrBlank() && origin != null) {
                origin.resolve("/")?.let { builder.header("Referer", it.toString()) }
            }
            headers.forEach { (name, value) ->
                if (sameOrigin || name.equals("User-Agent", true) || name.equals("Referer", true)) {
                    runCatching { builder.header(name, value) }
                }
            }
            chain.proceed(builder.build())
        }.build()
    }

    /**
     * Fetches a remote Legado 3.0 JSON book-source subscription URL (e.g. GitHub raw from `liufuyou/read`).
     */
    suspend fun importLegadoFromUrl(rawUrl: String): Result<LegadoImportResult> = withContext(Dispatchers.IO) {
        runCatching {
            val url = normalizeUrl(rawUrl)
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "application/json,text/plain,*/*")
                .build()
            client.newCall(req).readResponse { resp ->
                if (!resp.isSuccessful) error("拉取书源失败 HTTP ${resp.code}")
                val body = resp.body?.byteStream()?.readBoundedBytes(12 * 1024 * 1024)?.decodeToString().orEmpty()
                val parsed = LegadoRuleEngine.parseLegadoJson(body)
                if (parsed.sources.isEmpty()) error("未解析到有效的小说或漫画书源（请确认链接指向原始 JSON 文件）")
                parsed
            }
        }
    }

    suspend fun searchMultipleSources(
        sources: List<BookSourceEntity>,
        keyword: String,
        maxConcurrentSources: Int = 6,
        onProgress: suspend (MultiSourceSearchReport) -> Unit = {}
    ): MultiSourceSearchReport = coroutineScope {
        val enabled = sources.filter { it.enabled && it.baseUrl.isNotBlank() }.distinctBy { it.id }
        val pending = enabled.iterator()
        val outcomes = Channel<Pair<BookSourceEntity, Result<List<ScrapedSearchResult>>>>(Channel.BUFFERED)
        // Limit active requests, not the number of sources a user can search.
        repeat(minOf(enabled.size, maxConcurrentSources.coerceIn(1, 12))) {
            launch {
                while (true) {
                    val source = synchronized(pending) { if (pending.hasNext()) pending.next() else null } ?: break
                    val result = withTimeoutOrNull(15_000L) { searchSite(source.baseUrl, keyword, source) }
                        ?: Result.failure(java.net.SocketTimeoutException("搜索超时"))
                    outcomes.send(source to result)
                }
            }
        }
        val results = mutableListOf<ScrapedSearchResult>()
        val failed = mutableListOf<Pair<String, String>>()
        var success = 0
        fun snapshot() = MultiSourceSearchReport(results.toList(), success, failed.toList())
        repeat(enabled.size) {
            val (source, result) = outcomes.receive()
            result.onSuccess { books ->
                success++
                results.addAll(books.distinctBy { it.bookUrl }.map {
                    it.copy(sourceId = source.id, sourceName = source.name,
                        sourceType = source.sourceType, sourceRule = source)
                })
            }.onFailure { err ->
                failed.add(source.name to (err.message ?: "请求失败").take(90))
            }
            onProgress(snapshot())
        }
        snapshot()
    }

    suspend fun searchSite(
        siteUrlOrBase: String,
        keyword: String,
        sourceRule: BookSourceEntity? = null
    ): Result<List<ScrapedSearchResult>> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanBase = normalizeUrl(siteUrlOrBase)
            require(keyword.isNotBlank()) { "请输入要搜索的作品名或作者" }
            val srcName = sourceRule?.name?.ifBlank { cleanBase.substringAfter("://").substringBefore('/') }
                ?: cleanBase.substringAfter("://").substringBefore('/')
            val srcType = sourceRule?.sourceType ?: BookSourceEntity.SOURCE_TYPE_NOVEL
            val customHeaders = sourceRule?.headersJson?.let { LegadoRuleEngine.parseHeadersJson(it) }.orEmpty()

            if (sourceRule != null) {
                val preset = DiscoveryLinks.preset(sourceRule, keyword)
                if (preset.isNotEmpty()) return@runCatching preset
            }
            // Dedicated native adapters for MangaDex (Official Japanese Manga API) & Zongheng (Official Web Novels)
            if (isMangaDexSource(sourceRule, cleanBase)) {
                return@runCatching searchMangaDex(keyword, sourceRule, customHeaders)
            }
            if (isZonghengSource(sourceRule, cleanBase)) {
                return@runCatching searchZongheng(keyword, sourceRule, customHeaders)
            }

            if (sourceRule != null && sourceRule.searchUrlTemplate.isNotBlank() && sourceRule.searchResultSelector.isNotBlank()) {
                val spec = LegadoRuleEngine.parseSearchUrlSpec(
                    baseUrl = cleanBase,
                    rawSearchUrl = sourceRule.searchUrlTemplate,
                    keyword = keyword,
                    baseHeaders = customHeaders
                )
                if (spec != null) {
                    val (rawText, finalUrl) = fetchRawText(spec, sourceRule.baseUrl)
                    val root: Any = parseJsonOrHtml(rawText, finalUrl)
                    val items = LegadoRuleEngine.evalList(root, sourceRule.searchResultSelector, finalUrl)
                    val mapped = items.mapNotNull { node ->
                        val title = if (sourceRule.titleSelector.isBlank()) {
                            if (node is Element) node.text().trim() else ""
                        } else {
                            LegadoRuleEngine.evalString(node, sourceRule.titleSelector, finalUrl)
                        }
                        val href = if (sourceRule.linkSelector.isBlank()) {
                            if (node is Element) {
                                node.selectFirst("a[href]")?.absUrl("href")
                                    ?.ifBlank { node.attr("href") }.orEmpty()
                            } else ""
                        } else {
                            LegadoRuleEngine.evalString(node, sourceRule.linkSelector, finalUrl)
                        }
                        if (title.isBlank() || href.isBlank()) return@mapNotNull null

                        val author = if (sourceRule.authorSelector.isNotBlank()) {
                            LegadoRuleEngine.evalString(node, sourceRule.authorSelector, finalUrl)
                        } else ""
                        val cover = if (sourceRule.coverSelector.isNotBlank()) {
                            LegadoRuleEngine.evalString(node, sourceRule.coverSelector, finalUrl)
                        } else if (node is Element) {
                            node.selectFirst("img")?.let { img ->
                                img.attr("data-original").ifBlank { img.attr("data-src").ifBlank { img.attr("src") } }
                            }.orEmpty()
                        } else ""
                        val summary = if (sourceRule.introSelector.isNotBlank()) {
                            LegadoRuleEngine.evalString(node, sourceRule.introSelector, finalUrl)
                        } else ""

                        ScrapedSearchResult(
                            title = title,
                            bookUrl = DiscoveryLinks.httpsForPublisher(LegadoRuleEngine.resolveUrl(finalUrl, href)),
                            author = author,
                            summary = summary.take(160),
                            coverUrl = if (cover.isNotBlank()) LegadoRuleEngine.resolveUrl(finalUrl, cover) else "",
                            sourceId = sourceRule.id,
                            sourceName = srcName,
                            sourceType = srcType,
                            sourceRule = sourceRule
                        )
                    }.distinctBy { it.bookUrl }
                    if (mapped.isNotEmpty()) {
                        val isStaticCatalog = LegadoJavaScript.parse(sourceRule.searchUrlTemplate) == null &&
                            !sourceRule.searchUrlTemplate.contains("{{key}}") &&
                            !sourceRule.searchUrlTemplate.contains("{key}") &&
                            !sourceRule.searchUrlTemplate.contains("{query}")
                        if (isStaticCatalog) {
                            val kw = keyword.trim()
                            val matched = mapped.filter {
                                it.title.contains(kw, ignoreCase = true) ||
                                    it.summary.contains(kw, ignoreCase = true) ||
                                    it.author.contains(kw, ignoreCase = true)
                            }
                            return@runCatching matched.take(40)
                        }
                        return@runCatching mapped
                    }
                    return@runCatching emptyList()
                }
            }

            // Heuristic fallback (also rescues JS-heavy or minimal-rule sources!)
            val homeDoc = fetchDocument(cleanBase, customHeaders, sourceRule?.baseUrl)
            val discoveredUrls = discoverSearchUrls(homeDoc, cleanBase, keyword)
            val results = linkedMapOf<String, ScrapedSearchResult>()

            for (candidateUrl in discoveredUrls) {
                val searchDoc = runCatching { fetchDocument(candidateUrl, customHeaders, sourceRule?.baseUrl) }.getOrNull() ?: continue
                val extracted = extractSearchLinksHeuristically(searchDoc, cleanBase, keyword)
                for (r in extracted) {
                    results.putIfAbsent(
                        r.bookUrl,
                        r.copy(
                            sourceId = sourceRule?.id.orEmpty(),
                            sourceName = srcName,
                            sourceType = srcType,
                            sourceRule = sourceRule
                        )
                    )
                }
                if (results.size >= 8) break
            }

            if (results.isEmpty()) {
                extractSearchLinksHeuristically(homeDoc, cleanBase, keyword).forEach { r ->
                    results.putIfAbsent(
                        r.bookUrl,
                        r.copy(
                            sourceId = sourceRule?.id.orEmpty(),
                            sourceName = srcName,
                            sourceType = srcType,
                            sourceRule = sourceRule
                        )
                    )
                }
            }

            results.values.toList()
        }
    }

    suspend fun fetchCatalog(
        bookUrl: String,
        sourceRule: BookSourceEntity? = null,
        mangaDexLang: String = "auto"
    ): Result<List<ScrapedChapter>> = withContext(Dispatchers.IO) {
        runCatching {
            val customHeaders = sourceRule?.headersJson?.let { LegadoRuleEngine.parseHeadersJson(it) }.orEmpty()
            val target = bookUrl.toHttpUrlOrNull() ?: error("无效的作品地址")
            if (target.host == "api.mangadex.org" && target.encodedPath.startsWith("/at-home/server/")) {
                return@runCatching listOf(ScrapedChapter("本话直读", bookUrl))
            }
            if (sourceRule?.id == DiscoveryLinks.PEPPER && target.encodedPath.startsWith("/cn/webcomics/")) {
                return@runCatching DiscoveryLinks.pepperCatalog(fetchDocument(bookUrl, customHeaders))
            }
            if (isMangaDexSource(sourceRule, bookUrl)) {
                return@runCatching fetchMangaDexCatalog(bookUrl, customHeaders, mangaDexLang)
            }
            if (sourceRule != null && sourceRule.tocSelector.isNotBlank()) {
                val decoded = LegadoRuleEngine.decodeTocRule4(sourceRule.tocSelector)
                if (decoded.listRule.equals("self", ignoreCase = true)) {
                    val label = decoded.nameRule.ifBlank {
                        if (sourceRule.isComicSource) "本话全彩漫画" else "全文直读"
                    }
                    return@runCatching listOf(ScrapedChapter(label, bookUrl))
                }
            }

            var (rawText, activeUrl) = fetchRawText(LegadoRequestSpec(bookUrl, headers = customHeaders), sourceRule?.baseUrl)
            var root: Any = parseJsonOrHtml(rawText, activeUrl)

            if (root is Document && sourceRule?.id == DiscoveryLinks.WIKI && target.host == "zh.wikisource.org") {
                val chapters = DiscoveryLinks.wikiCatalog(root, target)
                if (chapters.isNotEmpty()) return@runCatching chapters
                if (target.pathSegments.last().matches(Regex("第[0-9]+回"))) {
                    return@runCatching listOf(ScrapedChapter(target.pathSegments.last(), activeUrl))
                }
            }

            // Follow Legado ruleBookInfo.tocUrl if catalog lives on a separate URL
            if (sourceRule != null && sourceRule.bookInfoTocSelector.isNotBlank()) {
                val tocLink = LegadoRuleEngine.evalString(root, sourceRule.bookInfoTocSelector, activeUrl)
                if (tocLink.isNotBlank()) {
                    val resolvedToc = LegadoRuleEngine.resolveUrl(activeUrl, tocLink)
                    if (resolvedToc != activeUrl) {
                        val fetched = fetchRawText(LegadoRequestSpec(resolvedToc, headers = customHeaders), sourceRule.baseUrl)
                        rawText = fetched.first
                        activeUrl = fetched.second
                        root = parseJsonOrHtml(rawText, activeUrl)
                    }
                }
            }

            if (sourceRule != null && sourceRule.tocSelector.isNotBlank()) {
                val decoded = LegadoRuleEngine.decodeTocRule4(sourceRule.tocSelector)
                val collected = linkedMapOf<String, ScrapedChapter>()
                val visitedTocUrls = linkedSetOf(activeUrl)
                var pageRoot: Any = root
                var pageUrl: String = activeUrl
                var pageCount = 0

                while (pageCount < 8) {
                    pageCount++
                    val nodes = LegadoRuleEngine.evalList(pageRoot, decoded.listRule, pageUrl)
                    for (node in nodes) {
                        val title = if (sourceRule.id == "builtin_novel_sfacg" && node is Element) {
                            node.attr("title").trim().ifBlank { node.text() }
                        } else if (decoded.nameRule.isNotBlank()) {
                            LegadoRuleEngine.evalString(node, decoded.nameRule, pageUrl)
                        } else if (node is Element) {
                            node.text().trim()
                        } else ""

                        val href = if (decoded.urlRule.isNotBlank()) {
                            LegadoRuleEngine.evalString(node, decoded.urlRule, pageUrl)
                        } else if (node is Element) {
                            node.absUrl("href").ifBlank { node.attr("href") }
                                .ifBlank { node.selectFirst("a[href]")?.attr("href").orEmpty() }
                        } else ""

                        if (sourceRule.id == "builtin_novel_sfacg" && title.replace(" ", "") == "封面&彩插&版权信息") continue
                        if (title.isNotBlank() && href.isNotBlank() && !href.startsWith("javascript")) {
                            val absHref = DiscoveryLinks.httpsForPublisher(LegadoRuleEngine.resolveUrl(pageUrl, href))
                            val chapterTarget = absHref.toHttpUrlOrNull() ?: continue
                            if (sourceRule.id == "builtin_novel_jjwxc" &&
                                (chapterTarget.host != "www.jjwxc.net" || chapterTarget.queryParameter("chapterid") == null)) continue
                            collected.putIfAbsent(absHref, ScrapedChapter(title, absHref))
                        }
                    }

                    if (decoded.nextTocUrlRule.isBlank()) break
                    val nextRaw = LegadoRuleEngine.evalString(pageRoot, decoded.nextTocUrlRule, pageUrl)
                    if (nextRaw.isBlank()) break
                    val nextUrl = LegadoRuleEngine.resolveUrl(pageUrl, nextRaw)
                    if (!nextUrl.startsWith("http") || !visitedTocUrls.add(nextUrl)) break
                    val nextFetched = fetchRawText(LegadoRequestSpec(nextUrl, headers = customHeaders), sourceRule?.baseUrl)
                    pageUrl = nextFetched.second
                    pageRoot = parseJsonOrHtml(nextFetched.first, pageUrl)
                }

                if (collected.isNotEmpty()) return@runCatching collected.values.toList()
                if (sourceRule.id == "builtin_novel_jjwxc" && target.queryParameter("chapterid") == null) {
                    error("未找到公开章节，请在晋江确认作品状态")
                }
            }

            val doc = root as? Document ?: Jsoup.parse(rawText, activeUrl)
            val heuristic = extractCatalogHeuristically(doc, activeUrl)
            if (heuristic.isNotEmpty()) heuristic
            else listOf(ScrapedChapter(if (sourceRule?.isComicSource == true) "本话漫画直读" else "正文直读", activeUrl))
        }
    }

    suspend fun fetchChapterMedia(
        chapterUrl: String,
        sourceRule: BookSourceEntity? = null,
        mangaDexQuality: String = "data-saver"
    ): Result<ScrapedChapterMedia> = withContext(Dispatchers.IO) {
        runCatching {
            val customHeaders = sourceRule?.headersJson?.let { LegadoRuleEngine.parseHeadersJson(it) }.orEmpty()
            if (chapterUrl.toHttpUrlOrNull()?.host == "api.mangadex.org" && chapterUrl.contains("/at-home/server/")) {
                return@runCatching fetchMangaDexPages(chapterUrl, customHeaders, mangaDexQuality)
            }
            val isComic = sourceRule?.isComicSource == true
            val (contentRule, nextContentUrlRule) = LegadoRuleEngine.decodeContentRule(sourceRule?.contentSelector.orEmpty())
            val (rawText, finalUrl) = fetchRawText(LegadoRequestSpec(DiscoveryLinks.httpsForPublisher(chapterUrl), headers = customHeaders), sourceRule?.baseUrl)
            val root = parseJsonOrHtml(rawText, finalUrl)

            if (isComic) {
                val allImgs = linkedSetOf<String>()
                val visited = linkedSetOf(finalUrl)
                var pageRoot: Any = root
                var pageUrl = finalUrl
                var pageCount = 0
                while (pageCount < 6) {
                    pageCount++
                    val images = LegadoRuleEngine.extractComicImages(pageRoot, contentRule, pageUrl)
                        .filter { it.toHttpUrlOrNull() != null }
                    check(images.isNotEmpty()) { "本页没有可读漫画图片，请检查书源规则或访问权限" }
                    allImgs.addAll(images)
                    if (nextContentUrlRule.isBlank()) break
                    val nextRaw = LegadoRuleEngine.evalString(pageRoot, nextContentUrlRule, pageUrl)
                    if (nextRaw.isBlank()) break
                    val nextUrl = LegadoRuleEngine.resolveUrl(pageUrl, nextRaw)
                    if (!nextUrl.startsWith("http") || !visited.add(nextUrl)) break
                    check(pageCount < 6) { "章节分页过多，无法完整读取，请尝试其他书源" }
                    val nextFetched = fetchRawText(LegadoRequestSpec(nextUrl, headers = customHeaders), sourceRule?.baseUrl)
                    pageUrl = nextFetched.second
                    pageRoot = parseJsonOrHtml(nextFetched.first, pageUrl)
                }
                return@runCatching ScrapedChapterMedia(
                    text = "",
                    imageUrls = allImgs.toList(),
                    referer = finalUrl,
                    isComic = true
                )
            }

            // Novel prose extraction (with optional Legado nextContentUrl pagination up to 6 pages)
            val scripted = LegadoJavaScript.parse(contentRule) != null || LegadoJavaScript.parse(nextContentUrlRule) != null
            if (root is Document && !scripted) {
                root.select("script, style, ins, iframe, .mw-editsection, .navbox, .toc, .noprint, .mw-jump-link, .catlinks, .mw-indicators, #favoriteshow_3, .readsmall").remove()
            }
            if (root is Document && sourceRule?.id == DiscoveryLinks.WIKI) {
                root.select(".mw-parser-output table, .mw-parser-output .ws-noexport, .mw-parser-output .header, .mw-parser-output .printfooter").remove()
            }
            if (sourceRule != null && contentRule.isNotBlank()) {
                val chunks = mutableListOf<String>()
                val visited = linkedSetOf(finalUrl)
                var pageRoot: Any = root
                var pageUrl = finalUrl
                var pageCount = 0
                while (pageCount < 6) {
                    pageCount++
                    if (pageRoot is Document && !scripted) {
                        pageRoot.select("script, style, ins, iframe, .mw-editsection, .navbox, .toc, .noprint, .mw-jump-link, .catlinks, .mw-indicators, #favoriteshow_3, .readsmall").remove()
                    }
                    val rule = if (sourceRule.id == "builtin_novel_jjwxc") {
                        "div.novelbody #paragraph_comment_content@html||$contentRule"
                    } else contentRule
                    val part = cleanNovelProse(LegadoRuleEngine.evalString(pageRoot, rule, pageUrl))
                    if (part.isNotBlank()) chunks.add(part) else if (pageCount > 1) error("第 $pageCount 页正文为空，未保存残缺章节")
                    if (nextContentUrlRule.isBlank()) break
                    val nextRaw = LegadoRuleEngine.evalString(pageRoot, nextContentUrlRule, pageUrl)
                    if (nextRaw.isBlank()) break
                    val nextUrl = LegadoRuleEngine.resolveUrl(pageUrl, nextRaw)
                    if (!nextUrl.startsWith("http") || !visited.add(nextUrl)) break
                    check(pageCount < 6) { "章节分页过多，无法完整读取，请尝试其他书源" }
                    val nextFetched = fetchRawText(LegadoRequestSpec(nextUrl, headers = customHeaders), sourceRule.baseUrl)
                    pageUrl = nextFetched.second
                    pageRoot = parseJsonOrHtml(nextFetched.first, pageUrl)
                }
                val extracted = chunks.joinToString("\n\n").trim()
                if (sourceRule.id == "builtin_novel_zongheng" && root is Document) {
                    check(root.selectFirst(".reader-end.reader-order, .reader-end.reader-app-download") == null) {
                        "该章节需在官网订阅或使用官方客户端阅读"
                    }
                }
                if (extracted.isNotBlank()) {
                    check(isCacheableProse(extracted)) { "章节不可读，请检查书源或登录状态" }
                    return@runCatching ScrapedChapterMedia(text = extracted, referer = finalUrl, isComic = false)
                }
                error("未提取到正文，章节可能需要登录、购买或仅含插图，请换章或检查书源")
            }

            val doc = root as? Document ?: Jsoup.parse(rawText, finalUrl)
            doc.select("script, style, ins, iframe, nav, footer, header, .ads, .ad").remove()

            val commonSelectors = listOf(
                "#content", "#chaptercontent", "#BookText", ".content", ".read-content",
                ".chapter-content", ".txtnav", "#txt", "article"
            )
            for (sel in commonSelectors) {
                val el = doc.selectFirst(sel)
                if (el != null && el.text().length > 160) {
                    return@runCatching ScrapedChapterMedia(text = formatCleanHtmlText(el.html()), referer = finalUrl, isComic = false)
                }
            }

            var bestNode: Element? = null
            var bestScore = 0.0
            for (el in doc.select("div, article, section, main")) {
                val text = el.text()
                if (text.length < 180) continue
                val linkLen = el.select("a").text().length
                val punctuation = text.count { it == '。' || it == '，' || it == '“' || it == '！' || it == '？' || it == '.' }
                val score = (text.length - linkLen * 2.5) + punctuation * 12.0
                if (score > bestScore && el.childrenSize() < 120) {
                    bestScore = score
                    bestNode = el
                }
            }
            val prose = formatCleanHtmlText(bestNode?.html().orEmpty())
            check(prose.isNotBlank()) { "未能识别正文，请检查章节地址或书源规则" }
            ScrapedChapterMedia(text = prose, referer = finalUrl, isComic = false)
        }
    }

    suspend fun fetchChapterText(
        chapterUrl: String,
        sourceRule: BookSourceEntity? = null
    ): Result<String> = fetchChapterMedia(chapterUrl, sourceRule).map { it.text }

    suspend fun downloadBookToTxt(
        title: String,
        chapters: List<ScrapedChapter>,
        outputFile: File,
        sourceRule: BookSourceEntity? = null,
        requestDelayMs: Long = 200L,
        onProgress: (done: Int, total: Int, currentTitle: String) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        writeDownload(outputFile) { tmpFile ->
            require(chapters.isNotEmpty()) { "章节列表为空" }
            BufferedWriter(OutputStreamWriter(FileOutputStream(tmpFile), Charsets.UTF_8)).use { writer ->
                writer.write("《$title》\n\n")
                chapters.forEachIndexed { index, chap ->
                    coroutineContext.ensureActive()
                    onProgress(index, chapters.size, chap.title)
                    val content = fetchChapterText(chap.url, sourceRule).getOrThrow()
                    require(isCacheableProse(content)) { "《${chap.title}》未获取到有效正文" }
                    writer.write(chap.title)
                    writer.write("\n\n")
                    writer.write(content)
                    writer.write("\n\n")
                    if (index < chapters.lastIndex && requestDelayMs > 0L) delay(requestDelayMs)
                }
            }
        }.onSuccess { onProgress(chapters.size, chapters.size, "完成") }
    }

    private suspend inline fun writeDownload(outputFile: File, write: (File) -> Unit): Result<File> {
        return try {
            val parent = outputFile.absoluteFile.parentFile
            parent?.mkdirs()
            val tmpFile = File.createTempFile("reader-", ".part", parent)
            try {
                write(tmpFile)
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                java.nio.file.Files.move(tmpFile.toPath(), outputFile.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                Result.success(outputFile)
            } finally {
                tmpFile.delete()
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    /**
     * Downloads selected comic chapters' images and packs them into a valid zero-extraction `.cbz` archive.
     */
    suspend fun downloadComicToCbz(
        title: String,
        chapters: List<ScrapedChapter>,
        outputFile: File,
        sourceRule: BookSourceEntity? = null,
        onProgress: (done: Int, total: Int, detail: String) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        var totalImages = 0
        writeDownload(outputFile) { tmpFile ->
            require(chapters.isNotEmpty()) { "漫画章节列表为空" }
            val images = comicImageClient(sourceRule)
            ZipOutputStream(BufferedOutputStream(FileOutputStream(tmpFile), 64 * 1024)).use { zos ->
                chapters.forEachIndexed { chIdx, chap ->
                    coroutineContext.ensureActive()
                    onProgress(chIdx, chapters.size, "解析：${chap.title}")
                    val media = fetchChapterMedia(chap.url, sourceRule).getOrThrow()
                    require(media.imageUrls.isNotEmpty()) { "《$title》${chap.title} 没有可下载的图片" }
                    media.imageUrls.forEachIndexed { imgIdx, imgUrl ->
                        coroutineContext.ensureActive()
                        val page = "${chap.title} 第 ${imgIdx + 1} 页"
                        onProgress(chIdx, chapters.size, "$page / ${media.imageUrls.size}")
                        val (bytes, ext) = try {
                            downloadImageBytes(imgUrl, media.referer.ifBlank { chap.url }, images)
                                ?: error("$page 下载失败或图片无效")
                        } catch (e: java.io.IOException) {
                            throw java.io.IOException("$page 下载中断，${e.message ?: "请检查连接后重试"}", e)
                        }
                        val entryName = "ch%04d_p%04d.%s".format(java.util.Locale.ROOT, chIdx + 1, imgIdx + 1, ext)
                        zos.putNextEntry(ZipEntry(entryName))
                        zos.write(bytes)
                        zos.closeEntry()
                        totalImages++
                    }
                }
            }
        }.onSuccess { onProgress(chapters.size, chapters.size, "已完成（共 $totalImages 页）") }
    }

    internal suspend fun downloadCachedPage(url: String, referer: String, source: BookSourceEntity?): ByteArray? {
        return downloadImageBytes(url, referer, comicImageClient(source))?.first
    }

    internal suspend fun inspectSourcePage(url: String): Result<List<SourcePageElement>> = withContext(Dispatchers.IO) {
        runCatching {
            fetchDocument(url).select("a[href], article, h1, h2, img[src], p, li")
                .take(120).map { element ->
                    SourcePageElement(
                        element.cssSelector(),
                        element.tagName(),
                        element.text().ifBlank { element.attr("alt").ifBlank { element.attr("src") } }.take(140)
                    )
                }
        }
    }

    private suspend fun downloadImageBytes(
        url: String,
        referer: String,
        images: OkHttpClient
    ): Pair<ByteArray, String>? {
        val target = url.toHttpUrlOrNull() ?: return null
        val request = Request.Builder().url(target).apply {
            referer.toHttpUrlOrNull()?.let { header("Referer", it.toString()) }
        }.build()
        repeat(3) { attempt ->
            currentCoroutineContext().ensureActive()
            try {
                return images.newCall(request).readResponse { resp ->
                    if (resp.code in listOf(408, 500, 502, 503, 504)) throw java.io.IOException("HTTP ${resp.code}")
                    if (resp.code != 200) return@readResponse null
                    val body = resp.body ?: return@readResponse null
                    if (body.contentLength() > MAX_COMIC_PAGE_BYTES) return@readResponse null
                    val source = body.source()
                    if (source.request(MAX_COMIC_PAGE_BYTES + 1)) return@readResponse null
                    val bytes = source.readByteArray()
                    val ext = comicImageExtension(bytes)
                    if (ext == null && resp.header("Content-Type")?.startsWith("image/") == true)
                        throw java.io.IOException("图片不完整")
                    ext?.let { bytes to it }
                }
            } catch (e: java.io.IOException) {
                currentCoroutineContext().ensureActive()
                if (attempt == 2 || e is javax.net.ssl.SSLPeerUnverifiedException ||
                    e is javax.net.ssl.SSLHandshakeException) throw e
                delay(500L * (attempt + 1))
            }
        }
        return null
    }

    private fun extractCatalogHeuristically(doc: Document, bookUrl: String): List<ScrapedChapter> {
        val candidateContainers = doc.select("dl, ul, div#list, div.listmain, div.chapter-list, div.catalog, div")
        var bestLinks: List<ScrapedChapter> = emptyList()
        var bestScore = 0
        val chapterHint = Regex("(第.{1,9}[章节回卷集篇话]|Chapter\\s*\\d+|\\d+\\.|话|卷)", RegexOption.IGNORE_CASE)

        for (container in candidateContainers) {
            val anchors = container.select("a[href]")
            if (anchors.size !in 4..8000) continue
            val chapterMatches = anchors.count { chapterHint.containsMatchIn(it.text()) }
            val densityRatio = chapterMatches.toFloat() / anchors.size.toFloat()
            val score = (chapterMatches * 2 + if (densityRatio > 0.42f) 40 else 0) - (if (anchors.size > 4000) 20 else 0)
            if (score > bestScore && chapterMatches >= 3) {
                bestScore = score
                bestLinks = anchors.mapNotNull { a ->
                    val t = a.text().trim()
                    val u = a.absUrl("href").ifBlank { resolveAbsUrl(bookUrl, a.attr("href")) }
                    if (t.isBlank() || u.startsWith("javascript") || u.endsWith("#")) null
                    else ScrapedChapter(t, u)
                }.distinctBy { it.url }
            }
        }
        if (bestLinks.isNotEmpty()) return bestLinks

        return doc.select("a[href]").mapNotNull { a ->
            val t = a.text().trim()
            val u = a.absUrl("href").ifBlank { resolveAbsUrl(bookUrl, a.attr("href")) }
            if (chapterHint.containsMatchIn(t) && u.startsWith("http")) ScrapedChapter(t, u) else null
        }.distinctBy { it.url }
    }

    private fun discoverSearchUrls(homeDoc: Document, baseUrl: String, keyword: String): List<String> {
        val urls = mutableListOf<String>()
        val encodedUtf8 = URLEncoder.encode(keyword, "UTF-8")

        for (form in homeDoc.select("form")) {
            val action = form.absUrl("action").ifBlank { resolveAbsUrl(baseUrl, form.attr("action")) }
            val input = form.select("input[type=text], input[type=search], input[name*=key], input[name*=q], input[name*=search]").firstOrNull()
            val paramName = input?.attr("name")?.takeIf { it.isNotBlank() } ?: "q"
            if (action.startsWith("http")) {
                val sep = if (action.contains("?")) "&" else "?"
                urls.add("$action$sep$paramName=$encodedUtf8")
            }
        }

        val trimmedBase = baseUrl.trimEnd('/')
        urls.add("$trimmedBase/s?q=$encodedUtf8")
        urls.add("$trimmedBase/search?q=$encodedUtf8")
        urls.add("$trimmedBase/search.php?searchkey=$encodedUtf8")
        urls.add("$trimmedBase/modules/article/search.php?searchkey=$encodedUtf8")
        return urls.distinct()
    }

    private fun extractSearchLinksHeuristically(
        doc: Document,
        baseUrl: String,
        keyword: String
    ): List<ScrapedSearchResult> {
        val out = mutableListOf<ScrapedSearchResult>()
        val seen = mutableSetOf<String>()
        for (a in doc.select("a[href]")) {
            val text = a.text().trim()
            val href = a.absUrl("href").ifBlank { resolveAbsUrl(baseUrl, a.attr("href")) }
            if (text.length !in 2..50) continue
            if (!href.startsWith("http") || href == baseUrl || href.endsWith("#")) continue
            if (text.contains(keyword, ignoreCase = true) && seen.add(href)) {
                out.add(ScrapedSearchResult(title = text, bookUrl = href))
            }
        }
        return out.take(30)
    }

    private fun parseJsonOrHtml(raw: String, baseUrl: String): Any {
        val t = raw.trim()
        if ((t.startsWith("{") && t.endsWith("}")) || (t.startsWith("[") && t.endsWith("]"))) {
            runCatching { json.parseToJsonElement(t) }.getOrNull()?.let { return it }
        }
        return Jsoup.parse(raw, baseUrl)
    }

    private suspend fun <T> Call.readResponse(read: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: java.io.IOException) {
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(runCatching { response.use(read) })
                }
            })
        }

    private val wikiGate = kotlinx.coroutines.sync.Mutex()
    private var nextWikiRequest = 0L
    @Volatile private var wikiCooldown = 0L

    private suspend fun waitForWiki() {
        wikiGate.lock()
        try {
            val now = System.nanoTime() / 1_000_000L
            check(now >= wikiCooldown) { "维基文库已限流，请在 ${(wikiCooldown - now) / 1000 + 1} 秒后重试" }
            if (nextWikiRequest > now) delay(nextWikiRequest - now)
            nextWikiRequest = System.nanoTime() / 1_000_000L + 1500L
        } finally {
            wikiGate.unlock()
        }
    }

    private suspend fun fetchRawText(spec: LegadoRequestSpec, sourceOrigin: String? = null): Pair<String, String> {
        val builder = Request.Builder()
            .tag(HttpUrl::class.java, sourceOrigin?.toHttpUrlOrNull())
            .url(spec.url)
            .header("User-Agent", userAgent)
            .header("Accept", "text/html,application/xhtml+xml,application/json,*/*;q=0.8")
        // Re-apply custom headers per hop. Redirected chapters must not inherit source tokens.
        val origin = sourceOrigin?.toHttpUrlOrNull() ?: spec.url.toHttpUrlOrNull() ?: error("无效的页面地址")
        val checked = okhttp3.Headers.Builder()
        spec.headers.forEach { (key, value) -> checked.set(key, value) }
        builder.tag(SourceHeaders::class.java, SourceHeaders(origin, spec.headers.toMap()))

        if (spec.method == "POST") {
            val bodyStr = spec.body.orEmpty()
            val isJson = bodyStr.trim().startsWith("{")
            val mediaType = (if (isJson) "application/json" else "application/x-www-form-urlencoded") + "; charset=${spec.charset}"
            builder.post(bodyStr.toRequestBody(mediaType.toMediaType()))
        } else {
            builder.get()
        }

        var lastError: Throwable? = null
        repeat(2) { attempt ->
            try {
                val request = builder.build()
                val wiki = request.url.host == "zh.wikisource.org"
                if (wiki) waitForWiki()
                return client.newCall(request).readResponse { resp ->
                    if (wiki && resp.code == 429) {
                        val seconds = (resp.header("Retry-After")?.toLongOrNull() ?: 60L).coerceIn(1L, 3600L)
                        wikiCooldown = System.nanoTime() / 1_000_000L + seconds * 1000L
                    }
                    if (!resp.isSuccessful) error(when (resp.code) {
                        429 -> "书源请求过于频繁，请稍后重试（429）"
                        401, 403, 405 -> "站点限制访问，请在官网确认权限或换源（${resp.code}）"
                        404 -> "页面已移动，请刷新目录（404）"
                        else -> "书源响应异常（HTTP ${resp.code}）"
                    })
                    val bytes = resp.body?.byteStream()?.readBoundedBytes(8 * 1024 * 1024) ?: error("空页面响应")
                    val charset = detectHtmlCharset(resp.header("Content-Type"), bytes, spec.charset)
                    val finalUrl = resp.request.url.toString()
                    bytes.toString(charset) to finalUrl
                }
            } catch (e: java.io.IOException) {
                currentCoroutineContext().ensureActive()
                lastError = e
                if (attempt == 1 || spec.method == "POST" || e is java.net.SocketTimeoutException) throw e
            }
        }
        throw lastError ?: IllegalStateException("请求失败 (${spec.url})")
    }

    private fun isMangaDexSource(sourceRule: BookSourceEntity?, url: String): Boolean {
        return sourceRule?.id == "builtin_comic_mangadex" || url.toHttpUrlOrNull()?.host == "api.mangadex.org"
    }

    private fun isZonghengSource(sourceRule: BookSourceEntity?, url: String): Boolean {
        return sourceRule?.id == "builtin_novel_zongheng" || url.toHttpUrlOrNull()?.host == "book.zongheng.com"
    }

    private suspend fun searchMangaDex(
        keyword: String,
        sourceRule: BookSourceEntity?,
        headers: Map<String, String>
    ): List<ScrapedSearchResult> {
        val enc = URLEncoder.encode(keyword.trim(), "UTF-8")
        val url = "https://api.mangadex.org/manga?title=$enc&limit=20&includes[]=cover_art" +
            "&hasAvailableChapters=true&order[followedCount]=desc&contentRating[]=safe&contentRating[]=suggestive"
        val (raw, _) = fetchRawText(LegadoRequestSpec(url, headers = headers))
        return parseMangaDexSearchJson(raw, sourceRule)
    }

    suspend fun validateSourcesBatch(
        sources: List<BookSourceEntity>,
        novelKeyword: String = "剑",
        comicKeyword: String = "Naruto",
        onProgress: (done: Int, total: Int, diag: SourceHealthDiagnostic) -> Unit = { _, _, _ -> }
    ): List<SourceHealthDiagnostic> = coroutineScope {
        val target = sources.filter { it.baseUrl.isNotBlank() }
        val results = mutableListOf<SourceHealthDiagnostic>()
        val chunks = target.chunked(5)
        var doneCount = 0
        for (chunk in chunks) {
            val batch = chunk.map { src ->
                async(Dispatchers.IO) {
                    val start = System.nanoTime()
                    val kw = when (src.id) {
                        DiscoveryLinks.PEPPER -> DiscoveryLinks.PEPPER_TITLE
                        DiscoveryLinks.WIKI -> "西游记"
                        "builtin_novel_sfacg" -> "异世界"
                        "builtin_novel_jjwxc" -> "穿书"
                        "builtin_novel_zongheng" -> "剑来"
                        else -> if (src.isComicSource) comicKeyword else novelKeyword
                    }
                    var stage = "search"
                    var count = 0
                    fun diagnostic(status: String, message: String) = SourceHealthDiagnostic(
                        src.id, src.name, src.sourceType, status, stage, count,
                        (System.nanoTime() - start) / 1_000_000, message.take(100))
                    try {
                        withTimeoutOrNull(35_000L) {
                            val hits = searchSite(src.baseUrl, kw, src).getOrThrow()
                            count = hits.size
                            val first = hits.firstOrNull() ?: return@withTimeoutOrNull diagnostic("empty", "未搜到《$kw》")
                            stage = "toc"
                            val chapters = fetchCatalog(first.bookUrl, src).getOrThrow()
                            val sample = chapters.firstOrNull { !it.title.contains("彩插") && !it.title.contains("封面") }
                                ?: chapters.firstOrNull() ?: return@withTimeoutOrNull diagnostic("empty", "目录为空")
                            stage = "content"
                            val media = fetchChapterMedia(sample.url, src).getOrThrow()
                            val detail = if (src.isComicSource) {
                                val page = media.imageUrls.firstOrNull() ?: error("未解析到图片")
                                check(downloadCachedPage(page, media.referer, src) != null) { "首张图片加载失败" }
                                "首图可读 · 本话 ${media.imageUrls.size} 页"
                            } else {
                                check(isCacheableProse(media.text)) { "未获取有效正文" }
                                "试读 ${media.text.length} 字"
                            }
                            diagnostic("ok", "目录 ${chapters.size} · $detail")
                        } ?: diagnostic("timeout", "检测超时")
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        val label = when (stage) { "search" -> "搜索"; "toc" -> "目录"; else -> "试读" }
                        diagnostic(if (e is java.net.SocketTimeoutException) "timeout" else "error",
                            "$label · ${e.message ?: "网络异常"}")
                    }
                }
            }.awaitAll()
            for (diag in batch) {
                doneCount++
                results.add(diag)
                onProgress(doneCount, target.size, diag)
            }
        }
        results
    }

    private suspend fun fetchMangaDexCatalog(
        bookUrl: String,
        headers: Map<String, String>,
        preferredLang: String = "auto"
    ): List<ScrapedChapter> {
        val mangaId = bookUrl.substringAfter("/manga/").substringBefore('?').substringBefore('/').trim()
        if (mangaId.isBlank()) error("无效的 MangaDex 作品 ID")
        val langQuery = when (preferredLang.lowercase()) {
            "zh" -> "&translatedLanguage[]=zh"
            "zh-hk" -> "&translatedLanguage[]=zh-hk"
            "en" -> "&translatedLanguage[]=en"
            "ja" -> "&translatedLanguage[]=ja"
            else -> "&translatedLanguage[]=zh&translatedLanguage[]=zh-hk&translatedLanguage[]=en&translatedLanguage[]=ja"
        }
        val pagePayloads = mutableListOf<String>()
        var offset = 0
        val limit = 100
        val maxChapters = 500
        while (offset < maxChapters) {
            val feedUrl = "https://api.mangadex.org/manga/$mangaId/feed?limit=$limit&offset=$offset" +
                "&order[chapter]=asc&includeExternalUrl=0$langQuery"
            val (raw, _) = fetchRawText(LegadoRequestSpec(feedUrl, headers = headers))
            pagePayloads.add(raw)
            val root = runCatching { parserJson.parseToJsonElement(raw).jsonObject }.getOrNull()
            val pageSize = (root?.get("data") as? JsonArray)?.size ?: 0
            val total = (root?.get("total") as? JsonPrimitive)?.intOrNull ?: pageSize
            offset += limit
            if (pageSize < limit || offset >= total) break
        }
        return parseMangaDexFeedPages(pagePayloads, preferredLang)
    }

    private suspend fun fetchMangaDexPages(
        chapterUrl: String,
        headers: Map<String, String>,
        quality: String = "data-saver"
    ): ScrapedChapterMedia {
        val (raw, _) = fetchRawText(LegadoRequestSpec(chapterUrl, headers = headers))
        val urls = parseMangaDexAtHomeJson(raw, preferOriginal = quality.equals("data", ignoreCase = true))
        check(urls.isNotEmpty()) { "该话没有可用图片，请切换语言或章节" }
        return ScrapedChapterMedia(
            text = "",
            imageUrls = urls,
            referer = "https://mangadex.org/",
            isComic = true
        )
    }

    private suspend fun searchZongheng(
        keyword: String,
        sourceRule: BookSourceEntity?,
        headers: Map<String, String>
    ): List<ScrapedSearchResult> {
        val enc = URLEncoder.encode(keyword.trim(), "UTF-8")
        val url = "https://search.zongheng.com/search/book?keyword=$enc&pageNo=1&pageNum=20"
        val (raw, _) = fetchRawText(LegadoRequestSpec(url, headers = headers))
        return parseZonghengSearchJson(raw, sourceRule)
    }

    private fun cleanNovelProse(raw: String): String {
        val noisePatterns = listOf(
            Regex("""\[添加书签\]"""),
            Regex("""\[\s*推荐给朋友\s*\]"""),
            Regex("""\[投诉\]"""),
            Regex("""displayyrt\([^)]*\)"""),
            Regex("""(?m)^插入书签\s*$""")
        )
        var out = raw
        for (p in noisePatterns) out = p.replace(out, "")
        return out.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    private suspend fun fetchDocument(url: String, headers: Map<String, String> = emptyMap(), sourceOrigin: String? = null): Document {
        val (text, finalUrl) = fetchRawText(LegadoRequestSpec(url, headers = headers), sourceOrigin)
        return Jsoup.parse(text, finalUrl)
    }

    private fun detectHtmlCharset(contentType: String?, bytes: ByteArray, hintCharset: String = "UTF-8"): Charset {
        val headerCharset = contentType?.split(';')?.firstOrNull {
            it.substringBefore('=').trim().equals("charset", true)
        }?.substringAfter('=')?.trim()?.trim('"', '\'')
        if (!headerCharset.isNullOrBlank()) {
            if (headerCharset.lowercase() in setOf("gb2312", "gbk", "gb18030")) return Charset.forName("GB18030")
            runCatching { return Charset.forName(headerCharset) }
        }
        val headAscii = bytes.take(2048).toByteArray().toString(Charsets.ISO_8859_1).lowercase()
        return when {
            headAscii.contains("gbk") || headAscii.contains("gb2312") || headAscii.contains("gb18030") ->
                runCatching { Charset.forName("GB18030") }.getOrDefault(Charsets.UTF_8)
            hintCharset.equals("gbk", true) || hintCharset.equals("gb2312", true) ->
                runCatching { Charset.forName("GB18030") }.getOrDefault(Charsets.UTF_8)
            else -> Charsets.UTF_8
        }
    }

    private fun formatCleanHtmlText(html: String): String {
        val normalized = html
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</p>"), "\n\n")
            .replace(Regex("(?i)</div>"), "\n")
        return Jsoup.parse(normalized).wholeText()
            .replace("\u00A0", " ")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
    }

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed
        else "https://$trimmed"
    }

    private fun resolveAbsUrl(base: String, href: String): String {
        return runCatching { URI(base).resolve(href).toString() }.getOrDefault(href)
    }

    companion object {
        private val parserJson = Json { ignoreUnknownKeys = true; isLenient = true }
        private val langPriority = mapOf("zh" to 0, "zh-hk" to 1, "en" to 2, "ja" to 3)
        private val langLabel = mapOf("zh" to "简中", "zh-hk" to "繁中", "en" to "EN", "ja" to "日文")

        @Volatile private var sharedInstance: NovelScraperEngine? = null

        internal fun shared(context: Context): NovelScraperEngine = sharedInstance ?: synchronized(this) {
            sharedInstance ?: run {
                val app = context.applicationContext
                NovelScraperEngine(DiscoveryCookies.persistent(app), DiscoveryWebLogin(app)).also { sharedInstance = it }
            }
        }

        internal fun parseMangaDexSearchJson(raw: String, sourceRule: BookSourceEntity?): List<ScrapedSearchResult> {
            val root = runCatching { parserJson.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return emptyList()
            val data = root["data"] as? JsonArray ?: return emptyList()
            val out = mutableListOf<ScrapedSearchResult>()

            for (el in data) {
                val obj = el as? JsonObject ?: continue
                val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (id.isBlank()) continue
                val attrs = obj["attributes"] as? JsonObject ?: continue

                val titleMap = attrs["title"] as? JsonObject
                val altList = attrs["altTitles"] as? JsonArray
                val title = pickLocalizedText(titleMap, altList)
                if (title.isBlank()) continue

                val descMap = attrs["description"] as? JsonObject
                val summary = pickLocalizedText(descMap, null).take(140)

                val rels = obj["relationships"] as? JsonArray
                var coverFile = ""
                if (rels != null) {
                    for (rel in rels) {
                        val rObj = rel as? JsonObject ?: continue
                        if ((rObj["type"] as? JsonPrimitive)?.contentOrNull == "cover_art") {
                            val rAttrs = rObj["attributes"] as? JsonObject
                            coverFile = (rAttrs?.get("fileName") as? JsonPrimitive)?.contentOrNull.orEmpty()
                            if (coverFile.isNotBlank()) break
                        }
                    }
                }
                val coverUrl = if (coverFile.isNotBlank()) {
                    "https://uploads.mangadex.org/covers/$id/$coverFile.256.jpg"
                } else ""

                out.add(
                    ScrapedSearchResult(
                        title = title,
                        bookUrl = "https://api.mangadex.org/manga/$id",
                        author = (attrs["status"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                        summary = summary,
                        coverUrl = coverUrl,
                        sourceId = sourceRule?.id ?: "builtin_comic_mangadex",
                        sourceName = sourceRule?.name ?: "MangaDex 官方日漫源",
                        sourceType = BookSourceEntity.SOURCE_TYPE_COMIC,
                        sourceRule = sourceRule
                    )
                )
            }
            return out
        }

        internal fun parseMangaDexFeedJson(raw: String, preferredLang: String = "auto"): List<ScrapedChapter> =
            parseMangaDexFeedPages(listOf(raw), preferredLang)

        internal fun parseMangaDexFeedPages(rawPages: List<String>, preferredLang: String = "auto"): List<ScrapedChapter> {
            data class Candidate(
                val id: String,
                val chNumStr: String,
                val chSort: Double,
                val lang: String,
                val title: String
            )

            val normPref = preferredLang.lowercase().trim()
            val byChapterKey = linkedMapOf<String, Candidate>()
            for (raw in rawPages) {
                val root = runCatching { parserJson.parseToJsonElement(raw).jsonObject }.getOrNull() ?: continue
                val data = root["data"] as? JsonArray ?: continue
                for (el in data) {
                    val obj = el as? JsonObject ?: continue
                    val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val attrs = obj["attributes"] as? JsonObject ?: continue
                    val pages = (attrs["pages"] as? JsonPrimitive)?.intOrNull ?: 0
                    val external = (attrs["externalUrl"] as? JsonPrimitive)?.contentOrNull
                    if (id.isBlank() || pages <= 0 || !external.isNullOrBlank()) continue

                    val lang = (attrs["translatedLanguage"] as? JsonPrimitive)?.contentOrNull?.lowercase().orEmpty()
                    if (normPref != "auto" && normPref.isNotBlank() && lang != normPref) continue
                    val chRaw = (attrs["chapter"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val chTitle = (attrs["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val chSort = chRaw.toDoubleOrNull() ?: 999999.0
                    val key = if (chRaw.isNotEmpty()) chRaw else id

                    val candidate = Candidate(id, chRaw, chSort, lang, chTitle)
                    val prev = byChapterKey[key]
                    val newPrio = if (normPref != "auto" && lang == normPref) -1 else (langPriority[lang] ?: 99)
                    val prevPrio = prev?.let {
                        if (normPref != "auto" && it.lang == normPref) -1 else (langPriority[it.lang] ?: 99)
                    } ?: 100
                    if (prev == null || newPrio < prevPrio) {
                        byChapterKey[key] = candidate
                    }
                }
            }

            return byChapterKey.values
                .sortedBy { it.chSort }
                .map { c ->
                    val badge = langLabel[c.lang] ?: c.lang.uppercase().ifBlank { "漫" }
                    val numPart = if (c.chNumStr.isNotEmpty()) "第 ${c.chNumStr} 话" else "番外/单话"
                    val fullTitle = if (c.title.isNotBlank()) "[$badge] $numPart · ${c.title}" else "[$badge] $numPart"
                    ScrapedChapter(
                        title = fullTitle,
                        url = "https://api.mangadex.org/at-home/server/${c.id}"
                    )
                }
        }

        internal fun parseMangaDexAtHomeJson(raw: String, preferOriginal: Boolean = false): List<String> {
            val root = runCatching { parserJson.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return emptyList()
            val baseUrl = (root["baseUrl"] as? JsonPrimitive)?.contentOrNull?.trimEnd('/').orEmpty()
            val chap = root["chapter"] as? JsonObject ?: return emptyList()
            val hash = (chap["hash"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (baseUrl.isBlank() || hash.isBlank()) return emptyList()

            val dataSaver = (chap["dataSaver"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            val fullData = (chap["data"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            val (mode, files) = if (preferOriginal) {
                if (fullData.isNotEmpty()) "data" to fullData else "data-saver" to dataSaver
            } else {
                if (dataSaver.isNotEmpty()) "data-saver" to dataSaver else "data" to fullData
            }
            return files.map { fn -> "$baseUrl/$mode/$hash/$fn" }
        }

        internal fun parseZonghengSearchJson(raw: String, sourceRule: BookSourceEntity?): List<ScrapedSearchResult> {
            val root = runCatching { parserJson.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return emptyList()
            val list = root["data"]?.jsonObject?.get("datas")?.jsonObject?.get("list")?.jsonArray ?: return emptyList()
            val htmlTagRegex = Regex("<[^>]+>")
            val out = mutableListOf<ScrapedSearchResult>()
            for (el in list) {
                val obj = el as? JsonObject ?: continue
                val bookId = (obj["bookId"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val rawName = (obj["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val name = htmlTagRegex.replace(rawName, "").trim()
                if (bookId.isBlank() || name.isBlank()) continue
                val author = htmlTagRegex.replace((obj["authorName"] as? JsonPrimitive)?.contentOrNull.orEmpty(), "").trim()
                val desc = htmlTagRegex.replace((obj["description"] as? JsonPrimitive)?.contentOrNull.orEmpty(), "").trim()
                val rawCover = (obj["coverUrl"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val coverUrl = when {
                    rawCover.startsWith("http://", true) || rawCover.startsWith("https://", true) -> rawCover
                    rawCover.startsWith("//") -> "https:$rawCover"
                    rawCover.startsWith("/") -> "https://static.zongheng.com/upload$rawCover"
                    else -> ""
                }
                out.add(
                    ScrapedSearchResult(
                        title = name,
                        bookUrl = "https://book.zongheng.com/showchapter/$bookId.html",
                        author = author,
                        summary = desc.take(150),
                        coverUrl = coverUrl,
                        sourceId = sourceRule?.id ?: "builtin_novel_zongheng",
                        sourceName = sourceRule?.name ?: "纵横中文网",
                        sourceType = BookSourceEntity.SOURCE_TYPE_NOVEL,
                        sourceRule = sourceRule
                    )
                )
            }
            return out
        }

        private fun pickLocalizedText(primary: JsonObject?, altTitles: JsonArray?): String {
            val preferredKeys = listOf("zh", "zh-hk", "zh-ro", "en", "ja-ro", "ja")
            // Check altTitles first for Chinese localized manga names (MangaDex often keeps romaji in primary.title and Chinese in altTitles!)
            if (altTitles != null) {
                for (lang in listOf("zh", "zh-hk")) {
                    for (entry in altTitles) {
                        val map = entry as? JsonObject ?: continue
                        val hit = (map[lang] as? JsonPrimitive)?.contentOrNull?.trim()
                        if (!hit.isNullOrBlank()) return hit
                    }
                }
            }
            if (primary != null) {
                for (lang in preferredKeys) {
                    val hit = (primary[lang] as? JsonPrimitive)?.contentOrNull?.trim()
                    if (!hit.isNullOrBlank()) return hit
                }
                for (v in primary.values) {
                    val hit = (v as? JsonPrimitive)?.contentOrNull?.trim()
                    if (!hit.isNullOrBlank()) return hit
                }
            }
            return ""
        }
    }
}
