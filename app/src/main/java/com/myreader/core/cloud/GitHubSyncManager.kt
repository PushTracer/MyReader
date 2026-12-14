package com.myreader.core.cloud

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.room.withTransaction
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.myreader.core.privacy.ChunkedAesCrypto
import com.myreader.core.privacy.PrivacyVaultManager
import com.myreader.core.storage.BookmarkEntity
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.SecretKey

@Serializable
data class GitHubSyncConfig(
    val token: String = "",
    val owner: String = "",
    val repo: String = "",
    val branch: String = "main",
    val proxyEndpoint: String = ""
) {
    val isConfigured: Boolean get() = token.isNotBlank() && owner.isNotBlank() && repo.isNotBlank()

    override fun toString(): String = "GitHubSyncConfig(owner=$owner, repo=$repo, branch=$branch)"
}

data class RemoteCloudFile(
    val name: String,
    val path: String,
    val size: Long,
    val downloadUrl: String,
    val assetId: Long? = null,
    val title: String? = null,
    val mediaType: String? = null
)

@Serializable
data class CloudEncryptedVaultItem(
    val id: String,
    val title: String,
    val mediaType: String,
    val fileSizeBytes: Long,
    val totalUnits: Long = 0L,
    val lastPosition: Long = 0L,
    val progress: Float = 0f,
    val hasThumb: Boolean = false,
    val uploadedAt: Long = System.currentTimeMillis(),
    val assetId: Long? = null,
    val thumbAssetId: Long? = null
)

@Serializable
data class CloudVaultManifest(
    val updatedAt: Long = System.currentTimeMillis(),
    val items: List<CloudEncryptedVaultItem> = emptyList()
)

data class RemoteEncryptedStreamSpec(
    val url: String,
    val headers: Map<String, String>,
    val secretKey: SecretKey,
    val dynamicHeadersProvider: (() -> Map<String, String>)? = null,
    val httpClient: OkHttpClient? = null
) {
    override fun toString(): String = "RemoteEncryptedStreamSpec"
}

@Serializable
private data class IndexedBook(
    val name: String,
    val title: String,
    val mediaType: String,
    val size: Long,
    val assetId: Long? = null
)

@Serializable
private data class CloudBookIndex(val books: Map<String, IndexedBook> = emptyMap())

