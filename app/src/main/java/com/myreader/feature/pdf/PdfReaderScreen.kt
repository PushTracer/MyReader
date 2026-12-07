package com.myreader.feature.pdf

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.ViewSidebar
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Filter1
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material.icons.rounded.ViewCarousel
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.myreader.core.ui.zoomPanAndHorizontalSwipe
import kotlinx.coroutines.delay
import com.myreader.core.effects.SkinBackgroundScaffold
import com.myreader.core.skin.LocalSkinConfig
import com.myreader.core.storage.BookmarkEntity
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.ReaderDocument
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfReaderScreen(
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
    val scope = rememberCoroutineScope()
    val skin = LocalSkinConfig.current
    val density = LocalDensity.current
    val config = LocalConfiguration.current

    val screenWidthPx = with(density) { config.screenWidthDp.dp.toPx().toInt() }.coerceAtLeast(720)

    var engine by remember(item.id, resolvedFile.absolutePath) { mutableStateOf<PdfRenderEngine?>(null) }
    var isEngineLoading by remember(item.id, resolvedFile.absolutePath) { mutableStateOf(true) }
    var needsPassword by remember(item.id, resolvedFile.absolutePath) { mutableStateOf(false) }
    var passwordError by remember(item.id, resolvedFile.absolutePath) { mutableStateOf<String?>(null) }
    var submittedPassword by remember(item.id, resolvedFile.absolutePath) { mutableStateOf<String?>(null) }
    var passwordInput by remember { mutableStateOf("") }

    var outlines by remember(item.id, resolvedFile.absolutePath) { mutableStateOf<List<PdfOutlineNode>>(emptyList()) }
    var pageTexts by remember(item.id, resolvedFile.absolutePath) { mutableStateOf<List<String>>(emptyList()) }

    LaunchedEffect(item.id, resolvedFile.absolutePath, submittedPassword) {
        isEngineLoading = true
        val prev = engine
        engine = null
        prev?.close()
        val result = withContext(Dispatchers.IO) {
            val rawBytes = runCatching {
                when {
                    document != null -> document.openStream().use { it.readBytes() }
                    resolvedFile.isFile -> resolvedFile.readBytes()
                    else -> null
                }
            }.getOrNull()

            var opened: PdfRenderEngine? = null
            var encrypted = rawBytes?.let { PdfStructureEngine.isEncryptedPdf(it) } == true
            var pwdWrong = false

            if (submittedPassword == null) {
                opened = runCatching {
                    if (document == null) PdfRenderEngine(resolvedFile) else PdfRenderEngine(document.openDescriptor())
                }.getOrNull()
                if (opened == null && !encrypted && rawBytes != null) {
                    encrypted = PdfStructureEngine.isEncryptedPdf(rawBytes)
                }
            } else {
                val pwd = submittedPassword.orEmpty()
                if (rawBytes != null) {
                    val tempDec = File.createTempFile("pdf_dec_", ".pdf", context.cacheDir)
                    val decryptedOk = PdfStructureEngine.decryptStandardPdf(rawBytes, pwd, tempDec)
                    if (decryptedOk) {
                        opened = runCatching { PdfRenderEngine(tempDec, tempFileToDelete = tempDec) }.getOrNull()
                        if (opened != null) {
                            val decBytes = runCatching { tempDec.readBytes() }.getOrNull()
                            if (decBytes != null) {
                                outlines = PdfStructureEngine.extractOutlines(decBytes)
                                pageTexts = PdfStructureEngine.extractPageTexts(decBytes)
                            }
                        } else {
                            tempDec.delete()
                            pwdWrong = true
                        }
                    } else {
                        tempDec.delete()
                        pwdWrong = true
                    }
                } else {
                    pwdWrong = true
                }
            }

            if (opened != null && rawBytes != null && !encrypted) {
                outlines = PdfStructureEngine.extractOutlines(rawBytes)
                pageTexts = PdfStructureEngine.extractPageTexts(rawBytes)
            }
            Triple(opened, encrypted && opened == null, pwdWrong)
        }
        engine = result.first
        needsPassword = result.second
        passwordError = if (result.third) "密码错误或暂不支持该 PDF 加密算法" else null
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
    var viewMode by remember(isExpandedScreen) {
        mutableStateOf(if (isExpandedScreen) PdfViewMode.DUAL_SPREAD else PdfViewMode.SINGLE_PAGE)
    }
    var rtlMangaMode by remember { mutableStateOf(false) }
    var coverAlone by remember { mutableStateOf(true) }
    var autoCropMargins by remember { mutableStateOf(false) }
    var nightInvert by remember { mutableStateOf(skin.isDark) }
    var lockZoomAcrossPages by remember { mutableStateOf(false) }
    var showHud by remember { mutableStateOf(true) }
    var showTabletSidebar by remember(isExpandedScreen) { mutableStateOf(false) }
    var showToolsSheet by remember { mutableStateOf(false) }
    var sidebarTab by remember { mutableIntStateOf(0) } // 0: 目录, 1: 书签, 2: 搜索
    var searchQuery by remember { mutableStateOf("") }
    var showTextCopySheet by remember { mutableStateOf(false) }
    val verticalListState = rememberLazyListState(initialFirstVisibleItemIndex = currentPage.coerceAtLeast(0))
    val bookmarks by database.bookmarkDao().observeForItem(item.id).collectAsState(initial = emptyList())
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    var scale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }

    // Persist reading progress automatically only after the engine is ready
    LaunchedEffect(engine, currentPage, totalPages) {
        if (engine != null && totalPages > 0) {
            val safePage = currentPage.coerceIn(0, totalPages - 1)
            val progress = ((safePage + 1).toFloat() / totalPages.toFloat()).coerceIn(0f, 1f)
            if (persistLocalProgress) database.libraryDao().updateProgress(
                id = item.id,
                position = safePage.toLong(),
                total = totalPages.toLong(),
                progress = progress
            )
            onRemoteProgressUpdate?.invoke(safePage.toLong(), totalPages.toLong(), progress)
        }
    }

    fun jumpToPage(pageIdx: Int) {
        if (totalPages <= 0) return
        val safe = pageIdx.coerceIn(0, totalPages - 1)
        currentPage = safe
        if (!lockZoomAcrossPages) {
            scale = 1f
            panOffset = Offset.Zero
        }
        if (viewMode == PdfViewMode.VERTICAL_SCROLL) {
            scope.launch { verticalListState.scrollToItem(safe) }
        }
    }

    fun goNext() {
        val step = if (viewMode == PdfViewMode.DUAL_SPREAD) {
            PdfSpreadLogic.stepForNext(currentPage, totalPages, coverAlone)
        } else 1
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
        if (currentPage <= 0) {
            Toast.makeText(context, "已是第一页", Toast.LENGTH_SHORT).show()
            return
        }
        currentPage = if (viewMode == PdfViewMode.DUAL_SPREAD) {
            PdfSpreadLogic.prevPage(currentPage, coverAlone)
        } else {
            (currentPage - 1).coerceAtLeast(0)
        }
        if (!lockZoomAcrossPages) {
            scale = 1f
            panOffset = Offset.Zero
        }
    }

    if (needsPassword) {
        AlertDialog(
            onDismissRequest = onBack,
            title = { Text("输入 PDF 访问密码") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("该 PDF 已加密，请输入打开密码以解密阅读。")
                    OutlinedTextField(
                        value = passwordInput,
                        onValueChange = { passwordInput = it },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        label = { Text("PDF 密码") }
                    )
                    if (!passwordError.isNullOrBlank()) {
                        Text(passwordError.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(onClick = { submittedPassword = passwordInput }) { Text("解锁") }
            },
            dismissButton = {
                TextButton(onClick = onBack) { Text("取消") }
            }
        )
    }

    SkinBackgroundScaffold(skin = skin, isReadingSurface = true) {
        if (isEngineLoading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Spacer(modifier = Modifier.height(12.dp))
                    Text("正在异步加载 PDF 文档…", style = MaterialTheme.typography.bodyMedium)
                }
            }
            return@SkinBackgroundScaffold
        }

        val activeEngine = engine
        if (activeEngine == null || totalPages == 0) {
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
                        .width(268.dp)
                        .fillMaxHeight()
                ) {
                    PdfStructurePanel(
                        outlines = outlines,
                        bookmarks = bookmarks,
                        pageTexts = pageTexts,
                        totalPages = totalPages,
                        currentPage = currentPage,
                        selectedTab = sidebarTab,
                        onSelectTab = { sidebarTab = it },
                        searchQuery = searchQuery,
                        onSearchQueryChange = { searchQuery = it },
                        onJumpPage = ::jumpToPage,
                        onDeleteBookmark = { bm -> scope.launch { database.bookmarkDao().delete(bm) } },
                        modifier = Modifier.padding(top = 74.dp)
                    )
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
            when (viewMode) {
                PdfViewMode.SINGLE_PAGE, PdfViewMode.DUAL_SPREAD -> {
                    val isDual = viewMode == PdfViewMode.DUAL_SPREAD
                    val renderW = if (isDual) (screenWidthPx / 2).coerceAtLeast(600) else (screenWidthPx * 1.15f).toInt()
                    var primaryBitmap by remember { mutableStateOf<Bitmap?>(null) }
                    var secondaryBitmap by remember { mutableStateOf<Bitmap?>(null) }
                    var tileBitmap by remember { mutableStateOf<Bitmap?>(null) }
                    var viewportSize by remember { mutableStateOf(IntSize.Zero) }

                    val swipeAnimX = remember { Animatable(0f) }

                    LaunchedEffect(activeEngine, currentPage, isDual, coverAlone, autoCropMargins, renderW) {
                        primaryBitmap = activeEngine.renderPage(currentPage, renderW, autoCropMargins)
                        secondaryBitmap = if (isDual && PdfSpreadLogic.hasSecondPage(currentPage, totalPages, coverAlone)) {
                            activeEngine.renderPage(currentPage + 1, renderW, autoCropMargins)
                        } else null
                        activeEngine.prefetchAround(currentPage, renderW, autoCropMargins)
                    }

                    LaunchedEffect(activeEngine, currentPage, isDual, scale, panOffset, viewportSize) {
                        tileBitmap = null
                        if (!isDual && scale > 1.35f && viewportSize.width > 0 && viewportSize.height > 0) {
                            delay(80)
                            tileBitmap = activeEngine.renderViewportTile(
                                pageIndex = currentPage,
                                zoom = scale,
                                panX = panOffset.x,
                                panY = panOffset.y,
                                viewportWidthPx = viewportSize.width,
                                viewportHeightPx = viewportSize.height
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .onSizeChanged { viewportSize = it }
                            .pointerInput(rtlMangaMode, viewMode, coverAlone, currentPage, totalPages) {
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
                                    val step = if (isDual) PdfSpreadLogic.stepForNext(currentPage, totalPages, coverAlone) else 1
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
                        } else if (!isDual && scale > 1.35f && tileBitmap != null) {
                            Image(
                                bitmap = tileBitmap!!.asImageBitmap(),
                                contentDescription = "PDF 第 ${currentPage + 1} 页高清局部",
                                contentScale = ContentScale.FillBounds,
                                colorFilter = if (nightInvert) InvertColorFilter else null,
                                modifier = Modifier.fillMaxSize()
                            )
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
                    LaunchedEffect(verticalListState.firstVisibleItemIndex, verticalListState.isScrollInProgress) {
                        if (verticalListState.isScrollInProgress) {
                            currentPage = verticalListState.firstVisibleItemIndex
                        }
                    }

                    LazyColumn(
                        state = verticalListState,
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
                            LaunchedEffect(activeEngine, pageIdx, autoCropMargins) {
                                pageBmp = activeEngine.renderPage(pageIdx, screenWidthPx, autoCropMargins)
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
                        if (pageTexts.getOrNull(currentPage)?.isNotBlank() == true) {
                            IconButton(onClick = { showTextCopySheet = true }) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = "复制当前页文本")
                            }
                        }
                        IconButton(onClick = {
                            if (isExpandedScreen) showTabletSidebar = !showTabletSidebar
                            else showToolsSheet = true
                        }) {
                            Icon(
                                Icons.AutoMirrored.Rounded.ViewSidebar,
                                contentDescription = "目录、书签与搜索",
                                tint = if (showTabletSidebar || showToolsSheet) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            )
                        }
                        IconButton(onClick = {
                            sidebarTab = 2
                            if (isExpandedScreen) showTabletSidebar = true
                            else showToolsSheet = true
                        }) {
                            Icon(Icons.Rounded.Search, contentDescription = "全文搜索")
                        }
                        IconButton(onClick = {
                            scope.launch {
                                val snippet = pageTexts.getOrNull(currentPage)?.take(80).orEmpty()
                                database.bookmarkDao().insert(
                                    BookmarkEntity(
                                        itemId = item.id,
                                        label = "第 ${currentPage + 1} 页",
                                        position = currentPage.toLong(),
                                        excerpt = snippet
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
                                onValueChange = { jumpToPage(it.toInt()) },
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
                            if (viewMode == PdfViewMode.DUAL_SPREAD) {
                                CompactToggleChip(
                                    icon = Icons.Rounded.Filter1,
                                    label = "封面单页",
                                    active = coverAlone,
                                    onClick = { coverAlone = !coverAlone }
                                )
                            }
                        }
                    }
                }
            }
        }
        }

        if (showToolsSheet) {
            ModalBottomSheet(onDismissRequest = { showToolsSheet = false }) {
                PdfStructurePanel(
                    outlines = outlines,
                    bookmarks = bookmarks,
                    pageTexts = pageTexts,
                    totalPages = totalPages,
                    currentPage = currentPage,
                    selectedTab = sidebarTab,
                    onSelectTab = { sidebarTab = it },
                    searchQuery = searchQuery,
                    onSearchQueryChange = { searchQuery = it },
                    onJumpPage = {
                        jumpToPage(it)
                        showToolsSheet = false
                    },
                    onDeleteBookmark = { bm -> scope.launch { database.bookmarkDao().delete(bm) } },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(420.dp)
                )
            }
        }

        if (showTextCopySheet) {
            ModalBottomSheet(onDismissRequest = { showTextCopySheet = false }) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(380.dp)
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("第 ${currentPage + 1} 页文本（长按选择复制）", style = MaterialTheme.typography.titleMedium)
                        IconButton(onClick = { showTextCopySheet = false }) {
                            Icon(Icons.Rounded.Close, contentDescription = "关闭")
                        }
                    }
                    SelectionContainer(
                        modifier = Modifier
                            .weight(1f)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            text = pageTexts.getOrNull(currentPage).orEmpty().ifBlank { "当前页暂无可提取的纯文本层" },
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PdfStructurePanel(
    outlines: List<PdfOutlineNode>,
    bookmarks: List<BookmarkEntity>,
    pageTexts: List<String>,
    totalPages: Int,
    currentPage: Int,
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    onJumpPage: (Int) -> Unit,
    onDeleteBookmark: (BookmarkEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    val searchHits = remember(pageTexts, searchQuery) {
        PdfStructureEngine.searchPages(pageTexts, searchQuery)
    }

    Column(modifier = modifier) {
        TabRow(selectedTabIndex = selectedTab) {
            Tab(selected = selectedTab == 0, onClick = { onSelectTab(0) }, text = { Text("目录") })
            Tab(selected = selectedTab == 1, onClick = { onSelectTab(1) }, text = { Text("书签(${bookmarks.size})") })
            Tab(selected = selectedTab == 2, onClick = { onSelectTab(2) }, text = { Text("搜索") })
        }

        when (selectedTab) {
            0 -> {
                LazyColumn(
                    contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (outlines.isNotEmpty()) {
                        items(outlines) { node ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (node.pageIndex == currentPage) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onJumpPage(node.pageIndex) }
                            ) {
                                Row(
                                    modifier = Modifier.padding(start = (10 + node.depth * 14).dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = node.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text("P.${node.pageIndex + 1}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    } else {
                        item {
                            Text(
                                "无内嵌大纲 · 页码快跳 ($totalPages 页)",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        items(totalPages) { pageIdx ->
                            val active = pageIdx == currentPage
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else Color.Transparent,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onJumpPage(pageIdx) }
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
            1 -> {
                LazyColumn(
                    contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (bookmarks.isEmpty()) {
                        item {
                            Text("暂无 PDF 书签，点击右上角书签图标即可添加。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    items(bookmarks, key = { it.id }) { bm ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onJumpPage(bm.position.toInt()) }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(bm.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                    if (bm.excerpt.isNotBlank()) {
                                        Text(bm.excerpt, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                IconButton(onClick = { onDeleteBookmark(bm) }, modifier = Modifier.size(28.dp)) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除书签", modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }
            else -> {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = onSearchQueryChange,
                        singleLine = true,
                        label = { Text("输入关键词搜索全文") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (searchQuery.isNotBlank() && searchHits.isEmpty()) {
                            item {
                                Text(
                                    if (pageTexts.all { it.isBlank() }) "该 PDF 可能为纯扫描图片版，暂无可搜索文本层。" else "未找到匹配关键词的内容。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        items(searchHits) { hit ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onJumpPage(hit.pageIndex) }
                            ) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Text("第 ${hit.pageIndex + 1} 页", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                    Text(hit.snippet, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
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
