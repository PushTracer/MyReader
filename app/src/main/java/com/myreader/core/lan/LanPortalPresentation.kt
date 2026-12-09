package com.myreader.core.lan

import android.os.Build
import android.content.Context
import com.myreader.core.privacy.ChunkedAesCrypto
import com.myreader.core.privacy.PrivacyVaultManager
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.RandomAccessFile
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.abs

internal fun htmlEscape(value: String): String = buildString(value.length) {
    for (ch in value) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(ch)
        }
    }
}

internal fun buildWebPortalLoginHtml(deviceName: String, errorMsg: String? = null): String {
    val safeName = htmlEscape(deviceName)
    return buildString {
        append("<!doctype html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>")
        append("<title>MyReader 局域网共享 · $safeName</title>")
        append("<style>body{font-family:system-ui,sans-serif;max-width:460px;margin:64px auto;padding:0 16px;background:#f6f1e7;color:#231f1b}")
        append(".card{background:#fcf9f2;border:1px solid #e2d9c8;border-radius:16px;padding:24px}")
        append("input{width:100%;box-sizing:border-box;padding:12px;border-radius:10px;border:1px solid #d2c7b4;font-size:18px;letter-spacing:4px;text-align:center;margin:12px 0}")
        append("button{width:100%;background:#b83b2a;color:#fff;border:none;padding:12px;border-radius:10px;font-size:15px;cursor:pointer}")
        append(".err{color:#b83b2a;font-size:13px;margin-top:8px}</style></head><body><div class='card'>")
        append("<h2>MyReader 局域网共享</h2><p>主机：<strong>$safeName</strong></p>")
        append("<p>请输入手机端「局域网共享」页面显示的 6 位配对码访问书库：</p>")
        append("<form method='post' action='/api/portal/auth'><input name='code' maxlength='6' inputmode='numeric' placeholder='6 位配对码' required autofocus />")
        append("<button type='submit'>解锁访问</button></form>")
        if (!errorMsg.isNullOrBlank()) {
            append("<p class='err'>${htmlEscape(errorMsg)}</p>")
        }
        append("</div></body></html>")
    }
}

internal fun buildWebPortalHtml(deviceName: String, items: List<LibraryItemEntity>): String = buildString {
    val safeName = htmlEscape(deviceName)
    append("<!doctype html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>")
    append("<title>MyReader 局域网共享 · $safeName</title>")
    append("<style>body{font-family:system-ui,sans-serif;max-width:860px;margin:24px auto;padding:0 16px;background:#f6f1e7;color:#231f1b}")
    append(".card{background:#fcf9f2;border:1px solid #e2d9c8;border-radius:14px;padding:14px 16px;margin:10px 0;display:flex;justify-content:space-between;align-items:center;gap:12px}")
    append("a.btn{background:#b83b2a;color:#fff;text-decoration:none;padding:8px 14px;border-radius:10px;font-size:13px;white-space:nowrap}</style></head><body>")
    append("<h2>MyReader 局域网实时共享</h2><p>主机：$safeName · 共 ${items.size} 项公开书库内容（隐私空间不共享）</p>")
    for (item in items) {
        val safeTitle = htmlEscape(item.title)
        val safeBadge = htmlEscape(item.resolvedType().badge)
        val safeFolder = htmlEscape(item.folderTag)
        val encodedId = URLEncoder.encode(item.id, "UTF-8").replace("+", "%20")
        append("<div class='card'><div><strong>$safeTitle</strong><br><small>$safeBadge · $safeFolder · ${LocalLibraryManager.formatBytes(item.fileSizeBytes)} · ${(item.progress * 100).toInt()}%</small></div>")
        append("<a class='btn' href='/api/file/$encodedId' target='_blank'>在线预览 / 下载</a></div>")
    }
    append("</body></html>")
}
