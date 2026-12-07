package com.myreader.core.lan

import android.os.Build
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
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKey

/**
 * Pure-Kotlin high-performance embedded HTTP/1.1 LAN Sync & Live Streaming Server.
 *
 * Features:
 * - RFC 7233 `Range: bytes=start-end` (`206 Partial Content`) for zero-storage ExoPlayer video streaming & seeking.
 * - Full catalog, cover thumbnails, bookmarks, and bidirectional progress sync endpoints.
 * - UDP LAN auto-discovery broadcaster so peer phones/tablets discover this device automatically.
 * - Built-in minimalist HTML5 web portal at `http://<ip>:<port>/` for PC/tablet browsers.
 */
class LanSyncServer(
    private val catalogProvider: suspend () -> List<LibraryItemEntity>,
    private val itemByIdProvider: suspend (String) -> LibraryItemEntity?,
    private val bookmarksProvider: suspend (String) -> List<LanBookmarkDto>,
    private val progressUpdater: suspend (LanProgressUpdate) -> Boolean,
    private val deviceNameProvider: () -> String = { "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "MyReader 设备" } },
    private val privateCatalogProvider: suspend () -> List<LibraryItemEntity> = { emptyList() },
    private val privateItemByIdProvider: suspend (String) -> LibraryItemEntity? = { null },
    private val vaultMasterKeyProvider: () -> SecretKey? = { null },
    private val bookmarkCountsProvider: (suspend () -> Map<String, Int>)? = null
) {
    constructor(database: MyReaderDatabase, vaultManager: PrivacyVaultManager? = null) : this(
        catalogProvider = { database.libraryDao().getAllPublicSnapshot() },
        itemByIdProvider = { id -> database.libraryDao().getById(id)?.takeIf { !it.isPrivate } },
        bookmarksProvider = { id ->
            database.bookmarkDao().getAllSnapshot()
                .filter { it.itemId == id }
                .map { LanBookmarkDto(it.label, it.position, it.excerpt, it.note, it.createdAt) }
        },
        progressUpdater = { update ->
            val dao = database.libraryDao()
            val target = dao.getById(update.itemId)
                ?: dao.getAllPublicSnapshot().firstOrNull {
                    it.title == update.title && it.mediaType == update.mediaType && it.fileSizeBytes == update.fileSizeBytes
                }
            if (target != null && !target.isPrivate && update.lastOpenedAt >= target.lastOpenedAt) {
                dao.updateProgress(
                    id = target.id,
                    position = update.lastPosition,
                    total = update.totalUnits,
                    progress = update.progress,
                    openedAt = update.lastOpenedAt
                )
                true
            } else false
        },
        privateCatalogProvider = {
            database.libraryDao().getAllPrivateSnapshot()
        },
        privateItemByIdProvider = { id -> database.libraryDao().getById(id)?.takeIf { it.isPrivate } },
        vaultMasterKeyProvider = { vaultManager?.getOrCreateMasterKey() },
        bookmarkCountsProvider = {
            database.bookmarkDao().getBookmarkCountsByItem().associate { it.itemId to it.count }
        }
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val exceptionHandler = CoroutineExceptionHandler { _, _ ->
        // Isolate transient client socket errors (e.g. HTML5 <video> Range aborts) so server & app never crash
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var beaconJob: Job? = null

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _listeningPort = MutableStateFlow(DEFAULT_HTTP_PORT)
    val listeningPort: StateFlow<Int> = _listeningPort.asStateFlow()

    private val _localAddresses = MutableStateFlow<List<String>>(emptyList())
    val localAddresses: StateFlow<List<String>> = _localAddresses.asStateFlow()

    // Opt-in LAN Vault Sharing (strictly OFF by default!)
    private val _vaultSharingEnabled = MutableStateFlow(false)
    val vaultSharingEnabled: StateFlow<Boolean> = _vaultSharingEnabled.asStateFlow()
    @Volatile
    private var vaultSharePassphrase: String = ""

    @Volatile
    private var localDeviceId: String = "android_${UUID.randomUUID().toString().take(8)}"

    @Volatile
    private var interconnectListener: ((baseUrl: String, info: LanDeviceInfo, connectionMode: String) -> Unit)? = null

    @Volatile
    private var incomingPushListener: ((sourceBaseUrl: String, request: LanPullFromPcRequest) -> Unit)? = null

    private class BridgeChannel(
        val queue: LinkedBlockingQueue<BridgeDispatchRequest> = LinkedBlockingQueue(64),
        @Volatile var lastSeenAt: Long = System.currentTimeMillis()
    )

    private class PendingBridgeCall {
        val headersReady = CountDownLatch(1)
        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut, 128 * 1024)
        @Volatile var status: Int = 502
        @Volatile var contentType: String = "application/octet-stream"
        @Volatile var contentRange: String? = null
        @Volatile var acceptRanges: String? = null
        @Volatile var contentLength: Long = -1L
        @Volatile var hasBody: Boolean = true
    }

    private val bridgeChannels = ConcurrentHashMap<String, BridgeChannel>()
    private val pendingBridgeCalls = ConcurrentHashMap<String, PendingBridgeCall>()

    fun setDeviceId(id: String) {
        if (id.isNotBlank()) localDeviceId = id.trim()
    }

    fun setInterconnectListener(listener: (baseUrl: String, info: LanDeviceInfo, connectionMode: String) -> Unit) {
        interconnectListener = listener
    }

    fun setIncomingPushListener(listener: (sourceBaseUrl: String, request: LanPullFromPcRequest) -> Unit) {
        incomingPushListener = listener
    }

    fun isBridgeActive(deviceId: String): Boolean {
        val ch = bridgeChannels[deviceId] ?: return false
        return System.currentTimeMillis() - ch.lastSeenAt < 45_000L
    }

    fun configureVaultSharing(enabled: Boolean, passphrase: String) {
        if (enabled && passphrase.trim().length >= 4) {
            vaultSharePassphrase = passphrase.trim()
            _vaultSharingEnabled.value = true
        } else {
            vaultSharePassphrase = ""
            _vaultSharingEnabled.value = false
        }
    }

    private fun isVaultRequestAuthorized(headers: Map<String, String>): Boolean {
        if (!_vaultSharingEnabled.value || vaultSharePassphrase.length < 4) return false
        val provided = headers["x-vault-passphrase"]?.trim().orEmpty()
        return provided.isNotEmpty() && provided == vaultSharePassphrase
    }

    fun start(port: Int = DEFAULT_HTTP_PORT, enableUdpBeacon: Boolean = true): Result<Int> = runCatching {
        if (_isRunning.value && serverSocket != null) return@runCatching _listeningPort.value

        val socket = runCatching { ServerSocket(port) }.getOrElse { ServerSocket(0) }
        socket.reuseAddress = true
        serverSocket = socket
        val boundPort = socket.localPort
        _listeningPort.value = boundPort
        _localAddresses.value = detectLocalIpv4Addresses()
        _isRunning.value = true

        acceptJob = scope.launch {
            while (isActive && !socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: Throwable) {
                    if (socket.isClosed || !_isRunning.value) break
                    continue
                }
                // Launch under SupervisorJob `scope` (NOT child of acceptJob) with full exception isolation
                scope.launch {
                    try {
                        handleClient(client)
                    } catch (_: Throwable) {
                        // Expected on abrupt client disconnects (e.g., browser <video> Range seek cancelling prior stream)
                    } finally {
                        runCatching { client.close() }
                    }
                }
            }
        }

        if (enableUdpBeacon) {
            beaconJob = scope.launch {
                runUdpBeaconLoop(boundPort)
            }
        }
        boundPort
    }

    fun stop() {
        _isRunning.value = false
        beaconJob?.cancel()
        beaconJob = null
        acceptJob?.cancel()
        acceptJob = null
        pendingBridgeCalls.values.forEach {
            runCatching { it.pipeOut.close() }
            it.headersReady.countDown()
        }
        pendingBridgeCalls.clear()
        bridgeChannels.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private suspend fun runUdpBeaconLoop(httpPort: Int) {
        var udp: DatagramSocket? = null
        try {
            udp = DatagramSocket().apply { broadcast = true }
            while (scope.isActive && _isRunning.value) {
                val count = runCatching { catalogProvider().size }.getOrDefault(0)
                val packetJson = json.encodeToString(
                    LanBeaconPacket(
                        deviceName = deviceNameProvider(),
                        port = httpPort,
                        itemCount = count,
                        deviceId = localDeviceId
                    )
                ).toByteArray(Charsets.UTF_8)

                val targets = mutableSetOf(InetAddress.getByName("255.255.255.255"))
                detectBroadcastAddresses().forEach { targets.add(it) }

                for (addr in targets) {
                    runCatching {
                        udp.send(DatagramPacket(packetJson, packetJson.size, addr, DISCOVERY_UDP_PORT))
                    }
                }
                delay(2200L)
            }
        } catch (_: Throwable) {
            // Best-effort beacon; manual IP connection remains available
        } finally {
            runCatching { udp?.close() }
        }
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 30_000
            runCatching { sock.tcpNoDelay = true }
            val input = BufferedInputStream(sock.getInputStream(), 16 * 1024)
            val output = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val fullTarget = parts[1]
            val rawPath = fullTarget.substringBefore('?')
            val rawQuery = fullTarget.substringAfter('?', "")
            val path = runCatching { URLDecoder.decode(rawPath, "UTF-8") }.getOrDefault(rawPath)
            val remoteIp = sock.inetAddress?.hostAddress.orEmpty()

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }

            when {
                method == "GET" && path == "/api/info" -> {
                    val items = catalogProvider()
                    val payload = json.encodeToString(
                        LanDeviceInfo(
                            deviceName = deviceNameProvider(),
                            port = _listeningPort.value,
                            itemCount = items.size,
                            deviceId = localDeviceId
                        )
                    )
                    writeJsonResponse(output, 200, "OK", payload)
                }

                method == "POST" && path == "/api/handshake" -> {
                    handleIncomingHandshake(input, output, headers, remoteIp)
                }

                method == "POST" && path == "/api/bridge/poll" -> {
                    handleBridgePoll(sock, input, output, headers)
                }

                method == "POST" && path.startsWith("/api/bridge/respond/") -> {
                    val reqId = path.removePrefix("/api/bridge/respond/")
                    handleBridgeRespond(reqId, input, output, headers)
                }

                path.startsWith("/api/bridge/proxy/") -> {
                    handleBridgeLocalProxy(sock, method, path, rawQuery, input, output, headers)
                }

                method == "GET" && path == "/api/catalog" -> {
                    val items = catalogProvider()
                    val bmCounts = bookmarkCountsProvider?.let { runCatching { it() }.getOrNull() }
                    val dtos = items.map { item ->
                        val bmCount = if (bmCounts != null) {
                            bmCounts[item.id] ?: 0
                        } else {
                            runCatching { bookmarksProvider(item.id).size }.getOrDefault(0)
                        }
                        LanCatalogItem(
                            id = item.id,
                            title = item.title,
                            mediaType = item.mediaType,
                            fileSizeBytes = item.fileSizeBytes,
                            hasCover = !item.coverPath.isNullOrBlank() && File(item.coverPath).exists(),
                            lastPosition = item.lastPosition,
                            totalUnits = item.totalUnits,
                            progress = item.progress,
                            folderTag = item.folderTag,
                            createdAt = item.createdAt,
                            lastOpenedAt = item.lastOpenedAt,
                            bookmarkCount = bmCount
                        )
                    }
                    writeJsonResponse(output, 200, "OK", json.encodeToString(dtos))
                }

                method == "GET" && path == "/api/handoff/latest" -> {
                    val latest = catalogProvider()
                        .filter { !it.isPrivate }
                        .maxByOrNull { it.lastOpenedAt }
                    val handoffItem = latest?.let { item ->
                        LanHandoffItem(
                            itemId = item.id,
                            title = item.title,
                            mediaType = item.mediaType,
                            fileSizeBytes = item.fileSizeBytes,
                            lastPosition = item.lastPosition,
                            totalUnits = item.totalUnits,
                            progress = item.progress,
                            lastOpenedAt = item.lastOpenedAt,
                            folderTag = item.folderTag,
                            deviceId = localDeviceId,
                            deviceName = deviceNameProvider()
                        )
                    }
                    writeJsonResponse(output, 200, "OK", json.encodeToString(LanHandoffResponse(item = handoffItem)))
                }

                method == "POST" && path == "/api/lan/pull-from-pc" -> {
                    val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 2 * 1024 * 1024) ?: 0
                    val bodyBytes = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(bodyBytes, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    val reqObj = runCatching {
                        json.decodeFromString<LanPullFromPcRequest>(String(bodyBytes, 0, read, Charsets.UTF_8))
                    }.getOrNull()
                    if (reqObj == null || reqObj.item.id.isBlank()) {
                        writeJsonResponse(output, 400, "Bad Request", """{"ok":false,"error":"invalid_payload"}""")
                    } else {
                        val listener = incomingPushListener
                        val bridgeUrl = if (reqObj.pcDeviceId.isNotBlank() && isBridgeActive(reqObj.pcDeviceId)) {
                            "http://127.0.0.1:${_listeningPort.value}/api/bridge/proxy/${reqObj.pcDeviceId}"
                        } else null
                        val directCandidate = reqObj.pcBaseUrl.trim().trimEnd('/').takeIf {
                            it.startsWith("http://", true) || it.startsWith("https://", true)
                        }
                        val sourceBaseUrl = when {
                            directCandidate != null && probeRemoteInfo(directCandidate, timeoutMs = 1500) != null -> directCandidate
                            bridgeUrl != null -> bridgeUrl
                            directCandidate != null -> directCandidate
                            remoteIp.isNotBlank() -> "http://$remoteIp:8765"
                            else -> ""
                        }
                        if (listener == null || sourceBaseUrl.isBlank()) {
                            writeJsonResponse(output, 503, "Service Unavailable", """{"ok":false,"error":"no_pull_route"}""")
                        } else {
                            listener(sourceBaseUrl, reqObj)
                            writeJsonResponse(output, 200, "OK", """{"ok":true,"queued":true}""")
                        }
                    }
                }

                method == "GET" && path.startsWith("/api/bookmarks/") -> {
                    val id = path.removePrefix("/api/bookmarks/")
                    val list = bookmarksProvider(id)
                    writeJsonResponse(output, 200, "OK", json.encodeToString(list))
                }

                method == "GET" && path.startsWith("/api/cover/") -> {
                    val id = path.removePrefix("/api/cover/")
                    val item = itemByIdProvider(id)
                    val coverFile = item?.coverPath?.let { File(it) }
                    if (coverFile == null || !coverFile.exists()) {
                        writeSimpleResponse(output, 404, "Not Found", "text/plain", "No cover")
                    } else {
                        serveFileWithRange(output, coverFile, "image/jpeg", headers["range"], headOnly = false)
                    }
                }

                (method == "GET" || method == "HEAD") && path.startsWith("/api/file/") -> {
                    val id = path.removePrefix("/api/file/")
                    val item = itemByIdProvider(id)
                    val file = item?.let { File(it.filePath) }
                    if (item == null || file == null || !file.exists()) {
                        writeSimpleResponse(output, 404, "Not Found", "text/plain", "File not found")
                    } else {
                        val mime = guessMimeType(item.resolvedType(), file.name)
                        serveFileWithRange(output, file, mime, headers["range"], headOnly = method == "HEAD")
                    }
                }

                method == "POST" && path == "/api/progress" -> {
                    val contentLen = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 256 * 1024) ?: 0
                    val bodyBytes = ByteArray(contentLen)
                    var offset = 0
                    while (offset < contentLen) {
                        val r = input.read(bodyBytes, offset, contentLen - offset)
                        if (r <= 0) break
                        offset += r
                    }
                    val ok = runCatching {
                        val update = json.decodeFromString<LanProgressUpdate>(String(bodyBytes, 0, offset, Charsets.UTF_8))
                        progressUpdater(update)
                    }.getOrDefault(false)
                    writeJsonResponse(output, 200, "OK", """{"updated":$ok}""")
                }

                method == "GET" && path == "/api/vault/catalog" -> {
                    if (!isVaultRequestAuthorized(headers)) {
                        writeSimpleResponse(output, 403, "Forbidden", "text/plain", "Vault sharing disabled or invalid passphrase")
                    } else {
                        val items = privateCatalogProvider()
                        val dtos = items.map { item ->
                            LanCatalogItem(
                                id = item.id,
                                title = item.title,
                                mediaType = item.mediaType,
                                fileSizeBytes = item.fileSizeBytes,
                                hasCover = !item.coverPath.isNullOrBlank() && File(item.coverPath).exists(),
                                lastPosition = item.lastPosition,
                                totalUnits = item.totalUnits,
                                progress = item.progress,
                                folderTag = item.folderTag,
                                createdAt = item.createdAt,
                                lastOpenedAt = item.lastOpenedAt
                            )
                        }
                        writeJsonResponse(output, 200, "OK", json.encodeToString(dtos))
                    }
                }

                (method == "GET" || method == "HEAD") && path.startsWith("/api/vault/file/") -> {
                    val masterKey = vaultMasterKeyProvider()
                    if (!isVaultRequestAuthorized(headers) || masterKey == null) {
                        writeSimpleResponse(output, 403, "Forbidden", "text/plain", "Unauthorized")
                    } else {
                        val id = path.removePrefix("/api/vault/file/")
                        val item = privateItemByIdProvider(id)
                        val encFile = item?.let { File(it.filePath) }
                        if (item == null || encFile == null || !encFile.exists()) {
                            writeSimpleResponse(output, 404, "Not Found", "text/plain", "Not Found")
                        } else {
                            // Stream chunked AES-256-GCM encrypted file decrypted on-the-fly with HTTP 206 Range support!
                            val mime = guessMimeType(item.resolvedType(), item.title)
                            serveEncryptedFileWithRange(output, encFile, masterKey, mime, headers["range"], method == "HEAD")
                        }
                    }
                }

                method == "GET" && path.startsWith("/api/vault/thumb/") -> {
                    val masterKey = vaultMasterKeyProvider()
                    if (!isVaultRequestAuthorized(headers) || masterKey == null) {
                        writeSimpleResponse(output, 403, "Forbidden", "text/plain", "Unauthorized")
                    } else {
                        val id = path.removePrefix("/api/vault/thumb/")
                        val item = privateItemByIdProvider(id)
                        val thumbFile = item?.coverPath?.let { File(it) }
                        if (thumbFile == null || !thumbFile.exists()) {
                            writeSimpleResponse(output, 404, "Not Found", "text/plain", "No thumb")
                        } else {
                            val baos = ByteArrayOutputStream()
                            ChunkedAesCrypto.decryptFileToStream(thumbFile, baos, masterKey)
                            val jpeg = baos.toByteArray()
                            val hdr = "HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpeg.size}\r\nConnection: close\r\n\r\n"
                            output.write(hdr.toByteArray(Charsets.US_ASCII))
                            output.write(jpeg)
                        }
                    }
                }

                method == "GET" && (path == "/" || path == "/index.html") -> {
                    val items = catalogProvider()
                    val html = buildWebPortalHtml(deviceNameProvider(), items)
                    writeSimpleResponse(output, 200, "OK", "text/html; charset=utf-8", html)
                }

                else -> writeSimpleResponse(output, 404, "Not Found", "text/plain", "Not Found")
            }
            runCatching { output.flush() }
        }
    }

    private fun serveFileWithRange(
        output: BufferedOutputStream,
        file: File,
        mimeType: String,
        rangeHeader: String?,
        headOnly: Boolean
    ) {
        val totalLen = file.length()
        var start = 0L
        var end = (totalLen - 1L).coerceAtLeast(0L)
        var isPartial = false

        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val startStr = spec.substring(0, dash).trim()
                val endStr = spec.substring(dash + 1).trim()
                if (startStr.isEmpty() && endStr.isNotEmpty()) {
                    val suffix = endStr.toLongOrNull() ?: 0L
                    start = (totalLen - suffix).coerceAtLeast(0L)
                    end = (totalLen - 1L).coerceAtLeast(0L)
                    isPartial = true
                } else {
                    start = startStr.toLongOrNull()?.coerceIn(0L, totalLen) ?: 0L
                    end = endStr.toLongOrNull()?.coerceIn(start, (totalLen - 1L).coerceAtLeast(0L))
                        ?: (totalLen - 1L).coerceAtLeast(0L)
                    isPartial = true
                }
            }
        }

        if (totalLen > 0L && start >= totalLen) {
            val resp = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$totalLen\r\nConnection: close\r\n\r\n"
            output.write(resp.toByteArray(Charsets.US_ASCII))
            return
        }

        val contentLen = if (totalLen == 0L) 0L else (end - start + 1L)
        val header = buildString {
            if (isPartial) {
                append("HTTP/1.1 206 Partial Content\r\n")
                append("Content-Range: bytes $start-$end/$totalLen\r\n")
            } else {
                append("HTTP/1.1 200 OK\r\n")
            }
            append("Content-Type: $mimeType\r\n")
            append("Content-Length: $contentLen\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Expose-Headers: Content-Range, Content-Length, Accept-Ranges\r\n")
            append("Connection: close\r\n\r\n")
        }
        try {
            output.write(header.toByteArray(Charsets.US_ASCII))
            output.flush()
            if (headOnly || contentLen <= 0L) return

            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(64 * 1024)
                var remaining = contentLen
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = raf.read(buf, 0, toRead)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    remaining -= n
                }
                output.flush()
            }
        } catch (_: IOException) {
            // Client aborted range stream (normal during HTML5 <video> probing & scrubbing)
        }
    }

    /**
     * Streams a local AES-256-GCM `.mrv` file with O(1) Range seeking directly over LAN (zero plaintext temp files).
     */
    private fun serveEncryptedFileWithRange(
        output: BufferedOutputStream,
        encryptedFile: File,
        masterKey: SecretKey,
        mimeType: String,
        rangeHeader: String?,
        headOnly: Boolean
    ) {
        ChunkedAesCrypto.RandomAccessDecryptor(encryptedFile, masterKey).use { dec ->
            val totalLen = dec.plaintextLength
            var start = 0L
            var end = (totalLen - 1L).coerceAtLeast(0L)
            var isPartial = false

            if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
                val spec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
                val dash = spec.indexOf('-')
                if (dash >= 0) {
                    val startStr = spec.substring(0, dash).trim()
                    val endStr = spec.substring(dash + 1).trim()
                    start = startStr.toLongOrNull()?.coerceIn(0L, totalLen) ?: 0L
                    end = endStr.toLongOrNull()?.coerceIn(start, (totalLen - 1L).coerceAtLeast(0L))
                        ?: (totalLen - 1L).coerceAtLeast(0L)
                    isPartial = true
                }
            }

            val contentLen = if (totalLen == 0L) 0L else (end - start + 1L)
            val header = buildString {
                if (isPartial) {
                    append("HTTP/1.1 206 Partial Content\r\n")
                    append("Content-Range: bytes $start-$end/$totalLen\r\n")
                } else {
                    append("HTTP/1.1 200 OK\r\n")
                }
                append("Content-Type: $mimeType\r\n")
                append("Content-Length: $contentLen\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Connection: close\r\n\r\n")
            }
            try {
                output.write(header.toByteArray(Charsets.US_ASCII))
                output.flush()
                if (headOnly || contentLen <= 0L) return

                val buf = ByteArray(64 * 1024)
                var pos = start
                var remaining = contentLen
                while (remaining > 0L) {
                    val step = minOf(buf.size.toLong(), remaining).toInt()
                    val n = dec.readAt(pos, buf, 0, step)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    pos += n
                    remaining -= n
                }
                output.flush()
            } catch (_: IOException) {
                // Client aborted encrypted range stream during video seek
            }
        }
    }

    private fun writeJsonResponse(output: BufferedOutputStream, code: Int, reason: String, body: String) {
        writeSimpleResponse(output, code, reason, "application/json; charset=utf-8", body)
    }

    private fun writeSimpleResponse(output: BufferedOutputStream, code: Int, reason: String, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
    }

    private fun readBodyBytes(input: BufferedInputStream, headers: Map<String, String>, maxBytes: Int): ByteArray {
        val contentLen = headers["content-length"]?.toIntOrNull()?.coerceIn(0, maxBytes) ?: 0
        if (contentLen == 0) return ByteArray(0)
        val buf = ByteArray(contentLen)
        var offset = 0
        while (offset < contentLen) {
            val r = input.read(buf, offset, contentLen - offset)
            if (r <= 0) break
            offset += r
        }
        return if (offset == contentLen) buf else buf.copyOf(offset)
    }

    private fun handleIncomingHandshake(
        input: BufferedInputStream,
        output: BufferedOutputStream,
        headers: Map<String, String>,
        remoteIp: String
    ) {
        val raw = readBodyBytes(input, headers, 128 * 1024).toString(Charsets.UTF_8)
        val req = runCatching { json.decodeFromString<LanHandshakeRequest>(raw) }.getOrNull()
        if (req == null || req.port !in 1..65535) {
            writeSimpleResponse(output, 400, "Bad Request", "application/json", """{"ok":false}""")
            return
        }
        if (req.deviceId.isNotBlank() && req.deviceId == localDeviceId) {
            writeJsonResponse(output, 200, "OK", json.encodeToString(LanHandshakeResponse(ok = false, directReachable = false, bridgeSupported = false)))
            return
        }

        val candidates = linkedSetOf<String>()
        if (remoteIp.isNotBlank() && isPrivateLanIp(remoteIp)) {
            candidates.add("http://$remoteIp:${req.port}")
        }
        req.candidateUrls.forEach { url ->
            val trimmed = url.trim().trimEnd('/')
            val host = runCatching { URL(trimmed).host }.getOrDefault("")
            if (host.isNotBlank() && isPrivateLanIp(host)) {
                candidates.add(trimmed)
            }
        }

        var reachableUrl: String? = null
        var verifiedInfo: LanDeviceInfo? = null
        for (url in candidates) {
            val probed = probeRemoteInfo(url, timeoutMs = 1500)
            if (probed != null && (probed.deviceId.isBlank() || probed.deviceId != localDeviceId)) {
                reachableUrl = url
                verifiedInfo = probed
                break
            }
        }

        if (reachableUrl != null && verifiedInfo != null) {
            interconnectListener?.invoke(reachableUrl, verifiedInfo, "DIRECT")
            writeJsonResponse(
                output,
                200,
                "OK",
                json.encodeToString(
                    LanHandshakeResponse(
                        ok = true,
                        directReachable = true,
                        reachableUrl = reachableUrl,
                        bridgeSupported = true
                    )
                )
            )
        } else {
            writeJsonResponse(
                output,
                200,
                "OK",
                json.encodeToString(
                    LanHandshakeResponse(
                        ok = true,
                        directReachable = false,
                        reachableUrl = null,
                        bridgeSupported = true
                    )
                )
            )
        }
    }

    private fun probeRemoteInfo(baseUrl: String, timeoutMs: Int): LanDeviceInfo? {
        return runCatching {
            val conn = (URL("${baseUrl.trimEnd('/')}/api/info").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
            }
            try {
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                    json.decodeFromString<LanDeviceInfo>(body)
                } else null
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun handleBridgePoll(
        sock: Socket,
        input: BufferedInputStream,
        output: BufferedOutputStream,
        headers: Map<String, String>
    ) {
        val raw = readBodyBytes(input, headers, 64 * 1024).toString(Charsets.UTF_8)
        val poll = runCatching { json.decodeFromString<BridgePollPayload>(raw) }.getOrNull()
        if (poll == null || poll.deviceId.isBlank() || poll.deviceId == localDeviceId) {
            writeSimpleResponse(output, 400, "Bad Request", "application/json", """{"error":"invalid deviceId"}""")
            return
        }
        sock.soTimeout = 30_000
        val safeId = poll.deviceId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
        val channel = bridgeChannels.computeIfAbsent(safeId) { BridgeChannel() }
        channel.lastSeenAt = System.currentTimeMillis()

        val bridgeBaseUrl = "http://127.0.0.1:${_listeningPort.value}/api/bridge/proxy/$safeId"
        val info = LanDeviceInfo(
            deviceName = poll.deviceName,
            port = _listeningPort.value,
            itemCount = poll.itemCount,
            deviceId = safeId,
            isPcHost = poll.isPcHost,
            freeSpaceBytes = poll.freeSpaceBytes,
            totalSpaceBytes = poll.totalSpaceBytes
        )
        interconnectListener?.invoke(bridgeBaseUrl, info, "BRIDGE")

        val nextReq = channel.queue.poll(20, TimeUnit.SECONDS)
        channel.lastSeenAt = System.currentTimeMillis()
        if (nextReq == null) {
            output.write("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        } else {
            writeJsonResponse(output, 200, "OK", json.encodeToString(nextReq))
        }
    }

    private fun handleBridgeRespond(
        reqId: String,
        input: BufferedInputStream,
        output: BufferedOutputStream,
        headers: Map<String, String>
    ) {
        val pending = pendingBridgeCalls.remove(reqId)
        if (pending == null) {
            writeSimpleResponse(output, 404, "Not Found", "application/json", """{"ok":false}""")
            return
        }
        val status = headers["x-bridge-status"]?.toIntOrNull() ?: 200
        val contentType = headers["x-bridge-content-type"] ?: "application/octet-stream"
        val contentRange = headers["x-bridge-content-range"]?.takeIf { it.isNotBlank() }
        val acceptRanges = headers["x-bridge-accept-ranges"]?.takeIf { it.isNotBlank() }
        val bodyLen = headers["content-length"]?.toLongOrNull() ?: 0L
        val advertisedLen = headers["x-bridge-content-length"]?.toLongOrNull() ?: bodyLen

        pending.status = status
        pending.contentType = contentType
        pending.contentRange = contentRange
        pending.acceptRanges = acceptRanges
        pending.contentLength = advertisedLen
        pending.hasBody = bodyLen > 0L
        pending.headersReady.countDown()

        try {
            if (bodyLen > 0L) {
                val buf = ByteArray(64 * 1024)
                var remaining = bodyLen
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val read = input.read(buf, 0, toRead)
                    if (read <= 0) break
                    pending.pipeOut.write(buf, 0, read)
                    remaining -= read
                }
                pending.pipeOut.flush()
            }
        } catch (_: Throwable) {
            // Local reader closed early (e.g., ExoPlayer seek cancelled old range)
        } finally {
            runCatching { pending.pipeOut.close() }
        }
        writeJsonResponse(output, 200, "OK", """{"ok":true}""")
    }

    private fun handleBridgeLocalProxy(
        sock: Socket,
        method: String,
        path: String,
        rawQuery: String,
        input: BufferedInputStream,
        output: BufferedOutputStream,
        headers: Map<String, String>
    ) {
        val remoteAddr = sock.inetAddress
        if (remoteAddr == null || !remoteAddr.isLoopbackAddress) {
            writeSimpleResponse(output, 403, "Forbidden", "text/plain", "Loopback only")
            return
        }
        val remainder = path.removePrefix("/api/bridge/proxy/")
        val slash = remainder.indexOf('/')
        if (slash <= 0) {
            writeSimpleResponse(output, 400, "Bad Request", "text/plain", "Invalid bridge target")
            return
        }
        val deviceId = remainder.substring(0, slash)
        val targetPath = remainder.substring(slash) + if (rawQuery.isNotBlank()) "?$rawQuery" else ""
        val channel = bridgeChannels[deviceId]
        if (channel == null || System.currentTimeMillis() - channel.lastSeenAt > 45_000L) {
            writeSimpleResponse(output, 503, "Service Unavailable", "text/plain", "PC 反向桥接未在线")
            return
        }

        val forwardHeaders = mutableMapOf<String, String>()
        listOf(
            "range", "content-type", "x-file-name", "x-title", "x-folder-tag",
            "x-progress", "x-last-position", "x-total-units", "x-last-opened-at", "x-bookmarks-json"
        ).forEach { key ->
            headers[key]?.let { forwardHeaders[key] = it }
        }

        val reqBody = if (method == "POST" || method == "PUT") {
            readBodyBytes(input, headers, 12 * 1024 * 1024)
        } else ByteArray(0)
        val bodyB64 = if (reqBody.isNotEmpty()) Base64.getEncoder().encodeToString(reqBody) else ""

        val reqId = UUID.randomUUID().toString()
        val pending = PendingBridgeCall()
        pendingBridgeCalls[reqId] = pending

        val offered = channel.queue.offer(
            BridgeDispatchRequest(
                reqId = reqId,
                method = method,
                path = targetPath,
                headers = forwardHeaders,
                bodyBase64 = bodyB64
            )
        )
        if (!offered) {
            pendingBridgeCalls.remove(reqId)
            runCatching { pending.pipeOut.close() }
            writeSimpleResponse(output, 503, "Service Unavailable", "text/plain", "Bridge queue full")
            return
        }

        val isLongTransfer = targetPath.contains("/api/lan/pull-item") || targetPath.contains("/api/upload")
        if (isLongTransfer) {
            runCatching { sock.soTimeout = 0 }
        }
        val ready = pending.headersReady.await(if (isLongTransfer) 1800L else 25L, TimeUnit.SECONDS)
        if (!ready) {
            pendingBridgeCalls.remove(reqId)
            runCatching { pending.pipeOut.close() }
            writeSimpleResponse(output, 504, "Gateway Timeout", "text/plain", "Bridge response timed out")
            return
        }

        val reason = when (pending.status) {
            200 -> "OK"
            204 -> "No Content"
            206 -> "Partial Content"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            416 -> "Range Not Satisfiable"
            else -> "Status"
        }
        val respHeaders = buildString {
            append("HTTP/1.1 ${pending.status} $reason\r\n")
            append("Content-Type: ${pending.contentType}\r\n")
            if (pending.contentLength >= 0L) append("Content-Length: ${pending.contentLength}\r\n")
            pending.contentRange?.let { append("Content-Range: $it\r\n") }
            pending.acceptRanges?.let { append("Accept-Ranges: $it\r\n") }
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        try {
            output.write(respHeaders.toByteArray(Charsets.US_ASCII))
            output.flush()

            if (method != "HEAD" && pending.hasBody) {
                pending.pipeIn.use { pipeIn ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val r = pipeIn.read(buf)
                        if (r <= 0) break
                        output.write(buf, 0, r)
                    }
                }
                output.flush()
            } else {
                runCatching { pending.pipeIn.close() }
            }
        } catch (_: IOException) {
            runCatching { pending.pipeIn.close() }
            runCatching { pending.pipeOut.close() }
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var prev = -1
        while (true) {
            val ch = input.read()
            if (ch == -1) return if (sb.isEmpty()) null else sb.toString()
            if (ch == '\n'.code) {
                if (prev == '\r'.code && sb.isNotEmpty()) sb.deleteCharAt(sb.length - 1)
                return sb.toString()
            }
            sb.append(ch.toChar())
            prev = ch
            if (sb.length > 8192) return sb.toString()
        }
    }

    private fun guessMimeType(type: MediaType, name: String): String {
        val lower = name.lowercase()
        return when (type) {
            MediaType.PDF -> "application/pdf"
            MediaType.IMAGE -> when {
                lower.endsWith(".png") -> "image/png"
                lower.endsWith(".webp") -> "image/webp"
                lower.endsWith(".gif") -> "image/gif"
                else -> "image/jpeg"
            }
            MediaType.TEXT -> "text/plain; charset=utf-8"
            MediaType.EPUB -> "application/epub+zip"
            MediaType.WORD -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            MediaType.PPT -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            MediaType.COMIC -> "application/vnd.comicbook+zip"
            MediaType.VIDEO -> when {
                lower.endsWith(".mkv") -> "video/x-matroska"
                lower.endsWith(".webm") -> "video/webm"
                else -> "video/mp4"
            }
        }
    }

    private fun buildWebPortalHtml(deviceName: String, items: List<LibraryItemEntity>): String = buildString {
        append("<!doctype html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>")
        append("<title>MyReader 局域网共享 · $deviceName</title>")
        append("<style>body{font-family:system-ui,sans-serif;max-width:860px;margin:24px auto;padding:0 16px;background:#f6f1e7;color:#231f1b}")
        append(".card{background:#fcf9f2;border:1px solid #e2d9c8;border-radius:14px;padding:14px 16px;margin:10px 0;display:flex;justify-content:space-between;align-items:center;gap:12px}")
        append("a.btn{background:#b83b2a;color:#fff;text-decoration:none;padding:8px 14px;border-radius:10px;font-size:13px;white-space:nowrap}</style></head><body>")
        append("<h2>MyReader 局域网实时共享</h2><p>主机：$deviceName · 共 ${items.size} 项公开书库内容（隐私空间不共享）</p>")
        for (item in items) {
            val safeTitle = item.title.replace("<", "&lt;").replace(">", "&gt;")
            append("<div class='card'><div><strong>$safeTitle</strong><br><small>${item.resolvedType().badge} · ${item.folderTag} · ${LocalLibraryManager.formatBytes(item.fileSizeBytes)} · ${(item.progress * 100).toInt()}%</small></div>")
            append("<a class='btn' href='/api/file/${item.id}' target='_blank'>在线预览 / 下载</a></div>")
        }
        append("</body></html>")
    }

    companion object {
        const val DEFAULT_HTTP_PORT = 18923
        const val DISCOVERY_UDP_PORT = 18924

        fun isPrivateLanIp(ip: String): Boolean {
            val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size != 4 || parts.any { it !in 0..255 }) return false
            val (a, b, _, _) = parts
            if (a == 127 || a == 0) return false
            if (a == 169 && b == 254) return false // APIPA link-local
            if (a == 198 && (b == 18 || b == 19)) return false // Clash/Mihomo fake-ip TUN
            return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
        }

        fun detectLocalIpv4Addresses(): List<String> {
            val preferred = mutableListOf<String>()
            val secondary = mutableListOf<String>()
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                while (ifaces.hasMoreElements()) {
                    val nif = ifaces.nextElement()
                    if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                    val ifName = nif.name.lowercase()
                    if (ifName.startsWith("tun") || ifName.startsWith("utun") || ifName.contains("meta")) continue
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (isPrivateLanIp(ip)) {
                                if (ifName.startsWith("wlan") || ifName.startsWith("eth") || ifName.startsWith("ap")) {
                                    preferred.add(ip)
                                } else {
                                    secondary.add(ip)
                                }
                            }
                        }
                    }
                }
            }
            return (preferred + secondary).distinct()
        }

        private fun detectBroadcastAddresses(): List<InetAddress> {
            val out = mutableListOf<InetAddress>()
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                while (ifaces.hasMoreElements()) {
                    val nif = ifaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    nif.interfaceAddresses.forEach { ia ->
                        ia.broadcast?.let { out.add(it) }
                    }
                }
            }
            return out
        }
    }
}
