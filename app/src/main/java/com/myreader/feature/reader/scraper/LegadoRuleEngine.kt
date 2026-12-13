package com.myreader.feature.reader.scraper

import com.myreader.core.storage.BookSourceEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import org.jsoup.helper.W3CDom
import org.jsoup.nodes.Element
import org.w3c.dom.Node
import javax.xml.XMLConstants
import javax.xml.xpath.XPathFactory
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest

data class LegadoImportResult(
    val sources: List<BookSourceEntity>,
    val novelCount: Int,
    val comicCount: Int,
    val jsScriptedCount: Int,
    val skippedCount: Int
)

data class LegadoRequestSpec(
    val url: String,
    val method: String = "GET",
    val body: String? = null,
    val charset: String = "UTF-8",
    val headers: Map<String, String> = emptyMap()
)

/**
 * Native Kotlin Legado 3.0 Book Source JSON Importer & Rule Evaluator.
 * Supports:
 * - Standard Legado 3.0 JSON arrays (including `liufuyou/read`, XIU2, Yiove, YCK, and Comic `bookSourceType=2` sources)
 * - `GET` & `POST` `searchUrl` templates with `{{key}}`, `{{page}}`, custom `charset`, and `headers`
 * - Chained Legado CSS/DOM rules (`class.foo.0@tag.a@href`, `id.content@textNodes`, `img@src||img@data-src`)
 * - Post-processing regex (`##pattern##replacement`) and fallback OR (`||`)
 * - Native JSONPath (`$.data.list[*]`, `$.title`, `$.images[*]`) for JSON API novel & comic sources
 */
object LegadoRuleEngine {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parseLegadoJson(rawText: String): LegadoImportResult {
        val trimmed = rawText.trim().removePrefix("\uFEFF")
        if (trimmed.isEmpty()) return LegadoImportResult(emptyList(), 0, 0, 0, 0)

        val root = runCatching { json.parseToJsonElement(trimmed) }.getOrNull()
            ?: return LegadoImportResult(emptyList(), 0, 0, 0, 1)

        val rawObjects: List<JsonObject> = when (root) {
            is JsonArray -> root.mapNotNull { it as? JsonObject }
            is JsonObject -> listOf(root)
            else -> emptyList()
        }

        val deduped = linkedMapOf<String, BookSourceEntity>()
        var novelCount = 0
        var comicCount = 0
        var jsCount = 0
        var skipped = 0

