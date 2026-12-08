package com.myreader.feature.reader.scraper

import android.content.Context
import coil.ImageLoader
import com.myreader.core.storage.BookSourceEntity
import kotlinx.coroutines.Dispatchers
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
    private val webLogin: DiscoveryWebLogin?
) {
    constructor() : this(CookieJar.NO_COOKIES, null)

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val client = OkHttpClient.Builder()
        .cookieJar(cookies)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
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
        val origin = source?.baseUrl?.toHttpUrlOrNull()
        val scoped = client.newBuilder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().tag(HttpUrl::class.java, origin).build())
        }.build()
        return ImageLoader.Builder(context.applicationContext).okHttpClient(scoped).diskCache(null).build()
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
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("拉取书源失败 HTTP ${resp.code}")
                val body = resp.body?.string().orEmpty()
                val parsed = LegadoRuleEngine.parseLegadoJson(body)
                if (parsed.sources.isEmpty()) error("未解析到有效的小说或漫画书源（请确认链接指向原始 JSON 文件）")
                parsed
            }
        }
    }

    suspend fun searchMultipleSources(
        sources: List<BookSourceEntity>,
        keyword: String,
        maxConcurrentSources: Int = 24
    ): MultiSourceSearchReport = coroutineScope {
        val enabled = sources.filter { it.enabled && it.baseUrl.isNotBlank() }.take(maxConcurrentSources)
        val deferred = enabled.map { source ->
            async(Dispatchers.IO) {
                val res = searchSite(source.baseUrl, keyword, source)
                source to res
            }
        }
        val outcomes = deferred.awaitAll()
        val combined = mutableListOf<ScrapedSearchResult>()
        val failed = mutableListOf<Pair<String, String>>()
        var okCount = 0

        for ((source, result) in outcomes) {
            result.onSuccess { list ->
                okCount++
                combined.addAll(
                    list.map {
                        it.copy(
                            sourceId = source.id,
                            sourceName = source.name,
                            sourceType = source.sourceType,
                            sourceRule = source
                        )
                    }
                )
            }.onFailure { err ->
                failed.add(source.name to (err.message ?: "请求失败"))
            }
        }

        MultiSourceSearchReport(
            results = combined,
            succeededSources = okCount,
            failedSources = failed
        )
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
                            bookUrl = LegadoRuleEngine.resolveUrl(finalUrl, href),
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
                            return@runCatching if (matched.isNotEmpty()) matched.take(40) else mapped.take(30)
                        }
                        return@runCatching mapped
                    }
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
            if (bookUrl.contains("api.mangadex.org/manga/", ignoreCase = true) || isMangaDexSource(sourceRule, bookUrl)) {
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
                    val nodes = LegadoRuleEngine.evalList(pageRoot, decoded.listRule, activeUrl)
                    for (node in nodes) {
                        val title = if (decoded.nameRule.isNotBlank()) {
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

                        if (title.isNotBlank() && href.isNotBlank() && !href.startsWith("javascript")) {
                            val absHref = LegadoRuleEngine.resolveUrl(pageUrl, href)
                            collected.putIfAbsent(absHref, ScrapedChapter(title, absHref))
                        }
                    }

                    if (decoded.nextTocUrlRule.isBlank()) break
                    val nextRaw = LegadoRuleEngine.evalString(pageRoot, decoded.nextTocUrlRule, pageUrl)
                    if (nextRaw.isBlank()) break
                    val nextUrl = LegadoRuleEngine.resolveUrl(pageUrl, nextRaw)
                    if (!nextUrl.startsWith("http") || !visitedTocUrls.add(nextUrl)) break
                    val nextFetched = runCatching {
                        fetchRawText(LegadoRequestSpec(nextUrl, headers = customHeaders), sourceRule?.baseUrl)
                    }.getOrNull() ?: break
                    pageUrl = nextFetched.second
                    pageRoot = parseJsonOrHtml(nextFetched.first, pageUrl)
                }

                if (collected.isNotEmpty()) return@runCatching collected.values.toList()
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
            if (chapterUrl.contains("api.mangadex.org/at-home/server/", ignoreCase = true)) {
                return@runCatching fetchMangaDexPages(chapterUrl, customHeaders, mangaDexQuality)
            }
            val isComic = sourceRule?.isComicSource == true
            val (contentRule, nextContentUrlRule) = LegadoRuleEngine.decodeContentRule(sourceRule?.contentSelector.orEmpty())
            val (rawText, finalUrl) = fetchRawText(LegadoRequestSpec(chapterUrl, headers = customHeaders), sourceRule?.baseUrl)
            val root = parseJsonOrHtml(rawText, finalUrl)

            if (isComic) {
                val allImgs = linkedSetOf<String>()
                val visited = linkedSetOf(finalUrl)
                var pageRoot: Any = root
                var pageUrl = finalUrl
                var pageCount = 0
                while (pageCount < 6) {
                    pageCount++
                    allImgs.addAll(LegadoRuleEngine.extractComicImages(pageRoot, contentRule, pageUrl))
                    if (nextContentUrlRule.isBlank()) break
                    val nextRaw = LegadoRuleEngine.evalString(pageRoot, nextContentUrlRule, pageUrl)
                    if (nextRaw.isBlank()) break
                    val nextUrl = LegadoRuleEngine.resolveUrl(pageUrl, nextRaw)
                    if (!nextUrl.startsWith("http") || !visited.add(nextUrl)) break
                    val nextFetched = runCatching {
                        fetchRawText(LegadoRequestSpec(nextUrl, headers = customHeaders), sourceRule?.baseUrl)
                    }.getOrNull() ?: break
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
                    val part = cleanNovelProse(LegadoRuleEngine.evalString(pageRoot, contentRule, pageUrl))
                    if (part.isNotBlank()) chunks.add(part)
                    if (nextContentUrlRule.isBlank()) break
                    val nextRaw = LegadoRuleEngine.evalString(pageRoot, nextContentUrlRule, pageUrl)
                    if (nextRaw.isBlank()) break
                    val nextUrl = LegadoRuleEngine.resolveUrl(pageUrl, nextRaw)
                    if (!nextUrl.startsWith("http") || !visited.add(nextUrl)) break
                    val nextFetched = runCatching {
                        fetchRawText(LegadoRequestSpec(nextUrl, headers = customHeaders), sourceRule.baseUrl)
                    }.getOrNull() ?: break
                    pageUrl = nextFetched.second
                    pageRoot = parseJsonOrHtml(nextFetched.first, pageUrl)
                }
                val extracted = chunks.joinToString("\n\n").trim()
                if (extracted.length > 40) {
                    return@runCatching ScrapedChapterMedia(text = extracted, referer = finalUrl, isComic = false)
                }
                if (finalUrl.contains("zongheng.com", true) || finalUrl.contains("sfacg.com", true) || finalUrl.contains("jjwxc.net", true)) {
                    return@runCatching ScrapedChapterMedia(
                        text = "该章节可能为官网 VIP 付费章节或彩插页，请选择免费试读章节，或导入自定义 Legado 书源继续阅读。",
                        referer = finalUrl,
                        isComic = false
                    )
                }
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

            var bestNode = doc.body()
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
            ScrapedChapterMedia(text = formatCleanHtmlText(bestNode?.html().orEmpty()), referer = finalUrl, isComic = false)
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
        runCatching {
            require(chapters.isNotEmpty()) { "章节列表为空" }
            outputFile.parentFile?.mkdirs()

            BufferedWriter(OutputStreamWriter(FileOutputStream(outputFile), Charsets.UTF_8)).use { writer ->
                writer.write("《$title》\n\n")
                chapters.forEachIndexed { index, chap ->
                    coroutineContext.ensureActive()
                    onProgress(index, chapters.size, chap.title)
                    val content = fetchChapterText(chap.url, sourceRule)
                        .getOrElse { "[本章抓取失败：${it.message}]" }
                    writer.write(chap.title)
                    writer.write("\n\n")
                    writer.write(content)
                    writer.write("\n\n")
                    if (index < chapters.lastIndex && requestDelayMs > 0L) delay(requestDelayMs)
                }
            }
            onProgress(chapters.size, chapters.size, "完成")
            outputFile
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
        runCatching {
            require(chapters.isNotEmpty()) { "漫画章节列表为空" }
            outputFile.parentFile?.mkdirs()
            val tmpFile = File(outputFile.parentFile, "${outputFile.name}.part")
            val customHeaders = sourceRule?.headersJson?.let { LegadoRuleEngine.parseHeadersJson(it) }.orEmpty()
            var totalImages = 0

            try {
                ZipOutputStream(BufferedOutputStream(FileOutputStream(tmpFile), 64 * 1024)).use { zos ->
                    chapters.forEachIndexed { chIdx, chap ->
                        coroutineContext.ensureActive()
                        onProgress(chIdx, chapters.size, "解析：${chap.title}")
                        val media = fetchChapterMedia(chap.url, sourceRule).getOrNull()
                        val imgs = media?.imageUrls.orEmpty()
                        imgs.forEachIndexed { imgIdx, imgUrl ->
                            coroutineContext.ensureActive()
                            val bytes = downloadImageBytes(imgUrl, media?.referer ?: chap.url, customHeaders,
                                sourceOrigin = sourceRule?.baseUrl)
                            if (bytes != null && bytes.size > 128) {
                                val ext = guessImageExt(imgUrl)
                                val entryName = "ch%04d_p%04d.%s".format(chIdx + 1, imgIdx + 1, ext)
                                zos.putNextEntry(ZipEntry(entryName))
                                zos.write(bytes)
                                zos.closeEntry()
                                totalImages++
                            }
                        }
                    }
                }
                if (totalImages == 0) error("未能下载到任何漫画图片页面")
                if (outputFile.exists()) outputFile.delete()
                if (!tmpFile.renameTo(outputFile)) {
                    tmpFile.copyTo(outputFile, overwrite = true)
                    tmpFile.delete()
                }
                onProgress(chapters.size, chapters.size, "已完成（共 $totalImages 页）")
                outputFile
            } catch (t: Throwable) {
                tmpFile.delete()
                throw t
            }
        }
    }

    internal fun downloadCachedPage(url: String, referer: String, source: BookSourceEntity?): ByteArray? {
        val headers = source?.headersJson?.let(LegadoRuleEngine::parseHeadersJson).orEmpty()
        return downloadImageBytes(url, referer, headers, maxBytes = 20L * 1024 * 1024, sourceOrigin = source?.baseUrl)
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

    private fun downloadImageBytes(
        url: String,
        referer: String,
        extraHeaders: Map<String, String>,
        maxBytes: Long = Long.MAX_VALUE,
        sourceOrigin: String? = null
    ): ByteArray? {
        return runCatching {
            val builder = Request.Builder()
                .url(url)
                .tag(HttpUrl::class.java, sourceOrigin?.toHttpUrlOrNull())
                .header("User-Agent", userAgent)
                .header("Referer", referer)
            extraHeaders.forEach { (k, v) -> builder.header(k, v) }
            client.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body ?: return@use null
                if (body.contentLength() > maxBytes) return@use null
                if (maxBytes == Long.MAX_VALUE) return@use body.bytes()
                val source = body.source()
                if (source.request(maxBytes + 1)) null else source.readByteArray()
            }
        }.getOrNull()
    }

    private fun guessImageExt(url: String): String {
        val clean = url.substringBefore('?').lowercase()
        return when {
            clean.endsWith(".png") -> "png"
            clean.endsWith(".webp") -> "webp"
            clean.endsWith(".gif") -> "gif"
            else -> "jpg"
        }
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

    private fun fetchRawText(spec: LegadoRequestSpec, sourceOrigin: String? = null): Pair<String, String> {
        val builder = Request.Builder()
            .tag(HttpUrl::class.java, sourceOrigin?.toHttpUrlOrNull())
            .url(spec.url)
            .header("User-Agent", userAgent)
            .header("Accept", "text/html,application/xhtml+xml,application/json,*/*;q=0.8")
        spec.headers.forEach { (k, v) -> builder.header(k, v) }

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
                client.newCall(builder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code} (${spec.url})")
                    val bytes = resp.body?.bytes() ?: error("空页面响应")
                    val charset = detectHtmlCharset(resp.header("Content-Type"), bytes, spec.charset)
                    val finalUrl = resp.request.url.toString()
                    return bytes.toString(charset) to finalUrl
                }
            } catch (e: java.io.IOException) {
                lastError = e
                if (attempt == 1) throw e
            }
        }
        throw lastError ?: IllegalStateException("请求失败 (${spec.url})")
    }

    private fun isMangaDexSource(sourceRule: BookSourceEntity?, url: String): Boolean {
        return sourceRule?.id == "builtin_comic_mangadex" ||
            sourceRule?.baseUrl?.contains("api.mangadex.org", ignoreCase = true) == true ||
            url.contains("api.mangadex.org", ignoreCase = true)
    }

    private fun isZonghengSource(sourceRule: BookSourceEntity?, url: String): Boolean {
        return sourceRule?.id == "builtin_novel_zongheng" ||
            sourceRule?.baseUrl?.contains("zongheng.com", ignoreCase = true) == true ||
            url.contains("zongheng.com", ignoreCase = true)
    }

    private fun searchMangaDex(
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
                    val startMs = System.currentTimeMillis()
                    val kw = if (src.isComicSource) comicKeyword else novelKeyword
                    val searchRes = searchSite(src.baseUrl, kw, src)
                    val latency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                    searchRes.fold(
                        onSuccess = { list ->
                            if (list.isEmpty()) {
                                SourceHealthDiagnostic(
                                    sourceId = src.id,
                                    sourceName = src.name,
                                    sourceType = src.sourceType,
                                    status = "empty",
                                    stage = "search",
                                    resultCount = 0,
                                    latencyMs = latency,
                                    message = "搜索无结果（关键词：$kw）"
                                )
                            } else {
                                // Probe TOC of first hit to verify end-to-end health
                                val first = list.first()
                                val tocRes = fetchCatalog(first.bookUrl, src)
                                val totalLatency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                                tocRes.fold(
                                    onSuccess = { chs ->
                                        if (chs.isNotEmpty()) {
                                            SourceHealthDiagnostic(
                                                sourceId = src.id,
                                                sourceName = src.name,
                                                sourceType = src.sourceType,
                                                status = "ok",
                                                stage = "toc",
                                                resultCount = list.size,
                                                latencyMs = totalLatency,
                                                message = "正常 · 搜到 ${list.size} 本，目录 ${chs.size} 章"
                                            )
                                        } else {
                                            SourceHealthDiagnostic(
                                                sourceId = src.id,
                                                sourceName = src.name,
                                                sourceType = src.sourceType,
                                                status = "empty",
                                                stage = "toc",
                                                resultCount = list.size,
                                                latencyMs = totalLatency,
                                                message = "搜到 ${list.size} 本但目录为空"
                                            )
                                        }
                                    },
                                    onFailure = { err ->
                                        val isTimeout = err is java.net.SocketTimeoutException
                                        SourceHealthDiagnostic(
                                            sourceId = src.id,
                                            sourceName = src.name,
                                            sourceType = src.sourceType,
                                            status = if (isTimeout) "timeout" else "error",
                                            stage = "toc",
                                            resultCount = list.size,
                                            latencyMs = totalLatency,
                                            message = "目录失败：${err.message?.take(48) ?: "未知错误"}"
                                        )
                                    }
                                )
                            }
                        },
                        onFailure = { err ->
                            val isTimeout = err is java.net.SocketTimeoutException
                            SourceHealthDiagnostic(
                                sourceId = src.id,
                                sourceName = src.name,
                                sourceType = src.sourceType,
                                status = if (isTimeout) "timeout" else "error",
                                stage = "search",
                                resultCount = 0,
                                latencyMs = latency,
                                message = "搜索失败：${err.message?.take(48) ?: "网络异常"}"
                            )
                        }
                    )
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

    private fun fetchMangaDexCatalog(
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

    private fun fetchMangaDexPages(
        chapterUrl: String,
        headers: Map<String, String>,
        quality: String = "data-saver"
    ): ScrapedChapterMedia {
        val (raw, _) = fetchRawText(LegadoRequestSpec(chapterUrl, headers = headers))
        val urls = parseMangaDexAtHomeJson(raw, preferOriginal = quality.equals("data", ignoreCase = true))
        return ScrapedChapterMedia(
            text = "",
            imageUrls = urls,
            referer = "https://mangadex.org/",
            isComic = true
        )
    }

    private fun searchZongheng(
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

    private fun fetchDocument(url: String, headers: Map<String, String> = emptyMap(), sourceOrigin: String? = null): Document {
        val (text, finalUrl) = fetchRawText(LegadoRequestSpec(url, headers = headers), sourceOrigin)
        return Jsoup.parse(text, finalUrl)
    }

    private fun detectHtmlCharset(contentType: String?, bytes: ByteArray, hintCharset: String = "UTF-8"): Charset {
        val headerCharset = contentType?.substringAfter("charset=", "")?.substringBefore(";")?.trim()
        if (!headerCharset.isNullOrBlank()) {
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
