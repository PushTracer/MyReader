package com.myreader.feature.reader.scraper

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Collections
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.myreader.core.storage.BookSourceEntity
import com.myreader.core.ui.zoomPanAndHorizontalSwipe
import com.myreader.feature.reader.PageNavigator
import com.myreader.feature.reader.TrackPageList
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

@Composable
internal fun DiscoveryModePill(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(11.dp),
        color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
        )
    }
}

@Composable
internal fun DiscoverySearchBox(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    searching: Boolean,
    onSearch: () -> Unit
) {
    val link = isDiscoveryLink(value)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            trailingIcon = if (value.isEmpty()) null else ({
                IconButton(onClick = { onValueChange("") }) { Icon(Icons.Rounded.Close, "清空") }
            }),
            keyboardOptions = KeyboardOptions(imeAction = if (link) ImeAction.Go else ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSearch() }, onGo = { onSearch() }),
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.weight(1f)
        )
        Button(
            enabled = !searching && value.isNotBlank(),
            onClick = onSearch,
            shape = RoundedCornerShape(14.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)
        ) {
            if (searching) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
            else Text(if (link) "打开" else "搜索")
        }
    }
}

@Composable
private fun DiscoveryCover(book: ScrapedSearchResult, context: Context) {
    val hidden = remember(context) {
        runCatching {
            context.getSharedPreferences("myreader_bookshelf_ui", Context.MODE_PRIVATE).getBoolean("hide_covers", false)
        }.getOrDefault(true)
    }
    Icon(if (book.isComic) Icons.Rounded.Collections else Icons.AutoMirrored.Rounded.MenuBook,
        null, tint = Color.White.copy(alpha = 0.7f))
    if (!hidden && book.coverUrl.isNotBlank()) {
        AsyncImage(
            model = ImageRequest.Builder(context).data(book.coverUrl).addHeader("Referer", book.bookUrl).build(),
            contentDescription = book.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()
        )
    }
}

