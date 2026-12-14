package com.myreader.core.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.room.withTransaction
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.catch
import java.nio.file.Files
import com.myreader.feature.comic.ComicArchiveEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID

data class StorageLocationOption(
    val label: String,
    val description: String,
    val directory: File,
    val freeBytes: Long,
    val isCurrent: Boolean
)

data class StorageRelocationResult(
    val newDir: File,
    val migratedFiles: Int,
    val migratedBytes: Long,
    val skippedFiles: Int,
    val didMigrateFiles: Boolean
)

class LocalLibraryManager(
    private val context: Context,
    private val database: MyReaderDatabase
) {
    private val storagePrefs = context.getSharedPreferences("myreader_storage_prefs", Context.MODE_PRIVATE)
    private val defaultLibraryDir: File get() = File(context.filesDir, "library").apply { mkdirs() }

    private val _currentStoragePath = MutableStateFlow(resolveActiveLibraryDir().absolutePath)
    val currentStoragePath: StateFlow<String> = _currentStoragePath.asStateFlow()

    val libraryDir: File
        get() = resolveActiveLibraryDir()

    val coversDir: File get() = File(context.filesDir, "covers").apply { mkdirs() }

    private fun resolveActiveLibraryDir(): File {
        val custom = runCatching { storagePrefs.getString("library_root_path", null) }.getOrNull()?.trim().orEmpty()
        if (custom.isNotEmpty()) {
            val dir = File(custom)
            val usable = runCatching { (dir.exists() && dir.isDirectory) || (!dir.exists() && dir.mkdirs()) }.getOrDefault(false)
            if (usable) return dir
        }
        return defaultLibraryDir
    }

    fun availableStorageLocations(): List<StorageLocationOption> {
        val currentCanonical = runCatching { libraryDir.canonicalPath }.getOrDefault(libraryDir.absolutePath)
        val options = mutableListOf<StorageLocationOption>()
        val seen = HashSet<String>()

        fun addCandidate(label: String, desc: String, dir: File?) {
            if (dir == null) return
            val canonical = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            if (!seen.add(canonical)) return
            val probeDir = if (dir.exists()) dir else dir.parentFile ?: dir
            val free = runCatching { probeDir.usableSpace }.getOrDefault(0L)
            options.add(
                StorageLocationOption(
                    label = label,
                    description = desc,
                    directory = dir,
                    freeBytes = free,
                    isCurrent = canonical == currentCanonical
                )
            )
        }

        addCandidate(
            label = "应用内部存储（默认）",
            desc = "读写速度最快，随应用卸载自动清理",
            dir = File(context.filesDir, "library")
        )

        val externalDirs = runCatching { context.getExternalFilesDirs("library") }.getOrNull().orEmpty().filterNotNull()
        externalDirs.forEachIndexed { idx, dir ->
            if (idx == 0) {
                addCandidate(
                    label = "手机外部专属目录",
                    desc = "位于 Android/data/.../library，方便 USB 与文件管理器访问",
                    dir = dir
                )
            } else {
                addCandidate(
                    label = "外置 SD 卡 / 扩展存储 #$idx",
                    desc = "大容量扩展卡目录，减轻手机内置空间占用",
                    dir = dir
                )
            }
        }

        // If user previously chose a custom path not in presets, include it as current!
        val currentFile = libraryDir
        addCandidate(
            label = "当前自定义目录",
            desc = currentFile.absolutePath,
            dir = currentFile
        )
        return options
    }

    /**
     * Switches the active local library directory and optionally migrates existing public library files
     * atomically (copy + size verification + Room DB path update -> delete old file) with zero data loss.
     */
    suspend fun relocateLibraryStorage(
        targetDir: File,
        migrateFiles: Boolean,
        onProgress: (done: Int, total: Int, detail: String) -> Unit = { _, _, _ -> }
    ): Result<StorageRelocationResult> = withContext(Dispatchers.IO) {
        runCatching {
            val oldDir = libraryDir
            val oldCanon = oldDir.canonicalFile
            val newCanon = targetDir.canonicalFile

            require(oldCanon != newCanon) { "目标目录与当前仓库位置相同，无需修改" }
            require(!newCanon.path.startsWith(oldCanon.path + File.separator)) {
                "新仓库位置不能位于当前仓库目录内部"
            }
            require(!oldCanon.path.startsWith(newCanon.path + File.separator)) {
                "新仓库位置不能包含当前仓库目录"
            }
            if (!newCanon.exists()) {
                check(newCanon.mkdirs()) { "无法创建目标目录：${newCanon.absolutePath}" }
            }
            check(newCanon.isDirectory) { "目标路径不是有效文件夹" }

            // Verify real writeability before touching any book!
            val probe = File(newCanon, ".myreader_write_probe_${System.currentTimeMillis()}")
            try {
                probe.writeText("ok")
            } catch (e: Throwable) {
                throw IllegalStateException("目标目录无写入权限（请选用应用外部目录、SD卡目录或授予存储权限）：${e.message}")
            } finally {
                probe.delete()
            }

            if (!migrateFiles) {
                storagePrefs.edit().putString("library_root_path", newCanon.absolutePath).apply()
                _currentStoragePath.value = newCanon.absolutePath
                return@runCatching StorageRelocationResult(
                    newDir = newCanon,
                    migratedFiles = 0,
                    migratedBytes = 0L,
                    skippedFiles = 0,
                    didMigrateFiles = false
                )
            }

            val items = database.libraryDao().getAllPublicSnapshot()
            val candidates = items.mapNotNull { item ->
                val src = File(item.filePath)
                if (src.exists() && src.isFile) item to src else null
            }
            val totalBytesNeeded = candidates.sumOf { it.second.length() }
            val usable = runCatching { newCanon.usableSpace }.getOrDefault(Long.MAX_VALUE)
            if (usable < totalBytesNeeded + 16L * 1024L * 1024L) {
                error("目标位置可用空间不足（需要 ${formatBytes(totalBytesNeeded)}，剩余 ${formatBytes(usable)}）")
            }

            var migratedCount = 0
            var migratedBytes = 0L
            var skippedCount = 0
            val total = candidates.size

            candidates.forEachIndexed { idx, (item, src) ->
                coroutineContext.ensureActive()
                onProgress(idx, total.coerceAtLeast(1), "正在搬运 ${idx + 1}/$total · ${item.title}")
                val srcCanon = runCatching { src.canonicalFile }.getOrDefault(src)
                if (srcCanon.parentFile == newCanon) {
                    skippedCount++
                    return@forEachIndexed
                }

                var dest = File(newCanon, src.name)
                if (dest.exists() && runCatching { dest.canonicalFile }.getOrDefault(dest) != srcCanon) {
                    val stem = src.nameWithoutExtension
                    val ext = src.extension.let { if (it.isNotEmpty()) ".$it" else "" }
                    dest = File(newCanon, "${stem}_${item.id.take(6)}$ext")
                }

                val tempPart = File(newCanon, ".migrate_${UUID.randomUUID().toString().take(8)}.part")
                try {
                    FileInputStream(src).use { input ->
                        FileOutputStream(tempPart).use { output ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                coroutineContext.ensureActive()
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                            }
                            output.flush()
                        }
                    }
                    check(tempPart.length() == src.length()) { "文件校验不完整：${item.title}" }
                    if (dest.exists()) dest.delete()
                    check(tempPart.renameTo(dest)) { "无法提交搬运文件：${item.title}" }
                    database.libraryDao().updateFilePath(item.id, dest.absolutePath)
                    // Delete original only AFTER verified copy & DB path commit
                    runCatching { src.delete() }
                    migratedCount++
                    migratedBytes += dest.length()
                } finally {
                    if (tempPart.exists()) tempPart.delete()
                }
            }

            storagePrefs.edit().putString("library_root_path", newCanon.absolutePath).apply()
            _currentStoragePath.value = newCanon.absolutePath
            onProgress(total.coerceAtLeast(1), total.coerceAtLeast(1), "搬运完成，已切换仓库位置")

            StorageRelocationResult(
                newDir = newCanon,
                migratedFiles = migratedCount,
                migratedBytes = migratedBytes,
                skippedFiles = skippedCount,
                didMigrateFiles = true
            )
        }.onFailure { if (it is CancellationException) throw it }
    }

    private val folderPrefs = context.getSharedPreferences("myreader_folders_prefs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private val _customFolders = MutableStateFlow(loadSavedFolders())
    val customFolders: StateFlow<List<String>> = _customFolders.asStateFlow()

    private fun loadSavedFolders(): List<String> {
        val raw = runCatching { folderPrefs.getString("folders_json", null) }.getOrNull()
        val parsed = raw?.let { runCatching { json.decodeFromString<List<String>>(it) }.getOrNull() }
        return (parsed ?: listOf("默认书架")).distinct().ifEmpty { listOf("默认书架") }
    }

    private fun persistFolders(list: List<String>) {
        val cleaned = (listOf("默认书架") + list).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        folderPrefs.edit().putString("folders_json", json.encodeToString(cleaned)).apply()
        _customFolders.value = cleaned
    }

    fun createFolder(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || _customFolders.value.contains(trimmed)) return false
        persistFolders(_customFolders.value + trimmed)
        return true
    }

    suspend fun renameFolder(oldName: String, newName: String): Boolean = withContext(Dispatchers.IO) {
        val trimmed = newName.trim()
        if (oldName == "默认书架" || trimmed.isEmpty() || trimmed == oldName || _customFolders.value.contains(trimmed)) {
            return@withContext false
        }
        database.libraryDao().moveAllBetweenFolders(oldName, trimmed)
        persistFolders(_customFolders.value.map { if (it == oldName) trimmed else it })
        true
    }

    suspend fun deleteFolder(folderName: String) = withContext(Dispatchers.IO) {
        if (folderName == "默认书架") return@withContext
        database.libraryDao().moveAllBetweenFolders(folderName, "默认书架")
        persistFolders(_customFolders.value.filterNot { it == folderName })
    }

    suspend fun renameItem(itemId: String, newTitle: String) = withContext(Dispatchers.IO) {
        val trimmed = newTitle.trim()
        if (trimmed.isNotEmpty()) {
            database.libraryDao().updateTitle(itemId, trimmed)
        }
    }

    suspend fun moveItemToFolder(itemId: String, targetFolder: String) = withContext(Dispatchers.IO) {
        val trimmed = targetFolder.trim().ifEmpty { "默认书架" }
        if (!_customFolders.value.contains(trimmed)) {
            persistFolders(_customFolders.value + trimmed)
        }
        database.libraryDao().updateFolder(itemId, trimmed)
    }

    suspend fun importUris(
        uris: List<Uri>,
        folderTag: String = "默认书架",
        onFileProgress: (index: Int, count: Int, bytes: Long, totalBytes: Long) -> Unit = { _, _, _, _ -> },
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): List<LibraryItemEntity> = withContext(Dispatchers.IO) {
        val imported = mutableListOf<LibraryItemEntity>()
        uris.forEachIndexed { idx, uri ->
            onProgress(idx, uris.size)
            coroutineContext.ensureActive()
            importUri(uri, folderTag) { bytes, totalBytes ->
                onFileProgress(idx, uris.size, bytes, totalBytes)
            }.onSuccess { imported.add(it) }
        }
        onProgress(uris.size, uris.size)
        imported
    }

    suspend fun importUri(
        uri: Uri,
        folderTag: String = "默认书架",
        onProgress: (bytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<LibraryItemEntity> = withContext(Dispatchers.IO) {
        runCatching {
            val displayName = resolveDisplayName(uri) ?: "未命名文档_${System.currentTimeMillis()}"
            val mimeType = context.contentResolver.getType(uri).orEmpty()
            val mediaType = detectMediaType(displayName, mimeType)

            val ext = displayName.substringAfterLast('.', defaultExtension(mediaType)).lowercase()
            val id = UUID.randomUUID().toString()
            val destFile = File(libraryDir, "$id.$ext")

            val stagingDir = File(libraryDir, ".imports").apply { mkdirs() }
            val stagingFile = File.createTempFile("import-", ".part", stagingDir)
            try {
                val totalBytes = runCatching {
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
                    }
                }.getOrNull() ?: -1L
                onProgress(0L, totalBytes)
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(stagingFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var copied = 0L
                        var lastReport = 0L
                        while (true) {
                            coroutineContext.ensureActive()
                            val size = input.read(buffer)
                            if (size == -1) break
                            output.write(buffer, 0, size)
                            copied += size
                            if (copied - lastReport >= 1024 * 1024 || copied == totalBytes) {
                                onProgress(copied, totalBytes)
                                lastReport = copied
                            }
                        }
                        check(totalBytes <= 0L || copied == totalBytes) { "源文件长度不符，请重新导入" }
                        output.fd.sync()
                        if (copied != lastReport) onProgress(copied, totalBytes)
                    }
                } ?: error("无法读取所选文件")
                coroutineContext.ensureActive()
                check(stagingFile.renameTo(destFile)) { "无法保存导入的文件" }
            } finally {
                stagingFile.delete()
            }

            registerLocalFile(
                file = destFile,
                title = displayName.substringBeforeLast('.').ifBlank { displayName },
                mediaType = mediaType,
                folderTag = folderTag,
                id = id
            )
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun registerLocalFile(
        file: File,
        title: String,
        mediaType: MediaType,
        folderTag: String = "默认书架",
        isPrivate: Boolean = false,
        id: String = UUID.randomUUID().toString()
    ): LibraryItemEntity = withContext(Dispatchers.IO) {
        val coverPath = if (!isPrivate) generateCoverThumbnail(file, mediaType, id) else null
        val totalUnits = if (!isPrivate) inspectTotalUnits(file, mediaType) else 0L

        val entity = LibraryItemEntity(
            id = id,
            title = title,
            filePath = file.absolutePath,
            mediaType = mediaType.name,
            fileSizeBytes = computeSize(file),
            coverPath = coverPath,
            totalUnits = totalUnits,
            folderTag = folderTag,
            isPrivate = isPrivate,
            createdAt = System.currentTimeMillis(),
            lastOpenedAt = System.currentTimeMillis()
        )
        database.withTransaction {
            check(database.libraryDao().trashEntry(id) == null) { "文件已在回收站中" }
            database.libraryDao().upsert(entity)
        }
        entity
    }

    suspend fun registerComicFolder(
        directory: File,
        folderTag: String = "默认书架"
    ): LibraryItemEntity = registerLocalFile(
        file = directory,
        title = directory.name.ifBlank { "漫画文件夹" },
        mediaType = MediaType.COMIC,
        folderTag = folderTag
    )

    private fun computeSize(file: File): Long {
        if (!file.isDirectory) return file.length()
        return file.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    val trashItems get() = database.libraryDao().observeTrash().catch { emit(emptyList()) }

    // Soft deletion keeps the row, file and annotations in place as one Room transaction.
    suspend fun trashItem(item: LibraryItemEntity, expectedSha256: String? = null) = withContext(Dispatchers.IO) {
        val dao = database.libraryDao()
        val file = File(item.filePath)
        check(!item.isPrivate && !Files.isSymbolicLink(file.toPath()))
        val stamp = LibraryTrashEntry(item.id, System.currentTimeMillis(), item.filePath, file.length(), file.lastModified())
        if (expectedSha256 != null) {
            val job = coroutineContext
            check(ContentFingerprint.sha256(file) { job.ensureActive() } == expectedSha256) { "文件内容已变化，请重新检查" }
        }
        database.withTransaction {
            val current = checkNotNull(dao.getById(item.id)) { "项目已被移动" }
            check(!current.isPrivate && current.filePath == item.filePath && current.createdAt == item.createdAt)
            check(stamp.fileBytes == file.length() && stamp.modifiedAt == file.lastModified())
            dao.markTrashed(stamp)
        }
    }

    suspend fun restoreItem(item: LibraryItemEntity) = withContext(Dispatchers.IO) {
        val dao = database.libraryDao()
        database.withTransaction {
            val current = checkNotNull(dao.getByIdIncludingTrash(item.id))
            val stamp = checkNotNull(dao.trashEntry(item.id))
            check(!current.isPrivate && current.filePath == stamp.originalPath && current.filePath == item.filePath)
            dao.unmarkTrashed(item.id)
        }
    }

    suspend fun purgeItem(item: LibraryItemEntity) = removePublicFile(item, fromTrash = true)

    // Only for confirmed LAN offload which explicitly requests freeing local storage.
    suspend fun deleteItem(item: LibraryItemEntity) = removePublicFile(item, fromTrash = false)

    private suspend fun removePublicFile(item: LibraryItemEntity, fromTrash: Boolean) = withContext(Dispatchers.IO) {
        val dao = database.libraryDao()
        val roots = buildSet {
            add(defaultLibraryDir.canonicalFile)
            context.getExternalFilesDirs("library").filterNotNull().forEach { add(it.canonicalFile) }
        }
        coroutineContext.ensureActive()
        withContext(NonCancellable) {
            database.withTransaction {
                val current = checkNotNull(dao.getByIdIncludingTrash(item.id))
                val stamp = dao.trashEntry(item.id)
                check((stamp != null) == fromTrash && !current.isPrivate && !item.isPrivate)
                check(current.filePath == item.filePath && current.createdAt == item.createdAt)
                val file = File(current.filePath)
                val others = dao.getAllPublicIncludingTrash() + dao.getAllPrivateSnapshot()
                val shared = others.filter { it.id != item.id }.flatMap {
                    listOfNotNull(it.filePath, it.coverPath)
                }.map { File(it).canonicalFile }.toSet()
                val cover = current.coverPath?.let { File(it) }
                // External files, user directories and shared paths are only unlinked from the shelf.
                if (file.canonicalFile !in shared && file.parentFile?.canonicalFile?.let(roots::contains) == true && !file.name.startsWith(".")) {
                    check(!Files.isSymbolicLink(file.toPath()))
                    if (stamp != null) check(stamp.originalPath == file.path)
                    if (file.isFile) {
                        if (stamp != null) check(stamp.fileBytes == file.length() && stamp.modifiedAt == file.lastModified()) {
                            "文件已被替换，请先恢复并检查"
                        }
                        Files.delete(file.toPath())
                    } else {
                        check(fromTrash && (file.isDirectory || Files.notExists(file.toPath())))
                    }
                } else check(fromTrash) { "已保留外部文件或共享副本" }
                if (cover != null && cover.parentFile?.canonicalFile == coversDir.canonicalFile &&
                    !Files.isSymbolicLink(cover.toPath()) && cover.isFile && cover.canonicalFile !in shared
                ) runCatching { Files.deleteIfExists(cover.toPath()) }
                database.bookmarkDao().deleteForItem(item.id)
                dao.unmarkTrashed(item.id)
                dao.delete(current)
            }
        }
    }

    fun resolveDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun generateCoverThumbnail(file: File, type: MediaType, id: String): String? {
        return runCatching {
            val bitmap: Bitmap? = when (type) {
                MediaType.PDF -> {
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                        PdfRenderer(pfd).use { renderer ->
                            if (renderer.pageCount > 0) {
                                renderer.openPage(0).use { page ->
                                    val targetW = 360
                                    val targetH = (page.height.toFloat() / page.width.coerceAtLeast(1) * targetW)
                                        .toInt().coerceIn(240, 640)
                                    Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888).also { bmp ->
                                        bmp.eraseColor(android.graphics.Color.WHITE)
                                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    }
                                }
                            } else null
                        }
                    }
                }
                MediaType.IMAGE -> {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.absolutePath, bounds)
                    if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                        var sample = 1
                        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 540) sample *= 2
                        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                        BitmapFactory.decodeFile(file.absolutePath, opts)
                    } else null
                }
                MediaType.COMIC -> {
                    val bytes = ComicArchiveEngine.extractFirstImageBytes(file)
                    if (bytes != null) {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                            var sample = 1
                            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 540) sample *= 2
                            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                        } else null
                    } else null
                }
                MediaType.VIDEO -> {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(file.absolutePath)
                        retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    } finally {
                        retriever.release()
                    }
                }
                else -> null
            }

            if (bitmap != null) {
                val out = File(coversDir, "$id.jpg")
                FileOutputStream(out).use { fos ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 82, fos)
                }
                bitmap.recycle()
                out.absolutePath
            } else null
        }.getOrNull()
    }

    private fun inspectTotalUnits(file: File, type: MediaType): Long {
        return runCatching {
            when (type) {
                MediaType.PDF -> ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { it.pageCount.toLong() }
                }
                MediaType.IMAGE -> 1L
                MediaType.PPT -> java.util.zip.ZipFile(file).use { zip ->
                    zip.entries().asSequence()
                        .count { it.name.startsWith("ppt/slides/slide") && it.name.endsWith(".xml") }
                        .toLong()
                }
                MediaType.COMIC -> ComicArchiveEngine.countPages(file).toLong()
                MediaType.VIDEO, MediaType.AUDIO -> {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(file.absolutePath)
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    } finally {
                        retriever.release()
                    }
                }
                else -> computeSize(file)
            }
        }.getOrDefault(0L)
    }

    companion object {
        fun detectMediaType(name: String, mime: String): MediaType {
            val lower = name.lowercase()
            return when {
                lower.endsWith(".pdf") || mime.contains("pdf") -> MediaType.PDF
                lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
                    lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".bmp") ||
                    lower.endsWith(".heic") || lower.endsWith(".heif") || mime.startsWith("image/") -> MediaType.IMAGE
                lower.endsWith(".epub") || mime.contains("epub") -> MediaType.EPUB
                lower.endsWith(".docx") || mime.contains("wordprocessingml") -> MediaType.WORD
                lower.endsWith(".pptx") || mime.contains("presentationml") -> MediaType.PPT
                lower.endsWith(".cbz") || lower.endsWith(".cbr") || lower.endsWith(".cb7") ||
                    lower.endsWith(".zip") || mime.contains("comicbook") || mime.contains("rar") ||
                    mime.contains("7z") -> MediaType.COMIC
                lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm") ||
                    lower.endsWith(".mov") || lower.endsWith(".avi") || mime.startsWith("video/") -> MediaType.VIDEO
                lower.endsWith(".mp3") || lower.endsWith(".m4b") || lower.endsWith(".m4a") ||
                    lower.endsWith(".ogg") || lower.endsWith(".wav") || lower.endsWith(".flac") ||
                    lower.endsWith(".aac") || mime.startsWith("audio/") -> MediaType.AUDIO
                else -> MediaType.TEXT
            }
        }

        fun defaultExtension(type: MediaType): String = when (type) {
            MediaType.PDF -> "pdf"
            MediaType.IMAGE -> "jpg"
            MediaType.TEXT -> "txt"
            MediaType.EPUB -> "epub"
            MediaType.WORD -> "docx"
            MediaType.PPT -> "pptx"
            MediaType.COMIC -> "cbz"
            MediaType.VIDEO -> "mp4"
            MediaType.AUDIO -> "mp3"
        }

        fun formatBytes(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024) return "${"%.1f".format(kb)} KB"
            val mb = kb / 1024.0
            if (mb < 1024) return "${"%.1f".format(mb)} MB"
            return "${"%.2f".format(mb / 1024.0)} GB"
        }

        /**
         * Natural sort comparator so `page_2.jpg` comes before `page_10.jpg`.
         */
        val NaturalNameComparator = Comparator<String> { a, b ->
            val chunksA = splitAlphaNum(a.lowercase())
            val chunksB = splitAlphaNum(b.lowercase())
            val len = minOf(chunksA.size, chunksB.size)
            for (i in 0 until len) {
                val ca = chunksA[i]
                val cb = chunksB[i]
                val numA = ca.toBigIntegerOrNull()
                val numB = cb.toBigIntegerOrNull()
                val cmp = if (numA != null && numB != null) {
                    numA.compareTo(numB)
                } else {
                    ca.compareTo(cb)
                }
                if (cmp != 0) return@Comparator cmp
            }
            chunksA.size.compareTo(chunksB.size)
        }

        private fun splitAlphaNum(s: String): List<String> {
            if (s.isEmpty()) return emptyList()
            val result = mutableListOf<String>()
            val current = StringBuilder()
            var isDigitMode = s[0].isDigit()
            for (ch in s) {
                val digit = ch.isDigit()
                if (digit != isDigitMode) {
                    result.add(current.toString())
                    current.clear()
                    isDigitMode = digit
                }
                current.append(ch)
            }
            if (current.isNotEmpty()) result.add(current.toString())
            return result
        }
    }
}
