package com.myreader.feature.storage

import android.content.Context
import android.os.StatFs
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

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
    val items: List<LibraryItemEntity>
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
 * Measures real filesystem usage across all media categories, encrypted vault,
 * skins, preview caches, and orphaned thumbnails/files.
 */
class StorageAnalyzer(
    private val context: Context,
    private val database: MyReaderDatabase
) {
    suspend fun analyze(): StorageReport = withContext(Dispatchers.IO) {
        val stat = runCatching { StatFs(context.filesDir.absolutePath) }.getOrNull()
        val deviceFree = stat?.availableBytes ?: 0L
        val deviceTotal = stat?.totalBytes ?: 0L

        val publicItems = database.libraryDao().getAllPublicSnapshot()
        val privateItems = database.libraryDao().getAllPrivateSnapshot()

        var videoBytes = 0L; var videoCount = 0
        var pdfBytes = 0L; var pdfCount = 0
        var imageBytes = 0L; var imageCount = 0
        var docBytes = 0L; var docCount = 0

        val referencedLibraryPaths = HashSet<String>(publicItems.size + privateItems.size)
        val referencedCoverPaths = HashSet<String>(publicItems.size)

        privateItems.mapTo(referencedLibraryPaths) { it.filePath }
        privateItems.mapNotNullTo(referencedCoverPaths) { it.coverPath }

        for (item in publicItems) {
            val realSize = File(item.filePath).takeIf { it.exists() }?.length() ?: item.fileSizeBytes
            referencedLibraryPaths.add(item.filePath)
            item.coverPath?.let { referencedCoverPaths.add(it) }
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

        // Skins & active covers
        val skinsBytes = directorySize(File(context.filesDir, "skins"))
        val coversDir = File(context.filesDir, "covers")
        var activeCoversBytes = 0L
        var orphanBytes = 0L
        var orphanCount = 0
        coversDir.listFiles()?.forEach { f ->
            if (f.isFile) {
                if (f.absolutePath in referencedCoverPaths) activeCoversBytes += f.length()
                else { orphanBytes += f.length(); orphanCount++ }
            }
        }

        // Unreferenced orphan files inside library/
        val libraryDir = File(context.filesDir, "library")
        libraryDir.listFiles()?.forEach { f ->
            if (f.isFile && f.absolutePath !in referencedLibraryPaths) {
                orphanBytes += f.length()
                orphanCount++
            }
        }

        // Reclaimable caches (LAN preview, vault ephemeral, Coil image cache, temp exports)
        val previewCacheBytes = directorySize(File(context.cacheDir, "lan_preview")) +
            directorySize(File(context.cacheDir, "vault_ephemeral")) +
            directorySize(File(context.cacheDir, "image_cache")) +
            directorySize(File(context.cacheDir, "exports"))
        val reclaimableTotal = previewCacheBytes + orphanBytes

        val buckets = listOf(
            StorageBucket("video", "高清视频", videoBytes, videoCount, 0xFF7B52AB),
            StorageBucket("pdf", "PDF 文档", pdfBytes, pdfCount, 0xFFC74B3A),
            StorageBucket("image", "图片图集", imageBytes, imageCount, 0xFF2D8A8A),
            StorageBucket("docs", "小说 / Office", docBytes, docCount, 0xFF3E8E5B),
            StorageBucket("vault", "隐私加密空间", vaultBytes, privateItems.size, 0xFF3A5BA0),
            StorageBucket("assets", "皮肤与封面", skinsBytes + activeCoversBytes, 0, 0xFF8C7355),
            StorageBucket("cache", "可清理缓存/残余", reclaimableTotal, orphanCount, 0xFFD99536)
        ).filter { it.bytes > 0L || it.id == "cache" }

        val appTotal = videoBytes + pdfBytes + imageBytes + docBytes + vaultBytes + skinsBytes + activeCoversBytes + reclaimableTotal

        val largest = publicItems
            .sortedByDescending { it.fileSizeBytes }
            .take(15)

        val duplicates = detectDuplicates(publicItems)

        StorageReport(
            deviceFreeBytes = deviceFree,
            deviceTotalBytes = deviceTotal,
            appTotalBytes = appTotal,
            buckets = buckets,
            reclaimableCacheBytes = reclaimableTotal,
            orphanFileCount = orphanCount,
            largestPublicItems = largest,
            duplicateGroups = duplicates
        )
    }

    /**
     * Safely deletes all ephemeral preview caches, image disk cache, and unreferenced orphan files.
     * Never touches any book in the database or any Privacy Vault item.
     */
    suspend fun cleanReclaimableCaches(): Long = withContext(Dispatchers.IO) {
        var freed = 0L
        val cacheDirs = listOf(
            File(context.cacheDir, "lan_preview"),
            File(context.cacheDir, "vault_ephemeral"),
            File(context.cacheDir, "image_cache"),
            File(context.cacheDir, "exports")
        )
        for (dir in cacheDirs) {
            freed += deleteChildrenAndCount(dir)
        }

        // Remove unreferenced orphan files in covers/ and library/
        val items = database.libraryDao().getAllPublicSnapshot() + database.libraryDao().getAllPrivateSnapshot()
        val validLibraryPaths = items.map { it.filePath }.toSet()
        val validCoverPaths = items.mapNotNull { it.coverPath }.toSet()

        File(context.filesDir, "covers").listFiles()?.forEach { f ->
            if (f.isFile && f.absolutePath !in validCoverPaths) {
                val len = f.length()
                if (f.delete()) freed += len
            }
        }
        File(context.filesDir, "library").listFiles()?.forEach { f ->
            if (f.isFile && f.absolutePath !in validLibraryPaths) {
                val len = f.length()
                if (f.delete()) freed += len
            }
        }
        freed
    }

    private fun directorySize(dir: File): Long {
        if (!dir.exists()) return 0L
        var sum = 0L
        dir.walkTopDown().forEach { if (it.isFile) sum += it.length() }
        return sum
    }

    private fun deleteChildrenAndCount(dir: File): Long {
        if (!dir.exists()) return 0L
        var freed = 0L
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) {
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
        fun detectDuplicates(items: List<LibraryItemEntity>): List<DuplicateGroup> {
            return items
                .filter { it.fileSizeBytes > 1024L }
                .groupBy { it.mediaType to it.fileSizeBytes }
                .values
                .filter { it.size >= 2 }
                .map { group ->
                    DuplicateGroup(
                        sizeBytes = group.first().fileSizeBytes,
                        mediaType = group.first().resolvedType(),
                        items = group.sortedByDescending { it.lastOpenedAt }
                    )
                }
                .sortedByDescending { it.sizeBytes * (it.items.size - 1) }
        }
    }
}
