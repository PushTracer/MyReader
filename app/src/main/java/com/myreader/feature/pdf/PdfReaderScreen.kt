package com.myreader.feature.pdf

import com.myreader.feature.reader.ReaderTapAction
import com.myreader.feature.reader.ReaderTapPicker
import com.myreader.feature.reader.readerTapAction
import com.myreader.feature.reader.rememberReaderTapLayout
import com.myreader.feature.reader.rememberReaderChrome
import com.myreader.feature.reader.rememberReaderLookAhead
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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.foundation.text.selection.SelectionContainer
import com.myreader.feature.knowledge.AssistantAction
import com.myreader.feature.knowledge.AssistantEvidence
import com.myreader.feature.knowledge.AssistantReference
import com.myreader.feature.knowledge.prepareAssistantEvidence
import com.myreader.feature.knowledge.ReadingAssistantDialog
import com.myreader.feature.knowledge.recapIndices
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ViewSidebar
import androidx.compose.material.icons.rounded.AutoStories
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
import com.myreader.feature.reader.PageNavigator
import com.myreader.feature.reader.PagePlaceholder
import com.myreader.feature.reader.PageProgressEffect
import com.myreader.feature.reader.TrackPageList
import com.myreader.feature.reader.rememberPageRender
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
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
import com.myreader.feature.tablet.ReaderCommand
import com.myreader.feature.tablet.ReaderNotesMenu
import com.myreader.feature.tablet.isInkNote
import com.myreader.feature.tablet.readerInk
import com.myreader.feature.tablet.readerKeys
import com.myreader.feature.tablet.readerNoteDetail
import com.myreader.feature.tablet.readerNoteLabel
import com.myreader.feature.tablet.readerWheelZoom
import com.myreader.feature.tablet.rejectReaderPalm
import com.myreader.feature.tablet.rememberTabletNotes
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.ReaderDocument
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicReference

