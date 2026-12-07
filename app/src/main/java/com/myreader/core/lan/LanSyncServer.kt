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
    private val bookmarkCountsProvider: (suspend () -> Map<String, Int>)? = null,
    private val itemCountProvider: suspend () -> Int = { catalogProvider().size }
) {
    internal constructor(
        database: MyReaderDatabase,
        vaultManager: PrivacyVaultManager? = null,
        context: Context? = null,
        fingerprints: LanFingerprints = LanFingerprints(),
        metadata: LanMetadataStore? = null
    ) : this(
        catalogProvider = { database.libraryDao().getAllPublicSnapshot() },
        itemByIdProvider = { id -> database.libraryDao().getById(id)?.takeIf { !it.isPrivate } },
        bookmarksProvider = { id ->
            database.bookmarkDao().getForItemSnapshot(id)
                .map { LanBookmarkDto(it.label, it.position, it.excerpt, it.note, it.createdAt) }
        },
        progressUpdater = { update ->
            val dao = database.libraryDao()
            val target = dao.getById(update.itemId)?.takeIf {
                !it.isPrivate && (update.contentFingerprint.isEmpty() ||
                    fingerprints.matches(it, update.contentFingerprint, update.title, update.mediaType, update.fileSizeBytes))
            }
                ?: dao.getAllPublicSnapshot().firstOrNull {
                    fingerprints.matches(it, update.contentFingerprint, update.title, update.mediaType, update.fileSizeBytes)
                }
            target != null && database.mergeLanItem(target.id, update)
        },
        privateCatalogProvider = {
            database.libraryDao().getAllPrivateSnapshot()
        },
        privateItemByIdProvider = { id -> database.libraryDao().getById(id)?.takeIf { it.isPrivate } },
        vaultMasterKeyProvider = {
            try {
                vaultManager?.getOrCreateMasterKey()
            } catch (_: Throwable) {
                null
            }
        },
        bookmarkCountsProvider = {
            database.bookmarkDao().getBookmarkCountsByItem().associate { it.itemId to it.count }
        },
        itemCountProvider = {
            database.libraryDao().getPublicCount()
        }
    ) {
        discovery = context?.let(::LanServiceDiscovery)
        contentFingerprints = fingerprints
        metadataStore = metadata ?: context?.let { LanMetadataStore(it, database, fingerprints) }
    }

    private var discovery: LanServiceDiscovery? = null
    private var contentFingerprints = LanFingerprints()
    private var metadataStore: LanMetadataStore? = null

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

    // Opt-in LAN Vault Sharing (strictly OFF by default; ciphertext + HMAC auth only)
    private val _vaultSharingEnabled = MutableStateFlow(false)
    val vaultSharingEnabled: StateFlow<Boolean> = _vaultSharingEnabled.asStateFlow()
    @Volatile
    private var vaultShareKey: SecretKey? = null
    @Volatile
    private var vaultShareSessionId: String = ""

    private val secureRandom = SecureRandom()
    private val _pairingCode = MutableStateFlow(generatePairingCode())
    val pairingCode: StateFlow<String> = _pairingCode.asStateFlow()

    private val pairedTokensByDevice = ConcurrentHashMap<String, String>()
    private val tokenToDevice = ConcurrentHashMap<String, String>()
    private val portalSessions = ConcurrentHashMap<String, Long>()
    private val handshakeFailures = ConcurrentHashMap<String, Pair<Int, Long>>()

    @Volatile
    private var localDeviceId: String = "android_${UUID.randomUUID().toString().take(8)}"

    @Volatile
    private var interconnectListener: ((baseUrl: String, info: LanDeviceInfo, connectionMode: String) -> Unit)? = null

    @Volatile
    private var incomingPushListener: ((sourceBaseUrl: String, request: LanPullFromPcRequest) -> Unit)? = null

    @Volatile
    private var peerTokenIssuedListener: ((deviceId: String, issuedInboundToken: String) -> Unit)? = null

    @Volatile
    private var peerOutboundTokenListener: ((deviceId: String, outboundToken: String) -> Unit)? = null

    private class BridgeChannel(
        val queue: LinkedBlockingQueue<BridgeDispatchRequest> = LinkedBlockingQueue(64),
        @Volatile var lastSeenAt: Long = System.currentTimeMillis()
    )

    private class PendingBridgeCall(
        val ownerDeviceId: String
    ) {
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

    private fun generatePairingCode(): String {
        val code = secureRandom.nextInt(1_000_000)
        return code.toString().padStart(6, '0')
    }

    private fun generateAuthToken(): String {
        val bytes = ByteArray(24).also { secureRandom.nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun rotatePairingCode(): String {
        val next = generatePairingCode()
        _pairingCode.value = next
        return next
    }

    fun setDeviceId(id: String) {
        if (id.isNotBlank()) localDeviceId = id.trim()
    }

    fun setInterconnectListener(listener: (baseUrl: String, info: LanDeviceInfo, connectionMode: String) -> Unit) {
        interconnectListener = listener
    }

    fun setIncomingPushListener(listener: (sourceBaseUrl: String, request: LanPullFromPcRequest) -> Unit) {
        incomingPushListener = listener
    }

    fun setPeerTokenIssuedListener(listener: (deviceId: String, issuedInboundToken: String) -> Unit) {
        peerTokenIssuedListener = listener
    }

    fun setPeerOutboundTokenListener(listener: (deviceId: String, outboundToken: String) -> Unit) {
        peerOutboundTokenListener = listener
    }

    fun loadPairedTokens(tokensByDeviceId: Map<String, String>) {
        pairedTokensByDevice.clear()
        tokenToDevice.clear()
        tokensByDeviceId.forEach { (rawId, rawTok) ->
            val id = rawId.trim()
            val tok = rawTok.trim()
            if (id.isNotEmpty() && tok.isNotEmpty()) {
                pairedTokensByDevice[id] = tok
                tokenToDevice[tok] = id
            }
        }
    }

    fun registerPairedPeerToken(deviceId: String, token: String) {
        val id = deviceId.trim()
        val tok = token.trim()
        if (id.isEmpty() || tok.isEmpty()) return
        val prev = pairedTokensByDevice.put(id, tok)
        if (prev != null && prev != tok) tokenToDevice.remove(prev)
        tokenToDevice[tok] = id
    }

    fun revokePairedPeer(deviceId: String) {
        val id = deviceId.trim()
        if (id.isEmpty()) return
        pairedTokensByDevice.remove(id)?.let { tokenToDevice.remove(it) }
        bridgeChannels.remove(id)
    }

    fun getOrIssueTokenForDevice(deviceId: String): String {
        val id = deviceId.trim()
        pairedTokensByDevice[id]?.let { return it }
        val token = generateAuthToken()
        registerPairedPeerToken(id, token)
        peerTokenIssuedListener?.invoke(id, token)
        return token
    }

    private fun extractPeerToken(headers: Map<String, String>): String {
        val auth = headers["authorization"]?.trim().orEmpty()
        if (auth.startsWith("Bearer ", ignoreCase = true)) {
            return auth.substring(7).trim()
        }
        return headers["x-myreader-token"]?.trim().orEmpty()
    }

    private fun authenticatePeer(headers: Map<String, String>): String? {
        val provided = extractPeerToken(headers)
        if (provided.isEmpty()) return null
        val providedBytes = provided.toByteArray(Charsets.UTF_8)
        for ((token, devId) in tokenToDevice) {
            if (MessageDigest.isEqual(providedBytes, token.toByteArray(Charsets.UTF_8))) {
                return devId
            }
        }
        return null
    }

    private fun isValidPortalSession(headers: Map<String, String>): Boolean {
        val cookieHeader = headers["cookie"].orEmpty()
        if (cookieHeader.isBlank()) return false
        val sessionId = cookieHeader.split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("myreader_portal=") }
            ?.substringAfter("myreader_portal=")
            ?.trim()
            ?: return false
        val expiresAt = portalSessions[sessionId] ?: return false
        if (System.currentTimeMillis() > expiresAt) {
            portalSessions.remove(sessionId)
            return false
        }
        return true
    }

    fun isBridgeActive(deviceId: String): Boolean {
        val ch = bridgeChannels[deviceId] ?: return false
        return System.currentTimeMillis() - ch.lastSeenAt < 45_000L
    }

    fun configureVaultSharing(enabled: Boolean, passphrase: String) {
        if (enabled && passphrase.trim().length >= 4) {
            vaultShareKey = ChunkedAesCrypto.deriveKeyFromPassphrase(passphrase.trim(), LAN_VAULT_SALT)
            vaultShareSessionId = UUID.randomUUID().toString()
            _vaultSharingEnabled.value = true
        } else {
            vaultShareKey = null
            vaultShareSessionId = ""
            _vaultSharingEnabled.value = false
        }
    }

    private fun isVaultRequestAuthorized(method: String, path: String, headers: Map<String, String>): Boolean {
        if (!_vaultSharingEnabled.value) return false
        val key = vaultShareKey ?: return false
        val tsStr = headers["x-vault-timestamp"]?.trim().orEmpty()
        val providedAuth = headers["x-vault-auth"]?.trim().orEmpty()
        val ts = tsStr.toLongOrNull() ?: return false
        val nowSec = System.currentTimeMillis() / 1000L
        if (abs(nowSec - ts) > 120L) return false
        val expected = computeVaultAuthTag(key, method, path, ts)
        val providedBytes = runCatching { Base64.getDecoder().decode(providedAuth) }.getOrNull() ?: return false
        return MessageDigest.isEqual(providedBytes, expected)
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
        discovery?.advertise(localDeviceId, boundPort)
        boundPort
    }

    fun stop() {
        _isRunning.value = false
        discovery?.stopAdvertising()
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
                val count = runCatching { itemCountProvider() }.getOrDefault(0)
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
                            deviceId = localDeviceId,
                            authRequired = true,
                            metadataSyncVersion = if (metadataStore == null) 0 else 1
                        )
                    )
                    writeJsonResponse(output, 200, "OK", payload)
                }

                method == "POST" && path == "/api/handshake" -> {
                    handleIncomingHandshake(input, output, headers, remoteIp)
                }

                method == "POST" && path == "/api/portal/auth" -> {
                    handlePortalAuth(input, output, headers, remoteIp)
                }

                method == "POST" && path == "/api/bridge/poll" -> {
                    val authDeviceId = authenticatePeer(headers)
                    if (authDeviceId == null) {
                        writeJsonResponse(output, 401, "Unauthorized", """{"error":"unauthorized"}""")
                    } else {
                        handleBridgePoll(sock, input, output, headers, authDeviceId)
                    }
                }

                method == "POST" && path.startsWith("/api/bridge/respond/") -> {
                    val authDeviceId = authenticatePeer(headers)
                    if (authDeviceId == null) {
                        writeJsonResponse(output, 401, "Unauthorized", """{"error":"unauthorized"}""")
                    } else {
                        val reqId = path.removePrefix("/api/bridge/respond/")
                        handleBridgeRespond(reqId, input, output, headers, authDeviceId)
                    }
                }

                path.startsWith("/api/bridge/proxy/") -> {
                    handleBridgeLocalProxy(sock, method, path, rawQuery, input, output, headers)
                }

                method == "GET" && path == "/api/catalog" -> {
                    if (authenticatePeer(headers) == null) {
                        writeJsonResponse(output, 401, "Unauthorized", """{"error":"unauthorized"}""")
                    } else {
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
                                bookmarkCount = bmCount,
                                contentFingerprint = contentFingerprints.of(item),
                                metadataUpdatedAt = metadataStore?.lastObserved(item) ?: 0
                            )
                        }
                        writeJsonResponse(output, 200, "OK", json.encodeToString(dtos))
                    }
                }

                method == "GET" && path == "/api/handoff/latest" -> {
                    if (authenticatePeer(headers) == null) {
                        writeJsonResponse(output, 401, "Unauthorized", """{"error":"unauthorized"}""")
                    } else {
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
                                deviceName = deviceNameProvider(),
                                contentFingerprint = contentFingerprints.of(item)
                            )
                        }
                        writeJsonResponse(output, 200, "OK", json.encodeToString(LanHandoffResponse(item = handoffItem)))
                    }
                }

                method == "POST" && path == "/api/lan/pull-from-pc" -> {
                    val authDeviceId = authenticatePeer(headers)
                    if (authDeviceId == null) {
                        writeJsonResponse(output, 401, "Unauthorized", """{"ok":false,"error":"unauthorized"}""")
                    } else {
                        val raw = readBodyBytes(input, headers, 2 * 1024 * 1024).toString(Charsets.UTF_8)
                        val reqObj = runCatching {
                            json.decodeFromString<LanPullFromPcRequest>(raw)
                        }.getOrNull()
                        if (reqObj == null || reqObj.item.id.isBlank()) {
                            writeJsonResponse(output, 400, "Bad Request", """{"ok":false,"error":"invalid_payload"}""")
                        } else if (reqObj.pcDeviceId.isNotBlank() && !reqObj.pcDeviceId.equals(authDeviceId, ignoreCase = true)) {
                            writeJsonResponse(output, 403, "Forbidden", """{"ok":false,"error":"device_mismatch"}""")
                        } else {
                            val listener = incomingPushListener
                            val bridgeUrl = if (isBridgeActive(authDeviceId)) {
                                "http://127.0.0.1:${_listeningPort.value}/api/bridge/proxy/$authDeviceId"
                            } else null
                            val directCandidate = reqObj.pcBaseUrl.trim().trimEnd('/').takeIf {
                                it.startsWith("http://", true) || it.startsWith("https://", true)
                            }
                            val directHost = directCandidate?.let { runCatching { URL(it).host }.getOrNull() }.orEmpty()
                            if (directCandidate != null && !isPrivateLanIp(directHost)) {
                                writeJsonResponse(output, 403, "Forbidden", """{"ok":false,"error":"forbidden_target"}""")
                            } else {
                                val verifiedDirect = directCandidate?.takeIf {
                                    val tok = pairedTokensByDevice[authDeviceId]
                                    probeRemoteInfo(it, timeoutMs = 1500, authToken = tok) != null
                                }
                                val sourceBaseUrl = when {
                                    verifiedDirect != null -> verifiedDirect
                                    bridgeUrl != null -> bridgeUrl
                                    directCandidate != null -> directCandidate
                                    remoteIp.isNotBlank() && isPrivateLanIp(remoteIp) -> "http://$remoteIp:$DEFAULT_HTTP_PORT"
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
                    }
                }

                (method == "GET" || method == "POST") && path.startsWith("/api/metadata/") -> {
                    val store = metadataStore
                    if (authenticatePeer(headers) == null) {
                        writeJsonResponse(output, 401, "Unauthorized", """{"error":"unauthorized"}""")
                    } else if (store == null) {
                        writeJsonResponse(output, 404, "Not Found", """{"error":"not_found"}""")
                    } else {
                        val id = path.removePrefix("/api/metadata/")
                        if (method == "GET") {
                            val metadata = store.snapshot(id)
                            if (metadata == null) writeJsonResponse(output, 404, "Not Found", """{"error":"not_found"}""")
                            else writeJsonResponse(output, 200, "OK", Json.encodeToString(metadata))
                        } else {
                            val raw = readBodyBytes(input, headers, 2 * 1024 * 1024).toString(Charsets.UTF_8)
                            val update = runCatching { json.decodeFromString<LanItemMetadata>(raw) }.getOrNull()
                            val ok = update != null && store.apply(id, update)
                            writeJsonResponse(output, 200, "OK", """{"updated":$ok}""")
                        }
                    }
                }

                method == "GET" && path.startsWith("/api/bookmarks/") -> {
                    if (authenticatePeer(headers) == null) {
                        writeJsonResponse(output, 401, "Unauthorized", """{"error":"unauthorized"}""")
                    } else {
                        val id = path.removePrefix("/api/bookmarks/")
                        val list = bookmarksProvider(id)
                        writeJsonResponse(output, 200, "OK", json.encodeToString(list))
                    }
                }

                method == "GET" && path.startsWith("/api/cover/") -> {
                    if (authenticatePeer(headers) == null && !isValidPortalSession(headers)) {
                        writeJsonResponse(output, 401, "Unauthorized", """{"error":"unauthorized"}""")
                    } else {
                        val id = path.removePrefix("/api/cover/")
                        val item = itemByIdProvider(id)
                        val coverFile = item?.coverPath?.let { File(it) }
                        if (coverFile == null || !coverFile.exists()) {
                            writeSimpleResponse(output, 404, "Not Found", "text/plain", "No cover")
                        } else {
                            serveFileWithRange(output, coverFile, "image/jpeg", headers["range"], headOnly = false)
                        }
                    }
                }

                (method == "GET" || method == "HEAD") && path.startsWith("/api/file/") -> {
                    if (authenticatePeer(headers) == null && !isValidPortalSession(headers)) {
                        writeJsonResponse(output, 401, "Unauthorized", """{"error":"unauthorized"}""")
                    } else {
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
                }

                method == "POST" && path == "/api/progress" -> {
                    if (authenticatePeer(headers) == null) {
                        writeJsonResponse(output, 401, "Unauthorized", """{"error":"unauthorized"}""")
                    } else {
                        val bodyBytes = readBodyBytes(input, headers, 2 * 1024 * 1024)
                        val ok = runCatching {
                            val update = json.decodeFromString<LanProgressUpdate>(String(bodyBytes, Charsets.UTF_8))
                            progressUpdater(update)
                        }.getOrDefault(false)
                        writeJsonResponse(output, 200, "OK", """{"updated":$ok}""")
                    }
                }

                method == "GET" && path == "/api/vault/catalog" -> {
                    if (authenticatePeer(headers) == null) {
                        writeJsonResponse(output, 401, "Unauthorized", """{"error":"unauthorized"}""")
                    } else if (!isVaultRequestAuthorized(method, path, headers)) {
                        writeSimpleResponse(output, 403, "Forbidden", "text/plain", "Vault sharing disabled or invalid auth")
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
                    val shareKey = vaultShareKey
                    if (authenticatePeer(headers) == null) {
                        writeJsonResponse(output, 401, "Unauthorized", """{"error":"unauthorized"}""")
                    } else if (!isVaultRequestAuthorized(method, path, headers) || masterKey == null || shareKey == null) {
                        writeSimpleResponse(output, 403, "Forbidden", "text/plain", "Unauthorized")
                    } else {
                        val id = path.removePrefix("/api/vault/file/")
                        val item = privateItemByIdProvider(id)
                        val encFile = item?.let { File(it.filePath) }
                        if (item == null || encFile == null || !encFile.exists()) {
                            writeSimpleResponse(output, 404, "Not Found", "text/plain", "Not Found")
                        } else {
                            // Stream re-encrypted MRV1 ciphertext over LAN with O(1) Range support (ZERO plaintext on Wi-Fi!)
                            val baseNonce = deriveLanVaultItemNonce(shareKey, vaultShareSessionId, item.id)
                            serveReencryptedVaultFileWithRange(
                                output = output,
                                encryptedFile = encFile,
                                sourceMasterKey = masterKey,
                                targetShareKey = shareKey,
                                targetBaseNonce = baseNonce,
                                rangeHeader = headers["range"],
                                headOnly = method == "HEAD"
                            )
                        }
                    }
                }

                method == "GET" && path.startsWith("/api/vault/thumb/") -> {
                    val masterKey = vaultMasterKeyProvider()
                    val shareKey = vaultShareKey
                    if (authenticatePeer(headers) == null) {
                        writeJsonResponse(output, 401, "Unauthorized", """{"error":"unauthorized"}""")
                    } else if (!isVaultRequestAuthorized(method, path, headers) || masterKey == null || shareKey == null) {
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
                            val encThumb = ChunkedAesCrypto.encryptBytes(baos.toByteArray(), shareKey)
                            val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nX-Vault-Encrypted: MRV1\r\nContent-Length: ${encThumb.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
                            output.write(hdr.toByteArray(Charsets.US_ASCII))
                            output.write(encThumb)
                        }
                    }
                }

                method == "GET" && (path == "/" || path == "/index.html") -> {
                    val html = if (isValidPortalSession(headers)) {
                        val items = catalogProvider()
                        buildWebPortalHtml(deviceNameProvider(), items)
                    } else {
                        buildWebPortalLoginHtml(deviceNameProvider())
                    }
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
            append("X-Content-Type-Options: nosniff\r\n")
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
     * Streams a local AES-256-GCM `.mrv` file re-encrypted on-the-fly under [targetShareKey]
     * as an `MRV1` (with header AAD) byte stream with O(1) HTTP 206 Range seeking (ZERO plaintext on Wi-Fi!).
     */
    private fun serveReencryptedVaultFileWithRange(
        output: BufferedOutputStream,
        encryptedFile: File,
        sourceMasterKey: SecretKey,
        targetShareKey: SecretKey,
        targetBaseNonce: ByteArray,
        rangeHeader: String?,
        headOnly: Boolean
    ) {
        ChunkedAesCrypto.RandomAccessDecryptor(encryptedFile, sourceMasterKey).use { dec ->
            val totalPlain = dec.plaintextLength
            val chunkSize = dec.chunkSize
            val numChunks = if (totalPlain <= 0L) 0L else (totalPlain + chunkSize - 1L) / chunkSize
            val totalLen = ChunkedAesCrypto.HEADER_SIZE.toLong() + totalPlain + numChunks * ChunkedAesCrypto.GCM_TAG_BYTES.toLong()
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
            val respHeader = buildString {
                if (isPartial) {
                    append("HTTP/1.1 206 Partial Content\r\n")
                    append("Content-Range: bytes $start-$end/$totalLen\r\n")
                } else {
                    append("HTTP/1.1 200 OK\r\n")
                }
                append("Content-Type: application/octet-stream\r\n")
                append("X-Vault-Encrypted: MRV1\r\n")
                append("Content-Length: $contentLen\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Cache-Control: no-store\r\n")
                append("X-Content-Type-Options: nosniff\r\n")
                append("Connection: close\r\n\r\n")
            }
            try {
                output.write(respHeader.toByteArray(Charsets.US_ASCII))
                output.flush()
                if (headOnly || contentLen <= 0L) return

                val mrvHeader = ByteBuffer.allocate(ChunkedAesCrypto.HEADER_SIZE)
                    .put(byteArrayOf('M'.code.toByte(), 'R'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte()))
                    .putInt(chunkSize)
                    .putLong(totalPlain)
                    .put(targetBaseNonce)
                    .putInt(ChunkedAesCrypto.FLAG_HEADER_AAD)
                    .array()

                var cursor = start
                if (cursor < ChunkedAesCrypto.HEADER_SIZE) {
                    val hStart = cursor.toInt()
                    val hEnd = minOf(ChunkedAesCrypto.HEADER_SIZE - 1, end.toInt())
                    output.write(mrvHeader, hStart, hEnd - hStart + 1)
                    cursor = hEnd + 1L
                }

                val plainBuf = ByteArray(chunkSize)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                val cipherStride = chunkSize.toLong() + ChunkedAesCrypto.GCM_TAG_BYTES.toLong()
                while (cursor <= end) {
                    val dataPos = cursor - ChunkedAesCrypto.HEADER_SIZE.toLong()
                    val chunkIdx = dataPos / cipherStride
                    val offsetInCipher = (dataPos % cipherStride).toInt()
                    val plainStart = chunkIdx * chunkSize.toLong()
                    val expectedPlainLen = minOf(chunkSize.toLong(), totalPlain - plainStart).toInt()
                    var plainRead = 0
                    while (plainRead < expectedPlainLen) {
                        val r = dec.readAt(plainStart + plainRead, plainBuf, plainRead, expectedPlainLen - plainRead)
                        if (r <= 0) break
                        plainRead += r
                    }
                    val nonce = ChunkedAesCrypto.deriveChunkNonce(targetBaseNonce, chunkIdx)
                    cipher.init(Cipher.ENCRYPT_MODE, targetShareKey, GCMParameterSpec(ChunkedAesCrypto.GCM_TAG_BITS, nonce))
                    cipher.updateAAD(mrvHeader)
                    val cipherChunk = cipher.doFinal(plainBuf, 0, plainRead)
                    val available = cipherChunk.size - offsetInCipher
                    val toWrite = minOf(available.toLong(), end - cursor + 1L).toInt()
                    if (toWrite <= 0) break
                    output.write(cipherChunk, offsetInCipher, toWrite)
                    cursor += toWrite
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
            append("X-Content-Type-Options: nosniff\r\n")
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

    private fun isRateLimited(sourceIp: String): Boolean {
        val entry = handshakeFailures[sourceIp] ?: return false
        return System.currentTimeMillis() < entry.second
    }

    private fun recordAuthFailure(sourceIp: String) {
        val now = System.currentTimeMillis()
        val prev = handshakeFailures[sourceIp]
        val nextCount = if (prev != null && now < prev.second + 60_000L) prev.first + 1 else 1
        val lockUntil = if (nextCount >= 5) now + 30_000L else 0L
        handshakeFailures[sourceIp] = nextCount to lockUntil
    }

    private fun handlePortalAuth(
        input: BufferedInputStream,
        output: BufferedOutputStream,
        headers: Map<String, String>,
        remoteIp: String
    ) {
        if (isRateLimited(remoteIp)) {
            writeSimpleResponse(output, 429, "Too Many Requests", "text/html; charset=utf-8", buildWebPortalLoginHtml(deviceNameProvider(), "尝试过多，请 30 秒后再试"))
            return
        }
        val raw = readBodyBytes(input, headers, 8 * 1024).toString(Charsets.UTF_8)
        val code = raw.split('&')
            .mapNotNull { kv ->
                val idx = kv.indexOf('=')
                if (idx <= 0) null
                else runCatching {
                    URLDecoder.decode(kv.substring(0, idx), "UTF-8") to URLDecoder.decode(kv.substring(idx + 1), "UTF-8")
                }.getOrNull()
            }
            .firstOrNull { it.first == "code" }
            ?.second
            ?.trim()
            .orEmpty()
        val expected = _pairingCode.value
        val valid = code.isNotEmpty() && MessageDigest.isEqual(code.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
        if (!valid) {
            recordAuthFailure(remoteIp)
            writeSimpleResponse(output, 401, "Unauthorized", "text/html; charset=utf-8", buildWebPortalLoginHtml(deviceNameProvider(), "配对码错误"))
            return
        }
        handshakeFailures.remove(remoteIp)
        val sessionId = generateAuthToken()
        portalSessions[sessionId] = System.currentTimeMillis() + 6L * 3600_000L
        val resp = ("HTTP/1.1 303 See Other\r\n" +
            "Location: /\r\n" +
            "Set-Cookie: myreader_portal=$sessionId; HttpOnly; SameSite=Strict; Path=/\r\n" +
            "Content-Length: 0\r\n" +
            "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
        output.write(resp)
    }

    private fun handleIncomingHandshake(
        input: BufferedInputStream,
        output: BufferedOutputStream,
        headers: Map<String, String>,
        remoteIp: String
    ) {
        if (isRateLimited(remoteIp)) {
            writeJsonResponse(output, 429, "Too Many Requests", """{"ok":false,"error":"rate_limited"}""")
            return
        }
        val raw = readBodyBytes(input, headers, 128 * 1024).toString(Charsets.UTF_8)
        val req = runCatching { json.decodeFromString<LanHandshakeRequest>(raw) }.getOrNull()
        if (req == null || req.port !in 1..65535) {
            writeSimpleResponse(output, 400, "Bad Request", "application/json", """{"ok":false}""")
            return
        }
        if (req.deviceId.isNotBlank() && req.deviceId == localDeviceId) {
            writeJsonResponse(output, 200, "OK", json.encodeToString(LanHandshakeResponse(ok = false, directReachable = false, bridgeSupported = false, deviceId = localDeviceId)))
            return
        }

        val peerId = req.deviceId.trim().ifBlank { "peer_${remoteIp.ifBlank { "unknown" }}" }
        val providedCode = req.pairingCode.trim()
        val expectedCode = _pairingCode.value
        val codeMatches = providedCode.isNotEmpty() && MessageDigest.isEqual(
            providedCode.toByteArray(Charsets.UTF_8),
            expectedCode.toByteArray(Charsets.UTF_8)
        )
        val authedDeviceId = authenticatePeer(headers)
        val tokenMatches = authedDeviceId != null && (req.deviceId.isBlank() || authedDeviceId.equals(peerId, ignoreCase = true))

        if (!codeMatches && !tokenMatches) {
            recordAuthFailure(remoteIp)
            writeJsonResponse(output, 401, "Unauthorized", """{"ok":false,"error":"pairing_required"}""")
            return
        }
        handshakeFailures.remove(remoteIp)

        val issuedToken = getOrIssueTokenForDevice(peerId)
        val peerOutboundToken = req.peerToken.trim()
        if (peerOutboundToken.isNotEmpty()) {
            peerOutboundTokenListener?.invoke(peerId, peerOutboundToken)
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
            val probed = probeRemoteInfo(url, timeoutMs = 1500, authToken = peerOutboundToken.takeIf { it.isNotEmpty() })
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
                        bridgeSupported = true,
                        authToken = issuedToken,
                        deviceId = localDeviceId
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
                        bridgeSupported = true,
                        authToken = issuedToken,
                        deviceId = localDeviceId
                    )
                )
            )
        }
    }

    private fun probeRemoteInfo(baseUrl: String, timeoutMs: Int, authToken: String? = null): LanDeviceInfo? {
        return runCatching {
            val conn = (URL("${baseUrl.trimEnd('/')}/api/info").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
                if (!authToken.isNullOrBlank()) {
                    setRequestProperty("Authorization", "Bearer $authToken")
                }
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
        headers: Map<String, String>,
        authDeviceId: String
    ) {
        val raw = readBodyBytes(input, headers, 64 * 1024).toString(Charsets.UTF_8)
        val poll = runCatching { json.decodeFromString<BridgePollPayload>(raw) }.getOrNull()
        if (poll == null || poll.deviceId.isBlank() || poll.deviceId == localDeviceId) {
            writeSimpleResponse(output, 400, "Bad Request", "application/json", """{"error":"invalid deviceId"}""")
            return
        }
        val safeId = poll.deviceId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
        if (!safeId.equals(authDeviceId, ignoreCase = true) && !poll.deviceId.equals(authDeviceId, ignoreCase = true)) {
            writeJsonResponse(output, 403, "Forbidden", """{"error":"device_mismatch"}""")
            return
        }
        sock.soTimeout = 30_000
        val channel = bridgeChannels.computeIfAbsent(authDeviceId) { BridgeChannel() }
        channel.lastSeenAt = System.currentTimeMillis()

        val bridgeBaseUrl = "http://127.0.0.1:${_listeningPort.value}/api/bridge/proxy/$authDeviceId"
        val info = LanDeviceInfo(
            deviceName = poll.deviceName,
            port = _listeningPort.value,
            itemCount = poll.itemCount,
            deviceId = authDeviceId,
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
        headers: Map<String, String>,
        authDeviceId: String
    ) {
        val pending = pendingBridgeCalls[reqId]
        if (pending == null) {
            writeSimpleResponse(output, 404, "Not Found", "application/json", """{"ok":false}""")
            return
        }
        if (!pending.ownerDeviceId.equals(authDeviceId, ignoreCase = true)) {
            writeJsonResponse(output, 403, "Forbidden", """{"ok":false,"error":"device_mismatch"}""")
            return
        }
        pendingBridgeCalls.remove(reqId, pending)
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
            "range", "content-type", "authorization", "x-myreader-token", "x-vault-auth", "x-vault-timestamp",
            "x-file-name", "x-title", "x-folder-tag",
            "x-progress", "x-last-position", "x-total-units", "x-last-opened-at", "x-bookmarks-json"
        ).forEach { key ->
            headers[key]?.let { forwardHeaders[key] = it }
        }

        val reqBody = if (method == "POST" || method == "PUT") {
            readBodyBytes(input, headers, 12 * 1024 * 1024)
        } else ByteArray(0)
        val bodyB64 = if (reqBody.isNotEmpty()) Base64.getEncoder().encodeToString(reqBody) else ""

        val reqId = UUID.randomUUID().toString()
        val pending = PendingBridgeCall(ownerDeviceId = deviceId)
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
            append("X-Content-Type-Options: nosniff\r\n")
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
            MediaType.AUDIO -> when {
                lower.endsWith(".m4b") || lower.endsWith(".m4a") || lower.endsWith(".aac") -> "audio/mp4"
                lower.endsWith(".ogg") -> "audio/ogg"
                lower.endsWith(".wav") -> "audio/wav"
                lower.endsWith(".flac") -> "audio/flac"
                else -> "audio/mpeg"
            }
        }
    }

    private fun htmlEscape(value: String): String = buildString(value.length) {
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

    private fun buildWebPortalLoginHtml(deviceName: String, errorMsg: String? = null): String {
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

    private fun buildWebPortalHtml(deviceName: String, items: List<LibraryItemEntity>): String = buildString {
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

    companion object {
        const val DEFAULT_HTTP_PORT = 18923
        const val DISCOVERY_UDP_PORT = 18924
        val LAN_VAULT_SALT: ByteArray = "MyReader.LanVault.Session.v2".toByteArray(Charsets.UTF_8)

        fun computeVaultAuthTag(shareKey: SecretKey, method: String, path: String, timestampSec: Long): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(shareKey)
            return mac.doFinal("MYREADER_LAN_VAULT_V2:${method.uppercase()}:$path:$timestampSec".toByteArray(Charsets.UTF_8))
        }

        fun computeVaultAuthHeaders(
            shareKey: SecretKey,
            method: String,
            path: String,
            timestampSec: Long = System.currentTimeMillis() / 1000L
        ): Map<String, String> {
            val tagB64 = Base64.getEncoder().encodeToString(computeVaultAuthTag(shareKey, method, path, timestampSec))
            return mapOf(
                "X-Vault-Timestamp" to timestampSec.toString(),
                "X-Vault-Auth" to tagB64
            )
        }

        private fun deriveLanVaultItemNonce(shareKey: SecretKey, sessionId: String, itemId: String): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(shareKey)
            val digest = mac.doFinal("nonce:$sessionId:$itemId".toByteArray(Charsets.UTF_8))
            return digest.copyOf(ChunkedAesCrypto.NONCE_BYTES)
        }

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
