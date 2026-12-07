package com.myreader.core.skin

import android.content.Context
import android.net.Uri
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private val Context.skinDataStore by preferencesDataStore(
    name = "myreader_skin_prefs",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

class SkinRepository(private val context: Context) {

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val activeSkinKey = stringPreferencesKey("active_skin_id")
    private val skinsDir: File get() = File(context.filesDir, "skins").apply { mkdirs() }
    private val customSkinsFile: File get() = File(skinsDir, "custom_skins.json")

    private val _allSkins = MutableStateFlow(BuiltInSkins.all)
    val allSkins: StateFlow<List<SkinConfig>> = _allSkins.asStateFlow()

    private val _activeSkin = MutableStateFlow(BuiltInSkins.InkPaper)
    val activeSkin: StateFlow<SkinConfig> = _activeSkin.asStateFlow()

    suspend fun initialize() = withContext(Dispatchers.IO) {
        val custom = loadCustomSkinsFromDisk()
        val combined = (BuiltInSkins.all + custom).distinctBy { it.id }
        _allSkins.value = combined

        val savedId = runCatching { context.skinDataStore.data.first()[activeSkinKey] }.getOrNull()
        val found = combined.firstOrNull { it.id == savedId } ?: BuiltInSkins.InkPaper
        _activeSkin.value = found
    }

    suspend fun selectSkin(skinId: String) = withContext(Dispatchers.IO) {
        val found = _allSkins.value.firstOrNull { it.id == skinId } ?: return@withContext
        _activeSkin.value = found
        context.skinDataStore.edit { it[activeSkinKey] = found.id }
    }

    suspend fun saveCustomSkin(skin: SkinConfig): SkinConfig = withContext(Dispatchers.IO) {
        val normalized = skin.copy(
            id = if (skin.id.isBlank() || skin.isBuiltIn) "custom_${UUID.randomUUID().toString().take(8)}" else skin.id,
            isBuiltIn = false
        )
        val currentCustom = loadCustomSkinsFromDisk().toMutableList()
        val idx = currentCustom.indexOfFirst { it.id == normalized.id }
        if (idx >= 0) {
            currentCustom[idx] = normalized
        } else {
            currentCustom.add(0, normalized)
        }
        persistCustomSkins(currentCustom)
        _allSkins.value = BuiltInSkins.all + currentCustom
        _activeSkin.value = normalized
        context.skinDataStore.edit { it[activeSkinKey] = normalized.id }
        normalized
    }

    suspend fun deleteCustomSkin(skinId: String) = withContext(Dispatchers.IO) {
        val currentCustom = loadCustomSkinsFromDisk().toMutableList()
        val target = currentCustom.firstOrNull { it.id == skinId } ?: return@withContext
        target.backgroundImagePath?.let { path ->
            runCatching { File(path).delete() }
        }
        currentCustom.removeAll { it.id == skinId }
        persistCustomSkins(currentCustom)
        _allSkins.value = BuiltInSkins.all + currentCustom
        if (_activeSkin.value.id == skinId) {
            selectSkin(BuiltInSkins.InkPaper.id)
        }
    }

    suspend fun importBackgroundImage(uri: Uri): String? = withContext(Dispatchers.IO) {
        runCatching {
            val destFile = File(skinsDir, "bg_${UUID.randomUUID().toString().take(8)}.img")
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output)
                }
            } ?: return@withContext null
            destFile.absolutePath
        }.getOrNull()
    }

    /**
     * Exports a skin as a portable `.mrskin` ZIP package containing `skin.json` and optional `background.img`.
     */
    suspend fun exportSkinPackage(skin: SkinConfig, targetUri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val hasBg = !skin.backgroundImagePath.isNullOrBlank() && File(skin.backgroundImagePath).exists()
            val portableSkin = skin.copy(
                isBuiltIn = false,
                backgroundImagePath = if (hasBg) "background.img" else null
            )
            context.contentResolver.openOutputStream(targetUri)?.use { rawOut ->
                ZipOutputStream(rawOut).use { zip ->
                    zip.putNextEntry(ZipEntry("skin.json"))
                    zip.write(json.encodeToString(portableSkin).toByteArray(Charsets.UTF_8))
                    zip.closeEntry()

                    if (hasBg) {
                        val bgFile = File(skin.backgroundImagePath!!)
                        zip.putNextEntry(ZipEntry("background.img"))
                        FileInputStream(bgFile).use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
            } ?: error("无法打开导出路径")
        }
    }

    /**
     * Imports a `.mrskin` ZIP package (or raw `.json` skin file) and activates it immediately.
     */
    suspend fun importSkinPackage(sourceUri: Uri): Result<SkinConfig> = withContext(Dispatchers.IO) {
        runCatching {
            val tempDir = File(context.cacheDir, "skin_import_${UUID.randomUUID().toString().take(6)}")
            tempDir.mkdirs()
            try {
                var skinJsonText: String? = null
                var importedBgFile: File? = null

                val bytes = context.contentResolver.openInputStream(sourceUri)?.use { it.readBytes() }
                    ?: error("无法读取皮肤包")

                // Detect ZIP magic header (PK) vs raw JSON
                if (bytes.size >= 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) {
                    ZipInputStream(bytes.inputStream()).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            when {
                                entry.name.endsWith("skin.json") -> {
                                    skinJsonText = zis.readBytes().toString(Charsets.UTF_8)
                                }
                                entry.name.startsWith("background") -> {
                                    val dest = File(skinsDir, "bg_${UUID.randomUUID().toString().take(8)}.img")
                                    FileOutputStream(dest).use { out -> zis.copyTo(out) }
                                    importedBgFile = dest
                                }
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                } else {
                    skinJsonText = bytes.toString(Charsets.UTF_8)
                }

                val parsed = json.decodeFromString<SkinConfig>(
                    skinJsonText ?: error("皮肤包内缺少 skin.json")
                )
                val readySkin = parsed.copy(
                    id = "imported_${UUID.randomUUID().toString().take(8)}",
                    isBuiltIn = false,
                    backgroundImagePath = importedBgFile?.absolutePath
                )
                saveCustomSkin(readySkin)
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    private fun loadCustomSkinsFromDisk(): List<SkinConfig> {
        if (!customSkinsFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<SkinConfig>>(customSkinsFile.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    private fun persistCustomSkins(list: List<SkinConfig>) {
        customSkinsFile.writeText(json.encodeToString(list), Charsets.UTF_8)
    }
}