        for (obj in rawObjects) {
            val name = obj.str("bookSourceName").ifBlank { obj.str("name") }
            val url = obj.str("bookSourceUrl").ifBlank { obj.str("baseUrl") }
            if (name.isBlank() || url.isBlank()) {
                skipped++
                continue
            }

            val rawType = obj.intVal("bookSourceType") ?: inferTypeFromGroup(obj.str("bookSourceGroup"), name)
            // Keep Novel (0) and Comic/Image (2); skip audio/file/video unless clearly text/comic
            if (rawType != BookSourceEntity.SOURCE_TYPE_NOVEL && rawType != BookSourceEntity.SOURCE_TYPE_COMIC) {
                skipped++
                continue
            }

            val searchObj = obj.obj("ruleSearch")
            val bookInfoObj = obj.obj("ruleBookInfo")
            val tocObj = obj.obj("ruleToc")
            val contentObj = obj.obj("ruleContent")

            val searchUrl = obj.str("searchUrl")
            val bookList = searchObj?.str("bookList").orEmpty()
            val titleRule = searchObj?.str("name").orEmpty()
            val linkRule = searchObj?.str("bookUrl").orEmpty()
            val authorRule = searchObj?.str("author").orEmpty()
            val coverRule = searchObj?.str("coverUrl").orEmpty().ifBlank { bookInfoObj?.str("coverUrl").orEmpty() }
            val introRule = searchObj?.str("intro").orEmpty().ifBlank { bookInfoObj?.str("intro").orEmpty() }
            val tocUrlRule = bookInfoObj?.str("tocUrl").orEmpty()

            val tocList = tocObj?.str("chapterList").orEmpty()
            val tocName = tocObj?.str("chapterName").orEmpty()
            val tocLink = tocObj?.str("chapterUrl").orEmpty()
            val nextTocUrlRule = tocObj?.str("nextTocUrl").orEmpty()
            val combinedTocRule = encodeTocRule(tocList, tocName, tocLink, nextTocUrlRule)

            val contentRule = contentObj?.str("content").orEmpty()
            val replaceRegex = contentObj?.str("replaceRegex").orEmpty()
            val nextContentUrlRule = contentObj?.str("nextContentUrl").orEmpty()
            val baseContentRule = if (replaceRegex.isNotBlank() && !contentRule.contains("##")) {
                "$contentRule##$replaceRegex"
            } else contentRule
            val finalContentRule = encodeContentRule(baseContentRule, nextContentUrlRule)

            val headerStr = obj.str("header")
            val groupTag = obj.str("bookSourceGroup")
            val enabled = obj.boolVal("enabled") ?: true

            val allRuleBlob = listOf(searchUrl, bookList, titleRule, linkRule, tocUrlRule, tocList, tocLink, contentRule)
                .joinToString("\n")
            val usesJs = allRuleBlob.contains("@js:", ignoreCase = true) ||
                allRuleBlob.contains("<js>", ignoreCase = true)

            val stableId = "legado_" + sha1Hex("${url.trim().lowercase()}|${name.trim().lowercase()}").take(14)
            val entity = BookSourceEntity(
                id = stableId,
                name = name.trim(),
                baseUrl = url.trim().trimEnd('/'),
                searchUrlTemplate = searchUrl.trim(),
                searchResultSelector = bookList.trim(),
                titleSelector = titleRule.trim(),
                linkSelector = linkRule.trim(),
                authorSelector = authorRule.trim(),
                tocSelector = combinedTocRule,
                contentSelector = finalContentRule.trim(),
                enabled = enabled,
                updatedAt = System.currentTimeMillis(),
                sourceType = rawType,
                groupTag = groupTag.trim(),
                coverSelector = coverRule.trim(),
                introSelector = introRule.trim(),
                bookInfoTocSelector = tocUrlRule.trim(),
                headersJson = headerStr.trim(),
                usesJs = usesJs
            )

            if (!deduped.containsKey(stableId)) {
                deduped[stableId] = entity
                if (rawType == BookSourceEntity.SOURCE_TYPE_COMIC) comicCount++ else novelCount++
                if (usesJs) jsCount++
            }
        }

        return LegadoImportResult(
            sources = deduped.values.toList(),
            novelCount = novelCount,
            comicCount = comicCount,
            jsScriptedCount = jsCount,
            skippedCount = skipped
        )
    }

    fun parseHeadersJson(rawHeaders: String): Map<String, String> {
        val trimmed = rawHeaders.trim()
        if (trimmed.isEmpty()) return emptyMap()
        val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return emptyMap()
        val out = linkedMapOf<String, String>()
        for ((k, v) in obj) {
            val s = (v as? JsonPrimitive)?.contentOrNull?.trim()
            if (!s.isNullOrEmpty()) out[k.trim()] = s
        }
        return out
    }

