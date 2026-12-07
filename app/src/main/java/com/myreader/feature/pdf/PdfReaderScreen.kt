package com.myreader.feature.pdf

import android.graphics.Bitmap
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import com.myreader.core.ui.zoomPanAndHorizontalSwipe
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
import androidx.compose.material.icons.automirrored.rounded.ViewSidebar
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material.icons.rounded.ViewCarousel
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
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
import com.myreader.core.effects.SkinBackgroundScaffold
import com.myreader.core.skin.LocalSkinConfig
import com.myreader.core.storage.BookmarkEntity
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.launch
import java.io.File

enum class PdfViewMode(val label: String) {
    SINGLE_PAGE("单页滑动/点按"),
    VERTICAL_SCROLL("纵向连续滚动"),
    DUAL_SPREAD("平板双页对开")
}

private val InvertColorFilter = ColorFilter.colorMatrix(
    ColorMatrix(
        floatArrayOf(
            -1f, 0f, 0f, 0f, 245f,
            0f, -1f, 0f, 0f, 240f,
            0f, 0f, -1f, 0f, 232f,
            0f, 0f, 0f, 1f, 0f
        )
    )
)

@Composable
fun PdfReaderScreen(
    item: LibraryItemEntity,
    resolvedFile: File,
    isExpandedScreen: Boolean,
    database: MyReaderDatabase,
    onRemoteProgressUpdate: ((position: Long, total: Long, progress: Float) -> Unit)? = null,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val skin = LocalSkinConfig.current
    val density = LocalDensity.current
    val config = LocalConfiguration.current

    val screenWidthPx = with(density) { config.screenWidthDp.dp.toPx().toInt() }.coerceAtLeast(720)

    val engine = remember(resolvedFile.absolutePath) {
        runCatching { PdfRenderEngine(resolvedFile) }.getOrNull()
    }

    DisposableEffect(engine) {
        onDispose { engine?.close() }
    }

    val totalPages = engine?.pageCount ?: 0
    var currentPage by remember(item.id) {
        mutableIntStateOf(item.lastPosition.toInt().coerceIn(0, (totalPages - 1).coerceAtLeast(0)))
    }
    var viewMode by remember(isExpandedScreen) {
        mutableStateOf(if (isExpandedScreen) PdfViewMode.DUAL_SPREAD else PdfViewMode.SINGLE_PAGE)
    }
    var rtlMangaMode by remember { mutableStateOf(false) }
    var autoCropMargins by remember { mutableStateOf(false) }
    var nightInvert by remember { mutableStateOf(skin.isDark) }
    var lockZoomAcrossPages by remember { mutableStateOf(false) }
    var showHud by remember { mutableStateOf(true) }
    var showTabletSidebar by remember(isExpandedScreen) { mutableStateOf(false) }
    val bookmarks by database.bookmarkDao().observeForItem(item.id).collectAsState(initial = emptyList())
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    var scale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }

    // Persist reading progress automatically
    LaunchedEffect(currentPage, totalPages) {
        if (totalPages > 0) {
            val progress = ((currentPage + 1).toFloat() / totalPages.toFloat()).coerceIn(0f, 1f)
            database.libraryDao().updateProgress(
                id = item.id,
                position = currentPage.toLong(),
                total = totalPages.toLong(),
                progress = progress
            )
            onRemoteProgressUpdate?.invoke(currentPage.toLong(), totalPages.toLong(), progress)
        }
    }

    fun goNext() {
        val step = if (viewMode == PdfViewMode.DUAL_SPREAD) 2 else 1
        if (currentPage + step < totalPages) {
            currentPage += step
            if (!lockZoomAcrossPages) {
                scale = 1f
                panOffset = Offset.Zero
            }
        } else {
            Toast.makeText(context, "已是最后一页", Toast.LENGTH_SHORT).show()
        }
    }

    fun goPrev() {
        val step = if (viewMode == PdfViewMode.DUAL_SPREAD) 2 else 1
        if (currentPage - step >= 0) {
            currentPage -= step
            if (!lockZoomAcrossPages) {
                scale = 1f
                panOffset = Offset.Zero
            }
        } else if (currentPage > 0) {
            currentPage = 0
        } else {
            Toast.makeText(context, "已是第一页", Toast.LENGTH_SHORT).show()
        }
    }

    SkinBackgroundScaffold(skin = skin, isReadingSurface = true) {
        if (engine == null || totalPages == 0) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("无法打开该 PDF 文档（可能已损坏或受密码保护）", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(12.dp))
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                }
            }
            return@SkinBackgroundScaffold
        }

        Row(
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(focusRequester)
                .focusable()
                .onPreviewKeyEvent { evt ->
                    if (evt.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (evt.key) {
                        Key.DirectionRight, Key.PageDown, Key.Spacebar -> {
                            if (rtlMangaMode) goPrev() else goNext()
                            true
                        }
                        Key.DirectionLeft, Key.PageUp -> {
                            if (rtlMangaMode) goNext() else goPrev()
                            true
                        }
                        else -> false
                    }
                }
        ) {
            if (isExpandedScreen && showTabletSidebar) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                    border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier
                        .width(220.dp)
                        .fillMaxHeight()
                ) {
                    LazyColumn(
                        contentPadding = PaddingValues(top = 78.dp, bottom = 24.dp, start = 12.dp, end = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (bookmarks.isNotEmpty()) {
                            item {
                                Text("书签", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            }
                            items(bookmarks, key = { it.id }) { bm ->
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { currentPage = bm.position.toInt().coerceIn(0, totalPages - 1) }
                                ) {
                                    Text(bm.label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(10.dp))
                                }
                            }
                            item { Spacer(Modifier.height(8.dp)) }
                        }
                        item {
                            Text("页面快跳 ($totalPages 页)", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        items(totalPages) { pageIdx ->
                            val active = pageIdx == currentPage
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else Color.Transparent,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { currentPage = pageIdx }
                            ) {
                                Text(
                                    text = "第 ${pageIdx + 1} 页",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
            when (viewMode) {
                PdfViewMode.SINGLE_PAGE, PdfViewMode.DUAL_SPREAD -> {
                    val isDual = viewMode == PdfViewMode.DUAL_SPREAD
                    val renderW = if (isDual) (screenWidthPx / 2).coerceAtLeast(600) else (screenWidthPx * 1.15f).toInt()
                    var primaryBitmap by remember { mutableStateOf<Bitmap?>(null) }
                    var secondaryBitmap by remember { mutableStateOf<Bitmap?>(null) }

                    val swipeAnimX = remember { Animatable(0f) }

                    LaunchedEffect(currentPage, isDual, autoCropMargins, renderW) {
                        primaryBitmap = engine.renderPage(currentPage, renderW, autoCropMargins)
                        secondaryBitmap = if (isDual && currentPage + 1 < totalPages) {
                            engine.renderPage(currentPage + 1, renderW, autoCropMargins)
                        } else null
                        engine.prefetchAround(currentPage, renderW, autoCropMargins)
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(rtlMangaMode, viewMode, currentPage, totalPages) {
                                detectTapGestures(
                                    onDoubleTap = {
                                        if (scale > 1.1f) {
                                            scale = 1f
                                            panOffset = Offset.Zero
                                        } else {
                                            scale = 2.2f
                                        }
                                    },
                                    onTap = { tap ->
                                        val fracX = tap.x / size.width.coerceAtLeast(1)
                                        when {
                                            fracX > 0.65f -> if (rtlMangaMode) goPrev() else goNext()
                                            fracX < 0.35f -> if (rtlMangaMode) goNext() else goPrev()
                                            else -> showHud = !showHud
                                        }
                                    }
                                )
                            }
                            .zoomPanAndHorizontalSwipe(
                                rtlMangaMode, viewMode, currentPage, totalPages,
                                swipeEnabled = { totalPages > 1 },
                                rtl = { rtlMangaMode },
                                getScale = { scale },
                                onTransform = { zoomChange, panChange ->
                                    val newScale = (scale * zoomChange).coerceIn(1f, 4.5f)
                                    scale = newScale
                                    panOffset = if (newScale > 1.02f) {
                                        panOffset + panChange
                                    } else {
                                        Offset.Zero
                                    }
                                },
                                onSwipeDrag = { dx ->
                                    scope.launch { swipeAnimX.snapTo(dx * 0.72f) }
                                },
                                onSwipeCancel = {
                                    scope.launch {
                                        swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
                                    }
                                },
                                onSwipeAction = { direction ->
                                    val step = if (isDual) 2 else 1
                                    val canMove = if (direction > 0) currentPage + step < totalPages else currentPage > 0
                                    if (canMove) {
                                        val visualSign = if (rtlMangaMode) direction else -direction
                                        scope.launch {
                                            swipeAnimX.animateTo(visualSign * 220f, tween(95))
                                            if (direction > 0) goNext() else goPrev()
                                            swipeAnimX.snapTo(-visualSign * 140f)
                                            swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
                                        }
                                    } else {
                                        if (direction > 0) goNext() else goPrev()
                                        scope.launch {
                                            swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
                                        }
                                    }
                                }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        if (primaryBitmap == null) {
                            CircularProgressIndicator()
                        } else {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer {
                                        scaleX = scale
                                        scaleY = scale
                                        translationX = panOffset.x + swipeAnimX.value
                                        translationY = panOffset.y
                                    },
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val firstBmp = if (isDual && rtlMangaMode && secondaryBitmap != null) secondaryBitmap else primaryBitmap
                                val secondBmp = if (isDual && rtlMangaMode && secondaryBitmap != null) primaryBitmap else secondaryBitmap

                                firstBmp?.let { bmp ->
                                    Image(
                                        bitmap = bmp.asImageBitmap(),
                                        contentDescription = "PDF 第 ${currentPage + 1} 页",
                                        contentScale = ContentScale.Fit,
                                        colorFilter = if (nightInvert) InvertColorFilter else null,
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                    )
                                }
                                if (isDual && secondBmp != null) {
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Image(
                                        bitmap = secondBmp.asImageBitmap(),
                                        contentDescription = "PDF 第 ${currentPage + 2} 页",
                                        contentScale = ContentScale.Fit,
                                        colorFilter = if (nightInvert) InvertColorFilter else null,
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                    )
                                }
                            }
                        }

                        // Subtle persistent corner indicator when HUD is hidden
                        if (!showHud) {
                            Surface(
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(14.dp)
                                    .navigationBarsPadding()
                            ) {
                                Text(
                                    text = "${currentPage + 1} / $totalPages",
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }

                PdfViewMode.VERTICAL_SCROLL -> {
                    val listState = rememberLazyListState(initialFirstVisibleItemIndex = currentPage)
                    LaunchedEffect(listState.firstVisibleItemIndex) {
                        currentPage = listState.firstVisibleItemIndex
                    }

                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(Unit) {
                                detectTapGestures(onTap = { showHud = !showHud })
                            }
                    ) {
                        items(totalPages) { pageIdx ->
                            var pageBmp by remember(pageIdx, autoCropMargins) { mutableStateOf<Bitmap?>(null) }
                            LaunchedEffect(pageIdx, autoCropMargins) {
                                pageBmp = engine.renderPage(pageIdx, screenWidthPx, autoCropMargins)
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = if (isExpandedScreen) 48.dp else 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                val bmp = pageBmp
                                if (bmp == null) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(420.dp)
                                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        CircularProgressIndicator(modifier = Modifier.size(26.dp), strokeWidth = 2.dp)
                                    }
                                } else {
                                    Image(
                                        bitmap = bmp.asImageBitmap(),
                                        contentDescription = "第 ${pageIdx + 1} 页",
                                        contentScale = ContentScale.FillWidth,
                                        colorFilter = if (nightInvert) InvertColorFilter else null,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Floating Glass Top Bar
            androidx.compose.animation.AnimatedVisibility(
                visible = showHud,
                enter = fadeIn() + slideInVertically { -it },
                exit = fadeOut() + slideOutVertically { -it },
                modifier = Modifier.align(Alignment.TopCenter)
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                    border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline),
                    shadowElevation = 6.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .statusBarsPadding()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "第 ${currentPage + 1} / $totalPages 页 · 点击右侧翻页 · 中间隐显菜单",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (isExpandedScreen) {
                            IconButton(onClick = { showTabletSidebar = !showTabletSidebar }) {
                                Icon(
                                    Icons.AutoMirrored.Rounded.ViewSidebar,
                                    contentDescription = "平板页码侧栏",
                                    tint = if (showTabletSidebar) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                        IconButton(onClick = {
                            scope.launch {
                                database.bookmarkDao().insert(
                                    BookmarkEntity(
                                        itemId = item.id,
                                        label = "第 ${currentPage + 1} 页",
                                        position = currentPage.toLong()
                                    )
                                )
                                Toast.makeText(context, "已添加第 ${currentPage + 1} 页书签", Toast.LENGTH_SHORT).show()
                            }
                        }) {
                            Icon(Icons.Rounded.BookmarkAdd, contentDescription = "添加书签")
                        }
                    }
                }
            }

            // Floating Glass Bottom Control Deck
            androidx.compose.animation.AnimatedVisibility(
                visible = showHud,
                enter = fadeIn() + slideInVertically { it },
                exit = fadeOut() + slideOutVertically { it },
                modifier = Modifier.align(Alignment.BottomCenter)
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                    shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                    border = BorderStroke(0.7.dp, MaterialTheme.colorScheme.outline),
                    shadowElevation = 10.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .navigationBarsPadding()
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text("${currentPage + 1}", style = MaterialTheme.typography.labelLarge)
                            Slider(
                                value = currentPage.toFloat(),
                                onValueChange = { currentPage = it.toInt().coerceIn(0, totalPages - 1) },
                                valueRange = 0f..(totalPages - 1).coerceAtLeast(1).toFloat(),
                                modifier = Modifier.weight(1f)
                            )
                            Text("$totalPages", style = MaterialTheme.typography.labelLarge)
                        }

                        // Mode Switch Row
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilterChip(
                                selected = viewMode == PdfViewMode.SINGLE_PAGE,
                                onClick = { viewMode = PdfViewMode.SINGLE_PAGE },
                                leadingIcon = { Icon(Icons.Rounded.ViewCarousel, null, Modifier.size(16.dp)) },
                                label = { Text("单页") }
                            )
                            FilterChip(
                                selected = viewMode == PdfViewMode.VERTICAL_SCROLL,
                                onClick = { viewMode = PdfViewMode.VERTICAL_SCROLL },
                                leadingIcon = { Icon(Icons.Rounded.ViewAgenda, null, Modifier.size(16.dp)) },
                                label = { Text("长滚") }
                            )
                            FilterChip(
                                selected = viewMode == PdfViewMode.DUAL_SPREAD,
                                onClick = { viewMode = PdfViewMode.DUAL_SPREAD },
                                leadingIcon = { Icon(Icons.Rounded.AutoStories, null, Modifier.size(16.dp)) },
                                label = { Text("双页") }
                            )
                        }

                        // Quick Pro Toggles (Manga RTL, Auto-Crop, Lock Zoom, Eye-Care Invert)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            CompactToggleChip(
                                icon = Icons.Rounded.SwapHoriz,
                                label = if (rtlMangaMode) "日漫右翻" else "常规左翻",
                                active = rtlMangaMode,
                                onClick = { rtlMangaMode = !rtlMangaMode }
                            )
                            CompactToggleChip(
                                icon = Icons.Rounded.Crop,
                                label = "自动切白边",
                                active = autoCropMargins,
                                onClick = { autoCropMargins = !autoCropMargins }
                            )
                            CompactToggleChip(
                                icon = if (lockZoomAcrossPages) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                                label = "锁缩放",
                                active = lockZoomAcrossPages,
                                onClick = { lockZoomAcrossPages = !lockZoomAcrossPages }
                            )
                            CompactToggleChip(
                                icon = Icons.Rounded.DarkMode,
                                label = "暗色反色",
                                active = nightInvert,
                                onClick = { nightInvert = !nightInvert }
                            )
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun CompactToggleChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        border = BorderStroke(
            width = 0.8.dp,
            color = if (active) MaterialTheme.colorScheme.primary else Color.Transparent
        )
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
