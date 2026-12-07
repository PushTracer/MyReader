package com.myreader.core.lan

import android.content.Context
import androidx.room.withTransaction
import com.myreader.core.storage.BookSourceEntity
import com.myreader.core.storage.MyReaderDatabase
import com.myreader.feature.insights.ReadingStatsManager
import com.myreader.feature.insights.ReadingStatsStore
import com.myreader.feature.reader.scraper.LegadoRuleEngine
import com.myreader.feature.reader.scraper.OnlineReadingRecord
import com.myreader.feature.reader.scraper.OnlineReadingStore
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Serializable
internal data class LanLibraryState(
    val deviceId: String,
    val sources: List<JsonObject> = emptyList(),
    val onlineReads: List<OnlineReadingRecord> = emptyList(),
    val stats: ReadingStatsStore = ReadingStatsStore()
)

internal class LanLibraryStateStore(
    context: Context,
    private val database: MyReaderDatabase,
    private val stats: ReadingStatsManager
) {
    private val online = OnlineReadingStore.shared(context)

    suspend fun snapshot(deviceId: String): LanLibraryState {
        val sources = database.bookSourceDao().observeAll().first()
        return LanLibraryState(
            deviceId = deviceId,
            sources = sources.filter { !it.id.startsWith("builtin_") && it.headersJson.isBlank() }
                .filter { isShareableUrl(it.baseUrl) && it.searchUrlTemplate.substringAfter(',', "").isBlank() }
                .take(500).map(::exportSource),
            onlineReads = online.records.value.filter { isShareableUrl(it.bookUrl) && isShareableUrl(it.lastChapterUrl, optional = true) },
            stats = stats.localTotalsForSync()
        )
    }

    suspend fun merge(state: LanLibraryState, authenticatedDevice: String) {
        require(state.deviceId == authenticatedDevice && state.sources.size <= 500 && state.onlineReads.size <= 200)
        val imported = state.sources.mapNotNull { wire ->
            if ("header" in wire || !isShareableUrl((wire["bookSourceUrl"] as? JsonPrimitive)?.contentOrNull.orEmpty())) {
                return@mapNotNull null
            }
            val source = LegadoRuleEngine.parseLegadoJson(wire.toString()).sources.singleOrNull()
                ?: return@mapNotNull null
            val revision = (wire["updatedAt"] as? JsonPrimitive)?.longOrNull ?: 0L
            source.copy(updatedAt = revision.coerceIn(0L, System.currentTimeMillis() + 60_000))
        }
        if (imported.isNotEmpty()) {
            database.withTransaction {
                val dao = database.bookSourceDao()
                val current = dao.observeAll().first().associateBy { sourceKey(it) }
                val changes = imported.mapNotNull { source ->
                    val old = current[sourceKey(source)]
                    when {
                        old == null -> source
                        old.id.startsWith("builtin_") || old.headersJson.isNotBlank() -> null
                        source.updatedAt > old.updatedAt -> source.copy(id = old.id)
                        else -> null
                    }
                }
                if (changes.isNotEmpty()) dao.upsertAll(changes)
            }
        }
        val sourceIds = database.bookSourceDao().observeAll().first().associateBy(::sourceKey)
        val remoteSources = state.sources.associateBy { (it["id"] as? JsonPrimitive)?.contentOrNull.orEmpty() }
        val reads = state.onlineReads.mapNotNull { read ->
            if (!isShareableUrl(read.bookUrl) || !isShareableUrl(read.lastChapterUrl, optional = true) ||
                read.sourceType !in listOf(0, 2) || read.updatedAt < 0 ||
                read.lastChapterIndex < 0 || read.totalChapters < 0 || read.lastOffset < 0
            ) return@mapNotNull null
            val wire = remoteSources[read.sourceId]
            val localId = wire?.let {
                val url = (it["bookSourceUrl"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val name = (it["bookSourceName"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                sourceIds[sourceKey(url, name)]?.id
            } ?: read.sourceId
            read.copy(sourceId = localId, key = OnlineReadingStore.buildKey(localId, read.bookUrl),
                updatedAt = read.updatedAt.coerceAtMost(System.currentTimeMillis() + 60_000))
        }
        online.mergeFromLan(reads)
        stats.mergePeerTotals(authenticatedDevice, state.stats)
    }

    private fun sourceKey(source: BookSourceEntity) = sourceKey(source.baseUrl, source.name)
    private fun sourceKey(url: String, name: String) = url.trimEnd('/').lowercase() to name.lowercase()

    private fun isShareableUrl(value: String, optional: Boolean = false): Boolean {
        if (value.isEmpty()) return optional
        val url = value.toHttpUrlOrNull() ?: return false
        return url.username.isEmpty() && url.password.isEmpty() &&
            url.queryParameterNames.none { it.lowercase() in setOf("token", "access_token", "api_key", "password", "auth") }
    }

    private fun exportSource(source: BookSourceEntity): JsonObject = buildJsonObject {
        put("id", source.id)
        put("bookSourceName", source.name)
        put("bookSourceUrl", source.baseUrl)
        put("bookSourceType", source.sourceType)
        put("bookSourceGroup", source.groupTag)
        put("enabled", source.enabled)
        put("updatedAt", source.updatedAt)
        put("searchUrl", source.searchUrlTemplate)
        put("ruleSearch", buildJsonObject {
            put("bookList", source.searchResultSelector)
            put("name", source.titleSelector)
            put("bookUrl", source.linkSelector)
            put("author", source.authorSelector)
            put("coverUrl", source.coverSelector)
            put("intro", source.introSelector)
        })
        put("ruleBookInfo", buildJsonObject { put("tocUrl", source.bookInfoTocSelector) })
        val toc = LegadoRuleEngine.decodeTocRule4(source.tocSelector)
        put("ruleToc", buildJsonObject {
            put("chapterList", toc.listRule)
            put("chapterName", toc.nameRule)
            put("chapterUrl", toc.urlRule)
            put("nextTocUrl", toc.nextTocUrlRule)
        })
        val (content, next) = LegadoRuleEngine.decodeContentRule(source.contentSelector)
        put("ruleContent", buildJsonObject {
            put("content", content)
            put("nextContentUrl", next)
        })
    }
}
