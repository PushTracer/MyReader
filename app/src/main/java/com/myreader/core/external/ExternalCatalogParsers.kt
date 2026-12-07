package com.myreader.core.external

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.DocumentType
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.InputStream

internal fun parseWebDav(input: InputStream, requestUrl: HttpUrl): ExternalPage {
    val root = parseCatalogXml(input, "multistatus")
    val parent = requestUrl.pathSegments.dropLastWhile(String::isEmpty)
    val entries = root.childrenNamed("response").mapNotNull { response ->
        val url = resolveCatalogLink(requestUrl, response.child("href")?.text()) ?: return@mapNotNull null
        if (!url.sameOrigin(requestUrl)) return@mapNotNull null
        val path = url.pathSegments.dropLastWhile(String::isEmpty)
        if (path.size != parent.size + 1 || path.dropLast(1) != parent) return@mapNotNull null

        val properties = response.childrenNamed("propstat").mapNotNull { propstat ->
            val status = propstat.child("status")?.text()?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull()
            propstat.child("prop")?.takeIf { status in 200..299 }
        }
        if (properties.isEmpty()) return@mapNotNull null
        fun property(name: String) = properties.firstNotNullOfOrNull { it.child(name) }

        val name = property("displayname")?.text()?.takeIf(String::isNotBlank) ?: path.last()
        val href = url.toString()
        if (property("resourcetype")?.child("collection") != null) {
            val folderUrl = if (url.encodedPath.endsWith('/')) url else url.newBuilder().addPathSegment("").build()
            ExternalEntry(name, folderUrl.toString())
        } else {
            val mime = property("getcontenttype")?.text().orEmpty()
            val type = supportedExternalMedia(path.last(), mime) ?: supportedExternalMedia(name, mime)
                ?: return@mapNotNull null
            val size = property("getcontentlength")?.text()?.toLongOrNull()?.coerceAtLeast(0) ?: 0L
            val revision = listOf(property("getetag")?.text(), property("getlastmodified")?.text(), size)
                .joinToString("|")
            ExternalEntry(name, href, type, size, revision = revision)
        }
    }.distinctBy { it.location }
    return ExternalPage(entries.sortedWith(compareByDescending<ExternalEntry> { it.isFolder }.thenBy { it.title.lowercase() }))
}

internal fun parseOpds(input: InputStream, requestUrl: HttpUrl): ExternalPage {
    val feed = parseCatalogXml(input, "feed")
    val feedBase = feed.baseFrom(requestUrl)
    val entries = feed.childrenNamed("entry").mapNotNull { entry ->
        val title = entry.child("title")?.text()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val base = entry.baseFrom(feedBase)
        val links = entry.childrenNamed("link")
        for (link in links) {
            if (link.attr("rel") !in acquisitionRelations) continue
            val url = resolveCatalogLink(link.baseFrom(base), link.attr("href")) ?: continue
            val type = supportedExternalMedia(url.pathSegments.last(), link.attr("type")) ?: continue
            val size = link.attr("length").toLongOrNull()?.coerceAtLeast(0) ?: 0L
            val identity = entry.child("id")?.text()?.takeIf(String::isNotBlank) ?: url.toString()
            return@mapNotNull ExternalEntry(
                title, url.toString(), type, size,
                revision = entry.child("updated")?.text().orEmpty(),
                identity = identity
            )
        }
        val navigation = links.firstNotNullOfOrNull { link ->
            val type = link.attr("type").substringBefore(';').trim()
            if (type == "application/atom+xml" && !link.attr("rel").startsWith(acquisitionPrefix)) {
                resolveCatalogLink(link.baseFrom(base), link.attr("href"))
            } else null
        } ?: return@mapNotNull null
        ExternalEntry(title, navigation.toString())
    }.distinctBy { it.identity }
    val next = feed.childrenNamed("link").firstNotNullOfOrNull {
        if (it.attr("rel") == "next") resolveCatalogLink(it.baseFrom(feedBase), it.attr("href")) else null
    }
    return ExternalPage(entries, next?.takeUnless { it == requestUrl }?.toString())
}

