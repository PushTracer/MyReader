package com.myreader.feature.bookshelf

import com.myreader.core.storage.LibraryItemEntity
import java.util.Locale

private const val RECENT_WINDOW_MS = 14 * 24 * 60 * 60 * 1000L
private val downloadedFolders = setOf("网文下载", "漫画订阅", "subscriptions", "remote cache")
private val seriesPattern = Regex(
    """^(.+?)[\s:：·-]*(?:第\s*([0-9]{1,3}|[一二三四五六七八九十]{1,3})\s*[卷册部]|(?:vol(?:ume)?\.?|part|book)\s*([0-9]{1,3}))[\s.。]*$""",
    RegexOption.IGNORE_CASE
)

internal enum class SmartShelf(val label: String) {
    ALL("全部状态"), ACTIVE("正在阅读"), UNFINISHED("尚未读完"), NEW("近 14 天新增"),
    DOWNLOADED("已下载未开始"), SERIES("按系列筛选");

    fun matches(progress: Float, created: Long, opened: Long, folder: String, now: Long): Boolean {
        val started = progress > 0f || (created > 0L && opened > created)
        return when (this) {
            ALL, SERIES -> true
            ACTIVE -> started && progress < 1f
            UNFINISHED -> progress < 1f
            NEW -> created > 0L && created <= now && now - created <= RECENT_WINDOW_MS
            DOWNLOADED -> !started && folder.trim().lowercase(Locale.ROOT) in downloadedFolders
        }
    }
}

internal data class SeriesVolume(val name: String, val number: Int)

internal fun seriesVolume(title: String): SeriesVolume? {
    val known = seriesPattern.matchEntire(title.trim()) ?: return null
    val name = known.groupValues[1].trim().trimEnd(':', '：', '·', '-').trim()
    if (name.isBlank()) return null
    val value = known.groupValues[2].ifEmpty { known.groupValues[3] }
    val digits = "〇一二三四五六七八九"
    val number = value.toIntOrNull() ?: if ('十' in value) {
        val parts = value.split('十')
        if (parts.size != 2) return null
        val tens = if (parts[0].isEmpty()) 1 else parts[0].singleOrNull()?.let { digits.indexOf(it) } ?: return null
        val units = if (parts[1].isEmpty()) 0 else parts[1].singleOrNull()?.let { digits.indexOf(it) } ?: return null
        if (tens < 1 || units < 0) return null
        tens * 10 + units
    } else value.singleOrNull()?.let { digits.indexOf(it) } ?: return null
    return if (number > 0) SeriesVolume(name, number) else null
}

internal fun smartSeries(items: List<LibraryItemEntity>): List<LibraryItemEntity> {
    val numbered = items.mapNotNull { book ->
        seriesVolume(book.title)?.let { volume ->
            Triple(listOf(book.folderTag.trim(), book.mediaType.toString(), volume.name.lowercase(Locale.ROOT)), volume, book)
        }
    }
    return numbered.groupBy { it.first }.entries
        .filter { (_, volumes) -> volumes.map { it.second.number }.distinct().size > 1 }
        .sortedWith(compareBy({ it.key[0] }, { it.key[2] }, { it.key[1] }))
        .flatMap { (_, volumes) -> volumes.sortedBy { it.second.number }.map { it.third } }
}
