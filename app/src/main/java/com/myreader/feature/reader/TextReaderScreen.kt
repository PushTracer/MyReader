package com.myreader.feature.reader

import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.TextFields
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import com.myreader.core.ui.SwipePageTurnLogic
import com.myreader.core.ui.horizontalSwipeWithoutBlockingVerticalScroll
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.myreader.core.effects.SkinBackgroundScaffold
import com.myreader.core.skin.LocalSkinConfig
import com.myreader.core.storage.BookmarkEntity
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

private data class ReadingPalettePreset(
    val name: String,
    val bg: Color?,
    val text: Color?
)

private val ReadingPresets = listOf(
    ReadingPalettePreset("跟随皮肤", null, null),
    ReadingPalettePreset("宣纸暖白", Color(0xFFF6F1E6), Color(0xFF26211B)),
    ReadingPalettePreset("护眼豆沙", Color(0xFFE3EDDF), Color(0xFF1F2E22)),
    ReadingPalettePreset("羊皮古卷", Color(0xFFEDE0C8), Color(0xFF2F2316)),
    ReadingPalettePreset("柔黑夜读", Color(0xFF111318), Color(0xFFD5DAE3))
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TextReaderScreen(
    item: LibraryItemEntity,
    resolvedFile: File,
    isExpandedScreen: Boolean = false,
    database: MyReaderDatabase,
    onRemoteProgressUpdate: ((position: Long, total: Long, progress: Float) -> Unit)? = null,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val skin = LocalSkinConfig.current

    val engine = remember(resolvedFile.absolutePath) {
        TextBookEngine(resolvedFile, isEpub = item.resolvedType() == MediaType.EPUB)
    }

    var chapters by remember { mutableStateOf<List<BookChapterRef>>(emptyList()) }
    var indexing by remember { mutableStateOf(true) }
    var currentChapterIndex by remember(item.id) { mutableIntStateOf(item.lastPosition.toInt().coerceAtLeast(0)) }
    var chapterText by remember { mutableStateOf("") }
    var chapterDirection by remember { mutableIntStateOf(1) }

    // Typography & reading controls
    var fontSizeSp by remember { mutableFloatStateOf(18.5f) }
    var lineHeightMultiplier by remember { mutableFloatStateOf(1.75f) }
    var horizontalPaddingDp by remember { mutableFloatStateOf(22f) }
    var useSerif by remember { mutableStateOf(true) }
    var paletteIndex by remember { mutableIntStateOf(0) }
    var manualCharsetIdx by remember { mutableIntStateOf(0) }
    var autoScrollActive by remember { mutableStateOf(false) }
    var horizontalPaging by remember { mutableStateOf(true) }
    var currentPageInChapter by remember(item.id) { mutableIntStateOf(0) }
    var landOnLastPageAfterChapterLoad by remember { mutableStateOf(false) }
    val swipeAnimX = remember { Animatable(0f) }
    val config = LocalConfiguration.current

    // HUD & Panels
    var showHud by remember { mutableStateOf(true) }
    var showTocSheet by remember { mutableStateOf(false) }
    var showTabletTocRail by remember(isExpandedScreen) { mutableStateOf(false) }
    var showTypographySheet by remember { mutableStateOf(false) }
    var showSearchDialog by remember { mutableStateOf(false) }
    var showPurifyDialog by remember { mutableStateOf(false) }
    var purifyRules by remember { mutableStateOf<List<PurificationRule>>(emptyList()) }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    val scrollState = rememberScrollState()

    val ttsManager = remember {
        TtsReadAloudManager(context) {
            scope.launch {
                if (currentChapterIndex + 1 < chapters.size) {
                    chapterDirection = 1
                    currentChapterIndex += 1
                }
            }
        }
    }
    val isSpeaking by ttsManager.isSpeaking.collectAsState()
    val ttsRate by ttsManager.speechRate.collectAsState()

    DisposableEffect(ttsManager) {
        onDispose { ttsManager.release() }
    }

    LaunchedEffect(engine, manualCharsetIdx) {
        indexing = true
        val chosen = TextBookEngine.SupportedManualCharsets.getOrNull(manualCharsetIdx)?.second
        val indexed = engine.openAndIndex(overrideCharset = chosen)
        chapters = indexed
        currentChapterIndex = currentChapterIndex.coerceIn(0, (indexed.size - 1).coerceAtLeast(0))
        indexing = false
    }

    LaunchedEffect(currentChapterIndex, chapters, purifyRules) {
        if (chapters.isNotEmpty()) {
            chapterText = engine.loadChapterContent(currentChapterIndex, purifyRules)
            scrollState.scrollTo(0)
            val progress = ((currentChapterIndex + 1).toFloat() / chapters.size.toFloat()).coerceIn(0f, 1f)
            database.libraryDao().updateProgress(
                id = item.id,
                position = currentChapterIndex.toLong(),
                total = chapters.size.toLong(),
                progress = progress
            )
            onRemoteProgressUpdate?.invoke(currentChapterIndex.toLong(), chapters.size.toLong(), progress)
            if (isSpeaking) {
                ttsManager.speakText(chapterText)
            }
        }
    }

    // Smooth auto-scroll coroutine
    LaunchedEffect(autoScrollActive) {
        while (autoScrollActive) {
            if (scrollState.value < scrollState.maxValue) {
                scrollState.scrollTo(scrollState.value + 2)
            } else if (currentChapterIndex + 1 < chapters.size) {
                chapterDirection = 1
                currentChapterIndex++
            } else {
                autoScrollActive = false
            }
            delay(28L)
        }
    }

    val preset = ReadingPresets[paletteIndex]
    val textColor = preset.text ?: MaterialTheme.colorScheme.onBackground
    val currentTitle = chapters.getOrNull(currentChapterIndex)?.title ?: item.title
    val pageUnitsBudget = remember(
        config.screenWidthDp, config.screenHeightDp, horizontalPaddingDp, fontSizeSp, lineHeightMultiplier, isExpandedScreen, showTabletTocRail
    ) {
        val effectiveW = if (isExpandedScreen && showTabletTocRail) (config.screenWidthDp - 268).coerceAtLeast(320) else config.screenWidthDp
        SwipePageTurnLogic.estimateVisualUnitsPerPage(
            viewportWidthDp = effectiveW.toFloat(),
            viewportHeightDp = config.screenHeightDp.toFloat(),
            horizontalPaddingDp = horizontalPaddingDp,
            fontSizeSp = fontSizeSp,
            lineHeightMultiplier = lineHeightMultiplier
        )
    }
    val chapterPages = remember(currentTitle, chapterText, pageUnitsBudget) {
        SwipePageTurnLogic.paginateChapterText(currentTitle, chapterText, pageUnitsBudget)
    }

    LaunchedEffect(chapterPages, currentChapterIndex) {
        currentPageInChapter = if (landOnLastPageAfterChapterLoad) {
            landOnLastPageAfterChapterLoad = false
            chapterPages.lastIndex.coerceAtLeast(0)
        } else {
            currentPageInChapter.coerceIn(0, chapterPages.lastIndex.coerceAtLeast(0))
        }
    }

    fun nextChapter() {
        if (currentChapterIndex + 1 < chapters.size) {
            chapterDirection = 1
            landOnLastPageAfterChapterLoad = false
            currentPageInChapter = 0
            currentChapterIndex++
        } else {
            Toast.makeText(context, "已是最后一章", Toast.LENGTH_SHORT).show()
        }
    }

    fun prevChapter(landOnLastPage: Boolean = false) {
        if (currentChapterIndex > 0) {
            chapterDirection = -1
            landOnLastPageAfterChapterLoad = landOnLastPage
            currentPageInChapter = 0
            currentChapterIndex--
        } else {
            Toast.makeText(context, "已是第一章", Toast.LENGTH_SHORT).show()
        }
    }

    fun nextPageOrChapter() {
        if (horizontalPaging && currentPageInChapter + 1 < chapterPages.size) {
            currentPageInChapter++
        } else {
            nextChapter()
        }
    }

    fun prevPageOrChapter() {
        if (horizontalPaging && currentPageInChapter > 0) {
            currentPageInChapter--
        } else {
            prevChapter(landOnLastPage = horizontalPaging)
        }
    }

    SkinBackgroundScaffold(skin = skin, isReadingSurface = true) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .then(if (preset.bg != null) Modifier.background(preset.bg) else Modifier)
                .focusRequester(focusRequester)
                .focusable()
                .onPreviewKeyEvent { evt ->
                    if (evt.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (evt.key) {
                        Key.DirectionRight, Key.PageDown, Key.Spacebar -> { nextPageOrChapter(); true }
                        Key.DirectionLeft, Key.PageUp -> { prevPageOrChapter(); true }
                        else -> false
                    }
                }
        ) {
            // Persistent Tablet TOC Side Drawer
            if (isExpandedScreen && showTabletTocRail) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                    border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier
                        .width(268.dp)
                        .fillMaxHeight()
                ) {
                    Column(modifier = Modifier.statusBarsPadding().padding(top = 68.dp, start = 14.dp, end = 14.dp)) {
                        Text("目录 (${chapters.size} 章)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(8.dp))
                        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                            items(chapters, key = { it.index }) { chap ->
                                val active = chap.index == currentChapterIndex
                                Text(
                                    text = chap.title,
                                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { currentChapterIndex = chap.index }
                                        .padding(vertical = 10.dp)
                                )
                                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                            }
                        }
                    }
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
            if (indexing) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text("正在高速解析章节索引…", color = textColor)
                }
            } else if (horizontalPaging) {
                val safePageIdx = currentPageInChapter.coerceIn(0, chapterPages.lastIndex.coerceAtLeast(0))
                val pageText = chapterPages.getOrElse(safePageIdx) { "（本章暂无内容）" }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(chapters.size, currentChapterIndex, safePageIdx, chapterPages.size) {
                            detectTapGestures(
                                onTap = { tap ->
                                    val fx = tap.x / size.width.coerceAtLeast(1)
                                    when {
                                        fx > 0.68f -> nextPageOrChapter()
                                        fx < 0.32f -> prevPageOrChapter()
                                        else -> showHud = !showHud
                                    }
                                }
                            )
                        }
                        .horizontalSwipeWithoutBlockingVerticalScroll(
                            chapters.size, currentChapterIndex, safePageIdx, chapterPages.size,
                            onSwipeDrag = { dx ->
                                scope.launch { swipeAnimX.snapTo(dx * 0.78f) }
                            },
                            onSwipeCancel = {
                                scope.launch { swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) }
                            },
                            onSwipeAction = { direction ->
                                val canMove = if (direction > 0) {
                                    safePageIdx + 1 < chapterPages.size || currentChapterIndex + 1 < chapters.size
                                } else {
                                    safePageIdx > 0 || currentChapterIndex > 0
                                }
                                if (canMove) {
                                    scope.launch {
                                        swipeAnimX.animateTo(-direction * 240f, tween(90))
                                        if (direction > 0) nextPageOrChapter() else prevPageOrChapter()
                                        swipeAnimX.snapTo(direction * 150f)
                                        swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
                                    }
                                } else {
                                    if (direction > 0) nextPageOrChapter() else prevPageOrChapter()
                                    scope.launch { swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium)) }
                                }
                            }
                        ),
                    contentAlignment = Alignment.TopCenter
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .widthIn(max = 760.dp)
                            .statusBarsPadding()
                            .navigationBarsPadding()
                            .padding(horizontal = horizontalPaddingDp.dp, vertical = 22.dp)
                            .graphicsLayer { translationX = swipeAnimX.value }
                    ) {
                        Text(
                            text = currentTitle,
                            style = MaterialTheme.typography.labelMedium,
                            color = textColor.copy(alpha = 0.56f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(14.dp))
                        Text(
                            text = pageText,
                            fontFamily = if (useSerif) FontFamily.Serif else FontFamily.SansSerif,
                            fontSize = fontSizeSp.sp,
                            lineHeight = (fontSizeSp * lineHeightMultiplier).sp,
                            color = textColor.copy(alpha = 0.93f),
                            modifier = Modifier.weight(1f)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "左右滑动翻页",
                                style = MaterialTheme.typography.labelSmall,
                                color = textColor.copy(alpha = 0.48f)
                            )
                            Text(
                                text = "第 ${safePageIdx + 1} / ${chapterPages.size} 页 · 第 ${currentChapterIndex + 1}/${chapters.size.coerceAtLeast(1)} 章",
                                style = MaterialTheme.typography.labelSmall,
                                color = textColor.copy(alpha = 0.56f)
                            )
                        }
                    }
                }
            } else {
                AnimatedContent(
                    targetState = currentChapterIndex to chapterText,
                    transitionSpec = {
                        if (chapterDirection >= 0) {
                            (slideInHorizontally { it / 4 } + fadeIn()) togetherWith
                                (slideOutHorizontally { -it / 4 } + fadeOut())
                        } else {
                            (slideInHorizontally { -it / 4 } + fadeIn()) togetherWith
                                (slideOutHorizontally { it / 4 } + fadeOut())
                        }
                    },
                    label = "chapterFlip"
                ) { (chapIdx, bodyText) ->
                    val chapTitle = chapters.getOrNull(chapIdx)?.title.orEmpty()
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(scrollState)
                            .horizontalSwipeWithoutBlockingVerticalScroll(
                                chapters.size, currentChapterIndex,
                                onSwipeDrag = { dx -> scope.launch { swipeAnimX.snapTo(dx * 0.45f) } },
                                onSwipeCancel = { scope.launch { swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) } },
                                onSwipeAction = { direction ->
                                    scope.launch { swipeAnimX.animateTo(0f, tween(80)) }
                                    if (direction > 0) nextChapter() else prevChapter()
                                }
                            )
                            .pointerInput(chapters.size, currentChapterIndex) {
                                detectTapGestures(
                                    onTap = { tap ->
                                        val fx = tap.x / size.width.coerceAtLeast(1)
                                        when {
                                            fx > 0.72f -> {
                                                if (scrollState.value < scrollState.maxValue - 24) {
                                                    scope.launch {
                                                        scrollState.animateScrollTo(
                                                            (scrollState.value + (size.height * 0.82f).toInt())
                                                                .coerceAtMost(scrollState.maxValue)
                                                        )
                                                    }
                                                } else nextChapter()
                                            }
                                            fx < 0.28f -> {
                                                if (scrollState.value > 24) {
                                                    scope.launch {
                                                        scrollState.animateScrollTo(
                                                            (scrollState.value - (size.height * 0.82f).toInt())
                                                                .coerceAtLeast(0)
                                                        )
                                                    }
                                                } else prevChapter()
                                            }
                                            else -> showHud = !showHud
                                        }
                                    }
                                )
                            },
                        contentAlignment = Alignment.TopCenter
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = 760.dp)
                                .statusBarsPadding()
                                .navigationBarsPadding()
                                .padding(horizontal = horizontalPaddingDp.dp, vertical = 56.dp)
                                .graphicsLayer { translationX = swipeAnimX.value }
                        ) {
                        Text(
                            text = chapTitle,
                            fontFamily = if (useSerif) FontFamily.Serif else FontFamily.SansSerif,
                            fontSize = (fontSizeSp + 4f).sp,
                            fontWeight = FontWeight.SemiBold,
                            color = textColor,
                            lineHeight = ((fontSizeSp + 4f) * 1.4f).sp
                        )
                        Spacer(Modifier.height(22.dp))
                        Text(
                            text = bodyText.ifBlank { "（本章暂无内容）" },
                            fontFamily = if (useSerif) FontFamily.Serif else FontFamily.SansSerif,
                            fontSize = fontSizeSp.sp,
                            lineHeight = (fontSizeSp * lineHeightMultiplier).sp,
                            color = textColor.copy(alpha = 0.92f)
                        )
                        Spacer(Modifier.height(44.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            TextButton(enabled = chapIdx > 0, onClick = { prevChapter() }) {
                                Text("← 上一章")
                            }
                            TextButton(enabled = chapIdx + 1 < chapters.size, onClick = { nextChapter() }) {
                                Text("下一章 →")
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
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                    border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline),
                    shadowElevation = 6.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .statusBarsPadding()
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回")
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(item.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                text = "$currentTitle (${currentChapterIndex + 1}/${chapters.size.coerceAtLeast(1)})",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(onClick = { showSearchDialog = true }) {
                            Icon(Icons.Rounded.Search, "全文搜索")
                        }
                        IconButton(onClick = { showPurifyDialog = true }) {
                            Icon(Icons.Rounded.CleaningServices, "内容净化")
                        }
                        IconButton(onClick = {
                            scope.launch {
                                database.bookmarkDao().insert(
                                    BookmarkEntity(
                                        itemId = item.id,
                                        label = currentTitle,
                                        position = currentChapterIndex.toLong(),
                                        excerpt = chapterText.take(60).replace('\n', ' ')
                                    )
                                )
                                Toast.makeText(context, "已加入书签", Toast.LENGTH_SHORT).show()
                            }
                        }) {
                            Icon(Icons.Rounded.BookmarkAdd, "书签")
                        }
                    }
                }
            }

            // Floating Glass Bottom Deck
            androidx.compose.animation.AnimatedVisibility(
                visible = showHud,
                enter = fadeIn() + slideInVertically { it },
                exit = fadeOut() + slideOutVertically { it },
                modifier = Modifier.align(Alignment.BottomCenter)
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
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
                        if (chapters.size > 1) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("${currentChapterIndex + 1}", style = MaterialTheme.typography.labelSmall)
                                Slider(
                                    value = currentChapterIndex.toFloat(),
                                    onValueChange = { currentChapterIndex = it.toInt().coerceIn(0, chapters.lastIndex) },
                                    valueRange = 0f..chapters.lastIndex.toFloat(),
                                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                                )
                                Text("${chapters.size}", style = MaterialTheme.typography.labelSmall)
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            ReaderActionPill(
                                icon = Icons.AutoMirrored.Rounded.FormatListBulleted,
                                label = "目录",
                                active = isExpandedScreen && showTabletTocRail,
                                onClick = {
                                    if (isExpandedScreen) showTabletTocRail = !showTabletTocRail
                                    else showTocSheet = true
                                }
                            )
                            ReaderActionPill(
                                icon = Icons.Rounded.TextFields,
                                label = "排版",
                                active = false,
                                onClick = { showTypographySheet = true }
                            )
                            ReaderActionPill(
                                icon = if (isSpeaking) Icons.Rounded.Stop else Icons.Rounded.Headphones,
                                label = if (isSpeaking) "停听书" else "听书",
                                active = isSpeaking,
                                onClick = {
                                    if (isSpeaking) ttsManager.stop() else ttsManager.speakText(chapterText)
                                }
                            )
                            ReaderActionPill(
                                icon = if (autoScrollActive) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                                label = if (autoScrollActive) "停滚屏" else "自动滚屏",
                                active = autoScrollActive,
                                onClick = {
                                    if (!autoScrollActive) horizontalPaging = false
                                    autoScrollActive = !autoScrollActive
                                }
                            )
                        }
                    }
                }
            }
        }
        }
    }

    // Chapter TOC Bottom Sheet
    if (showTocSheet) {
        ModalBottomSheet(onDismissRequest = { showTocSheet = false }) {
            Column(modifier = Modifier.padding(horizontal = 18.dp)) {
                Text("目录 (${chapters.size} 章)", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(10.dp))
                LazyColumn(
                    modifier = Modifier.height(420.dp),
                    contentPadding = PaddingValues(bottom = 24.dp)
                ) {
                    items(chapters, key = { it.index }) { chap ->
                        val active = chap.index == currentChapterIndex
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    currentChapterIndex = chap.index
                                    showTocSheet = false
                                }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = chap.title,
                                color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                    }
                }
            }
        }
    }

    // Typography & Reading Palette Sheet
    if (showTypographySheet) {
        ModalBottomSheet(onDismissRequest = { showTypographySheet = false }) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 20.dp, vertical = 8.dp)
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("阅读排版与听书语速", style = MaterialTheme.typography.titleLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ReadingPresets.forEachIndexed { idx, p ->
                        FilterChip(
                            selected = paletteIndex == idx,
                            onClick = { paletteIndex = idx },
                            label = { Text(p.name) }
                        )
                    }
                }
                Text("字号：${fontSizeSp.toInt()}sp", style = MaterialTheme.typography.bodyMedium)
                Slider(value = fontSizeSp, onValueChange = { fontSizeSp = it }, valueRange = 13f..30f)

                Text("行距：${"%.2f".format(lineHeightMultiplier)}x", style = MaterialTheme.typography.bodyMedium)
                Slider(value = lineHeightMultiplier, onValueChange = { lineHeightMultiplier = it }, valueRange = 1.25f..2.4f)

                Text("页边距：${horizontalPaddingDp.toInt()}dp", style = MaterialTheme.typography.bodyMedium)
                Slider(value = horizontalPaddingDp, onValueChange = { horizontalPaddingDp = it }, valueRange = 10f..48f)

                Text("TTS 听书语速：${"%.2f".format(ttsRate)}x", style = MaterialTheme.typography.bodyMedium)
                Slider(value = ttsRate, onValueChange = { ttsManager.setRate(it) }, valueRange = 0.6f..2.0f)

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilterChip(
                        selected = horizontalPaging,
                        onClick = {
                            horizontalPaging = true
                            autoScrollActive = false
                        },
                        label = { Text("左右滑动翻页") }
                    )
                    FilterChip(
                        selected = !horizontalPaging,
                        onClick = { horizontalPaging = false },
                        label = { Text("上下连续滚动") }
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilterChip(selected = useSerif, onClick = { useSerif = true }, label = { Text("典雅宋体/衬线") })
                    FilterChip(selected = !useSerif, onClick = { useSerif = false }, label = { Text("现代黑体/无衬线") })
                }

                if (item.resolvedType() == MediaType.TEXT) {
                    Text(
                        text = "文本编码（当前：${engine.detectedCharset.name()}）",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        itemsIndexed(TextBookEngine.SupportedManualCharsets) { idx, (label, _) ->
                            FilterChip(
                                selected = manualCharsetIdx == idx,
                                onClick = { manualCharsetIdx = idx },
                                label = { Text(label) }
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    // Full-Text Search Dialog
    if (showSearchDialog) {
        var query by remember { mutableStateOf("") }
        var hits by remember { mutableStateOf<List<TextSearchHit>>(emptyList()) }
        var searching by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { showSearchDialog = false },
            title = { Text("全文检索") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = { Text("输入关键词") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(onClick = {
                            searching = true
                            scope.launch {
                                hits = engine.searchText(query)
                                searching = false
                            }
                        }) { Text("搜") }
                    }
                    if (searching) CircularProgressIndicator(Modifier.size(22.dp))
                    LazyColumn(modifier = Modifier.height(220.dp)) {
                        items(hits) { hit ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        currentChapterIndex = hit.chapterIndex
                                        showSearchDialog = false
                                    }
                                    .padding(vertical = 8.dp)
                            ) {
                                Text(hit.chapterTitle, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                                Text(hit.snippet, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            HorizontalDivider()
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSearchDialog = false }) { Text("关闭") } }
        )
    }

    // Content Purification Dialog
    if (showPurifyDialog) {
        var pattern by remember { mutableStateOf("") }
        var replacement by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showPurifyDialog = false },
            title = { Text("内容净化替换（去广告/纠错）") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = pattern,
                        onValueChange = { pattern = it },
                        label = { Text("要过滤的文本或广告语") },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = replacement,
                        onValueChange = { replacement = it },
                        label = { Text("替换为（留空即删除）") },
                        singleLine = true
                    )
                    if (purifyRules.isNotEmpty()) {
                        Text("已启用 ${purifyRules.size} 条净化规则", style = MaterialTheme.typography.labelSmall)
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    if (pattern.isNotBlank()) {
                        purifyRules = purifyRules + PurificationRule(pattern, replacement, isRegex = false)
                    }
                    showPurifyDialog = false
                }) { Text("添加并生效") }
            },
            dismissButton = {
                TextButton(onClick = {
                    purifyRules = emptyList()
                    showPurifyDialog = false
                }) { Text("清空规则") }
            }
        )
    }
}

@Composable
private fun ReaderActionPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(
                    if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
                    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(18.dp)
            )
        }
        Spacer(Modifier.height(3.dp))
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}
