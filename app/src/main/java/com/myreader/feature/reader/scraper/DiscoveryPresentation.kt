package com.myreader.feature.reader.scraper

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.rememberUpdatedState
import com.myreader.feature.reader.TrackPageList
import com.myreader.feature.reader.PageNavigator
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Collections
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.myreader.core.effects.SkinBackgroundScaffold
import com.myreader.core.skin.LocalSkinConfig
import com.myreader.core.storage.BookSourceEntity
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import com.myreader.core.tasks.BackgroundTaskManager
import com.myreader.core.tasks.TaskKind
import com.myreader.core.ui.horizontalSwipeWithoutBlockingVerticalScroll
import com.myreader.core.ui.zoomPanAndHorizontalSwipe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.util.UUID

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
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = { Icon(Icons.Rounded.Search, null, Modifier.size(18.dp)) },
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
            else Text("搜索")
        }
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
                if (book.coverUrl.isNotBlank()) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(book.coverUrl)
                            .addHeader("Referer", book.bookUrl)
                            .crossfade(true)
                            .build(),
                        contentDescription = book.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        if (book.isComic) Icons.Rounded.Collections else Icons.AutoMirrored.Rounded.MenuBook,
                        null,
                        tint = Color.White.copy(alpha = 0.6f),
                        modifier = Modifier.size(22.dp)
                    )
                }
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
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "追更书架 / 最近在看 (${records.size})",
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
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(records.take(12), key = { it.key }) { rec ->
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
    showBackButton: Boolean,
    savedRecord: OnlineReadingRecord? = null,
    mangaDexLang: String = "auto",
    onSelectMangaDexLang: (String) -> Unit = {},
    onToggleFavorite: () -> Unit = {},
    pendingUpdates: Int = 0,
    onCacheLatest: (() -> Unit)? = null,
    onBack: () -> Unit,
    onOpenChapter: (Int) -> Unit,
    onDownloadAll: () -> Unit
) {
    val context = LocalContext.current
    val isMangaDex = book.bookUrl.contains("api.mangadex.org", ignoreCase = true)
    val resumeIdx = remember(savedRecord, catalog) {
        if (savedRecord == null || catalog.isEmpty()) -1
        else catalog.indexOfFirst { it.url == savedRecord.lastChapterUrl }
            .takeIf { it >= 0 }
            ?: savedRecord.lastChapterIndex.coerceIn(0, catalog.lastIndex)
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (showBackButton) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回") }
            }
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
                if (book.coverUrl.isNotBlank()) {
                    AsyncImage(
                        model = ImageRequest.Builder(context).data(book.coverUrl).addHeader("Referer", book.bookUrl).build(),
                        contentDescription = book.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        if (book.isComic) Icons.Rounded.Collections else Icons.AutoMirrored.Rounded.MenuBook,
                        null,
                        tint = Color.White.copy(alpha = 0.6f)
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(book.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    text = "来源：${book.sourceName} · ${if (book.isComic) "漫画" else "小说"} · ${catalog.size} 话/章",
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
                enabled = catalog.isNotEmpty(),
                onClick = { onOpenChapter(if (resumeIdx >= 0) resumeIdx else 0) },
                modifier = Modifier.weight(1f)
            ) {
                val cta = if (resumeIdx >= 0) {
                    "继续第 ${resumeIdx + 1} ${if (book.isComic) "话" else "章"}"
                } else if (book.isComic) "开始在线看漫" else "开始在线阅读"
                Text(cta, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }

            OutlinedButton(
                enabled = catalog.isNotEmpty(),
                onClick = onDownloadAll,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Rounded.Download, null, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (book.isComic) "打包 .cbz 存书库" else "缓存 TXT 存书库", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }

        if (onCacheLatest != null) {
            TextButton(onClick = onCacheLatest, enabled = catalog.isNotEmpty() && !loading) {
                Icon(Icons.Rounded.CloudDownload, null, Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (pendingUpdates > 0) "缓存更新（$pendingUpdates）" else "缓存最新章节")
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

        if (loading) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else if (catalog.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("未能解析出章节目录，可尝试更换书源或切换 MangaDex 语言", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(columns),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
                modifier = Modifier.weight(1f)
            ) {
                itemsIndexed(catalog) { idx, chap ->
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
                            text = if (isLastRead) "▸ ${chap.title}" else chap.title,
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
    }
}

@Composable
internal fun DiscoveryEmptyCard(
    isComic: Boolean,
    sourceCount: Int,
    onImportLegado: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                if (isComic) Icons.Rounded.Collections else Icons.AutoMirrored.Rounded.MenuBook,
                null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                modifier = Modifier.size(42.dp)
            )
            Text(
                text = if (isComic) "在线漫画发现（已启用 $sourceCount 个漫画源）" else "多源网文发现（已启用 $sourceCount 个小说源）",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "支持直接导入 Legado（阅读 3.0）书源合集（如 liufuyou/read 等仓库的 JSON 链接或本地 JSON 文件），自动区分小说源与漫画源，支持在线条漫/日漫阅读或打包为 .cbz 存入书库。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Button(onClick = onImportLegado, shape = RoundedCornerShape(14.dp)) {
                Icon(Icons.Rounded.CloudDownload, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("一键导入 Legado 书源")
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
    var showHud by remember { mutableStateOf(true) }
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
                    Text("本章未能解析到漫画图片，可尝试切换其他漫画源", color = Color.White)
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(onClick = onBack) { Text("返回目录") }
                }
            }
            webtoonMode -> {
                TrackPageList(webtoonListState, imageUrls.size, pageIdx) { pageIdx = it }
                LazyColumn(
                    state = webtoonListState,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) { detectTapGestures(onTap = { showHud = !showHud }) },
                    contentPadding = PaddingValues(top = 64.dp, bottom = 84.dp)
                ) {
                    itemsIndexed(imageUrls) { idx, url ->
                        OnlineComicPage(
                            loader, url, referer, idx, ContentScale.FillWidth,
                            Modifier.fillMaxWidth().heightIn(min = 96.dp)
                        )
                    }
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(20.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            OutlinedButton(enabled = chapterIndex > 0, onClick = onPrevChapter) { Text("← 上一话") }
                            Button(enabled = chapterIndex + 1 < totalChapters, onClick = onNextChapter) { Text("下一话 →") }
                        }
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

        if (showHud && !loading && imageUrls.size > 1) {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            ) {
                Box(Modifier.navigationBarsPadding().padding(horizontal = 12.dp)) {
                    PageNavigator(pageIdx, imageUrls.size) { target ->
                        pageIdx = target
                        scale = 1f
                        panOffset = Offset.Zero
                        if (webtoonMode) scope.launch { webtoonListState.scrollToItem(target) }
                    }
                }
            }
        }

        // Floating Top Bar
        AnimatedVisibility(visible = showHud, modifier = Modifier.align(Alignment.TopCenter)) {
            Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.statusBarsPadding().padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回") }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(chapterTitle, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            text = if (webtoonMode) "$bookTitle · 条漫模式 (${imageUrls.size} 页)" else "$bookTitle · 第 ${pageIdx + 1}/${imageUrls.size.coerceAtLeast(1)} 页",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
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
                    IconButton(onClick = onOpenToc) {
                        Icon(Icons.AutoMirrored.Rounded.FormatListBulleted, "目录")
                    }
                }
            }
        }
    }
}