    /**
     * Parses a Legado `searchUrl` string supporting GET, POST, JSON option suffix, charset, and `{{key}}` substitution.
     */
    fun parseSearchUrlSpec(
        baseUrl: String,
        rawSearchUrl: String,
        keyword: String,
        page: Int = 1,
        baseHeaders: Map<String, String> = emptyMap()
    ): LegadoRequestSpec? {
        val rule = LegadoJavaScript.parse(rawSearchUrl)
        val trimmed = (if (rule == null) rawSearchUrl else
            LegadoJavaScript.evaluate(rule, rule.selector, baseUrl, keyword, page).firstOrNull().orEmpty()).trim()
        if (trimmed.isEmpty()) return null

        var urlPart = trimmed
        var optObj: JsonObject? = null
        val commaBrace = trimmed.indexOf(",{")
        if (commaBrace > 0) {
            urlPart = trimmed.substring(0, commaBrace).trim()
            val optStr = trimmed.substring(commaBrace + 1).trim()
            optObj = runCatching { json.parseToJsonElement(optStr).jsonObject }.getOrNull()
        }

        val charset = optObj?.str("charset")?.ifBlank { "UTF-8" } ?: "UTF-8"
        val encodedKey = runCatching { URLEncoder.encode(keyword, charset) }
            .getOrElse { URLEncoder.encode(keyword, "UTF-8") }

        fun substitute(s: String): String = s
            .replace("{{key}}", encodedKey)
            .replace("{key}", encodedKey)
            .replace("{query}", encodedKey)
            .replace("{{page}}", page.toString())
            .replace("{page}", page.toString())

        val resolvedUrl = resolveUrl(baseUrl, substitute(urlPart))
        val uri = runCatching { URI(resolvedUrl) }.getOrNull()
        if (uri?.scheme?.lowercase() !in setOf("https", "http") || uri?.host == null || uri.userInfo != null) return null
        val method = optObj?.str("method")?.uppercase()?.ifBlank { "GET" } ?: "GET"
        val body = optObj?.str("body")?.takeIf { it.isNotBlank() }?.let { substitute(it) }
        val mergedHeaders = linkedMapOf<String, String>().apply {
            putAll(baseHeaders)
            optObj?.obj("headers")?.forEach { (k, v) ->
                (v as? JsonPrimitive)?.contentOrNull?.let { put(k, it) }
            }
        }
        return LegadoRequestSpec(
            url = resolvedUrl,
            method = method,
            body = body,
            charset = charset,
            headers = mergedHeaders
        )
    }

    /**
     * Evaluates a Legado list rule (`ruleSearch.bookList` or `ruleToc.chapterList`) against a Jsoup `Element` or `JsonElement`.
     */
    fun evalList(root: Any, rawRule: String, baseUrl: String = (root as? Element)?.baseUri().orEmpty()): List<Any> {
        val script = LegadoJavaScript.parse(rawRule)
        if (script != null) {
            val values = LegadoJavaScript.evaluate(script, scriptInput(root, script.selector, baseUrl), baseUrl)
            return values.flatMap { value ->
                when (val parsed = runCatching { json.parseToJsonElement(value) }.getOrNull()) {
                    is JsonArray -> parsed.toList()
                    null -> listOf(JsonPrimitive(value))
                    else -> listOf(parsed)
                }
            }
        }
        val clean = rawRule.trim()
        if (clean.isEmpty()) return emptyList()

        for (branch in splitOrBranches(clean)) {
            val b = branch.trim().removePrefix("+").removePrefix("-")
            if (b.isEmpty()) continue
            val hits: List<Any> = when {
                root is JsonElement && (b.startsWith("$") || b.startsWith("@json:", true)) -> {
                    evalJsonPathList(root, b.removePrefix("@json:").removePrefix("@JSON:").trim())
                }
                root is Element && xpathExpression(b) != null -> xpathElements(root, b)
                root is Element -> {
                    selectElementsByLegadoChain(root, b)
                }
                else -> emptyList()
            }
            if (hits.isNotEmpty()) return if (branch.trim().startsWith("-")) hits.reversed() else hits
        }
        return emptyList()
    }

    /**
     * Evaluates a Legado scalar string rule (`name`, `author`, `bookUrl`, `coverUrl`, `content`, etc.).
     */
    fun evalString(node: Any, rawRule: String, baseUrl: String = ""): String {
        val script = LegadoJavaScript.parse(rawRule)
        if (script != null) {
            return LegadoJavaScript.evaluate(script, scriptInput(node, script.selector, baseUrl), baseUrl)
                .joinToString("\n").trim()
        }
        val clean = rawRule.trim()
        if (clean.isEmpty()) return ""

        for (branch in splitOrBranches(clean)) {
            val (expr, regexPattern, regexRepl) = splitRegexSuffix(branch.trim())
            if (expr.isEmpty()) continue
            var value = when {
                node is JsonElement -> evalJsonPathString(node, expr.removePrefix("@json:").removePrefix("@JSON:").trim())
                node is Element && xpathExpression(expr) != null -> xpathString(node, expr)
                node is Element -> evalElementString(node, expr, baseUrl)
                else -> ""
            }
            if (value.isNotBlank() && regexPattern != null) {
                value = runCatching {
                    Regex(regexPattern).replace(value, regexRepl ?: "")
                }.getOrDefault(value)
            }
            if (value.isNotBlank()) return value.trim()
        }
        return ""
    }

