package com.myreader.feature.storage

import android.content.Context
import android.os.StatFs
import com.myreader.core.storage.ContentFingerprint
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale

data class StorageBucket(
    val id: String,
    val label: String,
    val bytes: Long,
    val itemCount: Int,
    val colorHex: Long
)

data class DuplicateGroup(
    val sizeBytes: Long,
    val mediaType: MediaType,
    val items: List<LibraryItemEntity>,
    val sha256: String
)

data class StorageReport(
    val deviceFreeBytes: Long,
    val deviceTotalBytes: Long,
    val appTotalBytes: Long,
    val buckets: List<StorageBucket>,
    val reclaimableCacheBytes: Long,
    val orphanFileCount: Int,
    val largestPublicItems: List<LibraryItemEntity>,
    val duplicateGroups: List<DuplicateGroup>
)

/**
 * Deep Storage Sense diagnostics & cleanup engine.
 * Measures real filesystem usage across all media categories (including trashed items),
 * encrypted vault, skins, covers, ephemeral caches, and SHA-256 verified duplicate files.
 */
class StorageAnalyzer(
    private val context: Context,
    private val database: MyReaderDatabase
) {
    suspend fun analyze(checkDuplicates: Boolean = false): StorageReport = withContext(Dispatchers.IO) {
        val coroutineContext = currentCoroutineContext()
        coroutineContext.ensureActive()

        val stat = runCatching { StatFs(context.filesDir.absolutePath) }.getOrNull()
        val deviceFree = stat?.availableBytes ?: 0L
        val deviceTotal = stat?.totalBytes ?: 0L

        val allPublicItems = database.libraryDao().getAllPublicIncludingTrash()
        val activePublicItems = database.libraryDao().getAllPublicSnapshot()
        val privateItems = database.libraryDao().getAllPrivateSnapshot()

        var videoBytes = 0L; var videoCount = 0
        var pdfBytes = 0L; var pdfCount = 0
        var imageBytes = 0L; var imageCount = 0
        var docBytes = 0L; var docCount = 0

        val referencedLibraryPaths = HashSet<String>(allPublicItems.size + privateItems.size)
        val referencedCoverPaths = HashSet<String>(allPublicItems.size + privateItems.size)
        val countedPublicFilePaths = HashSet<String>(allPublicItems.size)

        privateItems.forEach { item ->
            addPathVariants(referencedLibraryPaths, item.filePath)
            item.coverPath?.let { addPathVariants(referencedCoverPaths, it) }
        }

        for (item in allPublicItems) {
            coroutineContext.ensureActive()
            addPathVariants(referencedLibraryPaths, item.filePath)
            item.coverPath?.let { addPathVariants(referencedCoverPaths, it) }

            val file = File(item.filePath)
            val pathKey = canonicalPathKey(file)
            val isFirstCount = pathKey.isEmpty() || countedPublicFilePaths.add(pathKey)
            val realSize = if (isFirstCount) {
                regularFileSizeOrNull(file) ?: item.fileSizeBytes.coerceAtLeast(0L)
            } else {
                0L
            }
            when (item.resolvedType()) {
                MediaType.VIDEO, MediaType.AUDIO -> { videoBytes += realSize; videoCount++ }
                MediaType.PDF -> { pdfBytes += realSize; pdfCount++ }
                MediaType.IMAGE, MediaType.COMIC -> { imageBytes += realSize; imageCount++ }
                MediaType.TEXT, MediaType.EPUB, MediaType.WORD, MediaType.PPT -> { docBytes += realSize; docCount++ }
            }
        }

        // Encrypted Privacy Vault footprint (vault dir actual disk size)
        val vaultDir = File(context.filesDir, "vault")
        val vaultBytes = directorySize(vaultDir)

        // Skins & covers (unreferenced files in covers/ and library/ are diagnostic only, never auto-deleted)
        val skinsBytes = directorySize(File(context.filesDir, "skins"))
        val coversDir = File(context.filesDir, "covers")
        var activeCoversBytes = 0L
        var orphanBytes = 0L
        var orphanCount = 0
        coversDir.listFiles()?.forEach { f ->
            val size = regularFileSizeOrNull(f) ?: return@forEach
            if (isReferencedPath(referencedCoverPaths, f)) {
                activeCoversBytes += size
            } else {
                orphanBytes += size
                orphanCount++
            }
        }

        val libraryDir = File(context.filesDir, "library")
        libraryDir.listFiles()?.forEach { f ->
            val size = regularFileSizeOrNull(f) ?: return@forEach
            if (!isReferencedPath(referencedLibraryPaths, f)) {
                orphanBytes += size
                orphanCount++
            }
        }

        // Reclaimable caches only (LAN preview, vault ephemeral, Coil image cache, temp exports)
        val previewCacheBytes = reclaimableCacheDirs().sumOf { directorySize(it) }

        val buckets = listOf(
            StorageBucket("video", "高清视频", videoBytes, videoCount, 0xFF7B52AB),
            StorageBucket("pdf", "PDF 文档", pdfBytes, pdfCount, 0xFFC74B3A),
            StorageBucket("image", "图片图集", imageBytes, imageCount, 0xFF2D8A8A),
            StorageBucket("docs", "小说 / Office", docBytes, docCount, 0xFF3E8E5B),
            StorageBucket("vault", "隐私加密空间", vaultBytes, privateItems.size, 0xFF3A5BA0),
            StorageBucket("assets", "皮肤与封面", skinsBytes + activeCoversBytes, 0, 0xFF8C7355),
            StorageBucket("orphan", "疑似未登记文件", orphanBytes, orphanCount, 0xFF7A7F88),
            StorageBucket("cache", "可清理缓存", previewCacheBytes, 0, 0xFFD99536)
        ).filter { it.bytes > 0L || it.id == "cache" }

        val appTotal = videoBytes + pdfBytes + imageBytes + docBytes +
            vaultBytes + skinsBytes + activeCoversBytes + orphanBytes + previewCacheBytes

        val largest = activePublicItems
            .sortedByDescending { it.fileSizeBytes }
            .take(15)

        val privatePaths = buildPathKeySet(privateItems)
        val allDbPathCounts = buildPathRefCounts(allPublicItems + privateItems)
        val duplicates = if (!checkDuplicates) emptyList() else detectDuplicates(
            items = activePublicItems,
            privateDirs = defaultPrivateDirs(),
            privatePaths = privatePaths,
            externalPathRefCounts = allDbPathCounts
        )

        StorageReport(
            deviceFreeBytes = deviceFree,
            deviceTotalBytes = deviceTotal,
            appTotalBytes = appTotal,
            buckets = buckets,
            reclaimableCacheBytes = previewCacheBytes,
            orphanFileCount = orphanCount,
            largestPublicItems = largest,
            duplicateGroups = duplicates
        )
    }

    /**
     * Re-verifies both the kept item and all target duplicate items against the live database
     * and current filesystem contents before moving duplicates to trash.
     * Throws an exception if any check fails.
     */
    suspend fun verifyDuplicates(group: DuplicateGroup): Unit = withContext(Dispatchers.IO) {
        val coroutineContext = currentCoroutineContext()
        coroutineContext.ensureActive()

        if (group.items.size < 2) {
            throw IllegalArgumentException("重复文件组至少需要保留文件与待清理文件")
        }
        if (group.sha256.isBlank()) {
            throw IllegalArgumentException("缺少文件 SHA-256 指纹，无法校验")
        }
        if (group.sizeBytes <= 0L) {
            throw IllegalArgumentException("重复文件大小无效，无法校验")
        }
        if (group.items.map { it.id }.toSet().size != group.items.size) {
            throw IllegalArgumentException("重复文件组包含重复的书库记录")
        }

        val activePublicById = database.libraryDao().getAllPublicSnapshot().associateBy { it.id }
        val allPublicItems = database.libraryDao().getAllPublicIncludingTrash()
        val privateItems = database.libraryDao().getAllPrivateSnapshot()
        val allDbItems = allPublicItems + privateItems

        val privateDirs = defaultPrivateDirs()
        val privatePaths = buildPathKeySet(privateItems)

        val dbItemsByPathKey = HashMap<String, MutableList<LibraryItemEntity>>(allDbItems.size)
        for (dbRecord in allDbItems) {
            if (dbRecord.filePath.isBlank()) continue
            val key = canonicalPathKey(File(dbRecord.filePath))
            if (key.isNotEmpty()) {
                dbItemsByPathKey.getOrPut(key) { mutableListOf() }.add(dbRecord)
            }
        }

        val seenKeys = HashSet<String>(group.items.size)
        val seenPaths = ArrayList<Path>(group.items.size)

        for ((index, expectedItem) in group.items.withIndex()) {
            coroutineContext.ensureActive()

            val dbItem = activePublicById[expectedItem.id]
                ?: throw IllegalStateException("书库记录「${expectedItem.title}」已删除、移入回收站或不再公开")

            if (dbItem.isPrivate) {
                throw IllegalStateException("拒绝处理私密空间记录「${dbItem.title}」")
            }
            if (dbItem.filePath.isBlank() || dbItem.filePath != expectedItem.filePath) {
                throw IllegalStateException("文件「${dbItem.title}」路径已变更，请重新扫描")
            }
            if (dbItem.resolvedType() != group.mediaType) {
                throw IllegalStateException("文件「${dbItem.title}」类型已变更，请重新扫描")
            }

            val file = File(dbItem.filePath)
            if (isPrivatePath(file, privateDirs, privatePaths)) {
                throw IllegalStateException("拒绝处理私密路径文件「${dbItem.title}」")
            }

            val path = runCatching { file.toPath() }.getOrElse { e ->
                throw IllegalStateException("文件路径无效「${dbItem.title}」", e)
            }
            if (runCatching { Files.isSymbolicLink(path) }.getOrDefault(true)) {
                throw IllegalStateException("拒绝处理符号链接「${dbItem.title}」")
            }

            val attrs = runCatching {
                Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            }.getOrElse { e ->
                throw IllegalStateException("无法读取文件「${dbItem.title}」，可能已移动或删除", e)
            }
            if (attrs.isDirectory || attrs.isSymbolicLink || !attrs.isRegularFile) {
                throw IllegalStateException("目标不是普通文件「${dbItem.title}」")
            }
            if (attrs.size() != group.sizeBytes) {
                throw IllegalStateException("文件「${dbItem.title}」大小已变化，请重新扫描")
            }

            val canonicalKey = canonicalPathKey(file)
            if (canonicalKey.isEmpty() || !seenKeys.add(canonicalKey)) {
                throw IllegalStateException("检测到相同路径文件「${dbItem.title}」，已取消去重")
            }
            if (seenPaths.any { prev -> runCatching { Files.isSameFile(prev, path) }.getOrDefault(false) }) {
                throw IllegalStateException("检测到指向同一物理文件「${dbItem.title}」，已取消去重")
            }
            seenPaths.add(path)

            if (index > 0) {
                val hasOtherSameKey = dbItemsByPathKey[canonicalKey]
                    .orEmpty()
                    .any { it.id != dbItem.id }
                if (hasOtherSameKey) {
                    throw IllegalStateException("文件「${dbItem.title}」仍被其他书库记录引用，已取消去重")
                }
            }

            val actualSha256 = try {
                ContentFingerprint.sha256(file) {
                    coroutineContext.ensureActive()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IllegalStateException("校验文件「${dbItem.title}」内容失败：${e.message ?: "无法读取"}", e)
            }

            if (!actualSha256.equals(group.sha256, ignoreCase = true)) {
                throw IllegalStateException("文件「${dbItem.title}」内容已变化，请重新扫描")
            }
        }
    }

    /**
     * Safely deletes ephemeral preview caches, image disk cache, and temp exports.
     * Never deletes files inside library/ or covers/, any database item, or any Privacy Vault item.
     */
    suspend fun cleanReclaimableCaches(): Long = withContext(Dispatchers.IO) {
        val coroutineContext = currentCoroutineContext()
        var freed = 0L
        for (dir in reclaimableCacheDirs()) {
            coroutineContext.ensureActive()
            freed += deleteChildrenAndCount(dir)
        }
        freed
    }

    private fun reclaimableCacheDirs(): List<File> = listOf(
        File(context.cacheDir, "lan_preview"),
        File(context.cacheDir, "vault_ephemeral"),
        File(context.cacheDir, "image_cache"),
        File(context.cacheDir, "exports")
    )

    private fun defaultPrivateDirs(): List<File> = listOf(
        File(context.filesDir, "vault"),
        File(context.cacheDir, "vault_ephemeral")
    )

    private fun directorySize(dir: File): Long {
        if (!dir.exists()) return 0L
        if (runCatching { Files.isSymbolicLink(dir.toPath()) }.getOrDefault(false)) return 0L
        var sum = 0L
        val stack = ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val children = current.listFiles() ?: continue
            for (child in children) {
                val path = runCatching { child.toPath() }.getOrNull() ?: continue
                val attrs = runCatching {
                    Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                }.getOrNull() ?: continue
                if (attrs.isSymbolicLink) continue
                if (attrs.isDirectory) {
                    stack.add(child)
                } else if (attrs.isRegularFile) {
                    sum += attrs.size()
                }
            }
        }
        return sum
    }

    private fun deleteChildrenAndCount(dir: File): Long {
        if (!dir.exists()) return 0L
        if (runCatching { Files.isSymbolicLink(dir.toPath()) }.getOrDefault(false)) return 0L
        var freed = 0L
        dir.listFiles()?.forEach { child ->
            val isSymlink = runCatching { Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)
            if (isSymlink) {
                child.delete()
            } else if (child.isDirectory) {
                freed += deleteChildrenAndCount(child)
                child.delete()
            } else {
                val len = child.length()
                if (child.delete()) freed += len
            }
        }
        return freed
    }

    companion object {
        private data class Candidate(
            val item: LibraryItemEntity,
            val file: File,
            val path: Path,
            val canonicalKey: String,
            val mediaType: MediaType,
            val actualSize: Long
        )

        /**
         * Two-stage duplicate detector:
         * 1. Pre-filters active public regular files by resolved media type and actual byte size,
         *    ignoring private items/paths, directories, symbolic links, and duplicate paths.
         * 2. Confirms identical file contents via streaming SHA-256 on [Dispatchers.IO].
         */
        suspend fun detectDuplicates(
            items: List<LibraryItemEntity>,
            privateDirs: List<File> = emptyList(),
            privatePaths: Set<String> = emptySet(),
            externalPathRefCounts: Map<String, Int> = emptyMap()
        ): List<DuplicateGroup> = withContext(Dispatchers.IO) {
            val coroutineContext = currentCoroutineContext()
            val candidates = ArrayList<Candidate>(items.size)
            val inputPathCounts = HashMap<String, Int>(items.size)

            for (item in items) {
                coroutineContext.ensureActive()
                if (item.isPrivate || item.filePath.isBlank()) continue

                val file = File(item.filePath)
                if (isPrivatePath(file, privateDirs, privatePaths)) continue

                val path = runCatching { file.toPath() }.getOrNull() ?: continue
                if (runCatching { Files.isSymbolicLink(path) }.getOrDefault(true)) continue

                val attrs = runCatching {
                    Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                }.getOrNull() ?: continue
                if (attrs.isDirectory || attrs.isSymbolicLink || !attrs.isRegularFile) continue

                val actualSize = attrs.size()
                if (actualSize <= 0L) continue

                val canonicalKey = canonicalPathKey(file)
                if (canonicalKey.isEmpty()) continue

                inputPathCounts[canonicalKey] = (inputPathCounts[canonicalKey] ?: 0) + 1
                candidates.add(
                    Candidate(
                        item = item,
                        file = file,
                        path = path,
                        canonicalKey = canonicalKey,
                        mediaType = item.resolvedType(),
                        actualSize = actualSize
                    )
                )
            }

            if (candidates.size < 2) return@withContext emptyList()

            val sortedCandidates = candidates.sortedWith(
                compareByDescending<Candidate> { it.item.lastOpenedAt }
                    .thenByDescending { it.item.createdAt }
                    .thenBy { it.item.id }
            )

            val seenKeys = HashSet<String>(sortedCandidates.size)
            val uniquePathCandidates = ArrayList<Candidate>(sortedCandidates.size)
            for (candidate in sortedCandidates) {
                if (seenKeys.add(candidate.canonicalKey)) {
                    uniquePathCandidates.add(candidate)
                }
            }

            val sharedPathKeys = HashSet<String>()
            for ((key, count) in inputPathCounts) {
                if (count > 1) sharedPathKeys.add(key)
            }
            for ((key, count) in externalPathRefCounts) {
                if (count > 1) sharedPathKeys.add(key)
            }

            val preFilteredBuckets = uniquePathCandidates
                .groupBy { it.mediaType to it.actualSize }
                .values
                .filter { it.size >= 2 }

            if (preFilteredBuckets.isEmpty()) return@withContext emptyList()

            val groups = ArrayList<DuplicateGroup>()
            for (bucket in preFilteredBuckets) {
                coroutineContext.ensureActive()

                val physicalUnique = ArrayList<Candidate>(bucket.size)
                for (candidate in bucket) {
                    val sameAsExisting = physicalUnique.any { prev ->
                        runCatching { Files.isSameFile(prev.path, candidate.path) }.getOrDefault(false)
                    }
                    if (!sameAsExisting) {
                        physicalUnique.add(candidate)
                    }
                }
                if (physicalUnique.size < 2) continue

                val byHash = LinkedHashMap<String, MutableList<Candidate>>()
                for (candidate in physicalUnique) {
                    coroutineContext.ensureActive()
                    val sha256 = try {
                        ContentFingerprint.sha256(candidate.file) {
                            coroutineContext.ensureActive()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        continue
                    }
                    if (sha256.isBlank()) continue

                    val postSize = regularFileSizeOrNull(candidate.file) ?: continue
                    if (postSize != candidate.actualSize) continue

                    byHash.getOrPut(sha256) { mutableListOf() }.add(candidate)
                }

                for ((sha256, matching) in byHash) {
                    if (matching.size < 2) continue
                    val independent = matching.filterNot { it.canonicalKey in sharedPathKeys }
                    if (independent.size < 2) continue
                    val kept = independent.first()
                    val deletable = independent.drop(1)
                    if (deletable.isEmpty()) continue

                    val groupItems = buildList(1 + deletable.size) {
                        add(kept.item)
                        deletable.forEach { add(it.item) }
                    }
                    groups.add(
                        DuplicateGroup(
                            sizeBytes = kept.actualSize,
                            mediaType = kept.mediaType,
                            items = groupItems,
                            sha256 = sha256
                        )
                    )
                }
            }

            groups.sortedByDescending { it.sizeBytes * (it.items.size - 1) }
        }

        private fun regularFileSizeOrNull(file: File): Long? {
            val path = runCatching { file.toPath() }.getOrNull() ?: return null
            if (runCatching { Files.isSymbolicLink(path) }.getOrDefault(true)) return null
            val attrs = runCatching {
                Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            }.getOrNull() ?: return null
            return if (!attrs.isDirectory && !attrs.isSymbolicLink && attrs.isRegularFile) {
                attrs.size()
            } else {
                null
            }
        }

        private fun canonicalPathKey(file: File): String {
            return runCatching { file.canonicalFile.toPath().normalize().toString() }
                .getOrElse {
                    runCatching { file.toPath().toAbsolutePath().normalize().toString() }
                        .getOrElse { file.absolutePath }
                }
        }

        private fun addPathVariants(target: MutableSet<String>, rawPath: String) {
            if (rawPath.isBlank()) return
            target.add(rawPath)
            val file = File(rawPath)
            target.add(file.absolutePath)
            runCatching { file.toPath().toAbsolutePath().normalize().toString() }
                .getOrNull()?.let { target.add(it) }
            runCatching { file.canonicalPath }
                .getOrNull()?.let { target.add(it) }
        }

        private fun isReferencedPath(referenced: Set<String>, file: File): Boolean {
            if (file.absolutePath in referenced) return true
            val normalized = runCatching { file.toPath().toAbsolutePath().normalize().toString() }.getOrNull()
            if (normalized != null && normalized in referenced) return true
            val canonical = runCatching { file.canonicalPath }.getOrNull()
            return canonical != null && canonical in referenced
        }

        private fun buildPathKeySet(items: List<LibraryItemEntity>): Set<String> {
            val keys = HashSet<String>(items.size)
            for (item in items) {
                if (item.filePath.isBlank()) continue
                addPathVariants(keys, item.filePath)
            }
            return keys
        }

        private fun buildPathRefCounts(items: List<LibraryItemEntity>): Map<String, Int> {
            val counts = HashMap<String, Int>(items.size)
            for (item in items) {
                if (item.filePath.isBlank()) continue
                val key = canonicalPathKey(File(item.filePath))
                if (key.isNotEmpty()) {
                    counts[key] = (counts[key] ?: 0) + 1
                }
            }
            return counts
        }

        private fun isPrivatePath(
            file: File,
            privateDirs: List<File>,
            privatePaths: Set<String>
        ): Boolean {
            if (privatePaths.isNotEmpty() && isReferencedPath(privatePaths, file)) return true
            if (privateDirs.any { dir -> isInsideDirectory(file, dir) }) return true

            val absPath = runCatching { file.toPath().toAbsolutePath().normalize() }.getOrNull()
            if (absPath != null && hasPrivatePathSegment(absPath, allowBareVaultSegment = privateDirs.isEmpty())) {
                return true
            }
            val canonPath = runCatching { file.canonicalFile.toPath().normalize() }.getOrNull()
            return canonPath != null && hasPrivatePathSegment(canonPath, allowBareVaultSegment = privateDirs.isEmpty())
        }

        private fun isInsideDirectory(file: File, dir: File): Boolean {
            val dirAbs = runCatching { dir.toPath().toAbsolutePath().normalize() }.getOrNull()
            val fileAbs = runCatching { file.toPath().toAbsolutePath().normalize() }.getOrNull()
            if (dirAbs != null && fileAbs != null && fileAbs.startsWith(dirAbs)) return true

            val dirCanon = runCatching { dir.canonicalFile.toPath().normalize() }.getOrNull()
            val fileCanon = runCatching { file.canonicalFile.toPath().normalize() }.getOrNull()
            return dirCanon != null && fileCanon != null && fileCanon.startsWith(dirCanon)
        }

        private fun hasPrivatePathSegment(path: Path, allowBareVaultSegment: Boolean): Boolean {
            val parts = (0 until path.nameCount).map {
                path.getName(it).toString().lowercase(Locale.ROOT)
            }
            if (".myreader_vault" in parts || "vault_ephemeral" in parts) return true
            if (allowBareVaultSegment && "vault" in parts) return true
            for (i in 0 until parts.size - 1) {
                if (parts[i] == "files" && parts[i + 1] == "vault") return true
            }
            return false
        }
    }
}
