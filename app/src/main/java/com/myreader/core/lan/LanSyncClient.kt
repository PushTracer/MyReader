package com.myreader.core.lan

import android.content.Context
import com.myreader.core.storage.BookmarkEntity
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.URL
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.TimeUnit

@Serializable
private data class PcUploadReceipt(val ok: Boolean, val savedBytes: Long = 0L)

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
    val connectedAt: Long = System.currentTimeMillis()
)

class LanSyncClient(
    private val context: Context,
    private val database: MyReaderDatabase,
    private val libraryManager: LocalLibraryManager
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val repoPrefs = context.getSharedPreferences("myreader_lan_repos", Context.MODE_PRIVATE)

    val localDeviceId: String = runCatching { repoPrefs.getString("local_device_id", null) }.getOrNull()
        ?.takeIf { it.isNotBlank() }
        ?: "android_${UUID.randomUUID().toString().take(12)}".also {
            runCatching { repoPrefs.edit().putString("local_device_id", it).apply() }
        }

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val previewCacheDir: File
        get() = File(context.cacheDir, "lan_preview").apply { mkdirs() }

    private val _discoveredPeers = MutableStateFlow<List<LanDiscoveredPeer>>(emptyList())
    val discoveredPeers: StateFlow<List<LanDiscoveredPeer>> = _discoveredPeers.asStateFlow()

    private val _savedRepositories = MutableStateFlow(loadSavedRepositories())
    val savedRepositories: StateFlow<List<SavedLanRepository>> = _savedRepositories.asStateFlow()

    private fun isBridgeUrl(url: String): Boolean = url.contains("/api/bridge/proxy/")

    private fun isSelfAddress(baseUrl: String, cachedLocalIps: Set<String>? = null): Boolean {
        if (isBridgeUrl(baseUrl)) return false
        val host = runCatching { URL(baseUrl).host }.getOrDefault("").lowercase()
        if (host.isBlank()) return false
        if (host == "127.0.0.1" || host == "localhost" || host == "::1") return true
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
        connectionMode: String = if (isBridgeUrl(baseUrl)) "BRIDGE" else "DIRECT"
    ): SavedLanRepository? {
        val normalizedUrl = normalizeBaseUrl(baseUrl)
        if ((info.deviceId.isNotBlank() && info.deviceId == localDeviceId) || isSelfAddress(normalizedUrl)) {
            return null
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
            connectedAt = System.currentTimeMillis()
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
        localServerPort: Int = LanSyncServer.DEFAULT_HTTP_PORT
    ): Result<SavedLanRepository> {
        val normalized = normalizeBaseUrl(rawHostOrUrl)
        if (isSelfAddress(normalized)) {
            return Result.failure(IllegalArgumentException("不能连接本机自身 IP，请在电脑端查看本机局域网地址"))
        }
        return fetchDeviceInfo(normalized).mapCatching { info ->
            if (info.deviceId.isNotBlank() && info.deviceId == localDeviceId) {
                error("不能连接本机自身设备，请输入电脑端显示的局域网 IP")
            }
            val saved = saveConnectedRepository(normalized, info, "DIRECT")
                ?: error("无法保存本机地址为远程仓库")
            // Best-effort reverse handshake so PC automatically adds this phone too
            scope.launch {
                sendHandshakeToPeer(normalized, localServerPort)
            }
            saved
        }
    }

    private suspend fun sendHandshakeToPeer(baseUrl: String, localServerPort: Int) = withContext(Dispatchers.IO) {
        runCatching {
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
                    candidateUrls = candidateUrls
                )
            )
            val req = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/api/handshake")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().close()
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

    fun startDiscovery() {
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
                                if (beacon.app == "MyReaderLAN") {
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
                    _discoveredPeers.value = peersMap.values.sortedByDescending { it.lastSeenAt }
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
            val req = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/api/vault/catalog")
                .header("X-Vault-Passphrase", vaultPassphrase.trim())
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 403) error("对端未开启加密共享或口令错误")
                if (!resp.isSuccessful) error("获取加密列表失败 HTTP ${resp.code}")
                json.decodeFromString<List<LanCatalogItem>>(resp.body?.string().orEmpty())
            }
        }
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
            val req = Request.Builder()
                .url(buildVaultFileStreamUrl(baseUrl, remote.id))
                .header("X-Vault-Passphrase", vaultPassphrase.trim())
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 403) error("加密口令错误")
                if (!resp.isSuccessful) error("预览拉取失败 HTTP ${resp.code}")
                resp.body?.byteStream()?.use { input ->
                    FileOutputStream(dest).use { out -> input.copyTo(out, 64 * 1024) }
                } ?: error("空响应")
            }
            dest
        }
    }

    suspend fun fetchDeviceInfo(baseUrl: String): Result<LanDeviceInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url("${baseUrl.trimEnd('/')}/api/info").get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("连接失败 HTTP ${resp.code}")
                json.decodeFromString<LanDeviceInfo>(resp.body?.string().orEmpty())
            }
        }
    }

    suspend fun fetchCatalog(baseUrl: String): Result<List<LanCatalogItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url("${baseUrl.trimEnd('/')}/api/catalog").get().build()
            val items = client.newCall(req).execute().use { resp ->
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
            val req = Request.Builder().url("${baseUrl.trimEnd('/')}/api/handoff/latest").get().build()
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
            val req = Request.Builder().url("${baseUrl.trimEnd('/')}/api/bookmarks/$itemId").get().build()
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
            downloadUrlToFile(buildFileStreamUrl(baseUrl, remote.id), dest, remote.fileSizeBytes, onProgress)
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

            // Check if already saved locally (match by ID or title + type + exact byte size)
            val existing = dao.getById(remote.id)
                ?: dao.getAllPublicSnapshot().firstOrNull {
                    it.title == remote.title && it.mediaType == remote.mediaType && it.fileSizeBytes == remote.fileSizeBytes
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
                val destFile = File(libraryManager.libraryDir, "${remote.id}.$ext")
                downloadUrlToFile(buildFileStreamUrl(baseUrl, remote.id), destFile, remote.fileSizeBytes, onProgress)

                val folder = remote.folderTag.ifBlank { "局域网同步" }
                libraryManager.createFolder(folder)
                val registered = libraryManager.registerLocalFile(
                    file = destFile,
                    title = remote.title,
                    mediaType = type,
                    folderTag = folder,
                    isPrivate = false,
                    id = remote.id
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
                val existingBms = database.bookmarkDao().getAllSnapshot()
                    .filter { it.itemId == localEntity.id }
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

            val localBookmarks = database.bookmarkDao().getAllSnapshot()
                .filter { it.itemId == item.id }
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

            val streamingBody = object : RequestBody() {
                override fun contentType() = "application/octet-stream".toMediaType()
                override fun contentLength(): Long = totalBytes
                override fun writeTo(sink: BufferedSink) {
                    FileInputStream(file).use { fis ->
                        val buf = ByteArray(64 * 1024)
                        var sent = 0L
                        var lastReport = 0L
                        while (true) {
                            transferContext.ensureActive()
                            val n = fis.read(buf)
                            if (n <= 0) break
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

            val reqBuilder = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/api/upload")
                .header("X-File-Name", URLEncoder.encode(safeFileName, "UTF-8"))
                .header("X-Title", URLEncoder.encode(item.title, "UTF-8"))
                .header("X-Folder-Tag", URLEncoder.encode(item.folderTag, "UTF-8"))
                .header("X-Media-Type", item.mediaType)
                .header("X-Last-Position", item.lastPosition.toString())
                .header("X-Total-Units", item.totalUnits.toString())
                .header("X-Progress", item.progress.toString())
                .header("X-Last-Opened-At", item.lastOpenedAt.toString())
                .post(streamingBody)

            if (bmEncoded.isNotEmpty() && bmEncoded.length < 4096) {
                reqBuilder.header("X-Bookmarks-Json", bmEncoded)
            }

            // Use a dedicated extended write-timeout client for multi-GB LAN uploads
            val uploadClient = client.newBuilder()
                .writeTimeout(30, TimeUnit.MINUTES)
                .readTimeout(5, TimeUnit.MINUTES)
                .build()

            uploadClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("电脑端接收失败 HTTP ${resp.code}: ${resp.body?.string()?.take(120)}")
                }
                val receipt = json.decodeFromString<PcUploadReceipt>(resp.body?.string().orEmpty())
                check(receipt.ok && receipt.savedBytes == totalBytes) { "电脑端未确认完整接收文件" }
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
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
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
                    queue.removeAll { it.update.itemId == done.update.itemId && it.queuedAt <= done.queuedAt }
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
    suspend fun syncProgressBidirectional(baseUrl: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val remoteCatalog = fetchCatalog(baseUrl).getOrThrow()
            val localItems = database.libraryDao().getAllPublicSnapshot()
            var pulled = 0
            var pushed = 0

            for (remote in remoteCatalog) {
                val local = localItems.firstOrNull {
                    it.id == remote.id || (it.title == remote.title && it.mediaType == remote.mediaType && it.fileSizeBytes == remote.fileSizeBytes)
                } ?: continue

                when {
                    remote.lastOpenedAt > local.lastOpenedAt -> {
                        database.libraryDao().updateProgress(
                            id = local.id,
                            position = remote.lastPosition,
                            total = remote.totalUnits,
                            progress = remote.progress,
                            openedAt = remote.lastOpenedAt
                        )
                        pulled++
                    }
                    local.lastOpenedAt > remote.lastOpenedAt -> {
                        val ok = pushProgressToHost(
                            baseUrl,
                            LanProgressUpdate(
                                itemId = remote.id,
                                title = local.title,
                                mediaType = local.mediaType,
                                fileSizeBytes = local.fileSizeBytes,
                                lastPosition = local.lastPosition,
                                totalUnits = local.totalUnits,
                                progress = local.progress,
                                lastOpenedAt = local.lastOpenedAt
                            )
                        )
                        if (ok) pushed++
                    }
                }
            }
            "双向进度同步完成：拉取最新 $pulled 本，推送最新 $pushed 本"
        }
    }

    private suspend fun downloadUrlToFile(
        url: String,
        destFile: File,
        expectedTotal: Long,
        onProgress: (Long, Long) -> Unit
    ) {
        val transferContext = currentCoroutineContext()
        val destination = destFile.absoluteFile
        val stagingDir = File(destination.parentFile, ".transfers").apply { mkdirs() }
        val tempFile = File.createTempFile("lan-", ".part", stagingDir)
        try {
            val req = Request.Builder().url(url).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("下载失败 HTTP ${resp.code}")
                val body = resp.body ?: error("空响应体")
                val total = body.contentLength().takeIf { it >= 0L } ?: expectedTotal
                var copied = 0L
                var lastReport = 0L
                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            transferContext.ensureActive()
                            val size = input.read(buffer)
                            if (size == -1) break
                            out.write(buffer, 0, size)
                            copied += size
                            if (copied - lastReport >= 1024 * 1024 || copied == total) {
                                onProgress(copied, total)
                                lastReport = copied
                            }
                        }
                    }
                }
                check(total <= 0L || copied == total) { "下载文件大小不完整" }
                if (copied != lastReport) onProgress(copied, total)
            }
            transferContext.ensureActive()
            Files.move(
                tempFile.toPath(), destination.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
            )
        } finally {
            tempFile.delete()
        }
    }
}
