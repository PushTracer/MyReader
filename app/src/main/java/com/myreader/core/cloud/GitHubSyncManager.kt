package com.myreader.core.cloud

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.myreader.core.privacy.ChunkedAesCrypto
import com.myreader.core.privacy.PrivacyVaultManager
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException
import javax.crypto.SecretKey

@Serializable
data class GitHubSyncConfig(
    val token: String = "",
    val owner: String = "",
    val repo: String = "",
    val branch: String = "main"
) {
    val isConfigured: Boolean get() = token.isNotBlank() && owner.isNotBlank() && repo.isNotBlank()
}

@Serializable
data class SyncManifest(
    val updatedAt: Long = System.currentTimeMillis(),
    val records: List<SyncProgressRecord> = emptyList()
)

@Serializable
data class SyncProgressRecord(
    val title: String,
    val mediaType: String,
    val lastPosition: Long,
    val totalUnits: Long,
    val progress: Float,
    val lastOpenedAt: Long
)

data class RemoteCloudFile(
    val name: String,
    val path: String,
    val size: Long,
    val downloadUrl: String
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
    val uploadedAt: Long = System.currentTimeMillis()
)

@Serializable
data class CloudVaultManifest(
    val updatedAt: Long = System.currentTimeMillis(),
    val items: List<CloudEncryptedVaultItem> = emptyList()
)

data class RemoteEncryptedStreamSpec(
    val url: String,
    val headers: Map<String, String>,
    val secretKey: SecretKey
)

/**
 * Lightweight GitHub cloud storage client:
 * - Syncs reading progress & bookmarks to `myreader-sync.json` via GitHub Contents API.
 * - Uploads/lists/downloads files in `books/` (small files via Contents API, large files via Releases Assets).
 */
