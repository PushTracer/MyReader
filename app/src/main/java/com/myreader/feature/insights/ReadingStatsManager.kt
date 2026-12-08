package com.myreader.feature.insights

import com.myreader.feature.tablet.isInkNote
import com.myreader.feature.tablet.readerNoteLabel

import android.content.Context
import com.myreader.core.storage.BookmarkEntity
import com.myreader.core.storage.LibraryItemEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@Serializable
data class DailyReadingBucket(
    val date: String,
    val seconds: Long = 0L,
    val sessions: Int = 0
)

@Serializable
data class ReadingSessionRecord(
    val itemId: String,
    val title: String,
    val mediaType: String,
    val seconds: Long,
    val endedAt: Long
)

@Serializable
data class ReadingStatsStore(
    val daily: Map<String, DailyReadingBucket> = emptyMap(),
    val byMediaType: Map<String, Long> = emptyMap(),
    val recentSessions: List<ReadingSessionRecord> = emptyList()
)

data class HeatmapDay(
    val date: String,
    val seconds: Long,
    val level: Int // 0..4
)

data class ReadingStatsSummary(
    val totalSeconds: Long,
    val todaySeconds: Long,
    val streakDays: Int,
    val totalSessions: Int,
    val heatmap28: List<HeatmapDay>,
    val byMediaType: Map<String, Long>,
    val recentSessions: List<ReadingSessionRecord>
)

/**
 * Pure-Kotlin logic + SharedPreferences persistence for reading analytics,
 * 28-day heatmap, consecutive reading streak, and Markdown notes export.
 */
