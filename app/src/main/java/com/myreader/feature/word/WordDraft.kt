package com.myreader.feature.word

import com.myreader.core.storage.readBoundedBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** One private draft per document revision. Never replay edits against a replaced file. */
internal class WordDraft(private val directory: File, itemId: String, path: String) {
    private val key = UUID.nameUUIDFromBytes("$itemId\u0000$path".toByteArray())
    private fun file(revision: String): File {
        require(revision.matches(Regex("[A-Za-z0-9_-]{43}")))
        return File(directory, "$key-$revision.json")
    }

    suspend fun load(revision: String): List<DocxBlock>? = withContext(Dispatchers.IO) {
        lock.withLock {
            val target = file(revision)
            if (!target.exists()) return@withLock null
            val data = target.inputStream().use { it.readBoundedBytes(LIMIT) }
            Json.decodeFromString<List<DocxBlock>>(data.decodeToString()).also { blocks ->
                require(blocks.isNotEmpty() && blocks.distinctBy { it.id }.size == blocks.size)
            }
        }
    }

    suspend fun store(revision: String, blocks: List<DocxBlock>?) = withContext(Dispatchers.IO) {
        lock.withLock {
            val target = file(revision)
            if (blocks == null) {
                check(!target.exists() || target.delete()) { "无法清除草稿" }
            } else {
                val data = Json.encodeToString(blocks).toByteArray()
                require(data.size <= LIMIT) { "草稿过大" }
                atomicWordWrite(target) { it.writeBytes(data) }
            }
        }
    }

    private companion object {
        const val LIMIT = 16 * 1024 * 1024
        val lock = Mutex()
    }
}
