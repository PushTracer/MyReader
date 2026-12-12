package com.myreader.core.skin

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.AtomicFile
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.myreader.CrashGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private val Context.skinDataStore by preferencesDataStore(
    name = "myreader_skin_prefs",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

private const val MAX_IMAGE_BYTES = 32 * 1024 * 1024
private const val MAX_CATALOG_BYTES = 8 * 1024 * 1024
private const val MAX_JSON_BYTES = 128 * 1024
private val imageName = Regex("""bg_[a-zA-Z0-9_-]+\.img""")

internal fun skinImageFile(context: Context, path: String?): File? {
    if (path.isNullOrBlank()) return null
    val file = File(path)
    if (!imageName.matches(file.name)) return null
    val root = File(context.filesDir, "skins").canonicalFile
    return file.takeIf {
        it.canonicalFile == File(root, it.name) && it.isFile && it.length() in 1L..MAX_IMAGE_BYTES.toLong()
    }
}

private fun InputStream.copyLimited(out: OutputStream?, limit: Int): Int {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0
    while (true) {
        val size = read(buffer)
        if (size < 0) return total
        total += size
        require(total <= limit) { "皮肤文件过大" }
        out?.write(buffer, 0, size)
    }
}

private fun InputStream.readJson(): String {
    val out = ByteArrayOutputStream()
    copyLimited(out, MAX_JSON_BYTES)
    return out.toString("UTF-8").removePrefix("\uFEFF")
}

private inline fun <T> skinResult(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}

class SkinRepository(private val context: Context) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    private val activeSkinKey = stringPreferencesKey("active_skin_id")
    private val pendingKey = stringPreferencesKey("pending_skin_id")
    private val crashKey = stringPreferencesKey("previous_skin_crash")
    private val retryKey = stringPreferencesKey("skin_retry")
    private val stableKey = stringPreferencesKey("stable_skin_id")
    private val skinsDir: File get() = File(context.filesDir, "skins").apply { mkdirs() }
    private val customSkinsFile: File get() = File(skinsDir, "custom_skins.json")
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var confirmation: Job? = null
    private var initialized = false
    private var stableId = BuiltInSkins.InkPaper.id

    private val _allSkins = MutableStateFlow(BuiltInSkins.all)
    val allSkins: StateFlow<List<SkinConfig>> = _allSkins.asStateFlow()
    private val _activeSkin = MutableStateFlow(BuiltInSkins.InkPaper)
    val activeSkin: StateFlow<SkinConfig> = _activeSkin.asStateFlow()
    private val _recovery = MutableStateFlow<String?>(null)
    internal val recovery = _recovery.asStateFlow()

    private fun crashSignature() = CrashGuard.readPendingCrashReport(context)?.hashCode()?.toString().orEmpty()

    suspend fun initialize() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (initialized) return@withLock
            val combined = BuiltInSkins.all + skinResult { loadCustomSkinsFromDisk() }.getOrDefault(emptyList())
            _allSkins.value = combined
            val prefs = skinResult { context.skinDataStore.data.first() }.getOrNull()
            fun read(key: Preferences.Key<String>) =
                skinResult { prefs?.get(key) }.getOrNull()
            val savedId = read(activeSkinKey)
            val previousId = read(stableKey)
            val saved = combined.find { it.id == savedId } ?: BuiltInSkins.InkPaper
            val pending = read(pendingKey) == saved.id
            val crash = crashSignature()
            // A clean quick exit may leave a pending marker. Allow one retry without a new crash report.
            val rollback = pending && (read(retryKey) == saved.id || (crash.isNotEmpty() && crash != read(crashKey)))
            val stable = combined.find { it.id == previousId && it.id != saved.id } ?: BuiltInSkins.InkPaper
            stableId = stable.id
            val target = if (rollback) stable else saved
            if (rollback) _recovery.value = "上次皮肤未能稳定启动，已恢复「${target.name}」"
            skinResult { activate(target, retry = pending && !rollback) }.onFailure {
                _activeSkin.value = BuiltInSkins.InkPaper
                _recovery.value = "无法读取或保存皮肤设置，暂用宣纸雅韵"
            }
            initialized = true
        }
    }

    // Persist the guard before publishing the new skin. A recreation reuses the application repository.
    private suspend fun activate(skin: SkinConfig, retry: Boolean = false) {
        val safe = skin.id == BuiltInSkins.InkPaper.id
        val fallback = if (stableId == skin.id || safe) BuiltInSkins.InkPaper.id else stableId
        val signature = crashSignature()
        context.skinDataStore.edit {
            it[activeSkinKey] = skin.id
            it[stableKey] = fallback
            if (safe) it.remove(pendingKey) else it[pendingKey] = skin.id
            if (retry) it[retryKey] = skin.id else it.remove(retryKey)
            it[crashKey] = signature
        }
        confirmation?.cancel()
        stableId = fallback
        _activeSkin.value = skin
        if (!safe) confirmation = scope.launch {
            delay(12_000)
            withContext(Dispatchers.IO) {
                mutex.withLock {
                    if (_activeSkin.value != skin) return@withLock
                    skinResult {
                        context.skinDataStore.edit {
                            it[stableKey] = skin.id
                            it.remove(pendingKey)
                            it.remove(retryKey)
                        }
                        stableId = skin.id
                    }
                    Unit
                }
            }
        }
    }

    suspend fun selectSkin(skinId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val found = _allSkins.value.firstOrNull { it.id == skinId } ?: return@withLock
            if (found != _activeSkin.value) activate(found)
            _recovery.value = null
        }
    }

    private fun sanitize(skin: SkinConfig) = skin.normalized().copy(
        isBuiltIn = false,
        backgroundImagePath = skinResult { skinImageFile(context, skin.backgroundImagePath)?.absolutePath }.getOrNull()
    )

    suspend fun saveCustomSkin(skin: SkinConfig): SkinConfig = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = loadCustomSkinsFromDisk()
            val id = skin.id.takeIf { id -> !skin.isBuiltIn && current.any { it.id == id } }
                ?: "custom_${UUID.randomUUID()}"
            val normalized = sanitize(skin).copy(id = id)
            val oldPath = current.find { it.id == id }?.backgroundImagePath
            val updated = listOf(normalized) + current.filterNot { it.id == id }
            persistCustomSkins(updated)
            _allSkins.value = BuiltInSkins.all + updated
            activate(normalized)
            if (oldPath != null && oldPath != normalized.backgroundImagePath) discardDraftImage(oldPath)
            _recovery.value = null
            normalized
        }
    }

    suspend fun deleteCustomSkin(skinId: String): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = loadCustomSkinsFromDisk()
            val target = current.find { it.id == skinId } ?: return@withLock
            val remaining = current.filterNot { it.id == skinId }
            if (_activeSkin.value.id == skinId) activate(BuiltInSkins.InkPaper)
            persistCustomSkins(remaining)
            _allSkins.value = BuiltInSkins.all + remaining
            if (remaining.none { it.backgroundImagePath == target.backgroundImagePath }) {
                skinResult { skinImageFile(context, target.backgroundImagePath)?.delete() }
            }
            Unit
        }
    }

    // Only clean up images created during this editing session, and never remove a shared wallpaper.
    internal fun discardDraftImage(path: String) {
        scope.launch(Dispatchers.IO) {
            mutex.withLock {
                skinResult {
                    if (loadCustomSkinsFromDisk().none { it.backgroundImagePath == path }) {
                        skinImageFile(context, path)?.delete()
                    }
                }
            }
        }
    }

    private fun copyImage(input: InputStream): File {
        val dest = File(skinsDir, "bg_${UUID.randomUUID()}.img")
        try {
            dest.outputStream().use { input.copyLimited(it, MAX_IMAGE_BYTES) }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(dest.path, bounds)
            require(bounds.outWidth in 1..32768 && bounds.outHeight in 1..32768) { "不支持的壁纸或尺寸" }
            return dest
        } catch (failure: Exception) {
            dest.delete()
            throw failure
        }
    }

    suspend fun importBackgroundImage(uri: Uri): String? = withContext(Dispatchers.IO) {
        skinResult { context.contentResolver.openInputStream(uri)?.use { copyImage(it).absolutePath } }.getOrNull()
    }

    suspend fun exportSkinPackage(skin: SkinConfig, targetUri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        skinResult {
            val bg = skinImageFile(context, skin.backgroundImagePath)
            val portable = skin.normalized().copy(isBuiltIn = false, backgroundImagePath = bg?.let { "background.img" })
            val output = context.contentResolver.openOutputStream(targetUri) ?: error("无法打开导出路径")
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry("skin.json"))
                zip.write(json.encodeToString(portable).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                if (bg != null) {
                    zip.putNextEntry(ZipEntry("background.img"))
                    bg.inputStream().use { it.copyLimited(zip, MAX_IMAGE_BYTES) }
                    zip.closeEntry()
                }
            }
        }
    }

    internal suspend fun previewSkinPackage(sourceUri: Uri): Result<SkinConfig> = withContext(Dispatchers.IO) {
        skinResult {
            var bg: File? = null
            var ready = false
            try {
                val input = context.contentResolver.openInputStream(sourceUri) ?: error("无法读取皮肤包")
                val data = input.buffered().use { raw ->
                    raw.mark(2)
                    val zipped = raw.read() == 0x50 && raw.read() == 0x4b
                    raw.reset()
                    if (!zipped) return@use raw.readJson()
                    ZipInputStream(raw).use { zip ->
                        var manifest: String? = null
                        var entries = 0
                        var extraBudget = 1024 * 1024
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            require(++entries <= 32) { "皮肤包条目过多" }
                            when (entry.name.substringAfterLast('/').lowercase()) {
                                "skin.json" -> {
                                    require(manifest == null) { "重复的皮肤配置" }
                                    manifest = zip.readJson()
                                }
                                "background.img", "background.png", "background.jpg", "background.webp", "bg.webp" -> {
                                    require(bg == null) { "重复的壁纸" }
                                    bg = copyImage(zip)
                                }
                                else -> extraBudget -= zip.copyLimited(null, extraBudget)
                            }
                            zip.closeEntry()
                        }
                        manifest ?: error("皮肤包内缺少 skin.json")
                    }
                }
                val parsed = json.decodeFromString<SkinConfig>(data).normalized().copy(
                    id = "", isBuiltIn = false, backgroundImagePath = bg?.absolutePath
                )
                ready = true
                parsed
            } finally {
                if (!ready) bg?.delete()
            }
        }
    }

    suspend fun importSkinPackage(sourceUri: Uri): Result<SkinConfig> =
        skinResult { saveCustomSkin(previewSkinPackage(sourceUri).getOrThrow()) }

    private fun loadCustomSkinsFromDisk(): List<SkinConfig> {
        val file = customSkinsFile
        if (!file.exists() && !File(file.path + ".bak").exists()) return emptyList()
        val data = AtomicFile(file).openRead().use { input ->
            require(input.channel.size() <= MAX_CATALOG_BYTES) { "自制皮肤列表过大" }
            input.bufferedReader().readText()
        }
        return json.parseToJsonElement(data).jsonArray.mapNotNull { item ->
            skinResult { sanitize(json.decodeFromJsonElement<SkinConfig>(item)) }.getOrNull()
        }.filter { skin -> skin.id.isNotBlank() && BuiltInSkins.all.none { it.id == skin.id } }
            .distinctBy { it.id }
    }

    private fun persistCustomSkins(list: List<SkinConfig>) {
        val file = AtomicFile(customSkinsFile)
        val bytes = json.encodeToString(list).toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_CATALOG_BYTES) { "自制皮肤列表过大" }
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
    }
}