private data class PdfOpenResult(
    val engine: PdfRenderEngine?,
    val encrypted: Boolean,
    val pwdWrong: Boolean,
    val structureFile: File?
)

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
    val (tapLayout, setTapLayout) = rememberReaderTapLayout()
    val (chrome, setChrome) = rememberReaderChrome()
    val lookAhead = rememberReaderLookAhead(chrome)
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
    var passwordProtected by remember(item.id, resolvedFile.absolutePath) { mutableStateOf(false) }
    var passwordInput by remember { mutableStateOf("") }

    var outlines by remember(item.id, resolvedFile.absolutePath) { mutableStateOf<List<PdfOutlineNode>>(emptyList()) }
    var pageTexts by remember(item.id, resolvedFile.absolutePath) { mutableStateOf<List<String>>(emptyList()) }
    var showAssistant by remember(item.id) { mutableStateOf(false) }
    var structureFile by remember(item.id, resolvedFile.absolutePath) { mutableStateOf<File?>(null) }
    var isIndexingStructure by remember(item.id, resolvedFile.absolutePath) { mutableStateOf(false) }

    val pendingEngineRef = remember(item.id, resolvedFile.absolutePath) {
        AtomicReference<PdfRenderEngine?>(null)
    }

    DisposableEffect(item.id, resolvedFile.absolutePath) {
        onDispose {
            pendingEngineRef.getAndSet(null)?.close()
        }
    }

    LaunchedEffect(item.id, resolvedFile.absolutePath, submittedPassword) {
        isEngineLoading = true
        pendingEngineRef.getAndSet(null)?.close()
        val prev = engine
        engine = null
        prev?.close()
        outlines = emptyList()
        pageTexts = emptyList()
        structureFile = null
        isIndexingStructure = false

        val result = withContext(Dispatchers.IO) {
            val ioContext = currentCoroutineContext()
            var opened: PdfRenderEngine? = null
            var encrypted = false
            var pwdWrong = false
            var resolvedStructFile: File? = null
            var tempDec: File? = null

            try {
                if (submittedPassword == null) {
                    opened = runCatching {
                        if (document == null) PdfRenderEngine(resolvedFile) else PdfRenderEngine(document.openDescriptor())
                    }.getOrNull()
                    if (opened != null) {
                        resolvedStructFile = if (document == null) resolvedFile else null
                    } else {
                        encrypted = PdfStructureEngine.isEncryptedPdf(resolvedFile, document)
                    }
                } else {
                    encrypted = true
                    val pwd = submittedPassword.orEmpty()
                    val candidateTemp = runCatching { File.createTempFile("pdf_dec_", ".pdf", context.cacheDir) }.getOrNull()
                    tempDec = candidateTemp
                    if (candidateTemp != null) {
                        val decryptedOk = PdfStructureEngine.decryptStandardPdf(
                            file = if (document == null) resolvedFile else null,
                            document = document,
                            password = pwd,
                            outputFile = candidateTemp,
                            cancelCheck = { ioContext.ensureActive() }
                        )
                        if (decryptedOk) {
                            opened = runCatching { PdfRenderEngine(candidateTemp, tempFileToDelete = candidateTemp) }.getOrNull()
                            if (opened != null) {
                                resolvedStructFile = candidateTemp
                                tempDec = null
                            } else {
                                candidateTemp.delete()
                                tempDec = null
                                pwdWrong = true
                            }
                        } else {
                            candidateTemp.delete()
                            tempDec = null
                            pwdWrong = true
                        }
                    } else {
                        pwdWrong = true
                    }
                }
                if (!ioContext.isActive) {
                    opened?.close()
                    tempDec?.delete()
                    throw CancellationException()
                }
                pendingEngineRef.getAndSet(opened)?.close()
                PdfOpenResult(opened, encrypted, pwdWrong, resolvedStructFile)
            } catch (t: Throwable) {
                opened?.close()
                tempDec?.delete()
                throw t
            }
        }
        val handedOffEngine = pendingEngineRef.getAndSet(null) ?: result.engine
        passwordProtected = result.encrypted || submittedPassword != null
        structureFile = result.structureFile
        engine = handedOffEngine
        needsPassword = (result.encrypted || result.pwdWrong) && handedOffEngine == null
        passwordError = if (result.pwdWrong) "密码错误或暂不支持该 PDF 加密算法" else null
        isEngineLoading = false
    }

    LaunchedEffect(engine, structureFile) {
        if (engine == null) return@LaunchedEffect
        val targetFile = structureFile
        val targetDoc = if (targetFile == null) document else null
        if (targetFile == null && targetDoc == null) return@LaunchedEffect
        isIndexingStructure = true
        val structure = withContext(Dispatchers.IO) {
            val ioContext = currentCoroutineContext()
            try {
                PdfStructureEngine.extractStructure(
                    file = targetFile,
                    document = targetDoc,
                    cancelCheck = { ioContext.ensureActive() }
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
        }
        if (structure != null) {
            outlines = structure.outlines
            pageTexts = structure.pageTexts
        }
        isIndexingStructure = false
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
    var selectedViewMode by remember(item.id) { mutableStateOf<PdfViewMode?>(null) }
    val viewMode = selectedViewMode ?: if (isExpandedScreen) PdfViewMode.DUAL_SPREAD else PdfViewMode.SINGLE_PAGE
    var rtlMangaMode by remember { mutableStateOf(false) }
    var coverAlone by remember { mutableStateOf(true) }
    var autoCropMargins by remember { mutableStateOf(false) }
    var nightInvert by remember { mutableStateOf(skin.isDark) }
    var lockZoomAcrossPages by remember { mutableStateOf(false) }
    var showHud by remember { mutableStateOf(true) }
    var tabletPanelRequested by rememberSaveable(item.id) { mutableStateOf(false) }
    val showTabletSidebar = isExpandedScreen && tabletPanelRequested
    var showToolsSheet by remember { mutableStateOf(false) }
    var sidebarTab by rememberSaveable(item.id) { mutableIntStateOf(0) } // 0: 目录, 1: 书签, 2: 搜索
    var searchQuery by remember { mutableStateOf("") }
    var showTextCopySheet by remember { mutableStateOf(false) }
    val verticalListState = rememberLazyListState(initialFirstVisibleItemIndex = currentPage.coerceAtLeast(0))
    val notes = rememberTabletNotes(item.id, sessionOnly = passwordProtected && !item.isPrivate)
    val bookmarks = notes.entries
    var inkEnabled by remember { mutableStateOf(false) }
    var searchFocused by remember { mutableStateOf(false) }
    val showSpreadInk = notes.inkAt(currentPage.toLong()).isNotEmpty() ||
        (viewMode == PdfViewMode.DUAL_SPREAD && PdfSpreadLogic.hasSecondPage(currentPage, totalPages, coverAlone) &&
            notes.inkAt(currentPage.toLong() + 1).isNotEmpty())
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(totalPages > 0, showTabletSidebar) {
        if (totalPages > 0 && !showTabletSidebar) focusRequester.requestFocus()
    }

    var scale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }

    // Persist reading progress automatically only after the engine is ready
    PageProgressEffect(item.id, totalPages, database, persistLocalProgress, onRemoteProgressUpdate) { currentPage }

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
        if (viewMode == PdfViewMode.VERTICAL_SCROLL) {
            jumpToPage(currentPage + 1)
            return
        }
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
        if (viewMode == PdfViewMode.VERTICAL_SCROLL) {
            jumpToPage(currentPage - 1)
            return
        }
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

    fun openPanel(tab: Int) {
        sidebarTab = tab
        if (isExpandedScreen) tabletPanelRequested = true else showToolsSheet = true
    }

    fun addBookmark() {
        notes.addBookmark(currentPage.toLong(), "第 ${currentPage + 1} 页", pageTexts.getOrNull(currentPage)?.take(80).orEmpty())
    }

    fun zoom(factor: Float): Boolean {
        if (viewMode == PdfViewMode.VERTICAL_SCROLL) return false
        scale = (scale * factor).coerceIn(1f, 5f)
        if (scale == 1f) panOffset = Offset.Zero
        return true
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

        val thumbnails = isExpandedScreen && showTabletSidebar && config.screenWidthDp >= 1100
        fun leaveReaderLayer() {
            when {
                inkEnabled -> inkEnabled = false
                showTabletSidebar -> tabletPanelRequested = false
                else -> onBack()
            }
        }
        androidx.activity.compose.BackHandler(enabled = inkEnabled || showTabletSidebar) { leaveReaderLayer() }
        Row(
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(focusRequester)
                .readerKeys { command ->
                    if (showTabletSidebar && sidebarTab == 2 && searchFocused &&
                        command != ReaderCommand.SEARCH && command != ReaderCommand.ESCAPE
                    ) return@readerKeys false
                    when (command) {
                        ReaderCommand.NEXT -> goNext()
                        ReaderCommand.PREVIOUS -> goPrev()
                        ReaderCommand.RIGHT -> if (rtlMangaMode) goPrev() else goNext()
                        ReaderCommand.LEFT -> if (rtlMangaMode) goNext() else goPrev()
                        ReaderCommand.SEARCH -> openPanel(2)
                        ReaderCommand.ZOOM_IN -> return@readerKeys zoom(1.2f)
                        ReaderCommand.ZOOM_OUT -> return@readerKeys zoom(1f / 1.2f)
                        ReaderCommand.BOOKMARK -> addBookmark()
                        ReaderCommand.TOOLBAR -> showHud = !showHud
                        ReaderCommand.ESCAPE -> leaveReaderLayer()
                    }
                    true
                }
                .focusable()
        ) {
            if (thumbnails) {
                val thumbnailState = rememberLazyListState(initialFirstVisibleItemIndex = currentPage)
                LaunchedEffect(currentPage) {
                    if (thumbnailState.layoutInfo.visibleItemsInfo.none { it.index == currentPage })
                        thumbnailState.scrollToItem(currentPage)
                }
                LazyColumn(
                    modifier = Modifier.width(120.dp).fillMaxHeight().statusBarsPadding().navigationBarsPadding(),
                    state = thumbnailState, contentPadding = PaddingValues(8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(totalPages) { index ->
                        val preview = rememberPageRender(activeEngine, index, 200, false, activeEngine::renderPage)
                        val bitmap = preview.bitmap
                        Surface(
                            onClick = { jumpToPage(index) },
                            border = if (index == currentPage) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Column(Modifier.fillMaxWidth().padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                if (bitmap != null) Image(bitmap.asImageBitmap(), "第 ${index + 1} 页缩略图",
                                    modifier = Modifier.fillMaxWidth().height(106.dp), contentScale = ContentScale.Fit)
                                else Spacer(Modifier.height(106.dp))
                                Text("${index + 1}", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
            if (isExpandedScreen && showTabletSidebar && !thumbnails) {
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
                        onSearchFocusChanged = { searchFocused = it },
                        onJumpPage = ::jumpToPage,
                        onDeleteBookmark = notes::delete,
                        isIndexingStructure = isIndexingStructure,
                        modifier = Modifier.statusBarsPadding()
                    )
                }
            }

            Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                androidx.compose.animation.AnimatedVisibility(
                    visible = showHud,
                    enter = fadeIn() + slideInVertically { -it },
                    exit = fadeOut() + slideOutVertically { -it }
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
                            IconButton(onClick = ::leaveReaderLayer) {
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
                                    text = "第 ${currentPage + 1} / $totalPages 页 · ${if (viewMode == PdfViewMode.VERTICAL_SCROLL) "上下滚动" else if (rtlMangaMode) "点左侧翻页" else "点右侧翻页"}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(onClick = {
                                if (isExpandedScreen) tabletPanelRequested = !showTabletSidebar
                                else showToolsSheet = true
                            }) {
                                Icon(
                                    Icons.AutoMirrored.Rounded.ViewSidebar,
                                    contentDescription = "目录、书签与搜索",
                                    tint = if (showTabletSidebar || showToolsSheet) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                            }
                            IconButton(onClick = { openPanel(2) }) {
                                Icon(Icons.Rounded.Search, contentDescription = "全文搜索")
                            }
                            ReaderNotesMenu(
                                inkEnabled, { inkEnabled = !inkEnabled }, ::addBookmark,
                                { openPanel(1) }, sessionOnly = notes.isSessionOnly,
                                onOpenAssistant = if (!item.isPrivate && !passwordProtected) ({ showAssistant = true }) else null
                            )
                        }
                    }
                }
                Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                    when (viewMode) {
                        PdfViewMode.SINGLE_PAGE, PdfViewMode.DUAL_SPREAD -> {
                            val isDual = viewMode == PdfViewMode.DUAL_SPREAD
                            val paired = isDual && PdfSpreadLogic.hasSecondPage(currentPage, totalPages, coverAlone)
                            val renderW = if (paired) (screenWidthPx / 2).coerceAtLeast(600) else (screenWidthPx * 1.15f).toInt()
                            val useFullPage = inkEnabled || showSpreadInk
                            val cropPages = autoCropMargins && !useFullPage
                            val primary = rememberPageRender(activeEngine, currentPage, renderW, cropPages, activeEngine::renderPage)
                            val secondary = if (paired) {
                                rememberPageRender(activeEngine, currentPage + 1, renderW, cropPages, activeEngine::renderPage)
                            } else null
                            var tileBitmap by remember(primary, useFullPage, isDual) { mutableStateOf<Bitmap?>(null) }
                            var viewportSize by remember { mutableStateOf(IntSize.Zero) }

                            val swipeAnimX = remember { Animatable(0f) }

                            val ready = primary.bitmap != null && (!paired || secondary?.bitmap != null)
                            LaunchedEffect(primary, secondary, ready, lookAhead) {
                                if (!ready || !lookAhead) return@LaunchedEffect
                                delay(160)
                                activeEngine.prefetchAround(primary.index, renderW, cropPages, paired)
                            }

                            LaunchedEffect(primary, ready, isDual, scale, panOffset, viewportSize, useFullPage) {
                                tileBitmap = null
                                if (ready && !cropPages && !useFullPage && !isDual && scale > 1.35f && viewportSize.width > 0 && viewportSize.height > 0) {
                                    delay(80)
                                    tileBitmap = activeEngine.renderViewportTile(
                                        pageIndex = primary.index,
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
                                    .readerWheelZoom(zoom = ::zoom)
                                    .rejectReaderPalm(inkEnabled)
                                    .onSizeChanged { viewportSize = it }
                                    .pointerInput(inkEnabled, rtlMangaMode, viewMode, coverAlone, currentPage, totalPages, tapLayout) {
                                        if (inkEnabled) return@pointerInput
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
                                                val fracY = tap.y / size.height.coerceAtLeast(1)
                                                when (readerTapAction(tapLayout, fracX, fracY, rtlMangaMode)) {
                                                    ReaderTapAction.NEXT -> goNext()
                                                    ReaderTapAction.PREVIOUS -> goPrev()
                                                    ReaderTapAction.CONTROLS -> showHud = !showHud
                                                }
                                            }
                                        )
                                    }
                                    .then(
                                        if (inkEnabled) Modifier else
                                        Modifier.zoomPanAndHorizontalSwipe(
                                            rtlMangaMode, viewMode, coverAlone, currentPage, totalPages,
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
                                        )
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                if (ready && !cropPages && !useFullPage && !isDual && scale > 1.35f && tileBitmap != null) {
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
                                        val pages = when {
                                            secondary == null -> listOf(primary)
                                            rtlMangaMode -> listOf(secondary, primary)
                                            else -> listOf(primary, secondary)
                                        }
                                        pages.forEachIndexed { slot, page ->
                                            if (slot > 0) Spacer(Modifier.width(4.dp))
                                            val area = Modifier.weight(1f).fillMaxHeight()
                                            val bmp = page.bitmap
                                            if (bmp == null) {
                                                PagePlaceholder(page, area)
                                            } else {
                                                Image(
                                                    bitmap = bmp.asImageBitmap(),
                                                    contentDescription = "PDF 第 ${page.index + 1} 页",
                                                    contentScale = ContentScale.Fit,
                                                    colorFilter = if (nightInvert) InvertColorFilter else null,
                                                    modifier = area.readerInk(notes, page.index.toLong(), inkEnabled, bmp.width.toFloat() / bmp.height)
                                                )
                                            }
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
                            TrackPageList(verticalListState, totalPages, currentPage) { currentPage = it }
                            LazyColumn(
                                state = verticalListState,
                                contentPadding = PaddingValues(vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .fillMaxSize()
                                    .rejectReaderPalm(inkEnabled)
                                    .pointerInput(inkEnabled) {
                                        if (inkEnabled) return@pointerInput
                                        detectTapGestures(onTap = { showHud = !showHud })
                                    }
                            ) {
                                items(totalPages) { pageIdx ->
                                    val cropPage = autoCropMargins && !inkEnabled && notes.inkAt(pageIdx.toLong()).isEmpty()
                                    val page = rememberPageRender(activeEngine, pageIdx, screenWidthPx, cropPage, activeEngine::renderPage)
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = if (isExpandedScreen) 48.dp else 6.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        val bmp = page.bitmap
                                        if (bmp == null) {
                                            PagePlaceholder(page, Modifier.fillMaxWidth().height(420.dp))
                                        } else {
                                            Image(
                                                bitmap = bmp.asImageBitmap(),
                                                contentDescription = "第 ${pageIdx + 1} 页",
                                                contentScale = ContentScale.FillWidth,
                                                colorFilter = if (nightInvert) InvertColorFilter else null,
                                                modifier = Modifier.fillMaxWidth().readerInk(notes, pageIdx.toLong(), inkEnabled)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                androidx.compose.animation.AnimatedVisibility(
                    visible = showHud,
                    enter = fadeIn() + slideInVertically { it },
                    exit = fadeOut() + slideOutVertically { it }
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
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            PageNavigator(currentPage, totalPages, onJump = ::jumpToPage)

                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                ReaderTapPicker(tapLayout, setTapLayout, chrome, setChrome)
                                FilterChip(
                                    selected = viewMode == PdfViewMode.SINGLE_PAGE,
                                    onClick = { selectedViewMode = PdfViewMode.SINGLE_PAGE },
                                    leadingIcon = { Icon(Icons.Rounded.ViewCarousel, null, Modifier.size(16.dp)) },
                                    label = { Text("单页") }
                                )
                                FilterChip(
                                    selected = viewMode == PdfViewMode.VERTICAL_SCROLL,
                                    onClick = { selectedViewMode = PdfViewMode.VERTICAL_SCROLL },
                                    leadingIcon = { Icon(Icons.Rounded.ViewAgenda, null, Modifier.size(16.dp)) },
                                    label = { Text("长滚") }
                                )
                                FilterChip(
                                    selected = viewMode == PdfViewMode.DUAL_SPREAD,
                                    onClick = { selectedViewMode = PdfViewMode.DUAL_SPREAD },
                                    leadingIcon = { Icon(Icons.Rounded.AutoStories, null, Modifier.size(16.dp)) },
                                    label = { Text("双页") }
                                )
                                CompactToggleChip(
                                    icon = Icons.Rounded.SwapHoriz,
                                    label = if (rtlMangaMode) "日漫右翻" else "常规左翻",
                                    active = rtlMangaMode,
                                    onClick = { rtlMangaMode = !rtlMangaMode }
                                )
                                if (!chrome.compact || autoCropMargins) CompactToggleChip(
                                    icon = Icons.Rounded.Crop,
                                    label = "自动切白边",
                                    active = autoCropMargins && !inkEnabled && !showSpreadInk,
                                    onClick = { autoCropMargins = !autoCropMargins }
                                )
                                if (!chrome.compact || lockZoomAcrossPages) CompactToggleChip(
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
                                if (pageTexts.getOrNull(currentPage)?.isNotBlank() == true) {
                                    CompactToggleChip(Icons.Rounded.ContentCopy, "复制文本", false) { showTextCopySheet = true }
                                }
                            }
                        }
                    }
                }
            }
            if (thumbnails) {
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
                        onSearchFocusChanged = { searchFocused = it },
                        onJumpPage = ::jumpToPage,
                        onDeleteBookmark = notes::delete,
                        isIndexingStructure = isIndexingStructure,
                        modifier = Modifier.statusBarsPadding()
                    )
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
                    onDeleteBookmark = notes::delete,
                    isIndexingStructure = isIndexingStructure,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(420.dp)
                )
            }
        }

        if (showAssistant && !item.isPrivate && !passwordProtected) {
            ReadingAssistantDialog(
                "AI 伴读", AssistantAction.entries.filter { it != AssistantAction.NOTES }, { showAssistant = false },
                onOpenReference = { reference ->
                    reference.position?.toInt()?.takeIf { it in 0 until totalPages }?.let {
                        showAssistant = false
                        jumpToPage(it)
                    }
                }
            ) { action, input, includeUnread ->
                if (action == AssistantAction.DEFINE || action == AssistantAction.TRANSLATE) AssistantEvidence(input)
                else {
                    val indices = when {
                        action == AssistantAction.CHAPTER -> if (includeUnread) listOf(currentPage) else emptyList()
                        includeUnread && action == AssistantAction.BOOK && pageTexts.size > 16 ->
                            List(16) { (pageTexts.lastIndex.toLong() * it / 15).toInt() }
                        includeUnread && action == AssistantAction.BOOK -> pageTexts.indices.toList()
                        includeUnread && action == AssistantAction.CHARACTERS ->
                            recapIndices(currentPage + 1, pageTexts.size).toList()
                        else -> recapIndices(currentPage, pageTexts.size).toList()
                    }
                    prepareAssistantEvidence(indices.mapNotNull { index ->
                        pageTexts.getOrNull(index)?.let { AssistantReference("第 ${index + 1} 页", it.take(1300), index.toLong()) }
                    })
                }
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
    modifier: Modifier = Modifier,
    onSearchFocusChanged: (Boolean) -> Unit = {},
    isIndexingStructure: Boolean = false
) {
    var searchHits by remember(pageTexts, searchQuery) {
        mutableStateOf(emptyList<PdfSearchHit>())
    }
    var searching by remember(pageTexts, searchQuery) { mutableStateOf(searchQuery.isNotBlank()) }
    LaunchedEffect(pageTexts, searchQuery, selectedTab) {
        if (selectedTab != 2 || searchQuery.isBlank()) return@LaunchedEffect
        delay(180)
        searchHits = withContext(Dispatchers.Default) { PdfStructureEngine.searchPages(pageTexts, searchQuery) }
        searching = false
    }

    Column(modifier = modifier) {
        TabRow(selectedTabIndex = selectedTab) {
            Tab(selected = selectedTab == 0, onClick = { onSelectTab(0) }, text = { Text("目录") })
            Tab(selected = selectedTab == 1, onClick = { onSelectTab(1) }, text = { Text("书签/批注", maxLines = 1) })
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
                            Text("暂无书签或手写批注", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                                    Text(bm.readerNoteLabel, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                    if (bm.readerNoteDetail.isNotBlank() || bm.isInkNote) {
                                        Text(
                                            bm.readerNoteDetail.ifBlank { "第 ${bm.position + 1} 页" },
                                            style = MaterialTheme.typography.labelSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                IconButton(onClick = { onDeleteBookmark(bm) }, modifier = Modifier.size(28.dp)) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除书签或批注", modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }
            else -> {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val searchFocus = remember { FocusRequester() }
                    LaunchedEffect(Unit) { searchFocus.requestFocus() }
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = onSearchQueryChange,
                        singleLine = true,
                        label = { Text("输入关键词搜索全文") },
                        modifier = Modifier.fillMaxWidth().focusRequester(searchFocus)
                            .onFocusChanged { onSearchFocusChanged(it.hasFocus) }
                    )
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (isIndexingStructure && pageTexts.isEmpty()) {
                            item {
                                Text(
                                    "正在后台索引全文文本，请稍候…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else if (searching) {
                            item { Text("正在搜索…", style = MaterialTheme.typography.bodySmall) }
                        } else if (searchQuery.isNotBlank() && searchHits.isEmpty()) {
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