internal fun parseOpdsJson(body: String, requestUrl: HttpUrl): ExternalPage {
    val feed = Json.parseToJsonElement(body.trimStart('\uFEFF')) as? JsonObject ?: error("服务器未返回有效的 OPDS 目录")
    val entries = buildList {
        addAll(feed.opdsEntries(requestUrl))
        for (group in feed.objects("groups")) addAll(group.opdsEntries(requestUrl))
    }
    val next = feed.objects("links").firstNotNullOfOrNull { link ->
        if ("next" in link.relations()) resolveCatalogLink(requestUrl, link.string("href")) else null
    }
    return ExternalPage(entries.distinctBy { it.identity }, next?.takeUnless { it == requestUrl }?.toString())
}

private fun JsonObject.opdsEntries(base: HttpUrl): List<ExternalEntry> = buildList {
    for (link in objects("navigation")) {
        val url = resolveCatalogLink(base, link.string("href")) ?: continue
        val title = link.string("title")?.takeIf(String::isNotBlank) ?: continue
        add(ExternalEntry(title, url.toString()))
    }
    for (publication in objects("publications")) {
        val metadata = publication["metadata"] as? JsonObject ?: continue
        val title = metadata.string("title")?.takeIf(String::isNotBlank) ?: continue
        val entry = publication.objects("links").firstNotNullOfOrNull { link ->
            if (link.relations().none { it in acquisitionRelations }) return@firstNotNullOfOrNull null
            val url = resolveCatalogLink(base, link.string("href")) ?: return@firstNotNullOfOrNull null
            val type = supportedExternalMedia(url.pathSegments.last(), link.string("type").orEmpty())
                ?: return@firstNotNullOfOrNull null
            val identity = metadata.string("identifier")?.takeIf(String::isNotBlank) ?: url.toString()
            ExternalEntry(title, url.toString(), type, identity = identity, revision = metadata.string("modified").orEmpty())
        }
        if (entry != null) add(entry)
    }
}

private fun JsonObject.objects(name: String): List<JsonObject> =
    (get(name) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

private fun JsonObject.string(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull

private fun JsonObject.relations(): List<String> = when (val rel = get("rel")) {
    is JsonPrimitive -> listOfNotNull(rel.contentOrNull)
    is JsonArray -> rel.filterIsInstance<JsonPrimitive>().mapNotNull { it.contentOrNull }
    else -> emptyList()
}

internal fun resolveCatalogLink(base: HttpUrl, reference: String?): HttpUrl? =
    reference?.trim()?.takeIf { it.isNotEmpty() }?.let(base::resolve)
        ?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
        ?.newBuilder()?.fragment(null)?.build()

internal fun HttpUrl.sameOrigin(other: HttpUrl): Boolean =
    scheme == other.scheme && host == other.host && port == other.port

private const val acquisitionPrefix = "http://opds-spec.org/acquisition"
private val acquisitionRelations = setOf(acquisitionPrefix, "$acquisitionPrefix/open-access")

private fun parseCatalogXml(input: InputStream, expected: String): Element {
    // Jsoup parses XML without resolving external entities or fetching external resources.
    val document = Jsoup.parse(input, null, "", Parser.xmlParser())
    require(document.childNodes().none { it is DocumentType }) { "目录声明包含不受支持的文档类型" }
    return document.children().firstOrNull()?.takeIf { it.tagName().substringAfter(':') == expected }
        ?: error("服务器未返回有效的目录")
}

private fun Element.childrenNamed(name: String): List<Element> =
    children().filter { it.tagName().substringAfter(':') == name }

private fun Element.child(name: String): Element? = childrenNamed(name).firstOrNull()

private fun Element.baseFrom(base: HttpUrl): HttpUrl =
    resolveCatalogLink(base, attr("xml:base")) ?: base