    /**
     * Extracts ordered comic page image URLs from a chapter's HTML Document or JSON payload.
     */
    fun extractComicImages(root: Any, contentRule: String, baseUrl: String): List<String> {
        val urls = linkedSetOf<String>()
        if (LegadoJavaScript.parse(contentRule) != null || xpathExpression(contentRule) != null) {
            val script = LegadoJavaScript.parse(contentRule)
            val values = if (script != null) {
                LegadoJavaScript.evaluate(script, scriptInput(root, script.selector, baseUrl), baseUrl)
            } else evalString(root, contentRule, baseUrl).lines()
            values.map(String::trim).filter(::looksLikeImageUrl).mapTo(urls) { resolveUrl(baseUrl, it) }
            if (urls.isNotEmpty() || script != null) return urls.toList()
        }

        if (root is JsonElement) {
            val rule = contentRule.trim()
            if (rule.isNotEmpty()) {
                val list = evalList(root, rule)
                list.forEach { el ->
                    val s = (el as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (looksLikeImageUrl(s)) urls.add(resolveUrl(baseUrl, s))
                }
                if (urls.isEmpty()) {
                    val single = evalString(root, rule, baseUrl)
                    single.lines().forEach { line ->
                        val s = line.trim()
                        if (looksLikeImageUrl(s)) urls.add(resolveUrl(baseUrl, s))
                    }
                }
            }
            if (urls.isEmpty() && rule.isBlank()) {
                collectJsonImageUrls(root, baseUrl, urls)
            }
            return urls.toList()
        }

        if (root is Element) {
            val rule = contentRule.trim()
            if (rule.isNotEmpty()) {
                val selectorOnly = rule.substringBefore("##")
                    .replace(Regex("@(src|data-src|data-original|data-url|html|outerhtml)$", RegexOption.IGNORE_CASE), "")
                    .trim()
                val matchedEls = evalList(root, selectorOnly)
                for (el in matchedEls) {
                    if (el is Element) {
                        if (el.tagName().equals("img", true)) {
                            pickBestImgAttr(el, baseUrl)?.let { urls.add(it) }
                        } else {
                            el.select("img").forEach { img ->
                                pickBestImgAttr(img, baseUrl)?.let { urls.add(it) }
                            }
                        }
                    }
                }
            }
            if (urls.isEmpty() && rule.isBlank()) {
                // Only guess without a rule. An unavailable chapter often still has cover art.
                root.select("img").forEach { img ->
                    pickBestImgAttr(img, baseUrl)?.let { u ->
                        val lower = u.lowercase()
                        if (!lower.contains("logo") && !lower.contains("avatar") && !lower.contains("icon")) {
                            urls.add(u)
                        }
                    }
                }
            }
        }
        return urls.toList()
    }

    data class DecodedTocRule(
        val listRule: String,
        val nameRule: String,
        val urlRule: String,
        val nextTocUrlRule: String = ""
    )

    fun decodeTocRule4(encoded: String): DecodedTocRule {
        val parts = encoded.split(TOC_SEP)
        return when {
            parts.size >= 4 -> DecodedTocRule(parts[0], parts[1], parts[2], parts[3])
            parts.size == 3 -> DecodedTocRule(parts[0], parts[1], parts[2], "")
            else -> DecodedTocRule(encoded, "", "", "")
        }
    }

    fun decodeTocRule(encoded: String): Triple<String, String, String> {
        val decoded = decodeTocRule4(encoded)
        return Triple(decoded.listRule, decoded.nameRule, decoded.urlRule)
    }

    fun encodeTocRule(
        listRule: String,
        nameRule: String,
        urlRule: String,
        nextTocUrlRule: String = ""
    ): String {
        if (nameRule.isBlank() && urlRule.isBlank() && nextTocUrlRule.isBlank()) return listRule.trim()
        return if (nextTocUrlRule.isBlank()) {
            "${listRule.trim()}$TOC_SEP${nameRule.trim()}$TOC_SEP${urlRule.trim()}"
        } else {
            "${listRule.trim()}$TOC_SEP${nameRule.trim()}$TOC_SEP${urlRule.trim()}$TOC_SEP${nextTocUrlRule.trim()}"
        }
    }

    fun encodeContentRule(contentRule: String, nextContentUrlRule: String = ""): String {
        return if (nextContentUrlRule.isBlank()) contentRule.trim()
        else "${contentRule.trim()}$TOC_SEP${nextContentUrlRule.trim()}"
    }

    fun decodeContentRule(encoded: String): Pair<String, String> {
        val parts = encoded.split(TOC_SEP)
        return if (parts.size >= 2) parts[0] to parts[1] else encoded to ""
    }

    private fun evalElementString(root: Element, expr: String, baseUrl: String): String {
        val cleanExpr = expr.removePrefix("@css:").removePrefix("@CSS:").trim()
        val steps = cleanExpr.split('@').map { it.trim() }.filter { it.isNotEmpty() }
        if (steps.isEmpty()) return ""

        val last = steps.last().lowercase()
        val isTerminalAttr = last in setOf(
            "text", "textnodes", "owntext", "html", "outerhtml",
            "href", "src", "data-src", "data-original", "data-url", "content", "title", "alt"
        )
        val selectorSteps = if (isTerminalAttr) steps.dropLast(1) else steps
        val targets: List<Element> = if (selectorSteps.isEmpty()) {
            listOf(root)
        } else {
            selectElementsBySteps(root, selectorSteps)
        }
        if (targets.isEmpty()) return ""

        return when (last) {
            "text" -> targets.joinToString("\n") { it.text().trim() }.trim()
            "textnodes" -> targets.flatMap { it.textNodes() }.map { it.text().trim() }.filter { it.isNotEmpty() }.joinToString("\n")
            "owntext" -> targets.joinToString("\n") { it.ownText().trim() }.trim()
            "html" -> targets.joinToString("\n") { htmlToCleanText(it) }.trim()
            "outerhtml" -> targets.joinToString("\n") { it.outerHtml() }.trim()
            "href", "src", "data-src", "data-original", "data-url" -> {
                val raw = targets.firstNotNullOfOrNull { el ->
                    el.attr(last).trim().ifBlank { null }
                }.orEmpty()
                if (raw.isNotBlank() && baseUrl.isNotBlank()) resolveUrl(baseUrl, raw) else raw
            }
            "content", "title", "alt" -> targets.firstNotNullOfOrNull { it.attr(last).trim().ifBlank { null } }.orEmpty()
            else -> targets.joinToString("\n") { it.text().trim() }.trim()
        }
    }

    private fun scriptInput(root: Any, selector: String, baseUrl: String): String = when {
        selector.isNotBlank() -> evalString(root, selector, baseUrl)
        root is Element -> root.outerHtml()
        else -> root.toString()
    }

    private fun xpathExpression(rule: String): String? = when {
        rule.startsWith("@xpath:", ignoreCase = true) -> rule.substring(7).trim()
        rule.startsWith("/") || rule.startsWith("./") -> rule
        else -> null
    }

    private fun xpathElements(root: Element, rule: String): List<Element> = runCatching {
        root.selectXpath(xpathExpression(rule).orEmpty()).toList()
    }.getOrDefault(emptyList())

    private fun xpathString(root: Element, rule: String): String = runCatching {
        val bridge = W3CDom().namespaceAware(false)
        val document = bridge.fromJsoup(root)
        val context = bridge.contextNode(document)
        val xpath = XPathFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        }.newXPath()
        val expression = xpathExpression(rule).orEmpty()
        val nodes = runCatching { xpath.evaluate(expression, context, javax.xml.xpath.XPathConstants.NODESET) as org.w3c.dom.NodeList }
            .getOrNull()
        if (nodes == null) xpath.evaluate(expression, context)
        else (0 until nodes.length).joinToString("\n") { idx ->
            val match = nodes.item(idx)
            if (match.nodeType == Node.ELEMENT_NODE) match.textContent.orEmpty().trim()
            else match.nodeValue.orEmpty().trim()
        }
    }.getOrDefault("")

