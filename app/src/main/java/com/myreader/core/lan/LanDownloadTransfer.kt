package com.myreader.core.lan

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Call
import okhttp3.Response
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** A coroutine cancellation must also wake a blocking connect/read on a stalled peer. */
internal suspend fun <T> Call.useTransfer(block: (Response) -> T): T = coroutineScope {
    val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { this@useTransfer.cancel() }
    }
    try { execute().use(block) } finally { watcher.cancel() }
}

internal class LanDownloadTransfer(
    private val client: OkHttpClient,
    private val fingerprints: LanFingerprints,
    private val authorize: (Request.Builder, String) -> Request.Builder
) {
    private val transferLocks = Array(32) { Mutex() }

    suspend fun download(
        url: String,
        destFile: File,
        expectedTotal: Long,
        onProgress: (Long, Long) -> Unit,
        expectedFingerprint: String = "",
        allowResume: Boolean = true
    ) {
        val transferContext = currentCoroutineContext()
        val destination = destFile.absoluteFile
        val lock = transferLocks[(destination.path.hashCode() and Int.MAX_VALUE) % transferLocks.size]
        lock.withLock {
            val stagingDir = File(destination.parentFile, ".transfers").apply { mkdirs() }
            val source = if (expectedFingerprint.isNotBlank()) url.substringAfterLast("/api/file/") else url
            val key = MessageDigest.getInstance("SHA-256")
                .digest("$source|${destination.name}|$expectedTotal|$expectedFingerprint".toByteArray())
                .joinToString("") { "%02x".format(it) }
            val resumable = allowResume && expectedFingerprint.isNotEmpty() && expectedTotal > 0
            val tempFile = if (resumable) File(stagingDir, "$key.part")
                else File.createTempFile("lan-", ".part", stagingDir)
            try {
                if (expectedTotal > 0 && tempFile.length() >= expectedTotal) tempFile.delete()
                val offset = tempFile.length()
                val request = authorize(
                    Request.Builder().url(url),
                    url.substringBeforeLast("/api/file/")
                ).header("Accept-Encoding", "identity")
                if (offset > 0) request.header("Range", "bytes=$offset-")
                val req = request.get().build()
                client.newCall(req).useTransfer { resp ->
                    if (resp.code == 404) error("对端文件已移动或不可用，请刷新目录")
                    if (resp.code == 401) error("配对已失效，请重新连接设备")
                    if (!resp.isSuccessful) error("下载失败 HTTP ${resp.code}")
                    val body = resp.body ?: error("空响应体")
                    val append = resp.code == 206 && offset > 0
                    val responseLength = body.contentLength()
                    val total = if (append) {
                        val range = parseDownloadRange(resp.header("Content-Range"), offset, expectedTotal)
                        if (range == null || responseLength >= 0 && responseLength != range - offset) {
                            tempFile.delete()
                            error("服务器返回的续传范围无效")
                        }
                        range
                    } else {
                        check(resp.code == 200) { "服务器未返回完整文件" }
                        if (expectedTotal > 0 && responseLength >= 0 && responseLength != expectedTotal) {
                            tempFile.delete()
                            error("对端文件大小已变化，请刷新目录")
                        }
                        if (expectedTotal > 0) expectedTotal else responseLength
                    }
                    var copied = if (append) offset else 0L
                    var lastReport = copied
                    if (copied > 0) onProgress(copied, total)
                    body.byteStream().use { input ->
                        FileOutputStream(tempFile, append).use { out ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                transferContext.ensureActive()
                                val size = input.read(buffer)
                                if (size == -1) break
                                check(total < 0 || copied + size <= total) { "下载超出预计文件大小" }
                                out.write(buffer, 0, size)
                                copied += size
                                if (copied - lastReport >= 1024 * 1024 || copied == total) {
                                    onProgress(copied, total)
                                    lastReport = copied
                                }
                            }
                        }
                    }
                    check(total < 0L || copied == total) { "下载文件大小不完整" }
                    if (copied != lastReport) onProgress(copied, total)
                }
                transferContext.ensureActive()
                if (expectedFingerprint.isNotEmpty() && fingerprints.of(tempFile) != expectedFingerprint) {
                    tempFile.delete()
                    error("文件内容指纹校验失败，请刷新目录后重试")
                }
                Files.move(
                    tempFile.toPath(), destination.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                )
            } finally {
                if (!resumable) tempFile.delete()
            }
        }
    }
}