class ReadingStatsManager(context: Context) {
    private val prefs = context.getSharedPreferences("myreader_reading_stats", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private val _summary = MutableStateFlow(computeSummary(withPeerTotals(loadStore())))
    val summary: StateFlow<ReadingStatsSummary> = _summary.asStateFlow()

    private fun loadStore(): ReadingStatsStore {
        val raw = runCatching { prefs.getString("stats_json", null) }.getOrNull() ?: return ReadingStatsStore()
        return runCatching { json.decodeFromString<ReadingStatsStore>(raw) }.getOrDefault(ReadingStatsStore())
    }

    private fun saveStore(store: ReadingStatsStore) {
        prefs.edit().putString("stats_json", json.encodeToString(store)).apply()
        _summary.value = computeSummary(withPeerTotals(store))
    }

    @Synchronized
    fun recordSession(
        itemId: String,
        title: String,
        mediaType: String,
        durationSeconds: Long,
        endedAtMillis: Long = System.currentTimeMillis()
    ) {
        val clamped = durationSeconds.coerceIn(0L, 12L * 3600L)
        if (clamped < 5L) return // Ignore accidental <5s opens
        val updated = recordIntoStore(loadStore(), itemId, title, mediaType, clamped, endedAtMillis)
        saveStore(updated)
    }

    @Synchronized
    fun refresh() {
        _summary.value = computeSummary(withPeerTotals(loadStore()))
    }

    @Synchronized
    internal fun localTotalsForSync(): ReadingStatsStore = loadStore().copy(recentSessions = emptyList())

    @Synchronized
    internal fun mergePeerTotals(deviceId: String, incoming: ReadingStatsStore) {
        val clean = ReadingStatsStore(
            daily = incoming.daily.filter { (date, bucket) ->
                date.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")) &&
                    bucket.seconds in 0..31_536_000L && bucket.sessions in 0..100_000
            }.mapValues { (date, bucket) -> bucket.copy(date = date) },
            byMediaType = incoming.byMediaType.filter { (media, seconds) ->
                media.length in 1..24 && seconds in 0..31_536_000_000L
            }
        )
        if (clean.daily.size > 4000 || clean.byMediaType.size > 24) return
        val key = "peer_stats.$deviceId"
        val encoded = json.encodeToString(clean)
        if (runCatching { prefs.getString(key, null) }.getOrNull() == encoded) return
        prefs.edit().putString(key, encoded).apply()
        refresh()
    }

    private fun withPeerTotals(local: ReadingStatsStore): ReadingStatsStore {
        val daily = local.daily.toMutableMap()
        val formats = local.byMediaType.toMutableMap()
        for ((key, raw) in prefs.all) {
            if (!key.startsWith("peer_stats.") || raw !is String) continue
            val peer = runCatching { json.decodeFromString<ReadingStatsStore>(raw) }.getOrNull() ?: continue
            for ((date, bucket) in peer.daily) {
                val previous = daily[date] ?: DailyReadingBucket(date)
                daily[date] = previous.copy(seconds = previous.seconds + bucket.seconds,
                    sessions = previous.sessions + bucket.sessions)
            }
            for ((media, seconds) in peer.byMediaType) formats[media] = (formats[media] ?: 0L) + seconds
        }
        return local.copy(daily = daily, byMediaType = formats)
    }

    companion object {
        private fun formatDate(millis: Long): String {
            return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(millis))
        }

        fun recordIntoStore(
            store: ReadingStatsStore,
            itemId: String,
            title: String,
            mediaType: String,
            durationSeconds: Long,
            endedAtMillis: Long
        ): ReadingStatsStore {
            val dayKey = formatDate(endedAtMillis)
            val prev = store.daily[dayKey] ?: DailyReadingBucket(date = dayKey)
            val nextDaily = store.daily.toMutableMap().apply {
                put(dayKey, prev.copy(seconds = prev.seconds + durationSeconds, sessions = prev.sessions + 1))
            }
            val nextByType = store.byMediaType.toMutableMap().apply {
                put(mediaType, (this[mediaType] ?: 0L) + durationSeconds)
            }
            val nextRecent = (listOf(ReadingSessionRecord(itemId, title, mediaType, durationSeconds, endedAtMillis)) + store.recentSessions)
                .take(40)
            return ReadingStatsStore(
                daily = nextDaily,
                byMediaType = nextByType,
                recentSessions = nextRecent
            )
        }

        fun computeSummary(store: ReadingStatsStore, nowMillis: Long = System.currentTimeMillis()): ReadingStatsSummary {
            val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }
            val todayKey = formatDate(nowMillis)
            val todaySec = store.daily[todayKey]?.seconds ?: 0L
            val totalSec = store.daily.values.sumOf { it.seconds }
            val totalSessions = store.daily.values.sumOf { it.sessions }

            // Build 28-day heatmap (oldest -> today)
            val days = mutableListOf<HeatmapDay>()
            for (offset in 27 downTo 0) {
                val c = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -offset) }
                val key = formatDate(c.timeInMillis)
                val sec = store.daily[key]?.seconds ?: 0L
                val lvl = when {
                    sec <= 0L -> 0
                    sec < 300L -> 1
                    sec < 1200L -> 2
                    sec < 2700L -> 3
                    else -> 4
                }
                days.add(HeatmapDay(date = key, seconds = sec, level = lvl))
            }

            // Compute consecutive streak ending today (or yesterday if today hasn't started yet)
            var streak = 0
            val checkCal = cal.clone() as Calendar
            if ((store.daily[todayKey]?.seconds ?: 0L) <= 0L) {
                checkCal.add(Calendar.DAY_OF_YEAR, -1)
            }
            while (true) {
                val k = formatDate(checkCal.timeInMillis)
                if ((store.daily[k]?.seconds ?: 0L) > 0L) {
                    streak++
                    checkCal.add(Calendar.DAY_OF_YEAR, -1)
                } else {
                    break
                }
            }

            return ReadingStatsSummary(
                totalSeconds = totalSec,
                todaySeconds = todaySec,
                streakDays = streak,
                totalSessions = totalSessions,
                heatmap28 = days,
                byMediaType = store.byMediaType,
                recentSessions = store.recentSessions
            )
        }

        fun formatDuration(seconds: Long): String {
            if (seconds < 60L) return "${seconds}秒"
            val mins = seconds / 60L
            if (mins < 60L) return "${mins}分钟"
            val hrs = mins / 60L
            val rem = mins % 60L
            return if (rem == 0L) "${hrs}小时" else "${hrs}小时${rem}分"
        }

        /**
         * Exports all bookmarks & reading notes grouped by book into clean Markdown.
         */
        fun buildNotesMarkdown(
            items: List<LibraryItemEntity>,
            bookmarks: List<BookmarkEntity>
        ): String {
            val itemMap = items.associateBy { it.id }
            val df = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            val sb = StringBuilder()
            sb.append("# MyReader 阅读笔记与书签导出\n\n")
            sb.append("> 导出时间：").append(df.format(Date())).append(" · 共 ").append(bookmarks.size).append(" 条记录\n\n")

            if (bookmarks.isEmpty()) {
                sb.append("_暂无书签或笔记记录。_\n")
                return sb.toString()
            }

            val grouped = bookmarks.groupBy { it.itemId }
            for ((itemId, list) in grouped) {
                val book = itemMap[itemId]
                val title = book?.title ?: "未关联书籍 ($itemId)"
                val type = book?.resolvedType()?.badge ?: "DOC"
                sb.append("## 《").append(title).append("》 [").append(type).append("]\n\n")
                for (bm in list.sortedBy { it.position }) {
                    sb.append("- **").append(bm.readerNoteLabel).append("**")
                    if (bm.createdAt > 0L) {
                        sb.append(" _(").append(df.format(Date(bm.createdAt))).append(")_")
                    }
                    sb.append('\n')
                    if (bm.isInkNote) {
                        sb.append("  - 位置 ").append(bm.position + 1).append('\n')
                    } else if (bm.excerpt.isNotBlank()) {
                        sb.append("  > ").append(bm.excerpt.replace('\n', ' ')).append('\n')
                    }
                    if (bm.note.isNotBlank()) {
                        sb.append("  - 笔记：").append(bm.note.replace('\n', ' ')).append('\n')
                    }
                }
                sb.append('\n')
            }
            return sb.toString()
        }
    }
}