    private fun selectElementsByLegadoChain(root: Element, rule: String): List<Element> {
        val clean = rule.removePrefix("@css:").removePrefix("@CSS:").trim()
        if (!clean.contains('@') && !clean.startsWith("class.") && !clean.startsWith("tag.") && !clean.startsWith("id.")) {
            return runCatching { root.select(clean).toList() }.getOrDefault(emptyList())
        }
        val steps = clean.split('@').map { it.trim() }.filter { it.isNotEmpty() }
        return selectElementsBySteps(root, steps)
    }

    private fun selectElementsBySteps(root: Element, steps: List<String>): List<Element> {
        var current: List<Element> = listOf(root)
        for (rawStep in steps) {
            val step = rawStep.trim()
            if (step.isEmpty()) continue
            val next = mutableListOf<Element>()
            for (el in current) {
                val found = selectOneStep(el, step)
                next.addAll(found)
            }
            current = next
            if (current.isEmpty()) break
        }
        return current
    }

    private fun selectOneStep(el: Element, step: String): List<Element> {
        // Parse optional trailing index like `.0` or `.-1` on Legado shorthand (`class.foo.0`, `tag.a.1`, `id.main`)
        return when {
            step.startsWith("id.") -> {
                val parts = step.removePrefix("id.").split('.')
                val idName = parts[0]
                val list = el.select("#${escapeCssId(idName)}").toList()
                applyOptionalIndex(list, parts.getOrNull(1))
            }
            step.startsWith("class.") -> {
                val parts = step.removePrefix("class.").split('.')
                val cls = parts[0].trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(".") { ".$it" }
                val list = if (cls.isNotEmpty()) runCatching { el.select(cls).toList() }.getOrDefault(emptyList()) else emptyList()
                applyOptionalIndex(list, parts.getOrNull(1))
            }
            step.startsWith("tag.") -> {
                val parts = step.removePrefix("tag.").split('.')
                val tag = parts[0]
                val list = runCatching { el.select(tag).toList() }.getOrDefault(emptyList())
                applyOptionalIndex(list, parts.getOrNull(1))
            }
            step == "children" -> el.children().toList()
            else -> {
                // Support standard CSS + optional `.0` suffix if CSS selector itself fails
                val direct = runCatching { el.select(step).toList() }.getOrNull()
                if (!direct.isNullOrEmpty()) return direct
                val dotIdx = step.lastIndexOf('.')
                if (dotIdx > 0) {
                    val maybeIdx = step.substring(dotIdx + 1)
                    if (maybeIdx.toIntOrNull() != null) {
                        val baseSel = step.substring(0, dotIdx)
                        val list = runCatching { el.select(baseSel).toList() }.getOrDefault(emptyList())
                        return applyOptionalIndex(list, maybeIdx)
                    }
                }
                emptyList()
            }
        }
    }