@Composable
internal fun DiscoveryResultCard(
    book: ScrapedSearchResult,
    selected: Boolean,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(if (selected) 1.1.dp else 0.7.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(width = 50.dp, height = 68.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        Brush.linearGradient(
                            if (book.isComic) listOf(Color(0xFF8E3B6E), Color(0xFF3E1630))
                            else listOf(Color(0xFF2D5E4C), Color(0xFF173329))
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                DiscoveryCover(book, context)
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(book.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (book.author.isNotBlank() || book.summary.isNotBlank()) {
                    Text(
                        text = listOf(book.author, book.summary).filter { it.isNotBlank() }.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                    ) {
                        Text(
                            text = "来源：${book.sourceName}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    if (book.isComic) {
                        Surface(shape = RoundedCornerShape(6.dp), color = Color(0xFF8E3B6E).copy(alpha = 0.14f)) {
                            Text("漫画", style = MaterialTheme.typography.labelSmall, color = Color(0xFF8E3B6E), modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun OnlineTrackingStrip(
    records: List<OnlineReadingRecord>,
    updates: Map<String, ChapterUpdate>,
    lang: String,
    checking: Boolean,
    onCheck: () -> Unit,
    onResume: (OnlineReadingRecord) -> Unit,
    onRemove: (OnlineReadingRecord) -> Unit
) {
    var onlyUpdated by remember(lang) { mutableStateOf(false) }
    val updated = remember(records, updates, lang) {
        records.filter { it.isFavorite && (updates[OnlineChapterCache.updateKey(it.key, lang)]?.pending ?: 0) > 0 }
    }
    val visibleRecords = if (onlyUpdated) updated else records
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "追更书架 / 最近在看 (${visibleRecords.size})",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
            if (records.any { it.isFavorite }) {
                TextButton(enabled = !checking, onClick = onCheck) {
                    Text(if (checking) "检查中…" else "检查更新")
                }
            }
        }
        if (records.any { it.isFavorite }) {
            FilterChip(selected = onlyUpdated, onClick = { onlyUpdated = !onlyUpdated },
                label = { Text("只看有更新 · ${updated.size}") })
            if (onlyUpdated && updated.isEmpty()) Text("上次检查未发现新章", style = MaterialTheme.typography.bodySmall)
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(visibleRecords, key = { it.key }) { rec ->
                Surface(
                    onClick = { onResume(rec) },
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(
                        0.75.dp,
                        if (rec.isFavorite) MaterialTheme.colorScheme.primary.copy(alpha = 0.65f) else MaterialTheme.colorScheme.outline
                    ),
                    modifier = Modifier.width(196.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = if (rec.isFavorite) Icons.Rounded.Star else if (rec.isComic) Icons.Rounded.Collections else Icons.AutoMirrored.Rounded.MenuBook,
                            contentDescription = null,
                            tint = if (rec.isFavorite) Color(0xFFD69E2E) else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            val pending = if (rec.isFavorite) updates[OnlineChapterCache.updateKey(rec.key, lang)]?.pending ?: 0 else 0
                            Text(rec.title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                text = if (pending > 0) "$pending 话/章待缓存" else rec.lastChapterTitle.ifBlank { "点击继续查看目录" },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(onClick = { onRemove(rec) }, modifier = Modifier.size(22.dp)) {
                            Icon(Icons.Rounded.DeleteOutline, "移除记录", tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f), modifier = Modifier.size(15.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DiscoveryDetailPane(
    book: ScrapedSearchResult,
    catalog: List<ScrapedChapter>,
    loading: Boolean,
    columns: Int,
    message: String?,
    onRetry: () -> Unit,
    savedRecord: OnlineReadingRecord? = null,
    readingAnchors: List<OnlineReadingAnchor> = emptyList(),
    onRestoreAnchor: (OnlineReadingAnchor) -> Unit = {},
    mangaDexLang: String = "auto",
    onSelectMangaDexLang: (String) -> Unit = {},
    onToggleFavorite: () -> Unit = {},
    pendingUpdates: Int = 0,
    onCacheLatest: (() -> Unit)? = null,
    cached: Set<Int> = emptySet(),
    cacheChecked: Boolean = false,
    onCacheRange: ((IntRange) -> Unit)? = null,
    onPrepareOffline: ((List<Int>) -> Unit)? = null,
    autoPrepareWiFi: Boolean = false,
    onAutoPrepareWiFi: ((Boolean) -> Unit)? = null,
    onOpenOffline: ((Int) -> Unit)? = null,
    onBack: () -> Unit,
    onOpenChapter: (Int) -> Unit,
    onDownload: (IntRange) -> Unit
) {
    val context = LocalContext.current
    val isMangaDex = book.bookUrl.contains("api.mangadex.org", ignoreCase = true)
    val resumeIdx = remember(savedRecord, catalog) {
        if (savedRecord == null || savedRecord.lastChapterUrl.isBlank() || catalog.isEmpty()) -1
        else catalog.indexOfFirst { it.url == savedRecord.lastChapterUrl }
    }
    val anchorChanged = !savedRecord?.lastChapterUrl.isNullOrBlank() && resumeIdx < 0
    val offlinePlan = remember(catalog, savedRecord?.lastChapterUrl, cached, cacheChecked) {
        if (cacheChecked) planOfflinePreparation(catalog, savedRecord?.lastChapterUrl, cached) else null
    }

    var query by remember(book.sourceId, book.bookUrl) { mutableStateOf("") }
    var newestFirst by remember(book.sourceId, book.bookUrl) { mutableStateOf(false) }
    var offlineOnly by remember { mutableStateOf(false) }
    var selectCache by remember { mutableStateOf(false) }
    var showAnchors by remember { mutableStateOf(false) }
    if (showAnchors) {
        AlertDialog(onDismissRequest = { showAnchors = false }, title = { Text("阅读位置历史") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    readingAnchors.forEach { anchor ->
                        TextButton(onClick = { showAnchors = false; onRestoreAnchor(anchor) }) {
                            val chapter = anchor.chapterTitle.ifBlank { "第 "+(anchor.chapterIndex + 1)+" 章" }
                            val reason = if (anchor.reason == "sync") "同步前" else "跳章前"
                            Text("$reason · $chapter", maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showAnchors = false }) { Text("关闭") } })
    }
    val visibleIndices = remember(catalog, query, newestFirst, offlineOnly, cached) {
        val all = chapterIndices(catalog, query, newestFirst)
        if (offlineOnly) all.filter { it in cached } else all
    }
    if (selectCache && catalog.isNotEmpty() && onCacheRange != null) {
        OfflineRangeDialog(book, catalog, resumeIdx.coerceAtLeast(0) + 1, cacheOnly = true,
            onDismiss = { selectCache = false },
            onConfirm = { range -> selectCache = false; onCacheRange(range) })
    }
    var showRange by remember { mutableStateOf(false) }
    if (showRange && catalog.isNotEmpty()) {
        OfflineRangeDialog(book, catalog, resumeIdx.coerceAtLeast(0) + 1,
            onDismiss = { showRange = false },
            onConfirm = { range -> showRange = false; onDownload(range) })
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回发现") }
                    Box(
                        modifier = Modifier
                            .size(width = 58.dp, height = 78.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(
                                Brush.linearGradient(
                                    if (book.isComic) listOf(Color(0xFF8E3B6E), Color(0xFF3E1630))
                                    else listOf(Color(0xFF2D5E4C), Color(0xFF173329))
                                )
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        DiscoveryCover(book, context)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(book.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(
                            text = book.sourceName, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (book.author.isNotBlank()) {
                            Text("作者：${book.author}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    IconButton(onClick = onToggleFavorite) {
                        val fav = savedRecord?.isFavorite == true
                        Icon(
                            imageVector = if (fav) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                            contentDescription = if (fav) "已追更" else "加入追更",
                            tint = if (fav) Color(0xFFD69E2E) else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (isMangaDex) {
                    val langOptions = listOf("auto" to "自动优先中文", "zh" to "简中", "zh-hk" to "繁中", "en" to "EN", "ja" to "日文")
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(langOptions) { (code, label) ->
                            FilterChip(
                                selected = mangaDexLang.equals(code, ignoreCase = true),
                                onClick = { onSelectMangaDexLang(code) },
                                label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = catalog.isNotEmpty() && !anchorChanged,
                        onClick = { onOpenChapter(if (resumeIdx >= 0) resumeIdx else 0) },
                        modifier = Modifier.weight(1f)
                    ) {
                        val cta = if (resumeIdx >= 0) {
                            "继续第 ${resumeIdx + 1} ${if (book.isComic) "话" else "章"}"
                        } else if (anchorChanged) "请在目录中选章"
                        else if (book.isComic) "开始看漫" else "开始阅读"
                        Text(cta, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }

                    OutlinedButton(
                        enabled = catalog.isNotEmpty(),
                        onClick = { showRange = true },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Download, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("离线保存", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }

                if (readingAnchors.isNotEmpty()) {
                    TextButton(onClick = { showAnchors = true }) { Text("阅读位置历史") }
                }
                if (onAutoPrepareWiFi != null) {
                    FilterChip(selected = autoPrepareWiFi, onClick = { onAutoPrepareWiFi(!autoPrepareWiFi) },
                        label = { Text("仅 Wi-Fi 自动补齐") })
                    if (autoPrepareWiFi) {
                        Text("打开这本作品时才检查，并且只在非计量 Wi-Fi 下载。",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (offlinePlan != null && (onCacheRange != null || cached.isNotEmpty())) {
                    val unit = if (book.isComic) "话" else "章"
                    val through = offlinePlan.lastContinuousIndex
                    val gap = offlinePlan.firstGapIndex
                    Text(
                        when {
                            through == null -> "第 ${offlinePlan.startIndex + 1} $unit 尚不能离线读"
                            gap == null -> "从当前位置可离线读到目录末尾"
                            else -> "可离线读至第 ${through + 1} $unit · 第 ${gap + 1} $unit 未缓存"
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (onPrepareOffline != null && offlinePlan.missingInBatch.isNotEmpty()) {
                        Text("本次补齐最多 $OFFLINE_PREPARE_LIMIT_MB MiB，不删除已有缓存。",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        if (through != null && onOpenOffline != null) {
                            TextButton(onClick = { onOpenOffline(offlinePlan.startIndex) }, enabled = !loading) {
                                Text("离线续读")
                            }
                        }
                        if (onPrepareOffline != null && offlinePlan.missingInBatch.isNotEmpty()) {
                            TextButton(onClick = { onPrepareOffline(offlinePlan.missingInBatch) }, enabled = !loading) {
                                Text("只补缺失 ${offlinePlan.missingInBatch.size} $unit")
                            }
                        }
                    }
                }
                if (catalog.isNotEmpty() && (onCacheRange != null || cached.isNotEmpty() || offlineOnly)) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        FilterChip(selected = offlineOnly, onClick = { offlineOnly = !offlineOnly },
                            label = { Text("仅看已缓存 · ${cached.size}") })
                        if (onCacheRange != null) {
                            TextButton(onClick = { selectCache = true }, enabled = !loading) { Text("选章缓存") }
                        }
                    }
                    if (offlineOnly && cached.isEmpty()) Text("当前目录还没有可离线阅读的章节")
                }
                if (onCacheLatest != null) {
                    TextButton(onClick = onCacheLatest, enabled = catalog.isNotEmpty() && !loading) {
                        Icon(Icons.Rounded.CloudDownload, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (pendingUpdates > 0) "缓存更新（$pendingUpdates）" else "缓存最新章节")
                    }
                }

                if (catalog.isNotEmpty()) {
                    val unit = if (book.isComic) "话" else "章"
                    Text("可选起止$unit · 每批最多 ${book.offlineLimit} $unit · ${if (book.isComic) "CBZ" else "TXT"}",
                        style = MaterialTheme.typography.bodySmall)
                    HorizontalDivider()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("目录 · ${catalog.size} $unit", style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f))
                        if (catalog.size > 1) TextButton(onClick = { newestFirst = !newestFirst }) {
                            Text(if (newestFirst) "切换正序" else "切换倒序")
                        }
                    }
                    if (catalog.size > 8) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it.take(100) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            placeholder = { Text("输入序号或标题查找") },
                            leadingIcon = { Icon(Icons.Rounded.Search, null) },
                            trailingIcon = if (query.isBlank()) null else ({
                                IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, "清空筛选") }
                            }),
                            shape = RoundedCornerShape(14.dp)
                        )
                        if (visibleIndices.isEmpty() && query.isNotBlank()) Text("没有匹配的章节，请换个关键词")
                    }
                }
                if (loading) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text("正在加载目录…")
                    }
                } else if (message != null) {
                    Text(message, style = MaterialTheme.typography.bodyMedium,
                        color = if (catalog.isEmpty()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedButton(onClick = onRetry) { Text("重新加载目录") }
                }
            }
        }
        itemsIndexed(visibleIndices, key = { _, original -> original }) { _, idx ->
            val chap = catalog[idx]
            val isLastRead = idx == resumeIdx
            Surface(
                onClick = { onOpenChapter(idx) },
                shape = RoundedCornerShape(11.dp),
                color = if (isLastRead) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.38f),
                border = BorderStroke(
                    if (isLastRead) 1.dp else 0.5.dp,
                    if (isLastRead) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                )
            ) {
                Text(
                    text = "${if (isLastRead) "▸ " else ""}${if (idx in cached) "已缓存 · " else ""}${idx + 1} · ${chap.title}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = if (isLastRead) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (isLastRead) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                )
            }
        }
    }
}

@Composable
internal fun OfflineRangeDialog(
    book: ScrapedSearchResult, chapters: List<ScrapedChapter>, current: Int,
    cacheOnly: Boolean = false, onDismiss: () -> Unit, onConfirm: (IntRange) -> Unit
) {
    val limit = if (cacheOnly) OFFLINE_BATCH_CHAPTERS else book.offlineLimit
    val unit = if (book.isComic) "话" else "章"
    fun endOfBatch(first: Int) = minOf(chapters.size, first + limit - 1)
    var startText by remember { mutableStateOf(current.toString()) }
    var endText by remember { mutableStateOf(endOfBatch(current).toString()) }
    val start = startText.toIntOrNull() ?: 0
    val end = endText.toIntOrNull() ?: 0
    val validStart = start in 1..chapters.size
    val valid = validStart && end in start..endOfBatch(start)
    fun selectBatch(first: Int) {
        startText = first.toString()
        endText = endOfBatch(first).toString()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (cacheOnly) "缓存到追更书架" else "离线保存到书库") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (cacheOnly) Text("跳过已有缓存，追更位置保持不变。需要独立文件请用离线保存。")
                Text("按目录顺序编号，共 ${chapters.size} $unit，每批最多 $limit $unit。可跳过受限章节。")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = startText,
                        onValueChange = { startText = it.filter(Char::isDigit).take(8) },
                        label = { Text("起始") }, singleLine = true, modifier = Modifier.weight(1f),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )
                    OutlinedTextField(
                        value = endText,
                        onValueChange = { endText = it.filter(Char::isDigit).take(8) },
                        label = { Text("结束") }, singleLine = true, modifier = Modifier.weight(1f),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )
                }
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TextButton(onClick = { selectBatch(current) }) { Text("从第 $current $unit 起") }
                    TextButton(enabled = validStart, onClick = { endText = startText }) { Text("仅此$unit") }
                }
                if (valid) {
                    Text("$start · ${chapters[start - 1].title}", maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (start != end) Text("$end · ${chapters[end - 1].title}", maxLines = 2, overflow = TextOverflow.Ellipsis)
                } else {
                    Text(if (validStart) "结束序号应为 $start 至 ${endOfBatch(start)}" else "请输入有效的起始序号",
                        color = MaterialTheme.colorScheme.error)
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items((chapters.size + limit - 1) / limit) { batch ->
                        val first = 1 + batch * limit
                        val last = endOfBatch(first)
                        FilterChip(selected = start == first && end == last, onClick = { selectBatch(first) },
                            label = { Text("$first–$last") })
                    }
                }
            }
        },
        confirmButton = {
            Button(enabled = valid, onClick = { onConfirm(start..end) }) {
                Text(if (cacheOnly) "缓存" else if (valid) "保存 ${end - start + 1} $unit" else "保存")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
internal fun ChapterControls(
    comic: Boolean, index: Int, count: Int,
    onPrevious: () -> Unit, onCatalog: () -> Unit, onNext: () -> Unit
) {
    val unit = if (comic) "话" else "章"
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = index > 0, onClick = onPrevious, modifier = Modifier.weight(1f)) { Text("上一$unit") }
        TextButton(onClick = onCatalog, modifier = Modifier.weight(1f)) { Text("目录") }
        TextButton(enabled = index + 1 < count, onClick = onNext, modifier = Modifier.weight(1f)) { Text("下一$unit") }
    }
}

internal fun chapterIndices(catalog: List<ScrapedChapter>, query: String, newestFirst: Boolean): List<Int> {
    val term = query.trim()
    val number = term.toIntOrNull()?.takeIf { it in 1..catalog.size }
    val visible = if (number != null) listOf(number - 1)
        else catalog.indices.filter { term.isBlank() || catalog[it].title.contains(term, true) }
    return if (newestFirst) visible.asReversed() else visible
}

internal fun isDiscoveryLink(value: String): Boolean =
    value.trimStart().let { it.startsWith("http:", true) || it.startsWith("https:", true) || "://" in it }

internal val ScrapedSearchResult.offlineLimit: Int get() = if (isComic) 15 else 80

@Composable
internal fun DiscoveryRecommendations(
    comic: Boolean,
    sources: List<BookSourceEntity>,
    onSearch: (String, String?) -> Unit,
    onManage: () -> Unit,
    onImport: () -> Unit
) {
    val featured = sources.firstOrNull { it.id == (if (comic) DiscoveryLinks.PEPPER else DiscoveryLinks.WIKI) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (featured != null) {
            Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                Column(Modifier.fillMaxWidth().padding(14.dp)) {
                    Text(if (comic) "中文全彩漫画" else "四大名著", style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold)
                    Text(featured.name, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(10.dp))
                    val titles = if (comic) listOf(DiscoveryLinks.PEPPER_TITLE) else listOf("西游记", "三国演义", "红楼梦", "水浒传")
                    titles.chunked(2).forEach { group ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            group.forEach { title ->
                                Button(onClick = { onSearch(title, featured.id) }, modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)) {
                                    Text(title)
                                }
                            }
                        }
                    }
                }
            }
        }
        if (sources.isNotEmpty()) {
            Text("推荐搜索", style = MaterialTheme.typography.titleSmall)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val words = if (comic) BuiltinBookSources.COMIC_TEST_KEYWORDS else BuiltinBookSources.NOVEL_TEST_KEYWORDS
                items(words) { word ->
                    FilterChip(selected = false, onClick = { onSearch(word, null) }, label = { Text(word) })
                }
            }
        }
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("已启用 ${sources.size} 个${if (comic) "漫画源" else "小说源"}", Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall)
            TextButton(onClick = onManage) { Text("管理") }
            TextButton(onClick = onImport) { Text("导入") }
        }
        Text(if (sources.isEmpty()) "请启用书源或导入 Legado 书源，也可以直接粘贴作品链接。"
            else sources.take(6).joinToString(" · ") { it.name.substringBefore("（") } +
                if (sources.size > 6) " 等" else "",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun SearchFeedback(
    query: String, searching: Boolean, report: MultiSourceSearchReport?, total: Int, error: String?,
    onRetry: () -> Unit, onClose: () -> Unit, onSources: () -> Unit
) {
    val failed = report?.failedSources.orEmpty()
    val count = report?.results?.size ?: 0
    val completed = (report?.succeededSources ?: 0) + failed.size
    var expanded by remember(query) { mutableStateOf(false) }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(when {
                error != null -> error
                searching -> "正在搜索 $completed/$total 个源 · 已找到 $count 部"
                failed.size == total -> "全部书源请求失败"
                count == 0 -> "未找到作品，请换个关键词或书源"
                else -> "找到 $count 部作品 · 已搜索 $completed 个源"
            }, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                color = if (error != null || (!searching && count == 0)) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            TextButton(onClick = onClose) { Text(if (searching) "取消" else "返回推荐") }
        }
        if (failed.isNotEmpty() || (!searching && (count == 0 || error != null))) {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                if (failed.isNotEmpty()) {
                    TextButton(onClick = { expanded = !expanded }) {
                        Text(if (expanded) "收起详情" else "${failed.size} 个源失败")
                    }
                }
                if (!searching) TextButton(onClick = onRetry) { Text("重试") }
                TextButton(onClick = onSources) { Text("管理书源") }
            }
            if (expanded) {
                Text(failed.take(8).joinToString("\n") { (name, reason) -> "$name · ${reason.take(100)}" },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun OnlineComicPage(
    loader: ImageLoader,
    url: String,
    referer: String,
    index: Int,
    scale: ContentScale,
    modifier: Modifier
) {
    val context = LocalContext.current
    var failed by remember(url, referer) { mutableStateOf(false) }
    Box(modifier, contentAlignment = Alignment.Center) {
        if (failed) {
            Button(onClick = { failed = false }) { Text("第 ${index + 1} 页加载失败，重试") }
        } else {
            val request = remember(context, url, referer) {
                ImageRequest.Builder(context)
                    .data(url)
                    .addHeader("Referer", referer)
                    .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/128.0.0.0 Mobile Safari/537.36")
                    .crossfade(false)
                    .build()
            }
            AsyncImage(
                imageLoader = loader,
                model = request,
                contentDescription = "第 ${index + 1} 页",
                contentScale = scale,
                onError = { failed = true },
                modifier = if (scale == ContentScale.FillWidth) Modifier.fillMaxWidth() else Modifier.fillMaxSize()
            )
        }
    }
}

/**
 * Full-screen Online Manga / Comic Chapter Viewer supporting:
 * - Webtoon vertical scroll mode (条漫竖滑)
 * - 120Hz Horizontal Swipe mode (日漫左右滑动翻页 + RTL toggle + 5x pinch zoom)
 * - Anti-hotlink Referer header injection for Coil
 */
@Composable
internal fun OnlineComicChapterViewer(
    loader: ImageLoader,
    bookTitle: String,
    chapterTitle: String,
    chapterIndex: Int,
    totalChapters: Int,
    initialPageOffset: Int = 0,
    loading: Boolean,
    error: String?,
    onRetry: () -> Unit,
    imageUrls: List<String>,
    referer: String,
    isMangaDex: Boolean = false,
    mangaDexQuality: String = "data-saver",
    onToggleQuality: () -> Unit = {},
    onPageChanged: (Int) -> Unit = {},
    onOpenToc: () -> Unit = {},
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var webtoonMode by remember { mutableStateOf(true) }
    var rtlManga by remember { mutableStateOf(true) }
    var pageIdx by remember(bookTitle, chapterIndex, chapterTitle, imageUrls) {
        mutableIntStateOf(initialPageOffset.coerceIn(0, (imageUrls.size - 1).coerceAtLeast(0)))
    }
    val webtoonListState = androidx.compose.runtime.key(bookTitle, chapterIndex, imageUrls) {
        rememberLazyListState(initialFirstVisibleItemIndex = pageIdx)
    }
    var showHud by remember(chapterIndex) { mutableStateOf(true) }
    var scale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    val swipeAnimX = remember { Animatable(0f) }

    val notifyPage by rememberUpdatedState(onPageChanged)
    LaunchedEffect(bookTitle, chapterIndex, imageUrls, loading) {
        scale = 1f
        panOffset = Offset.Zero
        swipeAnimX.snapTo(0f)
        if (loading || imageUrls.isEmpty()) return@LaunchedEffect
        snapshotFlow { pageIdx }.collect { notifyPage(it) }
    }

    // Do not queue requests for every page crossed during a fling.
    LaunchedEffect(loader, imageUrls, referer, pageIdx, loading) {
        if (loading || imageUrls.isEmpty()) return@LaunchedEffect
        delay(180)
        for (ahead in 1..2) {
            val nextUrl = imageUrls.getOrNull(pageIdx + ahead) ?: break
            loader.enqueue(
                ImageRequest.Builder(context)
                    .data(nextUrl)
                    .addHeader("Referer", referer)
                    .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/128.0.0.0 Mobile Safari/537.36")
                    .build()
            )
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color(0xFF0A0C10))) {
        when {
            loading -> {
                CircularProgressIndicator(color = Color.White, modifier = Modifier.align(Alignment.Center))
            }
            imageUrls.isEmpty() -> {
                Column(modifier = Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(error ?: "未能解析漫画图片", color = Color.White, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = onRetry) { Text("重试本话") }
                }
            }
            webtoonMode -> {
                TrackPageList(webtoonListState, imageUrls.size, pageIdx) { pageIdx = it }
                LazyColumn(
                    state = webtoonListState,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) { detectTapGestures(onTap = { showHud = !showHud }) },
                    contentPadding = PaddingValues(top = 120.dp, bottom = 112.dp)
                ) {
                    itemsIndexed(imageUrls) { idx, url ->
                        OnlineComicPage(
                            loader, url, referer, idx, ContentScale.FillWidth,
                            Modifier.fillMaxWidth().heightIn(min = 96.dp)
                        )
                    }
                }
            }
            else -> {
                val safeIdx = pageIdx.coerceIn(0, imageUrls.lastIndex)
                fun nextP() {
                    if (safeIdx + 1 < imageUrls.size) { pageIdx = safeIdx + 1; scale = 1f; panOffset = Offset.Zero }
                    else onNextChapter()
                }
                fun prevP() {
                    if (safeIdx > 0) { pageIdx = safeIdx - 1; scale = 1f; panOffset = Offset.Zero }
                    else onPrevChapter()
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(safeIdx, rtlManga, imageUrls.size) {
                            detectTapGestures(
                                onDoubleTap = {
                                    if (scale > 1.1f) { scale = 1f; panOffset = Offset.Zero } else scale = 2.2f
                                },
                                onTap = { tap ->
                                    val fx = tap.x / size.width.coerceAtLeast(1)
                                    when {
                                        fx > 0.65f -> if (rtlManga) prevP() else nextP()
                                        fx < 0.35f -> if (rtlManga) nextP() else prevP()
                                        else -> showHud = !showHud
                                    }
                                }
                            )
                        }
                        .zoomPanAndHorizontalSwipe(
                            safeIdx, rtlManga, imageUrls.size,
                            rtl = { rtlManga },
                            getScale = { scale },
                            onTransform = { z, p ->
                                val ns = (scale * z).coerceIn(1f, 5f)
                                scale = ns
                                panOffset = if (ns > 1.02f) panOffset + p else Offset.Zero
                            },
                            onSwipeDrag = { dx -> scope.launch { swipeAnimX.snapTo(dx * 0.75f) } },
                            onSwipeCancel = { scope.launch { swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) } },
                            onSwipeAction = { dir ->
                                val sign = if (rtlManga) dir else -dir
                                scope.launch {
                                    swipeAnimX.animateTo(sign * 220f, tween(85))
                                    if (dir > 0) nextP() else prevP()
                                    swipeAnimX.snapTo(-sign * 140f)
                                    swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
                                }
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    OnlineComicPage(
                        loader, imageUrls[safeIdx], referer, safeIdx, ContentScale.Fit,
                        Modifier.fillMaxSize()
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = panOffset.x + swipeAnimX.value
                                translationY = panOffset.y
                            }
                    )
                }
            }
        }

        if (showHud || loading || imageUrls.isEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            ) {
                Column(Modifier.navigationBarsPadding().padding(horizontal = 12.dp)) {
                    ChapterControls(true, chapterIndex, totalChapters, onPrevChapter, onOpenToc, onNextChapter)
                    if (!loading && imageUrls.size > 1) PageNavigator(pageIdx, imageUrls.size) { target ->
                        pageIdx = target
                        scale = 1f
                        panOffset = Offset.Zero
                        if (webtoonMode) scope.launch { webtoonListState.scrollToItem(target) }
                    }
                }
            }
        }

        // Floating Top Bar
        AnimatedVisibility(visible = showHud || loading || imageUrls.isEmpty(), modifier = Modifier.align(Alignment.TopCenter)) {
            Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.statusBarsPadding().padding(horizontal = 8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回") }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(chapterTitle, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                text = "第 ${chapterIndex + 1}/$totalChapters 话 · $bookTitle",
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = onOpenToc) {
                            Icon(Icons.AutoMirrored.Rounded.FormatListBulleted, "目录")
                        }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        if (isMangaDex) {
                            FilterChip(
                                selected = mangaDexQuality == "data",
                                onClick = onToggleQuality,
                                label = { Text(if (mangaDexQuality == "data") "原图" else "省流", style = MaterialTheme.typography.labelSmall) }
                            )
                            Spacer(Modifier.width(4.dp))
                        }
                        FilterChip(
                            selected = !webtoonMode,
                            onClick = {
                                webtoonMode = !webtoonMode
                                scale = 1f
                                panOffset = Offset.Zero
                            },
                            leadingIcon = { Icon(if (webtoonMode) Icons.Rounded.ViewAgenda else Icons.Rounded.SwapHoriz, null, Modifier.size(16.dp)) },
                            label = { Text(if (webtoonMode) "条漫" else "左右滑") }
                        )
                        if (!webtoonMode) {
                            Spacer(Modifier.width(4.dp))
                            FilterChip(
                                selected = rtlManga,
                                onClick = { rtlManga = !rtlManga },
                                label = { Text(if (rtlManga) "右→左" else "左→右") }
                            )
                        }
                    }
                }
            }
        }
    }
}
