package com.myreader.core.external

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class ExternalCatalogClient {
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    suspend fun list(source: ExternalSource, location: String, password: String): ExternalPage {
        val request = Request.Builder().url(location)
        if (source.kind == ExternalSourceKind.WEBDAV) {
            request.header("Depth", "1").method("PROPFIND", propfindBody)
        } else {
            request.header("Accept", "application/opds+json, application/atom+xml, application/xml, text/xml")
        }
        return execute(source, password, request.build()).use { response ->
            val body = response.body ?: throw IOException("服务器返回空目录")
            val buffer = body.source()
            if (buffer.request(MAX_CATALOG_BYTES + 1)) throw IOException("目录过大")
            val bytes = buffer.readByteArray()
            bytes.inputStream().use {
                when (source.kind) {
                    ExternalSourceKind.WEBDAV -> parseWebDav(it, response.request.url)
                    ExternalSourceKind.OPDS -> {
                        val json = body.contentType()?.subtype?.endsWith("json") == true ||
                            bytes.firstOrNull { byte -> !byte.toInt().toChar().isWhitespace() } == '{'.code.toByte()
                        if (json) parseOpdsJson(bytes.toString(Charsets.UTF_8), response.request.url)
                        else parseOpds(it, response.request.url)
                    }
                    ExternalSourceKind.SAF -> error("授权文件夹不使用网络目录")
                }
            }
        }
    }

    suspend fun download(source: ExternalSource, entry: ExternalEntry, destination: File, password: String) {
        require(entry.size <= MAX_CACHE_BYTES) { "文件超过单文件缓存上限（1 GB）" }
        val context = currentCoroutineContext()
        val stage = File.createTempFile("download-", ".part", destination.parentFile)
        try {
            val request = Request.Builder().url(entry.location).build()
            execute(source, password, request).use { response ->
                if (response.code == 206) throw IOException("服务器仅返回了部分文件")
                val body = response.body ?: throw IOException("服务器返回空文件")
                val mime = body.contentType()
                if (mime?.type == "text" && mime.subtype == "html") throw IOException("服务器返回了网页，请确认下载链接和账号")
                val expected = body.contentLength()
                if (expected > MAX_CACHE_BYTES) throw IOException("文件超过单文件缓存上限（1 GB）")
                body.byteStream().use { input ->
                    stage.outputStream().buffered().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var written = 0L
                        while (true) {
                            context.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            written += count
                            if (written > MAX_CACHE_BYTES) throw IOException("文件超过单文件缓存上限（1 GB）")
                            output.write(buffer, 0, count)
                        }
                        if ((expected >= 0 && written != expected) || (expected < 0 && entry.size > 0 && written != entry.size)) {
                            throw IOException("下载不完整")
                        }
                    }
                }
            }
            context.ensureActive()
            check(stage.renameTo(destination)) { "无法保存下载缓存" }
        } finally {
            stage.delete()
        }
    }

    private suspend fun execute(source: ExternalSource, password: String, initial: Request): Response {
        val origin = source.location.toHttpUrl()
        var request = initial
        repeat(6) {
            currentCoroutineContext().ensureActive()
            if (source.kind == ExternalSourceKind.WEBDAV && !request.url.sameOrigin(origin)) {
                throw IOException("WebDAV 地址跳转到了其他服务器")
            }
            if (origin.isHttps && !request.url.isHttps) throw IOException("已拒绝降级到 HTTP 的链接")
            val builder = request.newBuilder().removeHeader("Authorization")
            if (request.url.sameOrigin(origin) && source.username.isNotEmpty()) {
                builder.header("Authorization", Credentials.basic(source.username, password, Charsets.UTF_8))
            }
            val response = client.newCall(builder.build()).execute()
            if (response.isSuccessful) return response
            response.use {
                if (it.code !in setOf(301, 302, 303, 307, 308)) {
                    throw IOException(if (it.code == 401 || it.code == 403) "访问被拒绝，请检查账号和权限" else "服务器返回 HTTP ${it.code}")
                }
                val target: HttpUrl = resolveCatalogLink(request.url, it.header("Location"))
                    ?: throw IOException("服务器返回了无效的跳转地址")
                if (request.url.isHttps && !target.isHttps) throw IOException("已拒绝降级到 HTTP 的链接")
                request = request.newBuilder().url(target).build()
            }
        }
        throw IOException("服务器跳转次数过多")
    }

    private companion object {
        const val MAX_CATALOG_BYTES = 8L * 1024L * 1024L
        val propfindBody = """
            <?xml version="1.0" encoding="UTF-8"?>
            <d:propfind xmlns:d="DAV:">
                <d:prop><d:displayname/><d:resourcetype/><d:getcontenttype/>
                <d:getcontentlength/><d:getetag/><d:getlastmodified/></d:prop>
            </d:propfind>
        """.trimIndent().toRequestBody("application/xml; charset=utf-8".toMediaType())
    }
}