    private fun applyOptionalIndex(list: List<Element>, idxToken: String?): List<Element> {
        if (idxToken.isNullOrBlank()) return list
        val idx = idxToken.toIntOrNull() ?: return list
        val resolved = if (idx < 0) list.size + idx else idx
        return list.getOrNull(resolved)?.let { listOf(it) } ?: emptyList()
    }

    private fun evalJsonPathList(root: JsonElement, path: String): List<JsonElement> {
        val tokens = tokenizeJsonPath(path)
        var current = listOf(root)
        for (tok in tokens) {
            val next = mutableListOf<JsonElement>()
            for (node in current) {
                when {
                    tok == "*" -> when (node) {
                        is JsonArray -> next.addAll(node)
                        is JsonObject -> next.addAll(node.values)
                        else -> {}
                    }
                    tok.toIntOrNull() != null && node is JsonArray -> {
                        val idx = tok.toInt()
                        val resolved = if (idx < 0) node.size + idx else idx
                        node.getOrNull(resolved)?.let { next.add(it) }
                    }
                    node is JsonObject -> node[tok]?.let { next.add(it) }
                }
            }
            current = next
            if (current.isEmpty()) break
        }
        // If single element is a JsonArray, unpack its children for list rules
        return if (current.size == 1 && current[0] is JsonArray) {
            (current[0] as JsonArray).toList()
        } else current
    }

