package com.myreader.core.lan

import android.content.Context
import com.myreader.core.cloud.RemoteEncryptedStreamSpec
import com.myreader.core.privacy.ChunkedAesCrypto
import com.myreader.core.storage.BookmarkEntity
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import com.myreader.feature.insights.ReadingStatsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.URL
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@Serializable
private data class PcUploadReceipt(
    val ok: Boolean = false,
    val savedBytes: Long = 0L,
    val id: String = "",
    val complete: Boolean = true
)

@Serializable
private data class PcPullItemRequest(
    val itemId: String,
    val fileName: String,
    val title: String,
    val folderTag: String,
    val mediaType: String,
    val fileSizeBytes: Long,
    val lastPosition: Long,
    val totalUnits: Long,
    val progress: Float,
    val lastOpenedAt: Long,
    val bookmarks: List<LanBookmarkDto> = emptyList()
)

@Serializable
data class SavedLanRepository(
    val baseUrl: String,
    val deviceName: String,
    val deviceId: String = "",
    val isPcHost: Boolean = false,
    val freeSpaceBytes: Long = 0L,
    val totalSpaceBytes: Long = 0L,
    val itemCount: Int = 0,
    val connectionMode: String = "DIRECT",
    val connectedAt: Long = System.currentTimeMillis(),
    val authToken: String = ""
)