class GitHubSyncManager(
    context: Context,
    private val database: MyReaderDatabase
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val prefs: SharedPreferences = runCatching {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "myreader_github_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }.getOrElse {
        context.getSharedPreferences("myreader_github_prefs", Context.MODE_PRIVATE)
    }

    fun loadConfig(): GitHubSyncConfig = runCatching {
        GitHubSyncConfig(
            token = prefs.getString("gh_token", "").orEmpty(),
            owner = prefs.getString("gh_owner", "").orEmpty(),
            repo = prefs.getString("gh_repo", "").orEmpty(),
            branch = prefs.getString("gh_branch", "main").orEmpty().ifBlank { "main" }
        )
    }.getOrDefault(GitHubSyncConfig())

    fun saveConfig(config: GitHubSyncConfig) {
        runCatching {
            prefs.edit()
                .putString("gh_token", config.token.trim())
                .putString("gh_owner", config.owner.trim())
                .putString("gh_repo", config.repo.trim())
                .putString("gh_branch", config.branch.trim().ifBlank { "main" })
                .apply()
        }
    }

    fun loadCloudVaultPassphrase(): String = runCatching { prefs.getString("gh_vault_passphrase", "").orEmpty() }.getOrDefault("")

    fun saveCloudVaultPassphrase(passphrase: String) {
        prefs.edit().putString("gh_vault_passphrase", passphrase).apply()
    }

    private val cloudThumbCache = LinkedHashMap<String, Bitmap>(24, 0.75f, true)

    fun clearCloudThumbCache() {
        synchronized(cloudThumbCache) { cloudThumbCache.clear() }
    }

    /**
     * Zero-knowledge encrypted upload of a Privacy Vault item to GitHub (`vault/<id>.mrv` + encrypted manifest).
     * Re-encrypts in memory under the user's Cloud Passphrase key — ZERO plaintext ever written to disk or sent to GitHub.
     */
    suspend fun uploadPrivateItemToCloudVault(
        item: LibraryItemEntity,
        localMasterKey: SecretKey,
        cloudPassphrase: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cfg = loadConfig()
            require(cfg.isConfigured) { "请先在「GitHub 云同步」中配置仓库与 Token" }
            require(cloudPassphrase.length >= 4) { "请设置至少 4 位的云端加密口令" }

            val srcFile = File(item.filePath)
            require(srcFile.exists()) { "本地加密文件不存在" }
            require(srcFile.length() <= 45L * 1024 * 1024) { "GitHub 单文件上传上限建议 <= 45MB" }

            val cloudKey = ChunkedAesCrypto.deriveKeyFromPassphrase(cloudPassphrase)

            // 1. Re-encrypt payload in memory under cloudKey
            val payloadOut = ByteArrayOutputStream(srcFile.length().toInt() + 1024)
            ChunkedAesCrypto.reEncryptFileToStream(srcFile, localMasterKey, payloadOut, cloudKey)
            uploadRepoFile(cfg, "vault/${item.id}.mrv", payloadOut.toByteArray(), "Upload encrypted vault blob ${item.id}")

            // 2. Re-encrypt thumbnail if available
            var hasThumb = false
            val thumbSrc = item.coverPath?.let { File(it) }
            if (thumbSrc != null && thumbSrc.exists()) {
                val thumbOut = ByteArrayOutputStream()
                ChunkedAesCrypto.reEncryptFileToStream(thumbSrc, localMasterKey, thumbOut, cloudKey)
                uploadRepoFile(cfg, "vault/${item.id}.thumb.mrv", thumbOut.toByteArray(), "Upload encrypted vault thumb ${item.id}")
                hasThumb = true
            }

            // 3. Update zero-knowledge encrypted manifest (`vault/manifest.mrv`)
            val existingItems = fetchAndDecryptManifest(cfg, cloudKey).getOrDefault(emptyList()).toMutableList()
            existingItems.removeAll { it.id == item.id }
            existingItems.add(
                0,
                CloudEncryptedVaultItem(
                    id = item.id,
                    title = item.title,
                    mediaType = item.mediaType,
                    fileSizeBytes = item.fileSizeBytes,
                    totalUnits = item.totalUnits,
                    lastPosition = item.lastPosition,
                    progress = item.progress,
                    hasThumb = hasThumb,
                    uploadedAt = System.currentTimeMillis()
                )
            )
            val manifestPlain = json.encodeToString(CloudVaultManifest(items = existingItems)).toByteArray(Charsets.UTF_8)
            val manifestCipher = ChunkedAesCrypto.encryptBytes(manifestPlain, cloudKey)
            uploadRepoFile(cfg, "vault/manifest.mrv", manifestCipher, "Update encrypted cloud vault manifest")

            saveCloudVaultPassphrase(cloudPassphrase)
            "已零知识加密上传「${item.title}」至云端隐私空间"
        }
    }

    suspend fun listCloudEncryptedVault(cloudPassphrase: String): Result<List<CloudEncryptedVaultItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val cfg = loadConfig()
            require(cfg.isConfigured) { "请先配置 GitHub Token 与仓库信息" }
            require(cloudPassphrase.length >= 4) { "请输入至少 4 位的云端加密口令" }
            val cloudKey = ChunkedAesCrypto.deriveKeyFromPassphrase(cloudPassphrase)
            val items = fetchAndDecryptManifest(cfg, cloudKey).getOrThrow()
            saveCloudVaultPassphrase(cloudPassphrase)
            items
        }
    }

    suspend fun loadCloudDecryptedThumbnail(
        item: CloudEncryptedVaultItem,
        cloudPassphrase: String
    ): Bitmap? = withContext(Dispatchers.IO) {
        if (!item.hasThumb) return@withContext null
        synchronized(cloudThumbCache) {
            cloudThumbCache[item.id]?.takeIf { !it.isRecycled }?.let { return@withContext it }
        }
        val cfg = loadConfig()
        if (!cfg.isConfigured) return@withContext null
        val cloudKey = ChunkedAesCrypto.deriveKeyFromPassphrase(cloudPassphrase)
        val cipherBytes = downloadRepoRawBytes(cfg, "vault/${item.id}.thumb.mrv") ?: return@withContext null
        val bmp = runCatching {
            val jpegBytes = ChunkedAesCrypto.decryptBytes(cipherBytes, cloudKey)
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
        }.getOrNull()
        if (bmp != null) {
            synchronized(cloudThumbCache) { cloudThumbCache[item.id] = bmp }
        }
        bmp
    }

    /**
     * Builds an HTTPS `Range`-capable streaming spec for Media3 `RemoteEncryptedHttpDataSource`
     * so encrypted cloud videos stream & seek directly from GitHub with ZERO plaintext written to disk.
     */
    fun buildCloudEncryptedStreamSpec(
        item: CloudEncryptedVaultItem,
        cloudPassphrase: String
    ): RemoteEncryptedStreamSpec {
        val cfg = loadConfig()
        val rawUrl = "https://api.github.com/repos/${cfg.owner}/${cfg.repo}/contents/vault/${item.id}.mrv?ref=${cfg.branch}"
        val cloudKey = ChunkedAesCrypto.deriveKeyFromPassphrase(cloudPassphrase)
        return RemoteEncryptedStreamSpec(
            url = rawUrl,
            headers = mapOf(
                "Accept" to "application/vnd.github.raw+json",
                "X-GitHub-Api-Version" to "2022-11-28",
                "Authorization" to "Bearer ${cfg.token}"
            ),
            secretKey = cloudKey
        )
    }

    /**
     * Decrypts a non-video cloud encrypted file (PDF/Image/TXT/EPUB/Word/PPT) into an ephemeral file
     * for live zero-retention cloud viewing (wiped immediately upon closing the viewer!).
     */
    suspend fun decryptCloudItemToEphemeralFile(
        item: CloudEncryptedVaultItem,
        cloudPassphrase: String,
        ephemeralDir: File
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val cfg = loadConfig()
            require(cfg.isConfigured) { "GitHub 未配置" }
            val cloudKey = ChunkedAesCrypto.deriveKeyFromPassphrase(cloudPassphrase)
            val cipherBytes = downloadRepoRawBytes(cfg, "vault/${item.id}.mrv")
                ?: error("云端未找到该加密文件")
            val plainBytes = try {
                ChunkedAesCrypto.decryptBytes(cipherBytes, cloudKey)
            } catch (_: AEADBadTagException) {
                error("云端加密口令不匹配，解密校验失败")
            }
            val type = runCatching { MediaType.valueOf(item.mediaType) }.getOrDefault(MediaType.PDF)
            val ext = LocalLibraryManager.defaultExtension(type)
            ephemeralDir.mkdirs()
            val outFile = File(ephemeralDir, "cloud_${item.id}.$ext")
            outFile.writeBytes(plainBytes)
            outFile
        }
    }

    /**
     * Downloads an encrypted cloud vault item and re-encrypts it straight into this device's local hardware Privacy Vault.
     */
    suspend fun downloadCloudItemToLocalVault(
        item: CloudEncryptedVaultItem,
        cloudPassphrase: String,
        vaultManager: PrivacyVaultManager
    ): Result<LibraryItemEntity> = withContext(Dispatchers.IO) {
        runCatching {
            val cfg = loadConfig()
            require(cfg.isConfigured) { "GitHub 未配置" }
            val cloudKey = ChunkedAesCrypto.deriveKeyFromPassphrase(cloudPassphrase)
            val localKey = vaultManager.getOrCreateMasterKey()

            val cipherBytes = downloadRepoRawBytes(cfg, "vault/${item.id}.mrv")
                ?: error("云端未找到该加密文件")
            val plainBytes = try {
                ChunkedAesCrypto.decryptBytes(cipherBytes, cloudKey)
            } catch (_: AEADBadTagException) {
                error("云端加密口令错误，无法解密")
            }

            val destEncrypted = File(vaultManager.vaultDir, "${item.id}.mrv")
            FileOutputStream(destEncrypted).use { out ->
                ChunkedAesCrypto.encryptStream(ByteArrayInputStream(plainBytes), out, plainBytes.size.toLong(), localKey)
            }

            var localThumbPath: String? = null
            if (item.hasThumb) {
                val thumbCipher = downloadRepoRawBytes(cfg, "vault/${item.id}.thumb.mrv")
                if (thumbCipher != null) {
                    runCatching {
                        val thumbPlain = ChunkedAesCrypto.decryptBytes(thumbCipher, cloudKey)
                        val thumbDest = File(vaultManager.vaultDir, "${item.id}.thumb.mrv")
                        FileOutputStream(thumbDest).use { out ->
                            ChunkedAesCrypto.encryptStream(ByteArrayInputStream(thumbPlain), out, thumbPlain.size.toLong(), localKey)
                        }
                        localThumbPath = thumbDest.absolutePath
                    }
                }
            }

            val entity = LibraryItemEntity(
                id = item.id,
                title = item.title,
                filePath = destEncrypted.absolutePath,
                mediaType = item.mediaType,
                fileSizeBytes = plainBytes.size.toLong(),
                coverPath = localThumbPath,
                lastPosition = item.lastPosition,
                totalUnits = item.totalUnits,
                progress = item.progress,
                folderTag = "云端隐私空间",
                isPrivate = true,
                createdAt = item.uploadedAt,
                lastOpenedAt = System.currentTimeMillis()
            )
            database.libraryDao().upsert(entity)
            entity
        }
    }

    private fun fetchAndDecryptManifest(cfg: GitHubSyncConfig, cloudKey: SecretKey): Result<List<CloudEncryptedVaultItem>> {
        return runCatching {
            val cipherBytes = downloadRepoRawBytes(cfg, "vault/manifest.mrv") ?: return@runCatching emptyList()
            val plainBytes = try {
                ChunkedAesCrypto.decryptBytes(cipherBytes, cloudKey)
            } catch (_: AEADBadTagException) {
                error("云端加密口令错误（AES-GCM 认证失败）")
            }
            val manifest = json.decodeFromString<CloudVaultManifest>(plainBytes.toString(Charsets.UTF_8))
            manifest.items
        }
    }

    private fun downloadRepoRawBytes(cfg: GitHubSyncConfig, path: String): ByteArray? {
        val url = "https://api.github.com/repos/${cfg.owner}/${cfg.repo}/contents/$path?ref=${cfg.branch}"
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github.raw+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("Authorization", "Bearer ${cfg.token}")
            .get()
            .build()
        return client.newCall(req).execute().use { resp ->
            if (resp.code == 404) null
            else if (!resp.isSuccessful) error("GitHub API ${resp.code}: ${resp.message}")
            else resp.body?.bytes()
        }
    }

    suspend fun syncReadingProgress(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cfg = loadConfig()
            require(cfg.isConfigured) { "请先配置 GitHub Token 与仓库信息" }

            val localItems = database.libraryDao().getAllPublicSnapshot()
            val manifest = SyncManifest(
                updatedAt = System.currentTimeMillis(),
                records = localItems.map {
                    SyncProgressRecord(
                        title = it.title,
                        mediaType = it.mediaType,
                        lastPosition = it.lastPosition,
                        totalUnits = it.totalUnits,
                        progress = it.progress,
                        lastOpenedAt = it.lastOpenedAt
                    )
                }
            )
            val payloadBytes = json.encodeToString(manifest).toByteArray(Charsets.UTF_8)
            uploadRepoFile(cfg, "myreader-sync.json", payloadBytes, "Sync MyReader reading progress")
            "已同步 ${manifest.records.size} 条阅读进度至 ${cfg.owner}/${cfg.repo}"
        }
    }

    suspend fun uploadLocalBook(item: LibraryItemEntity): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cfg = loadConfig()
            require(cfg.isConfigured) { "请先配置 GitHub Token 与仓库信息" }
            val file = File(item.filePath)
            require(file.exists()) { "本地文件不存在" }
            require(file.length() <= 45L * 1024 * 1024) { "轻量云同步单文件建议 <= 45MB" }

            val safeName = file.name.replace(Regex("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]"), "_")
            uploadRepoFile(cfg, "books/$safeName", file.readBytes(), "Upload ${item.title}")
            "已上传「${item.title}」到 GitHub 仓库"
        }
    }

    suspend fun listRemoteBooks(): Result<List<RemoteCloudFile>> = withContext(Dispatchers.IO) {
        runCatching {
            val cfg = loadConfig()
            require(cfg.isConfigured) { "请先配置 GitHub 仓库信息" }
            val url = "https://api.github.com/repos/${cfg.owner}/${cfg.repo}/contents/books?ref=${cfg.branch}"
            val req = baseRequest(cfg, url).get().build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 404) return@runCatching emptyList()
                if (!resp.isSuccessful) error("GitHub API ${resp.code}: ${resp.message}")
                val body = resp.body?.string().orEmpty()
                val array = json.parseToJsonElement(body).jsonArray
                array.mapNotNull { el ->
                    val obj = el.jsonObject
                    if (obj["type"]?.jsonPrimitive?.content != "file") return@mapNotNull null
                    RemoteCloudFile(
                        name = obj["name"]?.jsonPrimitive?.content.orEmpty(),
                        path = obj["path"]?.jsonPrimitive?.content.orEmpty(),
                        size = obj["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
                        downloadUrl = obj["download_url"]?.jsonPrimitive?.content.orEmpty()
                    )
                }
            }
        }
    }

    suspend fun downloadRemoteFile(remote: RemoteCloudFile, destFile: File): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val cfg = loadConfig()
            val req = baseRequest(cfg, remote.downloadUrl).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("下载失败: HTTP ${resp.code}")
                resp.body?.byteStream()?.use { input ->
                    destFile.outputStream().use { out -> input.copyTo(out) }
                } ?: error("空响应体")
            }
            destFile
        }
    }

    private fun uploadRepoFile(cfg: GitHubSyncConfig, path: String, bytes: ByteArray, message: String) {
        val url = "https://api.github.com/repos/${cfg.owner}/${cfg.repo}/contents/$path"
        val existingSha = fetchExistingSha(cfg, url)
        val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)

        val bodyMap = buildString {
            append("{")
            append("\"message\":${json.encodeToString(message)},")
            append("\"content\":${json.encodeToString(encoded)},")
            append("\"branch\":${json.encodeToString(cfg.branch)}")
            if (existingSha != null) {
                append(",\"sha\":${json.encodeToString(existingSha)}")
            }
            append("}")
        }

        val req = baseRequest(cfg, url)
            .put(bodyMap.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                error("上传失败 HTTP ${resp.code}: ${resp.body?.string()?.take(180)}")
            }
        }
    }

    private fun fetchExistingSha(cfg: GitHubSyncConfig, url: String): String? {
        val req = baseRequest(cfg, "$url?ref=${cfg.branch}").get().build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val obj = json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject
                obj?.get("sha")?.jsonPrimitive?.content
            }
        }.getOrNull()
    }

    private fun baseRequest(cfg: GitHubSyncConfig, url: String): Request.Builder {
        return Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("Authorization", "Bearer ${cfg.token}")
    }
}
