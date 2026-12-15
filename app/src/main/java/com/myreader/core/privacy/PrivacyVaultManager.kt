package com.myreader.core.privacy

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Base64
import androidx.room.withTransaction
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.myreader.core.memory.SafeBitmapDecoder
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

enum class UnlockResult {
    UNLOCKED_REAL,
    UNLOCKED_DECOY,
    INVALID_PIN,
    LOCKED_OUT
}

object VaultPinPolicy {
    const val PBKDF2_ITERATIONS = 120_000
    const val PBKDF2_PREFIX = "pbkdf2_v2:"

    fun hashPinPbkdf2(pin: String, saltB64: String): String {
        val saltBytes = runCatching { java.util.Base64.getDecoder().decode(saltB64) }
            .getOrElse { saltB64.toByteArray(Charsets.UTF_8) }
        val spec = PBEKeySpec(pin.toCharArray(), saltBytes, PBKDF2_ITERATIONS, 256)
        val encoded = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return PBKDF2_PREFIX + java.util.Base64.getEncoder().encodeToString(encoded)
    }

    fun hashPinLegacySha256(pin: String, saltB64: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest("$saltB64:$pin:myreader_v1".toByteArray(Charsets.UTF_8))
        return java.util.Base64.getEncoder().encodeToString(digest)
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    /**
     * Verifies [pin] against [storedHash], returning `(matched, needsUpgradeToPbkdf2)`.
     */
    fun verifyHash(pin: String, saltB64: String, storedHash: String): Pair<Boolean, Boolean> {
        return if (storedHash.startsWith(PBKDF2_PREFIX)) {
            constantTimeEquals(hashPinPbkdf2(pin, saltB64), storedHash) to false
        } else {
            val matched = constantTimeEquals(hashPinLegacySha256(pin, saltB64), storedHash)
            matched to matched
        }
    }

    fun lockoutDurationMs(failedAttempts: Int): Long = when {
        failedAttempts < 5 -> 0L
        failedAttempts == 5 -> 30_000L
        failedAttempts == 6 -> 60_000L
        failedAttempts == 7 -> 300_000L
        else -> 900_000L
    }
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

    private val _secureStorageError = MutableStateFlow<String?>(null)
    val secureStorageError: StateFlow<String?> = _secureStorageError.asStateFlow()

    private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var autoLockJob: Job? = null
    @Volatile
    private var backgroundedAtElapsedMs: Long = -1L

    // In-memory only cache for decrypted thumbnails (cleared completely when vault locks)
    private val decryptedThumbCache = LinkedHashMap<String, Bitmap>(32, 0.75f, true)

    @Volatile
    private var securePrefs: SharedPreferences? = openEncryptedPrefs()

    private val _autoLockTimeoutSec = MutableStateFlow(loadAutoLockTimeoutSec())
    val autoLockTimeoutSec: StateFlow<Int> = _autoLockTimeoutSec.asStateFlow()

    private fun openEncryptedPrefs(): SharedPreferences? {
        return runCatching {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                KEYSTORE_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }.onSuccess {
            _secureStorageError.value = null
        }.onFailure { err ->
            _secureStorageError.value = "硬件加密密钥库异常（已禁止降级为明文存储）：${err.message ?: err.javaClass.simpleName}"
        }.getOrNull()
    }

    fun resetSecureStorage(): Result<Unit> = runCatching {
        context.deleteSharedPreferences(KEYSTORE_PREFS_NAME)
        val reopened = openEncryptedPrefs()
            ?: error(_secureStorageError.value ?: "无法重建硬件加密存储")
        securePrefs = reopened
        _unlockState.value = null
    }

    private fun requireSecurePrefs(): SharedPreferences {
        return securePrefs ?: error(_secureStorageError.value ?: "硬件加密存储不可用，请先重置加密存储或重启设备")
    }

    private fun loadAutoLockTimeoutSec(): Int {
        return runCatching {
            securePrefs?.getInt(KEY_AUTO_LOCK_SEC, DEFAULT_AUTO_LOCK_SEC) ?: DEFAULT_AUTO_LOCK_SEC
        }.getOrDefault(DEFAULT_AUTO_LOCK_SEC)
    }

    fun setAutoLockTimeoutSec(seconds: Int) {
        _autoLockTimeoutSec.value = seconds
        runCatching {
            securePrefs?.edit()?.putInt(KEY_AUTO_LOCK_SEC, seconds)?.apply()
        }
    }

    fun onAppBackgrounded() {
        val state = _unlockState.value
        if (state != UnlockResult.UNLOCKED_REAL && state != UnlockResult.UNLOCKED_DECOY) return
        val timeoutSec = _autoLockTimeoutSec.value
        if (timeoutSec < 0) return
        autoLockJob?.cancel()
        backgroundedAtElapsedMs = SystemClock.elapsedRealtime()
        if (timeoutSec == 0) {
            lockVault()
            return
        }
        autoLockJob = lifecycleScope.launch {
            delay(timeoutSec * 1000L)
            lockVault()
        }
    }

    fun onAppForegrounded() {
        autoLockJob?.cancel()
        autoLockJob = null
        val bgAt = backgroundedAtElapsedMs
        backgroundedAtElapsedMs = -1L
        val timeoutSec = _autoLockTimeoutSec.value
        if (bgAt > 0L && timeoutSec >= 0) {
            val elapsed = SystemClock.elapsedRealtime() - bgAt
            if (elapsed >= timeoutSec * 1000L) {
                lockVault()
            }
        }
    }

    fun isPinConfigured(): Boolean = runCatching {
        !securePrefs?.getString("vault_pin_hash", null).isNullOrBlank()
    }.getOrDefault(false)

    fun configurePins(realPin: String, decoyPin: String? = null) {
        require(realPin.length >= 4) { "密码至少需要 4 位数字" }
        val prefs = requireSecurePrefs()
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val saltB64 = Base64.encodeToString(salt, Base64.NO_WRAP)
        prefs.edit()
            .putString("vault_salt", saltB64)
            .putString("vault_pin_hash", VaultPinPolicy.hashPinPbkdf2(realPin, saltB64))
            .putString("vault_decoy_hash", decoyPin?.takeIf { it.length >= 4 && it != realPin }?.let { VaultPinPolicy.hashPinPbkdf2(it, saltB64) })
            .putInt(KEY_FAILED_ATTEMPTS, 0)
            .putLong(KEY_LOCKOUT_UNTIL, 0L)
            .apply()
        getOrCreateMasterKey()
        _unlockState.value = UnlockResult.UNLOCKED_REAL
    }

    fun remainingLockoutSeconds(): Long {
        val until = runCatching { securePrefs?.getLong(KEY_LOCKOUT_UNTIL, 0L) ?: 0L }.getOrDefault(0L)
        val rem = until - System.currentTimeMillis()
        return if (rem > 0L) (rem + 999L) / 1000L else 0L
    }

    fun failedAttemptCount(): Int {
        return runCatching { securePrefs?.getInt(KEY_FAILED_ATTEMPTS, 0) ?: 0 }.getOrDefault(0)
    }

    fun verifyPin(pin: String): UnlockResult {
        val prefs = securePrefs ?: return UnlockResult.INVALID_PIN
        val now = System.currentTimeMillis()
        val lockoutUntil = runCatching { prefs.getLong(KEY_LOCKOUT_UNTIL, 0L) }.getOrDefault(0L)
        if (now < lockoutUntil) {
            _unlockState.value = UnlockResult.LOCKED_OUT
            return UnlockResult.LOCKED_OUT
        }
        val salt = prefs.getString("vault_salt", null) ?: return UnlockResult.INVALID_PIN
        val realHash = prefs.getString("vault_pin_hash", null) ?: return UnlockResult.INVALID_PIN
        val decoyHash = prefs.getString("vault_decoy_hash", null)

        val (realMatch, realNeedsUpgrade) = VaultPinPolicy.verifyHash(pin, salt, realHash)
        val (decoyMatch, decoyNeedsUpgrade) = if (decoyHash != null) {
            VaultPinPolicy.verifyHash(pin, salt, decoyHash)
        } else {
            false to false
        }

        val result = when {
            realMatch -> UnlockResult.UNLOCKED_REAL
            decoyMatch -> UnlockResult.UNLOCKED_DECOY
            else -> {
                val attempts = runCatching { prefs.getInt(KEY_FAILED_ATTEMPTS, 0) }.getOrDefault(0) + 1
                val lockoutMs = VaultPinPolicy.lockoutDurationMs(attempts)
                val editor = prefs.edit().putInt(KEY_FAILED_ATTEMPTS, attempts)
                if (lockoutMs > 0L) {
                    editor.putLong(KEY_LOCKOUT_UNTIL, now + lockoutMs)
                }
                editor.apply()
                val res = if (lockoutMs > 0L) UnlockResult.LOCKED_OUT else UnlockResult.INVALID_PIN
                _unlockState.value = res
                return res
            }
        }

        val editor = prefs.edit()
            .putInt(KEY_FAILED_ATTEMPTS, 0)
            .putLong(KEY_LOCKOUT_UNTIL, 0L)
        if (realMatch && realNeedsUpgrade) {
            editor.putString("vault_pin_hash", VaultPinPolicy.hashPinPbkdf2(pin, salt))
        }
        if (decoyMatch && decoyNeedsUpgrade) {
            editor.putString("vault_decoy_hash", VaultPinPolicy.hashPinPbkdf2(pin, salt))
        }
        editor.apply()
        _unlockState.value = result
        return result
    }

    fun unlockViaBiometric() {
        if (securePrefs == null || remainingLockoutSeconds() > 0L) return
        _unlockState.value = UnlockResult.UNLOCKED_REAL
    }

    fun lockVault() {
        autoLockJob?.cancel()
        autoLockJob = null
        backgroundedAtElapsedMs = -1L
        _unlockState.value = null
        clearDecryptedThumbCache()
        wipeEphemeralCache()
    }

    internal val fileWrites = Mutex()

    @Synchronized
    fun getOrCreateMasterKey(): SecretKey {
        val prefs = requireSecurePrefs()
        val existing = prefs.getString("vault_aes_key", null)
        if (existing != null) {
            return SecretKeySpec(Base64.decode(existing, Base64.NO_WRAP), "AES")
        }
        val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
        check(prefs.edit().putString("vault_aes_key", Base64.encodeToString(raw, Base64.NO_WRAP)).commit()) {
            "密钥保存失败，已停止导入"
        }
        return SecretKeySpec(raw, "AES")
    }

    private val batches = Mutex()
    private val pendingImport get() = File(context.noBackupFilesDir, "vault-import.pending")

    internal suspend fun takeInterruptedImportNotice(): Boolean = withContext(Dispatchers.IO) {
        if (!batches.tryLock()) return@withContext false
        try {
            requireRealVault()
            pendingImport.exists().also { if (it) pendingImport.delete() }
        } finally {
            batches.unlock()
        }
    }

    suspend fun importUrisToVault(
        uris: List<Uri>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): List<LibraryItemEntity> = withContext(Dispatchers.IO) {
        batches.withLock {
            // No URI, title, PIN or key is persisted. A hard process kill skips finally.
            val marker = pendingImport
            check(marker.createNewFile() || marker.isFile) { "无法创建导入记录，请检查剩余存储空间" }
            try {
                val imported = mutableListOf<LibraryItemEntity>()
                uris.forEachIndexed { idx, uri ->
                    currentCoroutineContext().ensureActive()
                    onProgress(idx, uris.size)
                    importUriToVault(uri).onSuccess { imported.add(it) }
                }
                onProgress(uris.size, uris.size)
                imported
            } finally {
                marker.delete()
            }
        }
    }

    suspend fun importUriToVault(uri: Uri): Result<LibraryItemEntity> = withContext(Dispatchers.IO) {
        fileWrites.withLock {
            val job = currentCoroutineContext()
            val id = UUID.randomUUID().toString()
            val destination = File(vaultDir, "$id.mrv")
            val thumb = File(vaultDir, "$id.thumb.mrv")
            var committed = false
            try {
                val (displayName, sizeBytes) = inspectUriMeta(uri)
                val mime = context.contentResolver.getType(uri).orEmpty()
                val mediaType = LocalLibraryManager.detectMediaType(displayName, mime)
                val key = getOrCreateMasterKey()
                val resolver = context.contentResolver
                val length = sizeBytes.takeIf { it > 0L }
                    ?: resolver.openAssetFileDescriptor(uri, "r")?.use { it.length }?.takeIf { it > 0L }
                    ?: resolver.openInputStream(uri)?.use { stream ->
                        val buffer = ByteArray(32 * 1024)
                        var size = 0L
                        while (true) {
                            job.ensureActive()
                            val count = stream.read(buffer)
                            if (count < 0) break
                            check(count > 0)
                            size += count
                        }
                        size
                    } ?: error("无法读取源文件")
                resolver.openInputStream(uri)?.use { input ->
                    VaultFiles.encrypt(input, destination, length, key) { job.ensureActive() }
                } ?: error("无法读取源文件")

                val (cover, units) = createEncryptedThumbnailAndMeta(uri, mediaType, id, key)
                if (cover == null) thumb.delete()
                job.ensureActive()
                val entity = LibraryItemEntity(
                    id = id, title = displayName.substringBeforeLast('.').ifBlank { displayName },
                    filePath = destination.absolutePath, mediaType = mediaType.name,
                    fileSizeBytes = length, coverPath = cover, totalUnits = units,
                    folderTag = "隐私空间", isPrivate = true
                )
                withContext(NonCancellable) {
                    database.libraryDao().upsert(entity)
                    committed = true
                }
                Result.success(entity)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                Result.failure(failure)
            } finally {
                if (!committed) {
                    withContext(NonCancellable) {
                        // A database error must never cause deletion of a possibly committed file.
                        val saved = runCatching { database.libraryDao().getById(id) }
                        if (saved.isSuccess && saved.getOrNull() == null) {
                            destination.delete()
                            thumb.delete()
                        }
                    }
                }
            }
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

    private fun requireRealVault() {
        check(unlockState.value == UnlockResult.UNLOCKED_REAL) { "请重新解锁隐私空间" }
    }

    private suspend fun <T> maintenance(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        requireRealVault()
        if (!fileWrites.tryLock()) throw VaultBusyException()
        try {
            block()
        } finally {
            fileWrites.unlock()
        }
    }

    private suspend fun referencedNames(except: String? = null): Set<String> {
        val dao = database.libraryDao()
        val rows = database.withTransaction { dao.getAllPrivateSnapshot() + dao.getAllPublicIncludingTrash() }
        return buildSet {
            for (row in rows) {
                if (row.id == except) continue
                for (path in listOfNotNull(row.filePath, row.coverPath)) {
                    val file = File(path)
                    add(file.name)
                    add(file.canonicalFile.name)
                }
            }
        }
    }

    // Called only by the cloud restore writer after its new row has committed.
    internal suspend fun removeSupersededFiles(previous: LibraryItemEntity) {
        val root = vaultDir.canonicalFile
        val references = referencedNames()
        for (path in listOfNotNull(previous.filePath, previous.coverPath)) {
            val file = File(path)
            if (file.name !in references && file.isFile && file.parentFile?.canonicalFile == root &&
                !java.nio.file.Files.isSymbolicLink(file.toPath()) && file.name.endsWith(".mrv")
            ) file.delete()
        }
    }

    internal suspend fun backupPrivate(id: String, uri: Uri, password: CharArray) = maintenance {
        val item = checkNotNull(database.libraryDao().getById(id))
        val source = File(item.filePath)
        check(item.isPrivate && source.canonicalFile.parentFile == vaultDir.canonicalFile)
        val encoded = checkNotNull(requireSecurePrefs().getString("vault_aes_key", null))
        val key = SecretKeySpec(Base64.decode(encoded, Base64.NO_WRAP), "AES")
        val job = currentCoroutineContext()
        val meta = PortableVault.Metadata(item.title, item.resolvedType().name, item.fileSizeBytes,
            item.progress, item.lastPosition, item.totalUnits)
        checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).buffered().use { output ->
            PortableVault.export(source, key, output, password, meta) {
                job.ensureActive()
                requireRealVault()
            }
        }
    }

    internal suspend fun restorePrivate(uri: Uri, password: CharArray) = maintenance {
        val id = UUID.randomUUID().toString()
        val destination = File(vaultDir, "$id.mrv")
        val job = currentCoroutineContext()
        val key = getOrCreateMasterKey()
        val meta = checkNotNull(context.contentResolver.openInputStream(uri)).buffered().use { stream ->
            PortableVault.restore(stream, key, destination, password) {
                job.ensureActive()
                requireRealVault()
            }
        }
        // A completed file remains recoverable through storage management if Room fails.
        database.withTransaction {
            requireRealVault()
            database.libraryDao().upsert(LibraryItemEntity(
                id = id, title = meta.title, mediaType = meta.mediaType, filePath = destination.absolutePath,
                folderTag = "隐私空间", fileSizeBytes = meta.length, progress = meta.progress,
                lastPosition = meta.lastPosition, totalUnits = meta.totalUnits, isPrivate = true
            ))
        }
        Unit
    }

    internal suspend fun inspectVault(): VaultInventory = maintenance {
        VaultFiles.scan(vaultDir, referencedNames()).also { requireRealVault() }
    }

    internal suspend fun cleanVault(selection: List<VaultCandidate>): VaultCleanup = maintenance {
        val job = currentCoroutineContext()
        database.withTransaction {
            VaultFiles.clean(vaultDir, referencedNames(), selection) {
                job.ensureActive()
                requireRealVault()
            }
        }
    }

    internal suspend fun recoverVaultFile(item: VaultCandidate, type: MediaType) = maintenance {
        check(item in VaultFiles.scan(vaultDir, referencedNames()).unindexed)
        val encoded = checkNotNull(requireSecurePrefs().getString("vault_aes_key", null))
        val key = SecretKeySpec(Base64.decode(encoded, Base64.NO_WRAP), "AES")
        val job = currentCoroutineContext()
        val length = VaultFiles.verify(item, key) {
            job.ensureActive()
            requireRealVault()
        }
        val id = UUID.randomUUID().toString()
        database.withTransaction {
            check(item in VaultFiles.scan(vaultDir, referencedNames()).unindexed)
            requireRealVault()
            val destination = File(vaultDir, "$id.mrv")
            check(!destination.exists() && item.file.renameTo(destination))
            // If Room fails, the complete file remains eligible for another recovery.
            database.libraryDao().upsert(LibraryItemEntity(
                id = id, title = "恢复文件 " + id.take(8), filePath = destination.absolutePath,
                mediaType = type.name, fileSizeBytes = length, folderTag = "隐私空间", isPrivate = true
            ))
        }
    }

    suspend fun deletePrivateItem(item: LibraryItemEntity) = maintenance {
        val dao = database.libraryDao()
        database.withTransaction {
            val row = checkNotNull(dao.getById(item.id))
            check(row.isPrivate && row.filePath == item.filePath)
            val protected = referencedNames(except = row.id)
            val root = vaultDir.canonicalFile
            val files = listOfNotNull(row.coverPath, row.filePath).map { File(it) }
            for (file in files) {
                check(file.canonicalFile.parentFile == root && file.absoluteFile.parentFile?.canonicalFile == root)
                check(file.name !in protected && !java.nio.file.Files.isSymbolicLink(file.toPath()))
                check(!file.exists() || file.isFile)
            }
            requireRealVault()
            for (file in files) java.nio.file.Files.deleteIfExists(file.toPath())
            database.bookmarkDao().deleteForItem(row.id)
            dao.delete(row)
        }
        synchronized(decryptedThumbCache) { decryptedThumbCache.remove(item.id) }
        Unit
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
                    SafeBitmapDecoder.decodeUri(
                        context = context,
                        uri = uri,
                        maxWidth = 480,
                        maxHeight = 480,
                        maxPixels = 360_000
                    )
                }
                MediaType.AUDIO -> {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(context, uri)
                        totalUnits = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                            ?.toLongOrNull() ?: 0L
                    } finally {
                        retriever.release()
                    }
                    null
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

    companion object {
        private const val KEYSTORE_PREFS_NAME = "myreader_vault_keystore_prefs"
        private const val KEY_FAILED_ATTEMPTS = "vault_failed_attempts"
        private const val KEY_LOCKOUT_UNTIL = "vault_lockout_until_ms"
        private const val KEY_AUTO_LOCK_SEC = "vault_auto_lock_sec"
        const val DEFAULT_AUTO_LOCK_SEC = 30
    }
}
