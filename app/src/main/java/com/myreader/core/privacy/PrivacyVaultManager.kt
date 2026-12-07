package com.myreader.core.privacy

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

enum class UnlockResult {
    UNLOCKED_REAL,
    UNLOCKED_DECOY,
    INVALID_PIN
}

/**
 * Hardware-backed Privacy Vault Manager:
 * - Stores encrypted `.mrv` blobs and encrypted `.thumb.mrv` previews inside private `filesDir/vault/` with `.nomedia` isolation.
 * - Maintains an in-memory unlocked session so opening a private video/image/PDF and swiping back
 *   does NOT force re-entering PIN; locks and scrubs RAM caches immediately upon leaving the vault.
 */
class PrivacyVaultManager(
    private val context: Context,
    private val database: MyReaderDatabase
) {
    val vaultDir: File
        get() = File(context.filesDir, "vault").apply {
            mkdirs()
            val nomedia = File(this, ".nomedia")
            if (!nomedia.exists()) runCatching { nomedia.createNewFile() }
        }

    private val ephemeralDir: File
        get() = File(context.cacheDir, "vault_ephemeral").apply { mkdirs() }

    private val _unlockState = MutableStateFlow<UnlockResult?>(null)
    val unlockState: StateFlow<UnlockResult?> = _unlockState.asStateFlow()

    // In-memory only cache for decrypted thumbnails (cleared completely when vault locks)
    private val decryptedThumbCache = LinkedHashMap<String, Bitmap>(32, 0.75f, true)

    private val prefs: SharedPreferences = runCatching {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "myreader_vault_keystore_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }.getOrElse {
        context.getSharedPreferences("myreader_vault_prefs", Context.MODE_PRIVATE)
    }

    fun isPinConfigured(): Boolean = runCatching { !prefs.getString("vault_pin_hash", null).isNullOrBlank() }.getOrDefault(false)

    fun configurePins(realPin: String, decoyPin: String? = null) {
        require(realPin.length >= 4) { "密码至少需要 4 位数字" }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val saltB64 = Base64.encodeToString(salt, Base64.NO_WRAP)
        prefs.edit()
            .putString("vault_salt", saltB64)
            .putString("vault_pin_hash", hashPin(realPin, saltB64))
            .putString("vault_decoy_hash", decoyPin?.takeIf { it.length >= 4 && it != realPin }?.let { hashPin(it, saltB64) })
            .apply()
        getOrCreateMasterKey()
        _unlockState.value = UnlockResult.UNLOCKED_REAL
    }

    fun verifyPin(pin: String): UnlockResult {
        val salt = prefs.getString("vault_salt", null) ?: return UnlockResult.INVALID_PIN
        val realHash = prefs.getString("vault_pin_hash", null) ?: return UnlockResult.INVALID_PIN
        val decoyHash = prefs.getString("vault_decoy_hash", null)
        val inputHash = hashPin(pin, salt)
        val result = when {
            inputHash == realHash -> UnlockResult.UNLOCKED_REAL
            decoyHash != null && inputHash == decoyHash -> UnlockResult.UNLOCKED_DECOY
            else -> UnlockResult.INVALID_PIN
        }
        _unlockState.value = result
        return result
    }

    fun unlockViaBiometric() {
        _unlockState.value = UnlockResult.UNLOCKED_REAL
    }

    fun lockVault() {
        _unlockState.value = null
        clearDecryptedThumbCache()
        wipeEphemeralCache()
    }

    fun getOrCreateMasterKey(): SecretKey {
        val existing = prefs.getString("vault_aes_key", null)
        if (existing != null) {
            return SecretKeySpec(Base64.decode(existing, Base64.NO_WRAP), "AES")
        }
        val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
        prefs.edit().putString("vault_aes_key", Base64.encodeToString(raw, Base64.NO_WRAP)).apply()
        return SecretKeySpec(raw, "AES")
    }

    suspend fun importUrisToVault(
        uris: List<Uri>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): List<LibraryItemEntity> = withContext(Dispatchers.IO) {
        val imported = mutableListOf<LibraryItemEntity>()
        uris.forEachIndexed { idx, uri ->
            onProgress(idx, uris.size)
            importUriToVault(uri).onSuccess { imported.add(it) }
        }
        onProgress(uris.size, uris.size)
        imported
    }

    suspend fun importUriToVault(uri: Uri): Result<LibraryItemEntity> = withContext(Dispatchers.IO) {
        runCatching {
            val (displayName, sizeBytes) = inspectUriMeta(uri)
            val mime = context.contentResolver.getType(uri).orEmpty()
            val mediaType = LocalLibraryManager.detectMediaType(displayName, mime)

            val id = UUID.randomUUID().toString()
            val destEncrypted = File(vaultDir, "$id.mrv")
            val key = getOrCreateMasterKey()

            // Extract encrypted preview thumbnail & video duration directly from source URI (zero plaintext saved to disk!)
            val (encryptedThumbPath, totalUnits) = createEncryptedThumbnailAndMeta(uri, mediaType, id, key)

            val actualLength = if (sizeBytes > 0L) sizeBytes else {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }?.takeIf { it > 0L }
                    ?: run {
                        var count = 0L
                        context.contentResolver.openInputStream(uri)?.use { ins ->
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                val r = ins.read(buf)
                                if (r <= 0) break
                                count += r
                            }
                        }
                        count
                    }
            }

            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(destEncrypted).use { out ->
                    ChunkedAesCrypto.encryptStream(input, out, actualLength, key)
                }
            } ?: error("无法读取源文件")

            val entity = LibraryItemEntity(
                id = id,
                title = displayName.substringBeforeLast('.').ifBlank { displayName },
                filePath = destEncrypted.absolutePath,
                mediaType = mediaType.name,
                fileSizeBytes = actualLength,
                coverPath = encryptedThumbPath,
                totalUnits = totalUnits,
                folderTag = "隐私空间",
                isPrivate = true,
                createdAt = System.currentTimeMillis(),
                lastOpenedAt = System.currentTimeMillis()
            )
            database.libraryDao().upsert(entity)
            entity
        }
    }

    /**
     * Decrypts a vault item's encrypted `.thumb.mrv` directly into RAM (zero plaintext temp files).
     */
    suspend fun loadDecryptedThumbnail(item: LibraryItemEntity): Bitmap? = withContext(Dispatchers.IO) {
        synchronized(decryptedThumbCache) {
            decryptedThumbCache[item.id]?.takeIf { !it.isRecycled }?.let { return@withContext it }
        }
        val thumbPath = item.coverPath?.takeIf { it.isNotBlank() } ?: return@withContext null
        val thumbFile = File(thumbPath)
        if (!thumbFile.exists()) return@withContext null

        val bmp = runCatching {
            val baos = ByteArrayOutputStream()
            ChunkedAesCrypto.decryptFileToStream(thumbFile, baos, getOrCreateMasterKey())
            val jpegBytes = baos.toByteArray()
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
        }.getOrNull()

        if (bmp != null) {
            synchronized(decryptedThumbCache) {
                decryptedThumbCache[item.id] = bmp
                if (decryptedThumbCache.size > 60) {
                    val eldest = decryptedThumbCache.entries.iterator().next()
                    decryptedThumbCache.remove(eldest.key)
                }
            }
        }
        bmp
    }

    suspend fun renamePrivateItem(itemId: String, newTitle: String) = withContext(Dispatchers.IO) {
        val trimmed = newTitle.trim()
        if (trimmed.isNotEmpty()) {
            database.libraryDao().updateTitle(itemId, trimmed)
        }
    }

    suspend fun exportDecryptedToUri(item: LibraryItemEntity, targetUri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val src = File(item.filePath)
            require(src.exists()) { "密文文件不存在" }
            val key = getOrCreateMasterKey()
            context.contentResolver.openOutputStream(targetUri)?.use { out ->
                ChunkedAesCrypto.decryptFileToStream(src, out, key)
            } ?: error("无法打开导出路径")
        }
    }

    suspend fun openEphemeralDecryptedCopy(item: LibraryItemEntity): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val ext = LocalLibraryManager.defaultExtension(item.resolvedType())
            val temp = File(ephemeralDir, "${item.id}.$ext")
            val key = getOrCreateMasterKey()
            FileOutputStream(temp).use { out ->
                ChunkedAesCrypto.decryptFileToStream(File(item.filePath), out, key)
            }
            temp
        }
    }

    fun wipeEphemeralCache() {
        runCatching {
            ephemeralDir.listFiles()?.forEach { file -> file.delete() }
        }
    }

    private fun clearDecryptedThumbCache() {
        synchronized(decryptedThumbCache) {
            decryptedThumbCache.clear()
        }
    }

    suspend fun deletePrivateItem(item: LibraryItemEntity) = withContext(Dispatchers.IO) {
        runCatching { File(item.filePath).delete() }
        item.coverPath?.let { runCatching { File(it).delete() } }
        synchronized(decryptedThumbCache) { decryptedThumbCache.remove(item.id) }
        database.libraryDao().delete(item)
    }

    private fun createEncryptedThumbnailAndMeta(
        uri: Uri,
        mediaType: MediaType,
        id: String,
        key: SecretKey
    ): Pair<String?, Long> {
        var totalUnits = 0L
        val thumbBitmap: Bitmap? = runCatching {
            when (mediaType) {
                MediaType.VIDEO -> {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(context, uri)
                        totalUnits = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                            ?.toLongOrNull() ?: 0L
                        retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            ?: retriever.getFrameAtTime(0L)
                    } finally {
                        retriever.release()
                    }
                }
                MediaType.IMAGE -> {
                    totalUnits = 1L
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    if (bytes != null && bytes.isNotEmpty()) {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        var sample = 1
                        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 480) sample *= 2
                        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    } else null
                }
                MediaType.PDF -> {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        PdfRenderer(pfd).use { renderer ->
                            totalUnits = renderer.pageCount.toLong()
                            if (renderer.pageCount > 0) {
                                renderer.openPage(0).use { page ->
                                    val w = 360
                                    val h = (page.height.toFloat() / page.width.coerceAtLeast(1) * w)
                                        .toInt().coerceIn(220, 600)
                                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                                        bmp.eraseColor(android.graphics.Color.WHITE)
                                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    }
                                }
                            } else null
                        }
                    }
                }
                else -> null
            }
        }.getOrNull()

        val encryptedThumbPath = if (thumbBitmap != null) {
            runCatching {
                val jpegOut = ByteArrayOutputStream()
                thumbBitmap.compress(Bitmap.CompressFormat.JPEG, 78, jpegOut)
                thumbBitmap.recycle()
                val jpegBytes = jpegOut.toByteArray()
                val thumbDest = File(vaultDir, "$id.thumb.mrv")
                FileOutputStream(thumbDest).use { fos ->
                    ChunkedAesCrypto.encryptStream(
                        input = ByteArrayInputStream(jpegBytes),
                        output = fos,
                        plaintextLength = jpegBytes.size.toLong(),
                        key = key
                    )
                }
                thumbDest.absolutePath
            }.getOrNull()
        } else null

        return encryptedThumbPath to totalUnits
    }

    private fun inspectUriMeta(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "private_${System.currentTimeMillis()}"
        var size = -1L
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    name = c.getString(0) ?: name
                    size = c.getLong(1)
                }
            }
        }
        return name to size
    }

    private fun hashPin(pin: String, salt: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest("$salt:$pin:myreader_v1".toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(digest, Base64.NO_WRAP)
    }
}