class LanSyncClient(
    private val context: Context,
    private val database: MyReaderDatabase,
    private val libraryManager: LocalLibraryManager,
    stats: ReadingStatsManager? = null
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val discovery = LanServiceDiscovery(context)
    private val fingerprints = LanFingerprints()
    private val libraryState = stats?.let { LanLibraryStateStore(context, database, it) }
    internal var metadataSyncStore: LanMetadataStore? = null
    private val syncLock = Mutex()
    private val transferLocks = Array(32) { Mutex() }
    private val repoPrefs = context.getSharedPreferences("myreader_lan_repos", Context.MODE_PRIVATE)

    val localDeviceId: String = runCatching { repoPrefs.getString("local_device_id", null) }.getOrNull()
        ?.takeIf { it.isNotBlank() }
        ?: "android_${UUID.randomUUID().toString().take(12)}".also {
            runCatching { repoPrefs.edit().putString("local_device_id", it).apply() }
        }

    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val previewCacheDir: File
        get() = File(context.cacheDir, "lan_preview").apply { mkdirs() }

    private val _discoveredPeers = MutableStateFlow<List<LanDiscoveredPeer>>(emptyList())
    val discoveredPeers: StateFlow<List<LanDiscoveredPeer>> = _discoveredPeers.asStateFlow()

    private val outboundTokensByDevice = ConcurrentHashMap<String, String>()
    @Volatile
    var inboundTokenForPeerProvider: ((deviceId: String) -> String)? = null

    private val _savedRepositories = MutableStateFlow(loadSavedRepositories())
    val savedRepositories: StateFlow<List<SavedLanRepository>> = _savedRepositories.asStateFlow()

    init {
        _savedRepositories.value.forEach { repo ->
            if (repo.deviceId.isNotBlank() && repo.authToken.isNotBlank()) {
                outboundTokensByDevice[repo.deviceId] = repo.authToken
            }
        }
    }

    fun loadInboundTokens(): Map<String, String> {
        val raw = runCatching { repoPrefs.getString("paired_inbound_tokens_json", null) }.getOrNull() ?: return emptyMap()
        return runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrDefault(emptyMap())
    }

    fun saveInboundToken(deviceId: String, token: String) {
        val id = deviceId.trim()
        val tok = token.trim()
        if (id.isEmpty() || tok.isEmpty()) return
        synchronized(this) {
            val map = loadInboundTokens().toMutableMap()
            map[id] = tok
            runCatching {
                repoPrefs.edit().putString("paired_inbound_tokens_json", json.encodeToString(map)).apply()
            }
        }
    }

    fun saveOutboundTokenForPeer(deviceId: String, token: String) {
        val id = deviceId.trim()
        val tok = token.trim()
        if (id.isEmpty() || tok.isEmpty()) return
        outboundTokensByDevice[id] = tok
        val current = _savedRepositories.value
        val idx = current.indexOfFirst { it.deviceId.equals(id, ignoreCase = true) }
        if (idx >= 0 && current[idx].authToken != tok) {
            val next = current.toMutableList().apply { set(idx, current[idx].copy(authToken = tok)) }
            persistSavedRepositories(next)
        }
    }

    private fun extractBridgeDeviceId(url: String): String? {
        if (!isBridgeUrl(url)) return null
        val after = url.substringAfter("/api/bridge/proxy/", "")
        val id = after.substringBefore('/').trim()
        return id.takeIf { it.isNotEmpty() }
    }

    fun authHeadersFor(baseUrl: String): Map<String, String> {
        val clean = baseUrl.trimEnd('/')
        val byUrl = _savedRepositories.value.firstOrNull {
            it.baseUrl.equals(clean, ignoreCase = true) && it.authToken.isNotBlank()
        }?.authToken
        val token = byUrl ?: extractBridgeDeviceId(clean)?.let { devId ->
            findRepositoryByDeviceId(devId)?.authToken?.takeIf { it.isNotBlank() }
                ?: outboundTokensByDevice[devId]
        } ?: ""
        return if (token.isNotBlank()) mapOf("Authorization" to "Bearer $token") else emptyMap()
    }

    private fun Request.Builder.withPeerAuth(baseUrl: String): Request.Builder {
        authHeadersFor(baseUrl).forEach { (k, v) -> header(k, v) }
        return this
    }

    private fun isBridgeUrl(url: String): Boolean = url.contains("/api/bridge/proxy/")

    private fun isSelfAddress(baseUrl: String, cachedLocalIps: Set<String>? = null): Boolean {
        if (isBridgeUrl(baseUrl)) return false
        val host = runCatching { URL(baseUrl).host }.getOrDefault("").lowercase()
        if (host.isBlank()) return false
        if (host.startsWith("127.") || host == "localhost" || host == "::1" ||
            host.startsWith("169.254.") || host.startsWith("198.18.") || host.startsWith("198.19.")
        ) return true
        val localIps = cachedLocalIps ?: LanSyncServer.detectLocalIpv4Addresses().toSet()
        return host in localIps
    }

    private fun loadSavedRepositories(): List<SavedLanRepository> {
        val raw = runCatching { repoPrefs.getString("saved_repos_json", null) }.getOrNull() ?: return emptyList()
        val parsed = runCatching { json.decodeFromString<List<SavedLanRepository>>(raw) }.getOrDefault(emptyList())
        if (parsed.isEmpty()) return emptyList()
        val localIps = LanSyncServer.detectLocalIpv4Addresses().toSet()
        // Auto-purge stale self-loop entries (e.g., connecting to phone's own IP)
        val cleaned = parsed.filterNot { repo ->
            (repo.deviceId.isNotBlank() && repo.deviceId == localDeviceId) || isSelfAddress(repo.baseUrl, localIps)
        }
        if (cleaned.size != parsed.size) {
            runCatching { repoPrefs.edit().putString("saved_repos_json", json.encodeToString(cleaned)).apply() }
        }
        return cleaned
    }

    private fun persistSavedRepositories(list: List<SavedLanRepository>) {
        val deduped = mutableListOf<SavedLanRepository>()
        val seenIds = HashSet<String>()
        val seenUrls = HashSet<String>()
        for (repo in list) {
            val urlKey = repo.baseUrl.trimEnd('/').lowercase()
            val idKey = repo.deviceId.trim().lowercase()
            if (urlKey in seenUrls) continue
            if (idKey.isNotBlank() && idKey in seenIds) continue
            seenUrls.add(urlKey)
            if (idKey.isNotBlank()) seenIds.add(idKey)
            deduped.add(repo)
        }
        repoPrefs.edit().putString("saved_repos_json", json.encodeToString(deduped)).apply()
        _savedRepositories.value = deduped
    }

    fun saveConnectedRepository(
        baseUrl: String,
        info: LanDeviceInfo,
        connectionMode: String = if (isBridgeUrl(baseUrl)) "BRIDGE" else "DIRECT",
        authToken: String = ""
    ): SavedLanRepository? {
        val normalizedUrl = normalizeBaseUrl(baseUrl)
        if ((info.deviceId.isNotBlank() && info.deviceId == localDeviceId) || isSelfAddress(normalizedUrl)) {
            return null
        }
        val existingByUrlOrId = _savedRepositories.value.firstOrNull { existing ->
            existing.baseUrl.equals(normalizedUrl, ignoreCase = true) ||
                (info.deviceId.isNotBlank() && existing.deviceId.equals(info.deviceId, ignoreCase = true))
        }
        val resolvedToken = authToken.trim()
            .ifBlank { outboundTokensByDevice[info.deviceId].orEmpty() }
            .ifBlank { existingByUrlOrId?.authToken.orEmpty() }
        if (info.deviceId.isNotBlank() && resolvedToken.isNotBlank()) {
            outboundTokensByDevice[info.deviceId] = resolvedToken
        }
        val repo = SavedLanRepository(
            baseUrl = normalizedUrl,
            deviceName = info.deviceName,
            deviceId = info.deviceId,
            isPcHost = info.isPcHost,
            freeSpaceBytes = info.freeSpaceBytes,
            totalSpaceBytes = info.totalSpaceBytes,
            itemCount = info.itemCount,
            connectionMode = connectionMode,
            connectedAt = System.currentTimeMillis(),
            authToken = resolvedToken
        )
        val filtered = _savedRepositories.value.filterNot { existing ->
            existing.baseUrl.equals(normalizedUrl, ignoreCase = true) ||
                (info.deviceId.isNotBlank() && existing.deviceId.equals(info.deviceId, ignoreCase = true))
        }
        persistSavedRepositories(listOf(repo) + filtered)
        return repo
    }

    suspend fun connectAndSaveRepository(
        rawHostOrUrl: String,
        localServerPort: Int = LanSyncServer.DEFAULT_HTTP_PORT,
        pairingCode: String = "",
        expectedDeviceId: String? = null
    ): Result<SavedLanRepository> {
        val normalized = normalizeBaseUrl(rawHostOrUrl)
        if (isSelfAddress(normalized)) {
            return Result.failure(IllegalArgumentException("不能连接本机自身 IP，请在电脑端查看本机局域网地址"))
        }
        return fetchDeviceInfo(normalized).mapCatching { info ->
            require(expectedDeviceId == null || info.deviceId == expectedDeviceId) { "对端设备与配对码不一致" }
            if (info.deviceId.isNotBlank() && info.deviceId == localDeviceId) {
                error("不能连接本机自身设备，请输入电脑端显示的局域网 IP")
            }
            val existingToken = findRepositoryByDeviceId(info.deviceId)?.authToken
                ?.takeIf { it.isNotBlank() }
                ?: authHeadersFor(normalized)["Authorization"]?.removePrefix("Bearer ")?.trim().orEmpty()
            val peerInboundToken = if (info.deviceId.isNotBlank()) {
                inboundTokenForPeerProvider?.invoke(info.deviceId).orEmpty()
            } else ""
            val handshake = sendHandshakeToPeer(
                baseUrl = normalized,
                localServerPort = localServerPort,
                pairingCode = pairingCode.trim(),
                peerInboundToken = peerInboundToken,
                existingAuthToken = existingToken
            )
            require(expectedDeviceId == null ||
                (handshake?.ok == true && handshake.deviceId == expectedDeviceId && handshake.authToken.isNotBlank())) {
                "二维码配对未完成，请在电脑端重新生成配对码"
            }
            val issuedToken = handshake?.authToken?.takeIf { it.isNotBlank() } ?: existingToken
            if (info.authRequired && issuedToken.isBlank()) {
                error("需要输入对端 6 位配对码（或配对码已过期）")
            }
            saveConnectedRepository(normalized, info, "DIRECT", authToken = issuedToken)
                ?: error("无法保存本机地址为远程仓库")
        }
    }

    internal suspend fun connectWithPairingCode(raw: String, localServerPort: Int): Result<SavedLanRepository> {
        val code = runCatching { LanPairingCode.parse(raw) }.getOrElse { return Result.failure(it) }
        val options = code.lanUrls()
        val reachable = options.firstOrNull { url ->
            currentCoroutineContext().ensureActive()
            !isSelfAddress(url) && fetchDeviceInfo(url, includeAuth = false).getOrNull()?.deviceId == code.deviceId
        } ?: return Result.failure(IllegalStateException("未找到配对码中的设备，请确认双方位于同一局域网"))
        return connectAndSaveRepository(reachable, localServerPort, code.pairingToken, code.deviceId)
    }

    private suspend fun sendHandshakeToPeer(
        baseUrl: String,
        localServerPort: Int,
        pairingCode: String = "",
        peerInboundToken: String = "",
        existingAuthToken: String = ""
    ): LanHandshakeResponse? = withContext(Dispatchers.IO) {
        val localIps = LanSyncServer.detectLocalIpv4Addresses()
        val candidateUrls = localIps.map { "http://$it:$localServerPort" }
        val count = database.libraryDao().getAllPublicSnapshot().size
        val payload = json.encodeToString(
            LanHandshakeRequest(
                deviceId = localDeviceId,
                deviceName = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim().ifBlank { "MyReader 手机" },
                port = localServerPort,
                isPcHost = false,
                itemCount = count,
                candidateUrls = candidateUrls,
                pairingCode = pairingCode,
                peerToken = peerInboundToken
            )
        )
        val reqBuilder = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/handshake")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (existingAuthToken.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $existingAuthToken")
        }
        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code == 401 || resp.code == 429) {
                if (resp.code == 429) error("配对尝试次数过多，请稍后再试")
                error("需要输入对端 6 位配对码或配对码错误")
            }
            if (!resp.isSuccessful) return@withContext null
            runCatching { json.decodeFromString<LanHandshakeResponse>(resp.body?.string().orEmpty()) }.getOrNull()
        }
    }

    fun findRepositoryByDeviceId(deviceId: String): SavedLanRepository? {
        if (deviceId.isBlank()) return null
        return _savedRepositories.value.firstOrNull { it.deviceId.equals(deviceId, ignoreCase = true) }
    }

    fun updateSavedRepositoryUrlByDeviceId(
        deviceId: String,
        newBaseUrl: String,
        deviceName: String? = null,
        itemCount: Int? = null
    ): SavedLanRepository? {
        if (deviceId.isBlank()) return null
        val normalized = normalizeBaseUrl(newBaseUrl)
        if (deviceId.equals(localDeviceId, ignoreCase = true) || isSelfAddress(normalized)) return null
        val current = _savedRepositories.value
        val matchIdx = current.indexOfFirst { it.deviceId.equals(deviceId, ignoreCase = true) }
        if (matchIdx < 0) return null
        val existing = current[matchIdx]
        val newMode = if (isBridgeUrl(normalized)) "BRIDGE" else "DIRECT"
        // Prefer keeping DIRECT over BRIDGE unless direct changed to another direct IP
        val updated = existing.copy(
            baseUrl = normalized,
            deviceName = deviceName?.takeIf { it.isNotBlank() } ?: existing.deviceName,
            itemCount = itemCount ?: existing.itemCount,
            connectionMode = newMode,
            connectedAt = System.currentTimeMillis()
        )
        if (updated.baseUrl.equals(existing.baseUrl, ignoreCase = true) &&
            updated.deviceName == existing.deviceName &&
            updated.itemCount == existing.itemCount
        ) {
            return existing
        }
        val next = current.toMutableList().apply { set(matchIdx, updated) }
        persistSavedRepositories(next)
        return updated
    }

    fun removeSavedRepository(baseUrl: String) {
        val normalized = normalizeBaseUrl(baseUrl)
        persistSavedRepositories(
            _savedRepositories.value.filterNot { it.baseUrl.equals(normalized, ignoreCase = true) }
        )
    }

    private var discoveryJob: Job? = null
    private var discoverySocket: DatagramSocket? = null
    private val udpPeers = MutableStateFlow<List<LanDiscoveredPeer>>(emptyList())
    private val dnsPeers = ConcurrentHashMap<String, LanDiscoveredPeer>()

    @Synchronized
    private fun publishDiscoveredPeers() {
        _discoveredPeers.value = (udpPeers.value + dnsPeers.values).distinctBy {
            it.deviceId.ifBlank { it.baseUrl }
        }.sortedByDescending { it.lastSeenAt }
    }

    fun startDiscovery() {
        discovery.discover({ peer ->
            if (peer.deviceId != localDeviceId && !isSelfAddress(peer.baseUrl)) {
                dnsPeers[peer.deviceName] = peer
                publishDiscoveredPeers()
            }
        }, { serviceName ->
            dnsPeers.remove(serviceName)
            publishDiscoveredPeers()
        })
        if (discoveryJob?.isActive == true) return
        discoveryJob = scope.launch {
            val localIps = LanSyncServer.detectLocalIpv4Addresses().toSet()
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(LanSyncServer.DISCOVERY_UDP_PORT))
                    soTimeout = 3000
                }
                discoverySocket = sock
                val buf = ByteArray(2048)
                val peersMap = linkedMapOf<String, LanDiscoveredPeer>()

                while (isActive && !sock.isClosed) {
                    val packet = DatagramPacket(buf, buf.size)
                    val received = runCatching {
                        sock.receive(packet)
                        true
                    }.getOrDefault(false)

                    val now = System.currentTimeMillis()
                    if (received) {
                        val senderIp = packet.address.hostAddress.orEmpty()
                        if (senderIp.isNotBlank() && senderIp !in localIps) {
                            val raw = String(packet.data, 0, packet.length, Charsets.UTF_8)
                            runCatching {
                                val beacon = json.decodeFromString<LanBeaconPacket>(raw)
                                if (beacon.app == "MyReaderLAN" && LanSyncServer.isPrivateLanIp(senderIp) &&
                                    beacon.port in 1..65535 && beacon.deviceId != localDeviceId
                                ) {
                                    val key = if (beacon.deviceId.isNotBlank()) beacon.deviceId else "$senderIp:${beacon.port}"
                                    peersMap[key] = LanDiscoveredPeer(
                                        host = senderIp,
                                        port = beacon.port,
                                        deviceName = beacon.deviceName,
                                        itemCount = beacon.itemCount,
                                        deviceId = beacon.deviceId,
                                        lastSeenAt = now
                                    )
                                    // Seamless IP reconnect: if a paired repository moved to a new DHCP IP, update its URL by deviceId!
                                    if (beacon.deviceId.isNotBlank()) {
                                        val candidateUrl = "http://$senderIp:${beacon.port}"
                                        val existingRepo = findRepositoryByDeviceId(beacon.deviceId)
                                        if (existingRepo != null &&
                                            !existingRepo.baseUrl.equals(candidateUrl, ignoreCase = true) &&
                                            existingRepo.connectionMode != "BRIDGE"
                                        ) {
                                            updateSavedRepositoryUrlByDeviceId(
                                                deviceId = beacon.deviceId,
                                                newBaseUrl = candidateUrl,
                                                deviceName = beacon.deviceName,
                                                itemCount = beacon.itemCount
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Prune stale peers not seen for > 12s
                    peersMap.entries.removeAll { now - it.value.lastSeenAt > 12_000L }
                    udpPeers.value = peersMap.values.toList()
                    publishDiscoveredPeers()
                }
            } catch (_: Throwable) {
                // Router or OS may restrict UDP bind; manual IP connection still works
            } finally {
                runCatching { sock?.close() }
                discoverySocket = null
            }
        }
    }

    fun stopDiscovery() {
        discovery.stopDiscovery()
        dnsPeers.clear()
        udpPeers.value = emptyList()
        publishDiscoveredPeers()
        discoveryJob?.cancel()
        discoveryJob = null
        runCatching { discoverySocket?.close() }
        discoverySocket = null
    }

    fun normalizeBaseUrl(rawInput: String): String {
        val trimmed = rawInput.trim().trimEnd('/')
        val withScheme = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            "http://$trimmed"
        }
        // Append default LAN port if user only typed an IP like `192.168.1.8`
        val afterScheme = withScheme.substringAfter("://")
        return if (!afterScheme.contains(':')) "$withScheme:${LanSyncServer.DEFAULT_HTTP_PORT}" else withScheme
    }

    fun buildFileStreamUrl(baseUrl: String, itemId: String): String = "${baseUrl.trimEnd('/')}/api/file/$itemId"

    fun buildCoverUrl(baseUrl: String, itemId: String): String = "${baseUrl.trimEnd('/')}/api/cover/$itemId"

    fun buildThumbUrl(baseUrl: String, itemId: String, isPcHost: Boolean): String =
        if (isPcHost) "${baseUrl.trimEnd('/')}/api/thumb/$itemId" else buildCoverUrl(baseUrl, itemId)

    fun buildVaultFileStreamUrl(baseUrl: String, itemId: String): String = "${baseUrl.trimEnd('/')}/api/vault/file/$itemId"

    fun buildVaultThumbUrl(baseUrl: String, itemId: String): String = "${baseUrl.trimEnd('/')}/api/vault/thumb/$itemId"

    suspend fun fetchVaultCatalog(baseUrl: String, vaultPassphrase: String): Result<List<LanCatalogItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val shareKey = ChunkedAesCrypto.deriveKeyFromPassphrase(vaultPassphrase.trim(), LanSyncServer.LAN_VAULT_SALT)
            val path = "/api/vault/catalog"
            val reqBuilder = Request.Builder()
                .url("${baseUrl.trimEnd('/')}$path")
                .withPeerAuth(baseUrl)
                .get()
            LanSyncServer.computeVaultAuthHeaders(shareKey, "GET", path).forEach { (k, v) ->
                reqBuilder.header(k, v)
            }
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 401) error("设备未完成局域网配对授权")
                if (resp.code == 403) error("对端未开启加密共享或口令错误")
                if (!resp.isSuccessful) error("获取加密列表失败 HTTP ${resp.code}")
                json.decodeFromString<List<LanCatalogItem>>(resp.body?.string().orEmpty())
            }
        }
    }

    fun buildLanVaultEncryptedStreamSpec(
        baseUrl: String,
        itemId: String,
        vaultPassphrase: String
    ): RemoteEncryptedStreamSpec {
        val shareKey = ChunkedAesCrypto.deriveKeyFromPassphrase(vaultPassphrase.trim(), LanSyncServer.LAN_VAULT_SALT)
        val path = "/api/vault/file/$itemId"
        return RemoteEncryptedStreamSpec(
            url = buildVaultFileStreamUrl(baseUrl, itemId),
            headers = authHeadersFor(baseUrl),
            secretKey = shareKey,
            dynamicHeadersProvider = { LanSyncServer.computeVaultAuthHeaders(shareKey, "GET", path) }
        )
    }

    suspend fun prepareEphemeralVaultPreviewFile(
        baseUrl: String,
        remote: LanCatalogItem,
        vaultPassphrase: String
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            require(remote.id.isNotBlank() && '/' !in remote.id && '\\' !in remote.id) {
                "对端文件 ID 无效"
            }
            val type = runCatching { MediaType.valueOf(remote.mediaType) }.getOrDefault(MediaType.PDF)
            val ext = LocalLibraryManager.defaultExtension(type)
            val dest = File(previewCacheDir, "vault_preview_${remote.id}.$ext")
            val cipherTemp = File.createTempFile("vault_enc_${remote.id}_", ".mrv", previewCacheDir)
            val shareKey = ChunkedAesCrypto.deriveKeyFromPassphrase(vaultPassphrase.trim(), LanSyncServer.LAN_VAULT_SALT)
            val path = "/api/vault/file/${remote.id}"
            try {
                val reqBuilder = Request.Builder()
                    .url(buildVaultFileStreamUrl(baseUrl, remote.id))
                    .withPeerAuth(baseUrl)
                    .get()
                LanSyncServer.computeVaultAuthHeaders(shareKey, "GET", path).forEach { (k, v) ->
                    reqBuilder.header(k, v)
                }
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 401) error("设备未完成局域网配对授权")
                    if (resp.code == 403) error("加密口令错误")
                    if (!resp.isSuccessful) error("预览拉取失败 HTTP ${resp.code}")
                    resp.body?.byteStream()?.use { input ->
                        FileOutputStream(cipherTemp).use { out -> input.copyTo(out, 64 * 1024) }
                    } ?: error("空响应")
                }
                FileOutputStream(dest).use { out ->
                    ChunkedAesCrypto.decryptFileToStream(cipherTemp, out, shareKey)
                }
            } finally {
                cipherTemp.delete()
            }
            dest
        }
    }

    suspend fun fetchDeviceInfo(baseUrl: String, includeAuth: Boolean = true): Result<LanDeviceInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url("${baseUrl.trimEnd('/')}/api/info")
                .apply { if (includeAuth) withPeerAuth(baseUrl) }.get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("连接失败 HTTP ${resp.code}")
                json.decodeFromString<LanDeviceInfo>(resp.body?.string().orEmpty())
            }
        }
    }

    suspend fun fetchCatalog(baseUrl: String): Result<List<LanCatalogItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url("${baseUrl.trimEnd('/')}/api/catalog").withPeerAuth(baseUrl).get().build()
            val items = client.newCall(req).execute().use { resp ->
                if (resp.code == 401) error("设备未配对或令牌已失效，请重新输入配对码连接")
                if (!resp.isSuccessful) error("获取目录失败 HTTP ${resp.code}")
                json.decodeFromString<List<LanCatalogItem>>(resp.body?.string().orEmpty())
            }
            // Best-effort flush any queued offline progress updates for this peer
            val matchedDeviceId = _savedRepositories.value
                .firstOrNull { it.baseUrl.equals(baseUrl.trimEnd('/'), ignoreCase = true) }
                ?.deviceId
                .orEmpty()
            scope.launch { flushPendingProgress(baseUrl, matchedDeviceId) }
            items
        }
    }

    suspend fun fetchPeerLatestHandoff(baseUrl: String): Result<LanHandoffItem?> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url("${baseUrl.trimEnd('/')}/api/handoff/latest").withPeerAuth(baseUrl).get().build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 204 || resp.code == 404) return@use null
                if (!resp.isSuccessful) error("获取跨设备接力失败 HTTP ${resp.code}")
                val raw = resp.body?.string().orEmpty().trim()
                if (raw.isBlank() || raw == "null" || raw == "{}") return@use null
                runCatching { json.decodeFromString<LanHandoffResponse>(raw).item }
                    .getOrNull()
                    ?: runCatching { json.decodeFromString<LanHandoffItem>(raw) }.getOrNull()
            }
        }
    }

    suspend fun fetchBookmarks(baseUrl: String, itemId: String): List<LanBookmarkDto> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url("${baseUrl.trimEnd('/')}/api/bookmarks/$itemId").withPeerAuth(baseUrl).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching emptyList()
                json.decodeFromString<List<LanBookmarkDto>>(resp.body?.string().orEmpty())
            }
        }.getOrDefault(emptyList())
    }

    /**
     * Mode 1 (Live Preview without saving to local bookshelf):
     * Streams non-HTTP-native formats (PDF/TXT/EPUB/Word/PPT) into an ephemeral cache file
     * that is deleted immediately on reader exit. (Videos & Images stream directly via HTTP without calling this!)
     */
    suspend fun prepareEphemeralPreviewFile(
        baseUrl: String,
        remote: LanCatalogItem,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            require(remote.id.isNotBlank() && '/' !in remote.id && '\\' !in remote.id) {
                "对端文件 ID 无效"
            }
            val type = MediaType.fromWireName(remote.mediaType)
            val ext = LocalLibraryManager.defaultExtension(type)
            val dest = File(previewCacheDir, "preview_${remote.id}.$ext")
            downloadUrlToFile(buildFileStreamUrl(baseUrl, remote.id), dest, remote.fileSizeBytes,
                onProgress, remote.contentFingerprint)
            dest
        }
    }

    fun wipePreviewCache() {
        runCatching {
            previewCacheDir.listFiles()?.forEach { it.delete() }
        }
    }

    /**
     * Mode 2 (Save to Local WITH Reading Progress, Bookmarks, and Folder Classification):
     * Deduplicates against existing local books; downloads file if absent, preserves folderTag,
     * reading position/progress/timestamp, and merges remote bookmarks.
     */
    suspend fun saveItemToLocalWithProgress(
        baseUrl: String,
        remote: LanCatalogItem,
        preloadedBookmarks: List<LanBookmarkDto>? = null,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<LibraryItemEntity> = withContext(Dispatchers.IO) {
        runCatching {
            require(remote.id.isNotBlank() && '/' !in remote.id && '\\' !in remote.id) {
                "对端文件 ID 无效"
            }
            val type = MediaType.fromWireName(remote.mediaType)
            val dao = database.libraryDao()

            val sameId = dao.getById(remote.id)
            val existing = sameId?.takeIf {
                !it.isPrivate && (remote.contentFingerprint.isEmpty() ||
                    fingerprints.matches(it, remote.contentFingerprint, remote.title, remote.mediaType, remote.fileSizeBytes))
            }
                ?: dao.getAllPublicSnapshot().firstOrNull {
                    fingerprints.matches(it, remote.contentFingerprint, remote.title, remote.mediaType, remote.fileSizeBytes)
                }

            val localEntity = if (existing != null && File(existing.filePath).exists()) {
                // Already local: merge folder & reading progress without re-downloading!
                if (remote.lastOpenedAt >= existing.lastOpenedAt) {
                    dao.updateProgress(
                        id = existing.id,
                        position = remote.lastPosition,
                        total = remote.totalUnits,
                        progress = remote.progress,
                        openedAt = remote.lastOpenedAt
                    )
                    existing.copy(
                        lastPosition = remote.lastPosition,
                        totalUnits = remote.totalUnits,
                        progress = remote.progress,
                        lastOpenedAt = remote.lastOpenedAt
                    )
                } else existing
            } else {
                val ext = LocalLibraryManager.defaultExtension(type)
                val localId = existing?.id ?: if (sameId == null) remote.id else UUID.randomUUID().toString()
                val destFile = File(libraryManager.libraryDir, "$localId.$ext")
                downloadUrlToFile(buildFileStreamUrl(baseUrl, remote.id), destFile, remote.fileSizeBytes,
                    onProgress, remote.contentFingerprint)

                val folder = remote.folderTag.ifBlank { "局域网同步" }
                libraryManager.createFolder(folder)
                val registered = libraryManager.registerLocalFile(
                    file = destFile,
                    title = remote.title,
                    mediaType = type,
                    folderTag = folder,
                    isPrivate = false,
                    id = localId
                )
                // Restore exact reading position, totalUnits, progress & lastOpenedAt from peer!
                dao.updateProgress(
                    id = registered.id,
                    position = remote.lastPosition,
                    total = if (remote.totalUnits > 0L) remote.totalUnits else registered.totalUnits,
                    progress = remote.progress,
                    openedAt = remote.lastOpenedAt
                )
                registered.copy(
                    lastPosition = remote.lastPosition,
                    totalUnits = if (remote.totalUnits > 0L) remote.totalUnits else registered.totalUnits,
                    progress = remote.progress,
                    lastOpenedAt = remote.lastOpenedAt
                )
            }

            // Sync all bookmarks for this item (deduplicated by label + position)
            val remoteBookmarks = preloadedBookmarks?.takeIf { it.isNotEmpty() } ?: fetchBookmarks(baseUrl, remote.id)
            if (remoteBookmarks.isNotEmpty()) {
                val existingBms = database.bookmarkDao().getForItemSnapshot(localEntity.id)
                    .map { it.label to it.position }
                    .toMutableSet()
                for (bm in remoteBookmarks) {
                    if (existingBms.add(bm.label to bm.position)) {
                        database.bookmarkDao().insert(
                            BookmarkEntity(
                                itemId = localEntity.id,
                                label = bm.label,
                                position = bm.position,
                                excerpt = bm.excerpt,
                                note = bm.note,
                                createdAt = bm.createdAt
                            )
                        )
                    }
                }
            }

            localEntity
        }
    }

    /**
     * Streams a local phone/tablet file (even 4GB+ videos or 1GB PDFs) directly to the PC Companion
     * storage host (`POST /api/upload`) using constant 64KB RAM, preserving reading progress, folder tag, and bookmarks!
     * Optionally deletes the local copy afterwards (`offloadAndFreeLocalSpace = true`) to reclaim phone storage.
     */
    suspend fun uploadItemToPcHost(
        baseUrl: String,
        item: LibraryItemEntity,
        offloadAndFreeLocalSpace: Boolean = false,
        onProgress: (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(item.filePath)
            require(file.exists()) { "本地文件不存在" }
            val totalBytes = file.length()
            val ext = LocalLibraryManager.defaultExtension(item.resolvedType())
            val safeFileName = "${item.title}.$ext"

            val localBookmarks = database.bookmarkDao().getForItemSnapshot(item.id)
                .map { LanBookmarkDto(it.label, it.position, it.excerpt, it.note, it.createdAt) }
            val transferContext = currentCoroutineContext()

            // If connected via Reverse Bridge (Windows Firewall blocks direct Phone -> PC),
            // send a tiny pull command over the Bridge so PC streams GET /api/file/{id} directly from this phone at full LAN speed!
            if (isBridgeUrl(baseUrl)) {
                onProgress(0L, totalBytes)
                val payload = json.encodeToString(
                    PcPullItemRequest(
                        itemId = item.id,
                        fileName = safeFileName,
                        title = item.title,
                        folderTag = item.folderTag,
                        mediaType = item.mediaType,
                        fileSizeBytes = totalBytes,
                        lastPosition = item.lastPosition,
                        totalUnits = item.totalUnits,
                        progress = item.progress,
                        lastOpenedAt = item.lastOpenedAt,
                        bookmarks = localBookmarks
                    )
                )
                val pullReq = Request.Builder()
                    .url("${baseUrl.trimEnd('/')}/api/lan/pull-item")
                    .withPeerAuth(baseUrl)
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                val pullClient = client.newBuilder()
                    .readTimeout(30, TimeUnit.MINUTES)
                    .writeTimeout(60, TimeUnit.SECONDS)
                    .build()
                pullClient.newCall(pullReq).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        error("电脑端反向拉取失败 HTTP ${resp.code}: ${resp.body?.string()?.take(120)}")
                    }
                    val receipt = json.decodeFromString<PcUploadReceipt>(resp.body?.string().orEmpty())
                    check(receipt.ok && receipt.savedBytes == totalBytes) { "电脑端未确认完整接收文件" }
                }
                onProgress(totalBytes, totalBytes)
                transferContext.ensureActive()
                return@runCatching if (offloadAndFreeLocalSpace) {
                    libraryManager.deleteItem(item)
                    "已通过反向桥接转存「${item.title}」至电脑并释放 ${LocalLibraryManager.formatBytes(totalBytes)} 手机空间"
                } else {
                    "已通过反向桥接备份「${item.title}」(${LocalLibraryManager.formatBytes(totalBytes)}) 至电脑书架"
                }
            }

            val bmEncoded = if (localBookmarks.isNotEmpty()) {
                URLEncoder.encode(json.encodeToString(localBookmarks), "UTF-8")
            } else ""
            val hostSupportsMetadata = (fetchDeviceInfo(baseUrl).getOrThrow().metadataSyncVersion >= 1)
            val fingerprint = fingerprints.of(file)
            val resumable = hostSupportsMetadata && fingerprint.isNotEmpty() && totalBytes > 0
            val transferId = UUID.nameUUIDFromBytes("$localDeviceId|${item.id}|$fingerprint".toByteArray()).toString()
            val separateBookmarks = bmEncoded.length >= 4096
            require(!separateBookmarks || hostSupportsMetadata) {
                "电脑端版本不支持传输这些书签，请更新桌面端后重试"
            }

            fun streamingBody(start: Long, length: Long) = object : RequestBody() {
                override fun contentType() = "application/octet-stream".toMediaType()
                override fun contentLength(): Long = length
                override fun writeTo(sink: BufferedSink) {
                    RandomAccessFile(file, "r").use { input ->
                        input.seek(start)
                        val buf = ByteArray(64 * 1024)
                        var sent = start
                        var lastReport = start
                        while (sent - start < length) {
                            transferContext.ensureActive()
                            val n = input.read(buf, 0, minOf(buf.size.toLong(), length - (sent - start)).toInt())
                            if (n <= 0) error("上传时本机文件已变化")
                            sink.write(buf, 0, n)
                            sent += n
                            if (sent - lastReport >= 1024 * 1024 || sent == totalBytes) {
                                onProgress(sent, totalBytes)
                                lastReport = sent
                            }
                        }
                        sink.flush()
                    }
                }
            }

            fun request() = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/api/upload")
                .withPeerAuth(baseUrl)
                .header("X-File-Name", URLEncoder.encode(safeFileName, "UTF-8"))
                .header("X-Title", URLEncoder.encode(item.title, "UTF-8"))
                .header("X-Folder-Tag", URLEncoder.encode(item.folderTag, "UTF-8"))
                .header("X-Media-Type", item.mediaType)
                .header("X-Last-Position", item.lastPosition.toString())
                .header("X-Total-Units", item.totalUnits.toString())
                .header("X-Progress", item.progress.toString())
                .header("X-Last-Opened-At", item.lastOpenedAt.toString())
                .apply {
                    if (bmEncoded.isNotEmpty() && !separateBookmarks) header("X-Bookmarks-Json", bmEncoded)
                    if (fingerprint.isNotEmpty()) header("X-Content-Fingerprint", fingerprint)
                }

            // Use a dedicated extended write-timeout client for multi-GB LAN uploads
            val uploadClient = client.newBuilder()
                .writeTimeout(30, TimeUnit.MINUTES)
                .readTimeout(5, TimeUnit.MINUTES)
                .build()

            var offset = 0L
            var receipt: PcUploadReceipt
            do {
                transferContext.ensureActive()
                val length = when {
                    !resumable -> totalBytes
                    offset == 0L -> 1L
                    else -> minOf(8L * 1024 * 1024, totalBytes - offset)
                }
                val req = request().post(streamingBody(offset, length))
                if (resumable) {
                    req.header("Content-Range", "bytes $offset-${offset + length - 1}/$totalBytes")
                    req.header("X-MyReader-Transfer-Id", transferId)
                }
                receipt = uploadClient.newCall(req.build()).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        error("电脑端接收失败 HTTP ${response.code}: ${body.take(120)}")
                    }
                    json.decodeFromString<PcUploadReceipt>(body)
                }
                check(receipt.ok && receipt.savedBytes in (offset + length)..totalBytes) { "电脑端确认的续传位置无效" }
                offset = receipt.savedBytes
                onProgress(offset, totalBytes)
            } while (offset < totalBytes)
            check(receipt.complete && receipt.savedBytes == totalBytes) { "电脑端未确认完整接收文件" }
            if (separateBookmarks) {
                check(receipt.id.isNotBlank()) { "电脑端没有返回书籍 ID，无法确认书签已保存" }
                val marks = fetchBookmarks(baseUrl, receipt.id).toSet() + localBookmarks
                val metadata = LanItemMetadata(
                    receipt.id, System.currentTimeMillis(), contentFingerprint = fingerprint, bookmarks = marks.toList()
                )
                val req = Request.Builder().url("${baseUrl.trimEnd('/')}/api/metadata/${receipt.id}")
                    .withPeerAuth(baseUrl)
                    .post(Json.encodeToString(metadata).toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                uploadClient.newCall(req).execute().use { response ->
                    val accepted = response.isSuccessful && response.body?.string()?.let {
                        json.parseToJsonElement(it).jsonObject["updated"]?.jsonPrimitive?.booleanOrNull
                    } == true
                    check(accepted || fetchBookmarks(baseUrl, receipt.id).containsAll(localBookmarks)) {
                        "文件已上传，书签未保存；请重试转存"
                    }
                }
            }
            transferContext.ensureActive()

            if (offloadAndFreeLocalSpace) {
                libraryManager.deleteItem(item)
                "已转存「${item.title}」至电脑并释放 ${LocalLibraryManager.formatBytes(totalBytes)} 手机空间"
            } else {
                "已备份「${item.title}」(${LocalLibraryManager.formatBytes(totalBytes)}) 至电脑存储"
            }
        }
    }

    private val pendingQueueLock = Any()

    private fun loadPendingProgressQueueLocked(): MutableList<PendingLanProgressEntry> {
        val raw = runCatching { repoPrefs.getString("pending_progress_queue_json", null) }.getOrNull()
            ?: return mutableListOf()
        return runCatching { json.decodeFromString<List<PendingLanProgressEntry>>(raw).toMutableList() }
            .getOrElse { mutableListOf() }
    }

    private fun savePendingProgressQueueLocked(list: List<PendingLanProgressEntry>) {
        val capped = list.sortedByDescending { it.queuedAt }.take(64)
        runCatching {
            repoPrefs.edit().putString("pending_progress_queue_json", json.encodeToString(capped)).apply()
        }
    }

    private fun enqueuePendingProgress(baseUrl: String, deviceId: String, update: LanProgressUpdate) {
        synchronized(pendingQueueLock) {
            val queue = loadPendingProgressQueueLocked()
            val normalizedUrl = baseUrl.trimEnd('/')
            queue.removeAll { entry ->
                entry.update.itemId == update.itemId && (
                    (deviceId.isNotBlank() && entry.deviceId.equals(deviceId, ignoreCase = true)) ||
                        entry.baseUrl.equals(normalizedUrl, ignoreCase = true)
                    )
            }
            queue.add(
                PendingLanProgressEntry(
                    baseUrl = normalizedUrl,
                    deviceId = deviceId,
                    update = update,
                    queuedAt = System.currentTimeMillis()
                )
            )
            savePendingProgressQueueLocked(queue)
        }
    }

    /**
     * Pushes a single reading progress update back to the remote LAN host.
     */
    suspend fun pushProgressToHost(baseUrl: String, update: LanProgressUpdate): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val payload = json.encodeToString(update)
            val req = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/api/progress")
                .withPeerAuth(baseUrl)
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { response ->
                if (!response.isSuccessful) return@use false
                val payload = response.body?.string().orEmpty()
                json.parseToJsonElement(payload).jsonObject["updated"]?.jsonPrimitive?.booleanOrNull != false
            }
        }.getOrDefault(false)
    }

    /**
     * Pushes reading progress back to a remote peer immediately, queuing it locally for automatic retry
     * if the network is momentarily interrupted.
     */
    suspend fun pushProgressWithRetry(
        baseUrl: String,
        update: LanProgressUpdate,
        deviceId: String = ""
    ): Boolean = withContext(Dispatchers.IO) {
        val resolvedUrl = findRepositoryByDeviceId(deviceId)?.baseUrl ?: baseUrl
        val ok = pushProgressToHost(resolvedUrl, update)
        if (!ok) {
            enqueuePendingProgress(resolvedUrl, deviceId, update)
        }
        ok
    }

    /**
     * Flushes any queued offline remote progress updates matching the given peer URL or deviceId.
     */
    suspend fun flushPendingProgress(baseUrl: String, deviceId: String = ""): Int = withContext(Dispatchers.IO) {
        val normalizedUrl = baseUrl.trimEnd('/')
        val candidates = synchronized(pendingQueueLock) {
            loadPendingProgressQueueLocked().filter { entry ->
                (deviceId.isNotBlank() && entry.deviceId.equals(deviceId, ignoreCase = true)) ||
                    entry.baseUrl.equals(normalizedUrl, ignoreCase = true)
            }
        }
        if (candidates.isEmpty()) return@withContext 0
        val succeeded = mutableListOf<PendingLanProgressEntry>()
        for (entry in candidates) {
            if (pushProgressToHost(normalizedUrl, entry.update)) {
                succeeded.add(entry)
            }
        }
        if (succeeded.isNotEmpty()) {
            synchronized(pendingQueueLock) {
                val queue = loadPendingProgressQueueLocked()
                for (done in succeeded) {
                    queue.removeAll {
                        it.update.itemId == done.update.itemId && it.queuedAt <= done.queuedAt &&
                            (it.baseUrl == done.baseUrl || (done.deviceId.isNotBlank() && it.deviceId == done.deviceId))
                    }
                }
                savePendingProgressQueueLocked(queue)
            }
        }
        succeeded.size
    }

    /**
     * Bidirectional reading progress sync between local library and remote LAN host
     * (compares `lastOpenedAt` timestamps per matching book).
     */
    var preferFurthestProgress: Boolean
        get() = runCatching { repoPrefs.getBoolean("prefer_furthest_progress", false) }.getOrDefault(false)
        set(value) { repoPrefs.edit().putBoolean("prefer_furthest_progress", value).apply() }

    var lastSyncConflict: String
        get() = runCatching { repoPrefs.getString("last_sync_conflict", "").orEmpty() }.getOrDefault("")
        private set(value) { repoPrefs.edit().putString("last_sync_conflict", value).apply() }

    private var automaticSync: Job? = null

    fun startAutomaticSync() {
        if (automaticSync?.isActive == true) return
        automaticSync = scope.launch {
            while (isActive) {
                for (repo in savedRepositories.value) {
                    if (repo.authToken.isBlank() || repo.deviceId.isBlank()) continue
                    val info = fetchDeviceInfo(repo.baseUrl).getOrNull()
                    if (info?.deviceId != repo.deviceId) continue
                    flushPendingProgress(repo.baseUrl, repo.deviceId)
                    syncProgressBidirectional(repo.baseUrl, info.metadataSyncVersion >= 1)
                    if (info.libraryStateVersion >= 1) exchangeLibraryState(repo)
                }
                delay(45_000L)
            }
        }
    }

    fun stopAutomaticSync() {
        automaticSync?.cancel()
        automaticSync = null
    }

    private suspend fun exchangeLibraryState(repo: SavedLanRepository) {
        val store = libraryState ?: return
        runCatching {
            val payload = json.encodeToString(store.snapshot(localDeviceId))
            if (payload.toByteArray().size > 2 * 1024 * 1024) return
            val request = Request.Builder().url("${repo.baseUrl.trimEnd('/')}/api/lan/library-state")
                .withPeerAuth(repo.baseUrl)
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            val peer = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return
                val source = response.body?.source() ?: return
                require(!source.request((2L * 1024 * 1024) + 1)) { "对端同步数据过大" }
                json.decodeFromString<LanLibraryState>(source.readUtf8())
            }
            store.merge(peer, repo.deviceId)
        }
    }

    suspend fun syncProgressBidirectional(baseUrl: String, hostSupportsMetadata: Boolean? = null): Result<String> =
        withContext(Dispatchers.IO) {
        syncLock.withLock { runCatching {
            val remoteCatalog = fetchCatalog(baseUrl).getOrThrow()
            val useMetadata = hostSupportsMetadata
                ?: ((fetchDeviceInfo(baseUrl).getOrNull()?.metadataSyncVersion ?: 0) >= 1)
            val localItems = database.libraryDao().getAllPublicSnapshot()
            val localById = localItems.associateBy { it.id }
            val localBySize = localItems.groupBy { it.fileSizeBytes }
            val preferFurthest = preferFurthestProgress
            var pulled = 0
            var pushed = 0

            for (remote in remoteCatalog) {
                currentCoroutineContext().ensureActive()
                val local = localById[remote.id]?.takeIf {
                    remote.contentFingerprint.isEmpty() || fingerprints.matches(
                        it, remote.contentFingerprint, remote.title, remote.mediaType, remote.fileSizeBytes
                    )
                } ?: localBySize[remote.fileSizeBytes]?.firstOrNull {
                    fingerprints.matches(it, remote.contentFingerprint, remote.title, remote.mediaType, remote.fileSizeBytes)
                } ?: continue

                val order = compareLanProgress(remote.progress, remote.lastOpenedAt,
                    local.progress, local.lastOpenedAt, preferFurthest)
                if (local.lastOpenedAt > 0 && remote.lastOpenedAt > 0 && remote.progress != local.progress &&
                    (remote.lastOpenedAt == local.lastOpenedAt ||
                        (remote.progress > local.progress) != (remote.lastOpenedAt > local.lastOpenedAt))
                ) {
                    lastSyncConflict = "${local.title} · 本机 ${(local.progress * 100).toInt()}% / 对端 " +
                        "${(remote.progress * 100).toInt()}% · 采用${if (order > 0) "对端" else "本机"}记录"
                }
                if (useMetadata) metadataSyncStore?.snapshot(local.id)
                val remoteMarks = if (!useMetadata && remote.bookmarkCount > 0) fetchBookmarks(baseUrl, remote.id) else emptyList()
                val localMarks = if (useMetadata) emptyList() else database.bookmarkDao().getForItemSnapshot(local.id)
                    .map { LanBookmarkDto(it.label, it.position, it.excerpt, it.note, it.createdAt) }
                val missingOnHost = localMarks.toSet() - remoteMarks.toSet()
                val missingLocally = remoteMarks.toSet() - localMarks.toSet()
                val remoteFolderWins = remote.lastOpenedAt > local.lastOpenedAt ||
                    (remote.lastOpenedAt == local.lastOpenedAt && remote.folderTag > local.folderTag)
                val folderDifferent = !useMetadata && remote.folderTag != local.folderTag
                if (order > 0 || missingLocally.isNotEmpty() || remoteFolderWins && folderDifferent) {
                    database.mergeLanItem(local.id, LanProgressUpdate(
                        remote.id, remote.title, remote.mediaType, remote.fileSizeBytes,
                        remote.lastPosition, remote.totalUnits, remote.progress, remote.lastOpenedAt,
                        remote.contentFingerprint, missingLocally.toList(),
                        remote.folderTag.takeUnless { useMetadata }, preferFurthest
                    ))
                    pulled++
                }
                if (order < 0 || missingOnHost.isNotEmpty() || !remoteFolderWins && folderDifferent) {
                    val current = database.libraryDao().getById(local.id) ?: continue
                    val update = LanProgressUpdate(
                        remote.id, current.title, current.mediaType, current.fileSizeBytes,
                        current.lastPosition, current.totalUnits, current.progress, current.lastOpenedAt,
                        remote.contentFingerprint, missingOnHost.toList(),
                        if (useMetadata || remoteFolderWins) null else local.folderTag, preferFurthest
                    )
                    val deviceId = savedRepositories.value.firstOrNull { it.baseUrl == baseUrl }?.deviceId.orEmpty()
                    if (pushProgressWithRetry(baseUrl, update, deviceId)) pushed++
                }
            }
            "双向进度同步完成：拉取最新 $pulled 本，推送最新 $pushed 本"
        } }
    }

    private suspend fun downloadUrlToFile(
        url: String,
        destFile: File,
        expectedTotal: Long,
        onProgress: (Long, Long) -> Unit,
        expectedFingerprint: String = ""
    ) {
        val transferContext = currentCoroutineContext()
        val destination = destFile.absoluteFile
        val lock = transferLocks[(destination.path.hashCode() and Int.MAX_VALUE) % transferLocks.size]
        lock.withLock {
        val stagingDir = File(destination.parentFile, ".transfers").apply { mkdirs() }
        val key = MessageDigest.getInstance("SHA-256")
            .digest("$url|${destination.name}|$expectedTotal|$expectedFingerprint".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val resumable = expectedFingerprint.isNotEmpty() && expectedTotal > 0
        val tempFile = if (resumable) File(stagingDir, "$key.part")
            else File.createTempFile("lan-", ".part", stagingDir)
        try {
            if (expectedTotal > 0 && tempFile.length() >= expectedTotal) tempFile.delete()
            val offset = tempFile.length()
            val request = Request.Builder().url(url).withPeerAuth(url.substringBeforeLast("/api/file/"))
                .header("Accept-Encoding", "identity")
            if (offset > 0) request.header("Range", "bytes=$offset-")
            val req = request.get().build()
            client.newCall(req).execute().use { resp ->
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
