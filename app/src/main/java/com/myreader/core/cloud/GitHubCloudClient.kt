package com.myreader.core.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

internal const val CONTENTS_FILE_LIMIT = 1024L * 1024
internal const val RELEASE_FILE_LIMIT = 2L * 1024 * 1024 * 1024 - 1
internal const val METADATA_LIMIT = 16L * 1024 * 1024
private const val JSON_ACCEPT = "application/vnd.github+json"
private const val OBJECT_ACCEPT = "application/vnd.github.object+json"
internal const val RAW_ACCEPT = "application/vnd.github.raw+json"
internal const val ASSET_ACCEPT = "application/octet-stream"

internal fun parseGitHubProxy(endpoint: String): Proxy? {
    if (endpoint.isBlank()) return null
    val address = runCatching { URI("http://" + endpoint.trim()) }.getOrNull()
    require(
        address != null && address.host != null && address.port in 1..65535 &&
            address.rawUserInfo == null && address.rawPath.isEmpty() &&
            address.rawQuery == null && address.rawFragment == null
    ) { "GitHub 代理请输入主机:端口，例如 127.0.0.1:7890" }
    val host = address.host.removeSurrounding("[", "]")
    return Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, address.port))
}

internal fun gitHubHttpClient() = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(45, TimeUnit.SECONDS)
    .writeTimeout(60, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .build()

internal class GitHubCloudClient(
    private val config: GitHubSyncConfig,
    baseClient: OkHttpClient
) {
    private val client = baseClient.newBuilder()
        .proxy(parseGitHubProxy(config.proxyEndpoint))
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val repo = "https://api.github.com/".toHttpUrl().newBuilder()
        .addPathSegment("repos")
        .addPathSegment(validSegment(config.owner))
        .addPathSegment(validSegment(config.repo))
        .build()
    private val releaseTag = "myreader-storage-" + MessageDigest.getInstance("SHA-256")
        .digest(config.branch.toByteArray()).take(16).joinToString("") { "%02x".format(it) }

    private data class CachedResponse(val etag: String, val bytes: ByteArray)
    private data class CacheKey(val url: HttpUrl, val accept: String)
    private val cache = object : LinkedHashMap<CacheKey, CachedResponse>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CachedResponse>) = size > 12
    }

    internal data class Contents(val sha: String, val bytes: ByteArray)

    fun contentsUrl(path: String, withRef: Boolean = true): HttpUrl =
        repoUrl("contents").newBuilder()
            .apply {
                path.split('/').forEach { addPathSegment(validSegment(it)) }
                if (withRef) addQueryParameter("ref", config.branch)
            }
            .build()

    fun assetUrl(id: Long): HttpUrl {
        require(id > 0) { "无效的 GitHub 资产 ID" }
        return repoUrl("releases", "assets", id.toString())
    }

    fun directory(path: String): ByteArray? = readCached(contentsUrl(path), JSON_ACCEPT)

    fun contentsSha(path: String): String? = contentsObject(path)?.requiredString("sha")

    fun readContents(path: String): Contents? {
        val entry = contentsObject(path) ?: return null
        val sha = entry.requiredString("sha")
        val size = entry.requiredString("size").toLong()
        require(size in 0..METADATA_LIMIT) { "GitHub 清单超过大小限制" }
        val bytes = if (entry["encoding"]?.jsonPrimitive?.content == "base64") {
            Base64.getMimeDecoder().decode(entry.requiredString("content"))
        } else {
            // The Contents API omits inline content above 1 MiB. Fetch this exact revision.
            readCached(repoUrl("git", "blobs", validSegment(sha)), RAW_ACCEPT)
                ?: error("GitHub 清单版本不存在")
        }
        check(bytes.size.toLong() == size) { "GitHub 清单内容不完整" }
        return Contents(sha, bytes)
    }

    fun putContents(path: String, bytes: ByteArray, message: String, expectedSha: String?): Boolean {
        require(bytes.size.toLong() <= METADATA_LIMIT) { "GitHub 清单超过大小限制" }
        val url = contentsUrl(path, withRef = false)
        val body = buildJsonObject {
            put("message", message)
            put("content", Base64.getEncoder().encodeToString(bytes))
            put("branch", config.branch)
            expectedSha?.let { put("sha", it) }
        }
        val status = execute(apiRequest(url, JSON_ACCEPT).put(body.requestBody()).build()).use { response ->
            when {
                response.isSuccessful -> true
                response.code == 409 -> false
                response.code == 422 -> {
                    // An absent path created by another client is reported as a validation error.
                    if (contentsSha(path) != expectedSha) false else throw githubError(response)
                }
                else -> throw githubError(response)
            }
        }
        if (status) synchronized(cache) {
            cache.keys.removeAll { it.url == contentsUrl(path) }
        }
        return status
    }

    fun uploadAsset(body: RequestBody, suffix: String = ".bin"): Long {
        require(body.contentLength() in 0..RELEASE_FILE_LIMIT) { "GitHub Release 单个资产必须小于 2 GiB" }
        val releaseId = findOrCreateRelease()
        // Upload immutable assets. A successfully committed Contents index selects the current version.
        val name = "myreader-" + UUID.randomUUID() + suffix
        val url = "https://uploads.github.com/".toHttpUrl().newBuilder()
            .addPathSegment("repos")
            .addPathSegment(config.owner)
            .addPathSegment(config.repo)
            .addPathSegments("releases/$releaseId/assets")
            .addQueryParameter("name", name)
            .build()
        return execute(apiRequest(url, JSON_ACCEPT).post(body).build()).use { response ->
            if (!response.isSuccessful) throw githubError(response)
            val asset = parseObject(response.requiredBody().boundedBytes())
            check(asset.requiredString("size").toLong() == body.contentLength()) { "GitHub 资产上传不完整" }
            asset.requiredString("id").toLong().also { check(it > 0) }
        }
    }

    fun <T> download(url: HttpUrl, accept: String, consume: (ResponseBody) -> T): T? =
        execute(apiRequest(url, accept).header("Accept-Encoding", "identity").build()).use { response ->
            if (response.code == 404) return null
            if (response.code != 200) throw githubError(response)
            consume(response.requiredBody())
        }

    fun <T> downloadAsset(id: Long, start: Long, size: Long, consume: (ResponseBody, Long) -> T): T? {
        val request = apiRequest(assetUrl(id), ASSET_ACCEPT).header("Accept-Encoding", "identity")
        if (start > 0) request.header("Range", "bytes=$start-")
        return execute(request.build()).use { response ->
            when (response.code) {
                404 -> null
                200 -> consume(response.requiredBody(), 0)
                206 -> {
                    require(start in 1 until size && response.header("Content-Range") == "bytes $start-${size - 1}/$size") {
                        "GitHub 资产分段与请求范围不匹配"
                    }
                    consume(response.requiredBody(), start)
                }
                else -> throw githubError(response)
            }
        }
    }

    fun requireAssetRange(id: Long) {
        execute(apiRequest(assetUrl(id), ASSET_ACCEPT)
            .header("Range", "bytes=0-0")
            .header("Accept-Encoding", "identity")
            .build()).use { response ->
            check(response.code == 206 && response.header("Content-Range")?.startsWith("bytes 0-0/") == true) {
                "GitHub 资产暂不支持分段播放，可存入本地私密空间后查看"
            }
        }
    }

    fun videoClient(asset: Boolean): OkHttpClient = client.newBuilder()
        .addInterceptor { chain ->
            val request = chain.request()
            require(isGitHubApi(request.url)) { "无效的 GitHub 视频地址" }
            followDownloads(request, chain::proceed).also { response ->
                if (asset && response.isSuccessful && response.code != 206) {
                    response.close()
                    throw IOException("GitHub 资产未返回视频分片")
                }
            }
        }
        .build()

    private fun contentsObject(path: String): JsonObject? =
        readCached(contentsUrl(path), OBJECT_ACCEPT)?.let(::parseObject)

    private fun findOrCreateRelease(): Long {
        val lookup = repoUrl("releases", "tags", releaseTag)
        fun find() = readCached(lookup, JSON_ACCEPT)?.let { releaseId(parseObject(it)) }
        find()?.let { return it }
        val body = buildJsonObject {
            put("tag_name", releaseTag)
            put("target_commitish", config.branch)
            put("name", "MyReader storage ($releaseTag)")
            put("prerelease", true)
            put("make_latest", "false")
        }
        val created = execute(apiRequest(repoUrl("releases"), JSON_ACCEPT).post(body.requestBody()).build())
            .use { response ->
                when {
                    response.isSuccessful -> releaseId(parseObject(response.requiredBody().boundedBytes()))
                    response.code == 422 || response.code == 409 -> null
                    else -> throw githubError(response)
                }
            }
        return created ?: find() ?: error("无法创建 GitHub 存储 Release，请确认分支存在且 Token 可写入仓库内容")
    }

    private fun releaseId(release: JsonObject): Long =
        release.requiredString("id").toLong().also { check(it > 0) }

    private fun readCached(url: HttpUrl, accept: String): ByteArray? {
        val key = CacheKey(url, accept)
        val cached = synchronized(cache) { cache[key] }
        val request = apiRequest(url, accept)
        cached?.let { request.header("If-None-Match", it.etag) }
        return execute(request.build()).use { response ->
            when (response.code) {
                304 -> cached?.bytes ?: error("GitHub 返回了无缓存的 304 响应")
                404 -> {
                    synchronized(cache) { cache.remove(key) }
                    null
                }
                200 -> response.requiredBody().boundedBytes().also { bytes ->
                    synchronized(cache) {
                        val etag = response.header("ETag")
                        if (etag != null && bytes.size <= CONTENTS_FILE_LIMIT) {
                            cache[key] = CachedResponse(etag, bytes)
                        } else {
                            cache.remove(key)
                        }
                    }
                }
                else -> throw githubError(response)
            }
        }
    }

    private fun repoUrl(vararg path: String): HttpUrl = repo.newBuilder().apply {
        path.forEach { addPathSegment(it) }
    }.build()

    private fun apiRequest(url: HttpUrl, accept: String): Request.Builder {
        check(isGitHubApi(url) || url.isOfficialHttps("uploads.github.com"))
        return Request.Builder().url(url).apply { authHeaders(accept).forEach { (key, value) -> header(key, value) } }
    }

    fun authHeaders(accept: String): Map<String, String> = mapOf(
        "Accept" to accept,
        "X-GitHub-Api-Version" to "2022-11-28",
        "Authorization" to "Bearer ${config.token}"
    )

    private fun execute(request: Request): Response =
        followDownloads(request) { client.newCall(it).execute() }

    private fun followDownloads(initial: Request, call: (Request) -> Response): Response {
        var request = initial
        repeat(5) {
            val response = call(request)
            if (request.method != "GET" || response.code !in REDIRECT_CODES) return response
            val destination = response.use { it.header("Location")?.let(request.url::resolve) }
                ?: throw IOException("GitHub 返回了无效的跳转地址")
            request = when {
                isGitHubApi(request.url) && isGitHubApi(destination) -> request.newBuilder().url(destination).build()
                CDN_HOSTS.any(destination::isOfficialHttps) -> Request.Builder().url(destination).apply {
                    initial.header("Range")?.let { header("Range", it) }
                    header("Accept-Encoding", "identity")
                }.build()
                else -> throw IOException("GitHub 下载跳转到了未授权的地址")
            }
        }
        throw IOException("GitHub 下载跳转次数过多")
    }

    private fun githubError(response: Response): IOException =
        IOException("GitHub 请求失败 (HTTP ${response.code})")

    private companion object {
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        val CDN_HOSTS = setOf(
            "release-assets.githubusercontent.com", "objects.githubusercontent.com",
            "github-releases.githubusercontent.com", "raw.githubusercontent.com", "media.githubusercontent.com"
        )

        fun isGitHubApi(url: HttpUrl) = url.isOfficialHttps("api.github.com")
    }
}

private fun HttpUrl.isOfficialHttps(expectedHost: String): Boolean =
    isHttps && host == expectedHost && port == 443 && username.isEmpty() && password.isEmpty()

private fun validSegment(value: String): String {
    require(value.isNotBlank() && value != "." && value != ".." &&
        '/' !in value && '\\' !in value) { "无效的 GitHub 仓库路径" }
    return value
}

internal fun parseObject(bytes: ByteArray) = Json.parseToJsonElement(bytes.decodeToString()).jsonObject

internal fun JsonObject.requiredString(key: String): String =
    getValue(key).jsonPrimitive.content

private fun JsonObject.requestBody() = toString().toRequestBody("application/json; charset=utf-8".toMediaType())

internal fun Response.requiredBody(): ResponseBody = body ?: error("GitHub 响应体为空")

internal fun ResponseBody.boundedBytes(maxSize: Long = METADATA_LIMIT): ByteArray {
    require(contentLength() <= maxSize) { "GitHub 响应超过大小限制" }
    val input = source()
    require(!input.request(maxSize + 1)) { "GitHub 响应超过大小限制" }
    return input.readByteArray()
}