class GitHubSyncManager(
    private val context: Context,
    private val database: MyReaderDatabase
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val baseClient = gitHubHttpClient()
    private val writes = Mutex()
    private val assetDownloads = Mutex()

    private var currentClient: Pair<GitHubSyncConfig, GitHubCloudClient>? = null

    private val _secureStorageError = MutableStateFlow<String?>(null)
    val secureStorageError: StateFlow<String?> = _secureStorageError.asStateFlow()

    @Volatile
    private var securePrefs: SharedPreferences? = openEncryptedPrefs()

    private fun openEncryptedPrefs(): SharedPreferences? = runCatching {
        val masterKey = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            context, KEYSTORE_PREFS_NAME, masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }.onSuccess {
        _secureStorageError.value = null
    }.onFailure {
        _secureStorageError.value = "GitHub 凭证加密存储异常（已禁止降级为明文存储）：${it.javaClass.simpleName}"
    }.getOrNull()

    fun resetSecureStorage(): Result<Unit> = runCatching {
        context.deleteSharedPreferences(KEYSTORE_PREFS_NAME)
        securePrefs = openEncryptedPrefs() ?: error(_secureStorageError.value ?: "无法重建 GitHub 加密凭证存储")
        forgetClient()
        clearCloudThumbCache()
    }

    fun loadConfig(): GitHubSyncConfig = runCatching {
        val prefs = securePrefs ?: return@runCatching GitHubSyncConfig()
        GitHubSyncConfig(
            token = prefs.getString("gh_token", "").orEmpty(),
            owner = prefs.getString("gh_owner", "").orEmpty(),
            repo = prefs.getString("gh_repo", "").orEmpty(),
            branch = prefs.getString("gh_branch", "main").orEmpty().ifBlank { "main" },
            proxyEndpoint = runCatching { prefs.getString("gh_proxy_endpoint", "").orEmpty() }.getOrDefault("")
        )
    }.getOrDefault(GitHubSyncConfig())

    fun saveConfig(config: GitHubSyncConfig): Result<Unit> = runCatching {
        val prefs = securePrefs ?: error("GitHub 加密凭证存储不可用")
        val previous = loadConfig()
        parseGitHubProxy(config.proxyEndpoint)
        prefs.edit()
            .putString("gh_token", config.token.trim())
            .putString("gh_owner", config.owner.trim())
            .putString("gh_repo", config.repo.trim())
            .putString("gh_branch", config.branch.trim().ifBlank { "main" })
            .putString("gh_proxy_endpoint", config.proxyEndpoint.trim())
            .apply()
        if (previous != loadConfig()) {
            forgetClient()
            clearCloudThumbCache()
        }
    }

    fun loadCloudVaultPassphrase(): String = runCatching {
        securePrefs?.getString("gh_vault_passphrase", "").orEmpty()
    }.getOrDefault("")

    fun saveCloudVaultPassphrase(passphrase: String) {
        runCatching { securePrefs?.edit()?.putString("gh_vault_passphrase", passphrase)?.apply() }
    }

    @Synchronized
    private fun cloud(config: GitHubSyncConfig = loadConfig()): GitHubCloudClient {
        require(config.isConfigured) { "请先配置 GitHub Token 与仓库信息" }
        return currentClient?.takeIf { it.first == config }?.second
            ?: GitHubCloudClient(config, baseClient).also { currentClient = config to it }
    }

    @Synchronized
    private fun forgetClient() {
        currentClient = null
    }

    private data class ThumbnailKey(
        val config: GitHubSyncConfig,
        val item: CloudEncryptedVaultItem,
        val passphraseHash: String
    )

    private val cloudThumbCache = object : LinkedHashMap<ThumbnailKey, Bitmap>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ThumbnailKey, Bitmap>) = size > 24
    }

    fun clearCloudThumbCache() {
        synchronized(cloudThumbCache) { cloudThumbCache.clear() }
    }

    suspend fun uploadPrivateItemToCloudVault(
        item: LibraryItemEntity,
        localMasterKey: SecretKey,
        cloudPassphrase: String
    ): Result<String> = ioResult {
        writes.withLock {
            val cloud = cloud()
            require(item.isPrivate) { "只能将私密文件上传到云端私密空间" }
            val id = vaultId(item.id)
            val source = File(item.filePath)
            require(source.isFile) { "本地加密文件不存在" }
            val cloudKey = cloudKey(cloudPassphrase)
            // Check the passphrase and current manifest before uploading any objects.
            val prior = readVault(cloud.readContents(VAULT_MANIFEST), cloudKey)
            val replacing = prior.items.any { it.id == id }
            val assetId = uploadVaultBlob(cloud, "vault/$id.mrv", source, localMasterKey, cloudKey, replacing)
            val thumb = item.coverPath?.let(::File)?.takeIf(File::isFile)
            val thumbAssetId = thumb?.let {
                uploadVaultBlob(cloud, "vault/$id.thumb.mrv", it, localMasterKey, cloudKey, replacing)
            }
            val entry = CloudEncryptedVaultItem(
                id, item.title, item.mediaType, item.fileSizeBytes, item.totalUnits, item.lastPosition,
                item.progress, thumb != null, System.currentTimeMillis(), assetId, thumbAssetId
            )
            editContents(cloud, VAULT_MANIFEST, "Update encrypted MyReader vault manifest") { current ->
                val latest = readVault(current, cloudKey)
                val merged = CloudVaultManifest(items = listOf(entry) + latest.items.filter { it.id != id })
                ChunkedAesCrypto.encryptBytes(json.encodeToString(merged).encodeToByteArray(), cloudKey) to Unit
            }
            clearCloudThumbCache()
            saveCloudVaultPassphrase(cloudPassphrase)
            "已加密上传「${item.title}」"
        }
    }

    private fun uploadVaultBlob(
        cloud: GitHubCloudClient,
        path: String,
        source: File,
        localKey: SecretKey,
        cloudKey: SecretKey,
        replacing: Boolean
    ): Long? {
        val length = localMrvLength(source)
        if (length > CONTENTS_FILE_LIMIT || replacing || cloud.contentsSha(path) != null) {
            return cloud.uploadAsset(streamingAssetBody(length) { output ->
                ChunkedAesCrypto.reEncryptFileToStream(source, localKey, output, cloudKey)
            }, ".mrv")
        }
        val payload = ByteArrayOutputStream(length.toInt())
        ChunkedAesCrypto.reEncryptFileToStream(source, localKey, payload, cloudKey)
        check(cloud.putContents(path, payload.toByteArray(), "Upload encrypted MyReader vault file", expectedSha = null)) {
            "云端已有同名加密文件，请重试"
        }
        return null
    }

    suspend fun listCloudEncryptedVault(cloudPassphrase: String): Result<List<CloudEncryptedVaultItem>> = ioResult {
        val items = readVault(cloud().readContents(VAULT_MANIFEST), cloudKey(cloudPassphrase)).items
        saveCloudVaultPassphrase(cloudPassphrase)
        items.map { it.copy(mediaType = MediaType.fromWireName(it.mediaType).name) }
    }

    suspend fun loadCloudDecryptedThumbnail(item: CloudEncryptedVaultItem, cloudPassphrase: String): Bitmap? = ioResult {
        if (!item.hasThumb) return@ioResult null
        val config = loadConfig()
        val cacheKey = ThumbnailKey(config, item, hash(cloudPassphrase))
        synchronized(cloudThumbCache) {
            cloudThumbCache[cacheKey]?.takeUnless { it.isRecycled }?.let { return@ioResult it }
        }
        val key = cloudKey(cloudPassphrase)
        val bitmap = downloadVaultBlob(cloud(config), item, thumb = true) { input ->
            readMrv(input, key) { plain, length ->
                require(length <= METADATA_LIMIT) { "云端封面超过大小限制" }
                val bytes = ByteArray(length.toInt()).also { DataInputStream(plain).readFully(it) }
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                options.inJustDecodeBounds = false
                options.inSampleSize = 1
                while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 512) {
                    options.inSampleSize *= 2
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            }
        }
        bitmap?.let { synchronized(cloudThumbCache) { cloudThumbCache[cacheKey] = it } }
        bitmap
    }.getOrNull()

    suspend fun checkCloudVideoRange(item: CloudEncryptedVaultItem): Result<Unit> = ioResult {
        item.assetId?.let { cloud().requireAssetRange(it) }
        Unit
    }

    fun buildCloudEncryptedStreamSpec(item: CloudEncryptedVaultItem, cloudPassphrase: String): RemoteEncryptedStreamSpec {
        val cloud = cloud()
        return RemoteEncryptedStreamSpec(
            url = (item.assetId?.let(cloud::assetUrl) ?: cloud.contentsUrl(vaultPath(item))).toString(),
            headers = cloud.authHeaders(if (item.assetId == null) RAW_ACCEPT else ASSET_ACCEPT),
            secretKey = cloudKey(cloudPassphrase),
            httpClient = cloud.videoClient(asset = item.assetId != null)
        )
    }

    suspend fun decryptCloudItemToEphemeralFile(
        item: CloudEncryptedVaultItem,
        cloudPassphrase: String,
        ephemeralDir: File
    ): Result<File> = ioResult {
        val cloud = cloud()
        val key = cloudKey(cloudPassphrase)
        val ext = LocalLibraryManager.defaultExtension(MediaType.fromWireName(item.mediaType))
        val destination = File(ephemeralDir, "cloud_${vaultId(item.id)}_${UUID.randomUUID()}.$ext")
        downloadVaultBlob(cloud, item) { input ->
            writeCloudFile(destination) { output ->
                readMrv(input, key) { plain, length -> verifyCloudLength(plain.copyTo(output), length) }
            }
        } ?: error("云端加密文件不存在")
        destination
    }

    suspend fun downloadCloudItemToLocalVault(
        item: CloudEncryptedVaultItem,
        cloudPassphrase: String,
        vaultManager: PrivacyVaultManager
    ): Result<LibraryItemEntity> = ioResult {
        writes.withLock {
            vaultManager.fileWrites.withLock {
                val cloud = cloud()
                val cloudKey = cloudKey(cloudPassphrase)
                val localKey = vaultManager.getOrCreateMasterKey()
                val id = vaultId(item.id)
                val stem = "$id-${UUID.randomUUID()}"
                val directory = vaultManager.vaultDir
                val destination = File(directory, "$stem.mrv")
                val thumbDestination = File(directory, "$stem.thumb.mrv")
                val dao = database.libraryDao()
                var committed = false
                try {
                    val plainLength = downloadVaultBlob(cloud, item) { input ->
                        writeCloudFile(destination) { rekeyCloudMrv(input, it, cloudKey, localKey) }
                    } ?: error("云端加密文件不存在")
                    val thumbPath = if (item.hasThumb) {
                        downloadVaultBlob(cloud, item, thumb = true) { input ->
                            writeCloudFile(thumbDestination) { rekeyCloudMrv(input, it, cloudKey, localKey) }
                            thumbDestination.absolutePath
                        }
                    } else null
                    currentCoroutineContext().ensureActive()
                    val (entity, previous) = database.withTransaction {
                        val old = dao.getByIdIncludingTrash(id)
                        check(old == null || old.isPrivate) { "本地书架已有相同 ID 的公开文件" }
                        val keepProgress = old != null && old.lastOpenedAt > item.uploadedAt
                        val local = LibraryItemEntity(
                            id = id, title = item.title, filePath = destination.absolutePath,
                            mediaType = MediaType.fromWireName(item.mediaType).name,
                            fileSizeBytes = plainLength, coverPath = thumbPath,
                            lastPosition = if (keepProgress) checkNotNull(old).lastPosition else item.lastPosition,
                            totalUnits = if (keepProgress) checkNotNull(old).totalUnits else item.totalUnits,
                            progress = if (keepProgress) checkNotNull(old).progress else item.progress,
                            folderTag = old?.folderTag ?: "云端私密空间",
                            isPrivate = true, createdAt = old?.createdAt ?: item.uploadedAt,
                            lastOpenedAt = if (keepProgress) checkNotNull(old).lastOpenedAt else item.uploadedAt
                        )
                        dao.upsert(local)
                        local to old
                    }
                    committed = true
                    if (previous != null) runCatching { vaultManager.removeSupersededFiles(previous) }
                    entity
                } finally {
                    if (!committed) {
                        // A cancellation can arrive just as Room commits. Preserve files referenced by the row.
                        withContext(NonCancellable) {
                            val savedPath = runCatching { dao.getByIdIncludingTrash(id)?.filePath }
                            if (savedPath.isSuccess && savedPath.getOrNull() != destination.absolutePath) {
                                destination.delete()
                                thumbDestination.delete()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun <T> downloadVaultBlob(
        cloud: GitHubCloudClient, item: CloudEncryptedVaultItem, thumb: Boolean = false,
        consume: (InputStream) -> T
    ): T? {
        val assetId = if (thumb) item.thumbAssetId else item.assetId
        val url = assetId?.let(cloud::assetUrl) ?: cloud.contentsUrl(vaultPath(item, thumb))
        return decodeVault {
            cloud.download(url, if (assetId == null) RAW_ACCEPT else ASSET_ACCEPT) { body ->
                body.byteStream().use(consume)
            }
        }
    }

    private fun readVault(entry: GitHubCloudClient.Contents?, key: SecretKey): CloudVaultManifest {
        if (entry == null) return CloudVaultManifest()
        return decodeVault {
            entry.bytes.inputStream().use { input ->
                readMrv(input, key) { plain, length ->
                    require(length <= METADATA_LIMIT) { "云端私密清单超过大小限制" }
                    val bytes = ByteArray(length.toInt()).also { DataInputStream(plain).readFully(it) }
                    json.decodeFromString<CloudVaultManifest>(bytes.decodeToString())
                }
            }
        }
    }

    private inline fun <T> decodeVault(block: () -> T): T = try {
        block()
    } catch (_: AEADBadTagException) {
        error("云端加密口令不匹配或文件已损坏")
    }

    suspend fun uploadLocalBook(item: LibraryItemEntity): Result<String> = ioResult {
        writes.withLock {
            val cloud = cloud()
            require(!item.isPrivate) { "私密文件请使用加密上传" }
            val file = File(item.filePath)
            require(file.isFile) { "本地文件不存在" }
            val length = file.length()
            val path = "books/" + file.name.replace(Regex("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]"), "_")
            val previous = readBookIndex(cloud.readContents(BOOK_INDEX)).books[path]
            val assetId = if (length > CONTENTS_FILE_LIMIT || previous?.assetId != null) {
                cloud.uploadAsset(streamingAssetBody(length) { output ->
                    file.inputStream().use { input -> verifyCloudLength(input.copyTo(output), length) }
                })
            } else {
                val bytes = ByteArray(length.toInt())
                DataInputStream(file.inputStream()).use {
                    it.readFully(bytes)
                    check(it.read() == -1) { "本地文件在上传期间发生变化" }
                }
                editContents(cloud, path, "Upload MyReader book", fetchBytes = false) { bytes to Unit }
                null
            }
            val extension = file.extension.ifBlank {
                LocalLibraryManager.defaultExtension(MediaType.fromWireName(item.mediaType))
            }
            val entry = IndexedBook("${item.title}.$extension", item.title, item.mediaType, length, assetId)
            editContents(cloud, BOOK_INDEX, "Update MyReader book index") { current ->
                val index = readBookIndex(current)
                check(assetId != null || index.books[path]?.assetId == null) { "云端文件刚被更新，请重试" }
                json.encodeToString(index.copy(books = index.books + (path to entry))).encodeToByteArray() to Unit
            }
            "已上传「${item.title}」到 GitHub 仓库"
        }
    }

    suspend fun listRemoteBooks(): Result<List<RemoteCloudFile>> = ioResult {
        val cloud = cloud()
        val indexed = readBookIndex(cloud.readContents(BOOK_INDEX)).books
        val legacy = cloud.directory("books")?.let { Json.parseToJsonElement(it.decodeToString()).jsonArray }
        val files = legacy.orEmpty().mapNotNull { entry ->
            val obj = entry.jsonObject
            if (obj["type"]?.jsonPrimitive?.content != "file") return@mapNotNull null
            val path = obj.requiredString("path")
            val indexedBook = indexed[path]
            if (indexedBook?.assetId != null) return@mapNotNull null
            RemoteCloudFile(
                indexedBook?.name ?: obj.requiredString("name"), path, obj.requiredString("size").toLong(),
                cloud.contentsUrl(path).toString(), title = indexedBook?.title, mediaType = indexedBook?.mediaType
            )
        }
        val assets = indexed.mapNotNull { (path, book) ->
            book.assetId?.let { RemoteCloudFile(book.name, path, book.size, cloud.assetUrl(it).toString(), it, book.title, book.mediaType) }
        }
        (files + assets).sortedBy { it.name }
    }

    suspend fun downloadRemoteFile(remote: RemoteCloudFile, destFile: File): Result<File> = ioResult {
        val config = loadConfig()
        val cloud = cloud(config)
        val job = currentCoroutineContext()
        require(remote.size in 0..RELEASE_FILE_LIMIT) { "无效的 GitHub 文件大小" }
        val assetId = remote.assetId
        if (assetId == null) {
            cloud.download(cloud.contentsUrl(remote.path), RAW_ACCEPT) { body ->
                writeCloudFile(destFile) { out ->
                    body.byteStream().use { input -> copyCloudBytes(input, out, remote.size) { job.ensureActive() } }
                }
            } ?: error("云端文件不存在")
        } else {
            assetDownloads.withLock {
                require(assetId > 0) { "无效的 GitHub 资产 ID" }
                val parent = checkNotNull(destFile.absoluteFile.parentFile)
                check(parent.isDirectory || parent.mkdirs()) { "无法创建下载目录" }
                val scope = hash("${config.owner.lowercase()}/${config.repo.lowercase()}").take(16)
                val partial = File(parent, ".myreader-$scope-$assetId-${remote.size}.part")
                val partialPath = partial.toPath()
                check(!Files.exists(partialPath, NOFOLLOW_LINKS) || Files.isRegularFile(partialPath, NOFOLLOW_LINKS)) {
                    "无效的下载缓存文件"
                }
                val start = partial.length()
                if (start > remote.size && !partial.delete()) error("无法清除无效的下载缓存")
                val resumeAt = partial.length()
                if (!partial.exists() || resumeAt < remote.size) {
                    val complete = cloud.downloadAsset(assetId, resumeAt, remote.size) { body, offset ->
                        try {
                            val mode = if (offset > 0) StandardOpenOption.APPEND else StandardOpenOption.TRUNCATE_EXISTING
                            Files.newOutputStream(partialPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, mode, NOFOLLOW_LINKS).use { out ->
                                body.byteStream().use { input ->
                                    copyCloudBytes(input, out, remote.size - offset) { job.ensureActive() }
                                }
                            }
                        } catch (failure: Exception) {
                            // Keep an incomplete prefix for Range. A full-length failed response is ambiguous.
                            if (partial.length() >= remote.size) partial.delete()
                            throw failure
                        }
                        true
                    }
                    if (complete == null) {
                        partial.delete()
                        error("云端文件不存在")
                    }
                }
                job.ensureActive()
                commitCloudFile(partial, destFile)
            }
        }
        destFile
    }

    private fun readBookIndex(contents: GitHubCloudClient.Contents?): CloudBookIndex =
        contents?.let { json.decodeFromString<CloudBookIndex>(it.bytes.decodeToString()) } ?: CloudBookIndex()

    suspend fun syncReadingProgress(): Result<String> = ioResult {
        writes.withLock {
            val config = loadConfig()
            val cloud = cloud(config)
            val baselineKey = "gh_folders_" + hash("${config.owner.lowercase()}/${config.repo.lowercase()}/${config.branch}")
            val baseline = runCatching {
                json.decodeFromString<Map<String, String>>(securePrefs?.getString(baselineKey, "{}") ?: "{}")
            }.getOrDefault(emptyMap())
            val snapshot = database.withTransaction { localPublicMetadata() }
            val now = System.currentTimeMillis()
            val merged = editContents(cloud, "myreader-sync.json", "Sync MyReader metadata") { current ->
                val remote = current?.let { json.decodeFromString<SyncManifest>(it.bytes.decodeToString()) }
                    ?: SyncManifest(updatedAt = 0L)
                val remoteByBook = remote.records.groupBy { it.book }
                val records = snapshot.items.map { (book, item) ->
                    val latestCategory = remoteByBook[book].orEmpty().filter { it.folderTag != null }
                        .maxByOrNull { it.folderUpdatedAt ?: 0L }
                    val (folder, folderTime) = categoryChange(item.folderTag, baseline[item.id], latestCategory, now)
                    item.progressRecord().copy(folderTag = folder, folderUpdatedAt = folderTime)
                }
                val result = mergeCloudMetadata(remote, SyncManifest(records = records, bookmarks = snapshot.bookmarks), now)
                val bytes = if (result == remote) null else json.encodeToString(result).encodeToByteArray()
                bytes to result
            }
            val syncedFolders = database.withTransaction { applyCloudMetadata(snapshot, merged) }
            if (loadConfig() == config) {
                runCatching { securePrefs?.edit()?.putString(baselineKey, json.encodeToString(syncedFolders))?.apply() }
            }
            "已双向同步 ${merged.records.size} 条阅读进度和 ${merged.bookmarks.size} 条书签"
        }
    }

    private data class LocalMetadata(
        val items: Map<CloudBookKey, LibraryItemEntity>,
        val bookmarks: List<SyncBookmarkRecord>
    )

    private suspend fun localPublicMetadata(): LocalMetadata {
        val items = database.libraryDao().getAllPublicSnapshot()
            .groupBy { cloudBookKey(it.title, it.mediaType) }
            .mapNotNull { (key, matches) -> matches.singleOrNull()?.let { key to it } }
            .toMap()
        val byId = items.values.associateBy { it.id }
        val bookmarks = database.bookmarkDao().getAllSnapshot().mapNotNull { bookmark ->
            byId[bookmark.itemId]?.let { item ->
                SyncBookmarkRecord(
                    item.title, item.resolvedType().name, bookmark.label, bookmark.position,
                    bookmark.excerpt, bookmark.note, bookmark.createdAt
                )
            }
        }
        return LocalMetadata(items, bookmarks)
    }

    private suspend fun applyCloudMetadata(snapshot: LocalMetadata, merged: SyncManifest): Map<String, String> {
        val latestLocal = localPublicMetadata()
        val folders = mutableMapOf<String, String>()
        val library = database.libraryDao()
        val byBook = merged.records.associateBy { it.book }
        for ((key, item) in latestLocal.items) {
            val record = byBook[key] ?: continue
            val local = item.progressRecord()
            if (record.lastOpenedAt > 0 && cloudProgressOrder.compare(local, record) < 0) {
                library.updateProgress(item.id, record.lastPosition, record.totalUnits, record.progress, record.lastOpenedAt)
            }
            val previous = snapshot.items[key]?.takeIf { it.id == item.id }
            if (previous != null) {
                if (item.folderTag == previous.folderTag) {
                    val folder = record.folderTag ?: item.folderTag
                    if (folder != item.folderTag) library.updateFolder(item.id, folder)
                    folders[item.id] = folder
                } else {
                    folders[item.id] = previous.folderTag
                }
            }
        }
        val seen = latestLocal.bookmarks.toMutableSet()
        val bookmarks = database.bookmarkDao()
        for (bookmark in merged.bookmarks) {
            val item = latestLocal.items[bookmark.book] ?: continue
            if (seen.add(bookmark)) {
                bookmarks.insert(BookmarkEntity(
                    itemId = item.id, label = bookmark.label, position = bookmark.position,
                    excerpt = bookmark.excerpt, note = bookmark.note, createdAt = bookmark.createdAt
                ))
            }
        }
        return folders
    }

    private fun LibraryItemEntity.progressRecord() = SyncProgressRecord(
        title, resolvedType().name, lastPosition, totalUnits, progress,
        if (lastPosition == 0L && progress == 0f && lastOpenedAt - createdAt in 0L..1000L) 0L else lastOpenedAt
    )

    private suspend fun <T> editContents(
        cloud: GitHubCloudClient,
        path: String,
        message: String,
        fetchBytes: Boolean = true,
        edit: (GitHubCloudClient.Contents?) -> Pair<ByteArray?, T>
    ): T {
        repeat(4) {
            currentCoroutineContext().ensureActive()
            val current = if (fetchBytes) cloud.readContents(path)
                else cloud.contentsSha(path)?.let { GitHubCloudClient.Contents(it, byteArrayOf()) }
            val (bytes, result) = edit(current)
            if (bytes == null || cloud.putContents(path, bytes, message, current?.sha)) return result
        }
        error("GitHub 清单更新冲突，请重试")
    }

    private fun vaultPath(item: CloudEncryptedVaultItem, thumb: Boolean = false): String =
        "vault/${vaultId(item.id)}" + if (thumb) ".thumb.mrv" else ".mrv"

    private fun vaultId(id: String): String {
        require(id.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))) { "无效的云端私密文件 ID" }
        return id
    }

    private fun cloudKey(passphrase: String): SecretKey {
        require(passphrase.length >= 4) { "请输入至少 4 位的云端加密口令" }
        return ChunkedAesCrypto.deriveKeyFromPassphrase(passphrase)
    }

    private fun hash(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).joinToString("") { "%02x".format(it) }

    private suspend fun <T> ioResult(block: suspend () -> T): Result<T> = withContext(Dispatchers.IO) {
        runCatching { block() }.onFailure { if (it is CancellationException) throw it }
    }

    private companion object {
        const val KEYSTORE_PREFS_NAME = "myreader_github_secure_prefs"
        const val BOOK_INDEX = "myreader-books.json"
        const val VAULT_MANIFEST = "vault/manifest.mrv"
    }
}
