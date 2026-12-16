package com.myreader.core.lan

import android.content.Context
import androidx.room.withTransaction
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

@Serializable
internal data class LanReadingAnchor(val position: Long, val units: Long, val percent: Float, val time: Long) {
    constructor(item: LibraryItemEntity) : this(item.lastPosition, item.totalUnits, item.progress, item.lastOpenedAt)
    fun matches(item: LibraryItemEntity): Boolean = this == LanReadingAnchor(item)
}

@Serializable
internal data class LanPositionReceipt(
    val id: String, val itemId: String, val title: String, val filePath: String, val modified: Long,
    val fingerprint: String, val before: LanReadingAnchor, val after: LanReadingAnchor
)

/** Private, bounded local receipts. Never sent over LAN with the active progress. */
internal class LanProgressRecovery private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("myreader_lan_position_undo", Context.MODE_PRIVATE)
    private val fingerprints = LanFingerprints()
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val state = MutableStateFlow(runCatching {
        json.decodeFromString<List<LanPositionReceipt>>(prefs.getString("items", "[]").orEmpty())
    }.getOrDefault(emptyList()).take(24))
    val receipts = state.asStateFlow()

    private fun persistLocked(items: List<LanPositionReceipt>) {
        runCatching { prefs.edit().putString("items", json.encodeToString(items)).apply() }
        state.value = items
    }

    suspend fun record(before: LibraryItemEntity, after: LibraryItemEntity) = withContext(Dispatchers.IO) {
        if (before.isPrivate || after.isPrivate || before.id != after.id || before.filePath != after.filePath) return@withContext
        if (before.lastOpenedAt == before.createdAt && before.lastPosition <= 0 && before.progress <= 0f) return@withContext
        val marker = LanReadingAnchor(before)
        val applied = LanReadingAnchor(after)
        if (marker.copy(time = applied.time) == applied) return@withContext
        val file = File(after.filePath)
        val modified = file.lastModified()
        val fingerprint = fingerprints.of(after)
        if (fingerprint.isEmpty() || !file.isFile || file.lastModified() != modified) return@withContext
        val receipt = LanPositionReceipt(UUID.randomUUID().toString(), after.id, after.title, after.filePath, modified,
            fingerprint, marker, applied)
        synchronized(lock) {
            if (state.value.any { it.itemId == receipt.itemId && it.after.time > receipt.after.time }) return@synchronized
            persistLocked(listOf(receipt) + state.value.filterNot { it.itemId == receipt.itemId }.take(23))
        }
    }

    suspend fun restore(database: MyReaderDatabase, id: String): Boolean = withContext(Dispatchers.IO) {
        val receipt = state.value.firstOrNull { it.id == id } ?: return@withContext false
        val restored = database.withTransaction {
            val dao = database.libraryDao()
            val item = dao.getById(receipt.itemId)?.takeUnless { it.isPrivate } ?: return@withTransaction false
            if (!receipt.after.matches(item) || receipt.filePath != item.filePath ||
                File(item.filePath).lastModified() != receipt.modified || fingerprints.of(item) != receipt.fingerprint ||
                item.lastOpenedAt == Long.MAX_VALUE
            ) return@withTransaction false
            dao.updateProgress(item.id, receipt.before.position, receipt.before.units, receipt.before.percent,
                maxOf(System.currentTimeMillis(), item.lastOpenedAt + 1))
            true
        }
        if (restored) synchronized(lock) { persistLocked(state.value.filterNot { it.id == receipt.id }) }
        restored
    }

    companion object {
        @Volatile private var instance: LanProgressRecovery? = null

        fun shared(context: Context): LanProgressRecovery = instance ?: synchronized(this) {
            instance ?: LanProgressRecovery(context.applicationContext).also { instance = it }
        }
    }
}