    private fun evalJsonPathString(root: JsonElement, path: String): String {
        val list = evalJsonPathList(root, path)
        return list.mapNotNull { el ->
            when (el) {
                is JsonPrimitive -> el.contentOrNull
                else -> null
            }
        }.joinToString("\n")
    }

    private fun tokenizeJsonPath(raw: String): List<String> {
        val clean = raw.trim().removePrefix("$").removePrefix(".")
        if (clean.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        val re = Regex("""\[(\*|-?\d+|'[^']+'|"[^"]+")\]|([^.\[\]]+)""")
        for (m in re.findAll(clean)) {
            val token = (m.groupValues[1].ifEmpty { m.groupValues[2] }).trim('\'', '"')
            if (token.isNotEmpty()) out.add(token)
        }
        return out
    }

    private fun pickBestImgAttr(img: Element, baseUrl: String): String? {
        val candidates = listOf("data-original", "data-src", "data-lazy-src", "data-url", "src")
        for (attr in candidates) {
            val raw = img.attr(attr).trim()
            if (raw.isNotBlank() && !raw.startsWith("data:image/gif") && !raw.startsWith("data:image/svg")) {
                return resolveUrl(baseUrl, raw)
            }
        }
        return null
    }

    private fun collectJsonImageUrls(el: JsonElement, baseUrl: String, out: MutableSet<String>) {
        when (el) {
            is JsonPrimitive -> {
                val s = el.contentOrNull?.trim().orEmpty()
                if (looksLikeImageUrl(s)) out.add(resolveUrl(baseUrl, s))
            }
            is JsonArray -> el.forEach { collectJsonImageUrls(it, baseUrl, out) }
            is JsonObject -> el.values.forEach { collectJsonImageUrls(it, baseUrl, out) }
        }
    }

    private fun looksLikeImageUrl(s: String): Boolean {
        if (s.length < 6) return false
        val lower = s.lowercase()
        val pathOnly = lower.substringBefore('?')
        return (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("/")) &&
            (pathOnly.endsWith(".jpg") || pathOnly.endsWith(".jpeg") || pathOnly.endsWith(".png") ||
                pathOnly.endsWith(".webp") || pathOnly.endsWith(".gif") || pathOnly.endsWith(".avif"))
    }

    private fun htmlToCleanText(el: Element): String {
        val copy = el.clone()
        copy.select("script, style, ins, iframe").remove()
        copy.select("br").after("\\n")
        copy.select("p, div").after("\\n")
        return copy.text().replace("\\n", "\n")
            .lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    private fun splitOrBranches(rule: String): List<String> = rule.split("||")

    private fun splitRegexSuffix(branch: String): Triple<String, String?, String?> {
        val idx = branch.indexOf("##")
        if (idx < 0) return Triple(branch, null, null)
        val expr = branch.substring(0, idx).trim()
        val rest = branch.substring(idx + 2)
        val second = rest.indexOf("##")
        return if (second < 0) {
            Triple(expr, rest, "")
        } else {
            Triple(expr, rest.substring(0, second), rest.substring(second + 2))
        }
    }

    private fun escapeCssId(id: String): String = id.replace(Regex("""([^\w\-])"""), "\\\\$1")

    private fun inferTypeFromGroup(group: String, name: String): Int {
        val combined = "$group $name".lowercase()
        return if (combined.contains("漫画") || combined.contains("漫源") || combined.contains("comic") || combined.contains("manga")) {
            BookSourceEntity.SOURCE_TYPE_COMIC
        } else {
            BookSourceEntity.SOURCE_TYPE_NOVEL
        }
    }

    fun resolveUrl(baseUrl: String, relativeOrAbs: String): String {
        val raw = relativeOrAbs.trim()
        if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) return raw
        if (raw.startsWith("//")) return "https:$raw"
        return runCatching { URI(baseUrl).resolve(raw).toString() }.getOrElse {
            "${baseUrl.trimEnd('/')}/${raw.trimStart('/')}"
        }
    }

    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.intVal(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.boolVal(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun sha1Hex(text: String): String {
        val bytes = MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private const val TOC_SEP = "\u001F"
}
