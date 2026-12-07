package com.myreader.core.external

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

internal class SafTreeScanner(private val resolver: ContentResolver) {
    fun hasReadGrant(tree: Uri): Boolean =
        resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }

    fun rootName(tree: Uri): String {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
        return resolver.query(root, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }?.takeIf { it.isNotBlank() } ?: rootId.substringAfterLast('/').substringAfterLast(':')
            .ifBlank { "授权文件夹" }
    }

    suspend fun scan(tree: Uri): ExternalPage {
        check(hasReadGrant(tree)) { "文件夹授权已失效，请重新选择该文件夹" }
        val context = currentCoroutineContext()
        val pending = ArrayDeque<Pair<String, String>>()
        val visited = HashSet<String>()
        val entries = ArrayList<ExternalEntry>()
        pending.add(DocumentsContract.getTreeDocumentId(tree) to "")

        while (pending.isNotEmpty()) {
            context.ensureActive()
            val (directoryId, parentPath) = pending.removeLast()
            if (!visited.add(directoryId)) continue
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, directoryId)
            resolver.query(children, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    context.ensureActive()
                    val id = cursor.getString(0) ?: continue
                    val name = cursor.getString(1)?.takeIf { it.isNotBlank() } ?: continue
                    val mime = cursor.getString(2).orEmpty()
                    if (mime == Document.MIME_TYPE_DIR) {
                        pending.add(id to if (parentPath.isEmpty()) name else "$parentPath/$name")
                    } else {
                        if (cursor.getInt(4) and Document.FLAG_VIRTUAL_DOCUMENT != 0) continue
                        val type = supportedExternalMedia(name, mime) ?: continue
                        entries.add(
                            ExternalEntry(
                                title = name,
                                location = DocumentsContract.buildDocumentUriUsingTree(tree, id).toString(),
                                mediaType = type,
                                size = cursor.getLong(3).coerceAtLeast(0),
                                detail = parentPath,
                                identity = id
                            )
                        )
                    }
                }
                val error = cursor.extras.getString(DocumentsContract.EXTRA_ERROR)
                if (!error.isNullOrBlank()) throw IOException(error)
                if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) {
                    throw IOException("文件提供方仍在加载目录，请稍后刷新")
                }
            } ?: throw IOException("无法读取授权文件夹")
        }

        return ExternalPage(entries.distinctBy { it.identity }.sortedWith(
            compareBy<ExternalEntry> { it.detail.lowercase() }.thenBy { it.title.lowercase() }
        ))
    }

    private companion object {
        val projection = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_FLAGS
        )
    }
}
