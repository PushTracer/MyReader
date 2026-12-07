package com.myreader.feature.comic

import android.graphics.Bitmap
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
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.SwapHoriz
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
import com.myreader.core.storage.MyReaderDatabase
import com.myreader.core.ui.zoomPanAndHorizontalSwipe
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun ComicReaderScreen(
    item: LibraryItemEntity,
    resolvedFile: File,
    isExpandedScreen: Boolean,
    database: MyReaderDatabase,
    onRemoteProgressUpdate: ((position: Long, total: Long, progress: Float) -> Unit)? = null,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val config = LocalConfiguration.current
    val screenWidthPx = with(density) { config.screenWidthDp.dp.toPx().toInt() }.coerceAtLeast(720)

    val engine = remember(resolvedFile.absolutePath) {
        runCatching { ComicArchiveEngine(resolvedFile) }.getOrNull()
    }
    DisposableEffect(engine) {
        onDispose { engine?.close() }
    }

    val totalPages = engine?.pageCount ?: 0
    var currentPage by remember(item.id) {
        mutableIntStateOf(item.lastPosition.toInt().coerceIn(0, (totalPages - 1).coerceAtLeast(0)))
    }
    var dualSpread by remember(isExpandedScreen) { mutableStateOf(isExpandedScreen) }
    var rtlMangaMode by remember { mutableStateOf(true) }
    var showHud by remember { mutableStateOf(true) }
    var scale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    val swipeAnimX = remember { Animatable(0f) }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }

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
        val step = if (dualSpread) 2 else 1
        if (currentPage + step < totalPages) {
            currentPage += step
            scale = 1f
            panOffset = Offset.Zero
        } else {
            Toast.makeText(context, "已是最后一页", Toast.LENGTH_SHORT).show()
        }
    }

    fun goPrev() {
        val step = if (dualSpread) 2 else 1
        if (currentPage - step >= 0) {
            currentPage -= step
            scale = 1f
            panOffset = Offset.Zero
        } else if (currentPage > 0) {
            currentPage = 0
            scale = 1f
            panOffset = Offset.Zero
        } else {
            Toast.makeText(context, "已是第一页", Toast.LENGTH_SHORT).show()
        }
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
        if (engine == null || totalPages == 0) {
            Column(
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("压缩包内未找到可读图片页面", color = Color.White, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(12.dp))
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回", tint = Color.White)
                }
            }
            return@Box
        }

        val renderW = if (dualSpread) (screenWidthPx / 2).coerceAtLeast(600) else (screenWidthPx * 1.15f).toInt()
        var primaryBmp by remember { mutableStateOf<Bitmap?>(null) }
        var secondaryBmp by remember { mutableStateOf<Bitmap?>(null) }

        LaunchedEffect(currentPage, dualSpread, renderW) {
            primaryBmp = engine.renderPage(currentPage, renderW)
            secondaryBmp = if (dualSpread && currentPage + 1 < totalPages) {
                engine.renderPage(currentPage + 1, renderW)
            } else null
            engine.prefetchAround(currentPage, renderW)
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(rtlMangaMode, dualSpread, currentPage, totalPages) {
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
                            when {
                                fx > 0.65f -> if (rtlMangaMode) goPrev() else goNext()
                                fx < 0.35f -> if (rtlMangaMode) goNext() else goPrev()
                                else -> showHud = !showHud
                            }
                        }
                    )
                }
                .zoomPanAndHorizontalSwipe(
                    rtlMangaMode, dualSpread, currentPage, totalPages,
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
                        val step = if (dualSpread) 2 else 1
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
            if (primaryBmp == null) {
                CircularProgressIndicator(color = Color.White)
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
                    val first = if (dualSpread && rtlMangaMode && secondaryBmp != null) secondaryBmp else primaryBmp
                    val second = if (dualSpread && rtlMangaMode && secondaryBmp != null) primaryBmp else secondaryBmp
                    first?.let { bmp ->
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "漫画第 ${currentPage + 1} 页",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.weight(1f).fillMaxHeight()
                        )
                    }
                    if (dualSpread && second != null) {
                        Spacer(Modifier.width(3.dp))
                        Image(
                            bitmap = second.asImageBitmap(),
                            contentDescription = "漫画第 ${currentPage + 2} 页",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.weight(1f).fillMaxHeight()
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
                            text = "第 ${currentPage + 1} / $totalPages 页 · ${if (rtlMangaMode) "日漫右→左" else "常规左→右"} · 左右滑动翻页",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = {
                        scope.launch {
                            database.bookmarkDao().insert(
                                BookmarkEntity(
                                    itemId = item.id,
                                    label = "第 ${currentPage + 1} 页",
                                    position = currentPage.toLong(),
                                    excerpt = engine.pageName(currentPage)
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
                    if (totalPages > 1) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${currentPage + 1}", style = MaterialTheme.typography.labelSmall)
                            Slider(
                                value = currentPage.toFloat(),
                                onValueChange = { currentPage = it.toInt().coerceIn(0, totalPages - 1) },
                                valueRange = 0f..(totalPages - 1).toFloat(),
                                modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                            )
                            Text("$totalPages", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilterChip(
                            selected = rtlMangaMode,
                            onClick = { rtlMangaMode = !rtlMangaMode },
                            leadingIcon = { Icon(Icons.Rounded.SwapHoriz, null) },
                            label = { Text(if (rtlMangaMode) "日漫右→左" else "常规左→右") }
                        )
                        FilterChip(
                            selected = dualSpread,
                            onClick = { dualSpread = !dualSpread },
                            leadingIcon = { Icon(Icons.Rounded.AutoStories, null) },
                            label = { Text(if (dualSpread) "双页对开" else "单页显示") }
                        )
                    }
                }
            }
        }
    }
}
