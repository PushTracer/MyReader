package com.myreader.feature.comic

import com.myreader.feature.reader.ReaderTapAction
import com.myreader.feature.reader.ReaderTapPicker
import com.myreader.feature.reader.readerTapAction
import com.myreader.feature.reader.rememberReaderTapLayout
import com.myreader.feature.reader.rememberReaderChrome
import com.myreader.feature.reader.rememberReaderLookAhead
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Filter1
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import com.myreader.feature.reader.PageNavigator
import com.myreader.feature.reader.PagePlaceholder
import com.myreader.feature.reader.PageProgressEffect
import com.myreader.feature.reader.TrackPageList
import com.myreader.feature.reader.rememberPageRender
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.myreader.core.storage.BookmarkEntity
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.ReaderDocument
import com.myreader.core.storage.MyReaderDatabase
import com.myreader.core.ui.zoomPanAndHorizontalSwipe
import com.myreader.feature.pdf.PdfSpreadLogic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ComicReaderScreen(
    item: LibraryItemEntity,
    resolvedFile: File,
    isExpandedScreen: Boolean,
    database: MyReaderDatabase,
    onRemoteProgressUpdate: ((position: Long, total: Long, progress: Float) -> Unit)? = null,
    document: ReaderDocument? = null,
    persistLocalProgress: Boolean = true,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val (tapLayout, setTapLayout) = rememberReaderTapLayout()
    val (chrome, setChrome) = rememberReaderChrome()
    val lookAhead = rememberReaderLookAhead(chrome)
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val config = LocalConfiguration.current
    val screenWidthPx = with(density) { config.screenWidthDp.dp.toPx().toInt() }.coerceAtLeast(720)

    var engine by remember(item.id, resolvedFile.absolutePath) { mutableStateOf<ComicArchiveEngine?>(null) }
    var isEngineLoading by remember(item.id, resolvedFile.absolutePath) { mutableStateOf(true) }

    LaunchedEffect(item.id, resolvedFile.absolutePath) {
        isEngineLoading = true
        val prev = engine
        engine = null
        prev?.close()
        val opened = withContext(Dispatchers.IO) {
            runCatching { ComicArchiveEngine(resolvedFile, document) }.getOrNull()
        }
        engine = opened
        isEngineLoading = false
    }

    DisposableEffect(engine) {
        val currentEngine = engine
        onDispose { currentEngine?.close() }
    }

    val totalPages = engine?.pageCount ?: 0
    var currentPage by remember(item.id) {
        mutableIntStateOf(item.lastPosition.toInt().coerceAtLeast(0))
    }
    LaunchedEffect(totalPages, item.id) {
        if (totalPages > 0) {
            currentPage = currentPage.coerceIn(0, totalPages - 1)
        }
    }
    var dualSpread by remember(isExpandedScreen) { mutableStateOf(isExpandedScreen) }
    var coverAlone by remember { mutableStateOf(true) }
    var webtoonMode by remember { mutableStateOf(false) }
    var autoCropMargins by remember { mutableStateOf(false) }
    var rtlMangaMode by remember { mutableStateOf(true) }
    var showHud by remember { mutableStateOf(true) }
    var showBookmarksSheet by remember { mutableStateOf(false) }
    var scale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    val swipeAnimX = remember { Animatable(0f) }
    val focusRequester = remember { FocusRequester() }
    val webtoonListState = rememberLazyListState(initialFirstVisibleItemIndex = currentPage.coerceAtLeast(0))
    val bookmarks by remember(database, item.id) {
        database.bookmarkDao().observeForItem(item.id).catch { emit(emptyList()) }
    }.collectAsState(initial = emptyList())

    LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }

    PageProgressEffect(item.id, totalPages, database, persistLocalProgress, onRemoteProgressUpdate) { currentPage }

    fun jumpToPage(pageIdx: Int) {
        if (totalPages <= 0) return
        val safe = pageIdx.coerceIn(0, totalPages - 1)
        currentPage = safe
        scale = 1f
        panOffset = Offset.Zero
        if (webtoonMode) {
            scope.launch { webtoonListState.scrollToItem(safe) }
        }
    }

    fun goNext() {
        if (webtoonMode) return jumpToPage(currentPage + 1)
        val step = if (dualSpread) PdfSpreadLogic.stepForNext(currentPage, totalPages, coverAlone) else 1
        if (currentPage + step < totalPages) {
            currentPage += step
            scale = 1f
            panOffset = Offset.Zero
        } else {
            Toast.makeText(context, "已是最后一页", Toast.LENGTH_SHORT).show()
        }
    }

    fun goPrev() {
        if (webtoonMode) return jumpToPage(currentPage - 1)
        if (currentPage <= 0) {
            Toast.makeText(context, "已是第一页", Toast.LENGTH_SHORT).show()
            return
        }
        currentPage = if (dualSpread) PdfSpreadLogic.prevPage(currentPage, coverAlone) else (currentPage - 1).coerceAtLeast(0)
        scale = 1f
        panOffset = Offset.Zero
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0C10))
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { evt ->
                if (evt.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (evt.key) {
                    Key.PageDown, Key.Spacebar, Key.DirectionDown -> { goNext(); true }
                    Key.PageUp, Key.DirectionUp -> { goPrev(); true }
                    Key.DirectionRight -> {
                        if (rtlMangaMode) goPrev() else goNext()
                        true
                    }
                    Key.DirectionLeft -> {
                        if (rtlMangaMode) goNext() else goPrev()
                        true
                    }
                    else -> false
                }
            }
    ) {
        if (isEngineLoading) {
            Column(
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                CircularProgressIndicator(color = Color.White)
                Spacer(Modifier.height(12.dp))
                Text("正在异步索引漫画归档…", color = Color.White, style = MaterialTheme.typography.bodyMedium)
            }
            return@Box
        }

        val activeEngine = engine
        if (activeEngine == null || totalPages == 0) {
            Column(
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    activeEngine?.unsupportedMessage ?: "压缩包或文件夹内未找到可读图片页面",
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(Modifier.height(12.dp))
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回", tint = Color.White)
                }
            }
            return@Box
        }

        if (webtoonMode) {
            TrackPageList(webtoonListState, totalPages, currentPage) { currentPage = it }
            LazyColumn(
                state = webtoonListState,
                contentPadding = PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) { detectTapGestures(onTap = { showHud = !showHud }) }
            ) {
                items(totalPages) { pageIdx ->
                    val page = rememberPageRender(activeEngine, pageIdx, screenWidthPx, autoCropMargins, activeEngine::renderPage)
                    val bmp = page.bitmap
                    if (bmp == null) {
                        PagePlaceholder(page, Modifier.fillMaxWidth().height(360.dp))
                    } else {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "漫画第 ${pageIdx + 1} 页",
                            contentScale = ContentScale.FillWidth,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        } else {
            val paired = dualSpread && PdfSpreadLogic.hasSecondPage(currentPage, totalPages, coverAlone)
            val renderW = if (paired) (screenWidthPx / 2).coerceAtLeast(600) else (screenWidthPx * 1.15f).toInt()
            val primary = rememberPageRender(activeEngine, currentPage, renderW, autoCropMargins, activeEngine::renderPage)
            val secondary = if (paired) {
                rememberPageRender(activeEngine, currentPage + 1, renderW, autoCropMargins, activeEngine::renderPage)
            } else null
            val ready = primary.bitmap != null && (!paired || secondary?.bitmap != null)
            LaunchedEffect(primary, secondary, ready, lookAhead) {
                if (!ready || !lookAhead) return@LaunchedEffect
                delay(160)
                activeEngine.prefetchAround(primary.index, renderW, autoCropMargins, paired)
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(rtlMangaMode, dualSpread, coverAlone, currentPage, totalPages, tapLayout) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.1f) {
                                    scale = 1f
                                    panOffset = Offset.Zero
                                } else {
                                    scale = 2.3f
                                }
                            },
                            onTap = { tap ->
                                val fx = tap.x / size.width.coerceAtLeast(1)
                                val fy = tap.y / size.height.coerceAtLeast(1)
                                when (readerTapAction(tapLayout, fx, fy, rtlMangaMode)) {
                                    ReaderTapAction.NEXT -> goNext()
                                    ReaderTapAction.PREVIOUS -> goPrev()
                                    ReaderTapAction.CONTROLS -> showHud = !showHud
                                }
                            }
                        )
                    }
                    .zoomPanAndHorizontalSwipe(
                        rtlMangaMode, dualSpread, coverAlone, currentPage, totalPages,
                        swipeEnabled = { totalPages > 1 },
                        rtl = { rtlMangaMode },
                        getScale = { scale },
                        onTransform = { zoomChange, panChange ->
                            val nextScale = (scale * zoomChange).coerceIn(1f, 5f)
                            scale = nextScale
                            panOffset = if (nextScale > 1.02f) panOffset + panChange else Offset.Zero
                        },
                        onSwipeDrag = { dx -> scope.launch { swipeAnimX.snapTo(dx * 0.75f) } },
                        onSwipeCancel = { scope.launch { swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) } },
                        onSwipeAction = { direction ->
                            val step = if (dualSpread) PdfSpreadLogic.stepForNext(currentPage, totalPages, coverAlone) else 1
                            val canMove = if (direction > 0) currentPage + step < totalPages else currentPage > 0
                            if (canMove) {
                                val visualSign = if (rtlMangaMode) direction else -direction
                                scope.launch {
                                    swipeAnimX.animateTo(visualSign * 240f, tween(90))
                                    if (direction > 0) goNext() else goPrev()
                                    swipeAnimX.snapTo(-visualSign * 150f)
                                    swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
                                }
                            } else {
                                if (direction > 0) goNext() else goPrev()
                                scope.launch { swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium)) }
                            }
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    modifier = Modifier.fillMaxSize().graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = panOffset.x + swipeAnimX.value
                        translationY = panOffset.y
                    },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val pages = when {
                        secondary == null -> listOf(primary)
                        rtlMangaMode -> listOf(secondary, primary)
                        else -> listOf(primary, secondary)
                    }
                    pages.forEachIndexed { slot, page ->
                        if (slot > 0) Spacer(Modifier.width(3.dp))
                        val area = Modifier.weight(1f).fillMaxHeight()
                        val bmp = page.bitmap
                        if (bmp == null) {
                            PagePlaceholder(page, area)
                        } else {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "漫画第 ${page.index + 1} 页",
                                contentScale = ContentScale.Fit,
                                modifier = area
                            )
                        }
                    }
                }

                if (!showHud) {
                    Surface(
                        color = Color.Black.copy(alpha = 0.64f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp).navigationBarsPadding()
                    ) {
                        Text(
                            text = "${currentPage + 1} / $totalPages",
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }

        // Top HUD
        AnimatedVisibility(
            visible = showHud,
            enter = fadeIn() + slideInVertically { -it },
            exit = fadeOut() + slideOutVertically { -it },
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.statusBarsPadding().padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回")
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(item.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            text = "第 ${currentPage + 1} / $totalPages 页 · ${if (webtoonMode) "上下滚动" else if (rtlMangaMode) "日漫右→左" else "常规左→右"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = { showBookmarksSheet = true }) {
                        Icon(Icons.Rounded.Bookmark, "书签列表")
                    }
                    IconButton(onClick = {
                        scope.launch {
                            database.bookmarkDao().insert(
                                BookmarkEntity(
                                    itemId = item.id,
                                    label = "第 ${currentPage + 1} 页",
                                    position = currentPage.toLong(),
                                    excerpt = activeEngine.pageName(currentPage)
                                )
                            )
                            Toast.makeText(context, "已收藏第 ${currentPage + 1} 页", Toast.LENGTH_SHORT).show()
                        }
                    }) {
                        Icon(Icons.Rounded.BookmarkAdd, "加入书签")
                    }
                }
            }
        }

        // Bottom HUD
        AnimatedVisibility(
            visible = showHud,
            enter = fadeIn() + slideInVertically { it },
            exit = fadeOut() + slideOutVertically { it },
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
                border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    PageNavigator(currentPage, totalPages, onJump = ::jumpToPage)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ReaderTapPicker(tapLayout, setTapLayout, chrome, setChrome)
                        FilterChip(
                            selected = webtoonMode,
                            onClick = { webtoonMode = !webtoonMode },
                            leadingIcon = { Icon(Icons.Rounded.ViewAgenda, null, Modifier.size(16.dp)) },
                            label = { Text("条漫长滑") }
                        )
                        if (!chrome.compact || autoCropMargins) FilterChip(
                            selected = autoCropMargins,
                            onClick = { autoCropMargins = !autoCropMargins },
                            leadingIcon = { Icon(Icons.Rounded.Crop, null, Modifier.size(16.dp)) },
                            label = { Text("切白边") }
                        )
                        if (!webtoonMode) {
                            FilterChip(
                                selected = rtlMangaMode,
                                onClick = { rtlMangaMode = !rtlMangaMode },
                                leadingIcon = { Icon(Icons.Rounded.SwapHoriz, null, Modifier.size(16.dp)) },
                                label = { Text(if (rtlMangaMode) "日漫右→左" else "常规左→右") }
                            )
                            FilterChip(
                                selected = dualSpread,
                                onClick = { dualSpread = !dualSpread },
                                leadingIcon = { Icon(Icons.Rounded.AutoStories, null, Modifier.size(16.dp)) },
                                label = { Text(if (dualSpread) "双页对开" else "单页") }
                            )
                            if (dualSpread) {
                                FilterChip(
                                    selected = coverAlone,
                                    onClick = { coverAlone = !coverAlone },
                                    leadingIcon = { Icon(Icons.Rounded.Filter1, null, Modifier.size(16.dp)) },
                                    label = { Text("封面单页") }
                                )
                            }
                        }
                    }
                }
            }
        }

        if (showBookmarksSheet) {
            ModalBottomSheet(onDismissRequest = { showBookmarksSheet = false }) {
                Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) {
                    Text("漫画书签 (${bookmarks.size})", style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.height(8.dp))
                    LazyColumn(modifier = Modifier.height(340.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (bookmarks.isEmpty()) {
                            item {
                                Text("暂无书签，点击右上角书签即可收藏当前页。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        items(bookmarks, key = { it.id }) { bm ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        jumpToPage(bm.position.toInt())
                                        showBookmarksSheet = false
                                    }
                            ) {
                                Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(bm.label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                                        if (bm.excerpt.isNotBlank()) {
                                            Text(bm.excerpt, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    IconButton(onClick = { scope.launch { database.bookmarkDao().delete(bm) } }) {
                                        Icon(Icons.Rounded.DeleteOutline, "删除")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
