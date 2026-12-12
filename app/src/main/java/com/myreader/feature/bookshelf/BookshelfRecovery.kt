package com.myreader.feature.bookshelf

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import kotlinx.coroutines.NonCancellable
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/** Keep the original database ID and bookmarks. Never overwrite a file that came back online. */
internal suspend fun restoreShelfFile(
    context: Context,
    manager: LocalLibraryManager,
    database: MyReaderDatabase,
    item: LibraryItemEntity,
    uri: Uri
) = withContext(Dispatchers.IO) {
    val resolver = context.contentResolver
    val name = manager.resolveDisplayName(uri).orEmpty()
    val type = LocalLibraryManager.detectMediaType(name, resolver.getType(uri).orEmpty())
    require(type == item.resolvedType()) { "文件格式不符，请选择原文件" }
    val extension = name.substringAfterLast('.', "").takeIf { it.matches(Regex("[a-zA-Z0-9]{1,10}")) }
        ?: LocalLibraryManager.defaultExtension(type)
    val copy = File.createTempFile("restored-", ".$extension", manager.libraryDir)
    try {
        val source = resolver.openInputStream(uri) ?: error("无法读取所选文件")
        source.use { input ->
            copy.outputStream().use { output ->
                val buffer = ByteArray(128 * 1024)
                var copied = 0L
                while (true) {
                    coroutineContext.ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    copied += read
                    require(item.fileSizeBytes <= 0 || copied <= item.fileSizeBytes) { "文件大小不符，请选择原文件" }
                }
            }
        }
        require(copy.length() > 0 && (item.fileSizeBytes <= 0 || copy.length() == item.fileSizeBytes)) {
            "文件大小不符，请选择原文件"
        }
        coroutineContext.ensureActive()
        // Once the DB commits, cancellation must never remove the referenced copy.
        withContext(NonCancellable) {
            database.withTransaction {
                val current = database.libraryDao().getById(item.id)
                check(current != null && !current.isPrivate && current.filePath == item.filePath &&
                    !File(item.filePath).canRead()) { "原文件已恢复或书库已变化，请重新打开" }
                database.libraryDao().updateFilePath(item.id, copy.absolutePath)
            }
        }
    } catch (failure: Exception) {
        copy.delete()
        throw failure
    }
}
