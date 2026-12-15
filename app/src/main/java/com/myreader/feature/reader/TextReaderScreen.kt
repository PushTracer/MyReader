package com.myreader.feature.reader

import android.graphics.Bitmap
import android.provider.OpenableColumns
import com.myreader.core.memory.SafeBitmapDecoder
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import com.myreader.core.ui.pageForMatch
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.flow.catch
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
import com.myreader.core.storage.ReaderDocument
import kotlinx.coroutines.CancellationException
import com.myreader.core.storage.MediaType
import com.myreader.feature.knowledge.AssistantAction
import com.myreader.feature.knowledge.AssistantEvidence
import com.myreader.feature.knowledge.AssistantReference
import com.myreader.feature.knowledge.prepareAssistantEvidence
import com.myreader.feature.knowledge.ReadingAssistantDialog
import com.myreader.feature.knowledge.recapIndices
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

private fun paginateWithTextMeasurer(
    title: String,
    body: String,
    textMeasurer: TextMeasurer,
    textStyle: TextStyle,
    maxWidthPx: Int,
    maxHeightPx: Int
): List<String> {
    val cleanBody = body.replace("\r\n", "\n").replace('\r', '\n').trim()
    if (cleanBody.isEmpty()) {
        return listOf(if (title.isNotBlank()) "$title\n\n（本章暂无内容）" else "（本章暂无内容）")
    }
    val fullText = if (title.isNotBlank()) "$title\n\n$cleanBody" else cleanBody
    if (maxWidthPx <= 80 || maxHeightPx <= 80 || fullText.length > 90_000) {
        return SwipePageTurnLogic.paginateChapterText(title, body, 600)
    }
    val layout = textMeasurer.measure(
        text = AnnotatedString(fullText),
        style = textStyle,
        constraints = Constraints(maxWidth = maxWidthPx)
    )
    if (layout.lineCount == 0) return listOf(fullText)
    val pages = ArrayList<String>()
    var startLine = 0
    while (startLine < layout.lineCount) {
        val topY = layout.getLineTop(startLine)
        val maxY = topY + maxHeightPx.toFloat()
        var endLine = startLine
        while (endLine + 1 < layout.lineCount && layout.getLineBottom(endLine + 1) <= maxY) {
            endLine++
        }
        val startOffset = layout.getLineStart(startLine)
        val endOffset = layout.getLineEnd(endLine, visibleEnd = true).coerceAtLeast(startOffset + 1).coerceAtMost(fullText.length)
        val slice = fullText.substring(startOffset, endOffset).trim()
        if (slice.isNotEmpty()) pages.add(slice)
        startLine = endLine + 1
    }
    return pages.ifEmpty { listOf(fullText) }
}

private fun buildHighlightedAnnotated(text: String, bookmarks: List<BookmarkEntity>): AnnotatedString {
    if (text.isEmpty() || bookmarks.isEmpty()) return AnnotatedString(text)
    val excerpts = bookmarks.mapNotNull { it.excerpt.trim().takeIf { ex -> ex.length >= 2 } }
    if (excerpts.isEmpty()) return AnnotatedString(text)
    return buildAnnotatedString {
        append(text)
        for (excerpt in excerpts) {
            var idx = text.indexOf(excerpt)
            var guard = 0
            while (idx >= 0 && guard < 12) {
                addStyle(
                    style = SpanStyle(
                        background = Color(0x40FFD54F),
                        textDecoration = TextDecoration.Underline
                    ),
                    start = idx,
                    end = (idx + excerpt.length).coerceAtMost(text.length)
                )
                idx = text.indexOf(excerpt, idx + excerpt.length)
                guard++
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun TextReaderScreen(
    item: LibraryItemEntity,
    resolvedFile: File,
    isExpandedScreen: Boolean = false,
    database: MyReaderDatabase,
    onRemoteProgressUpdate: ((position: Long, total: Long, progress: Float) -> Unit)? = null,
    document: ReaderDocument? = null,
    persistLocalProgress: Boolean = true,
    persistIntraChapterPosition: Boolean = true,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val (tapLayout, setTapLayout) = rememberReaderTapLayout()
    val (chrome, setChrome) = rememberReaderChrome()
    val scope = rememberCoroutineScope()
    val skin = LocalSkinConfig.current
    val prefs = remember(context) { TextReaderPrefs(context) }
    val initialPrefs = remember { runCatching { prefs.loadSettings() }.getOrDefault(TextReaderSettingsSnapshot()) }

    val engine = remember(item.id, resolvedFile.absolutePath) {
        TextBookEngine(resolvedFile, isEpub = item.resolvedType() == MediaType.EPUB, document = document)
    }

    var chapters by remember { mutableStateOf<List<BookChapterRef>>(emptyList()) }
    var tocEntries by remember { mutableStateOf<List<TocEntry>>(emptyList()) }
    var richBlocks by remember { mutableStateOf<List<EpubRichBlock>>(emptyList()) }
    var indexing by remember { mutableStateOf(true) }
    var readError by remember(item.id) { mutableStateOf<String?>(null) }
    var currentChapterIndex by remember(item.id) { mutableIntStateOf(item.lastPosition.toInt().coerceAtLeast(0)) }
    var pendingHit by remember(item.id) { mutableStateOf<TextSearchHit?>(null) }
    var chapterText by remember { mutableStateOf("") }
    var chapterDirection by remember { mutableIntStateOf(1) }

    // Persisted typography & reading controls
    var fontSizeSp by remember { mutableFloatStateOf(initialPrefs.fontSizeSp) }
    var lineHeightMultiplier by remember { mutableFloatStateOf(initialPrefs.lineHeightMultiplier) }
    var horizontalPaddingDp by remember { mutableFloatStateOf(initialPrefs.horizontalPaddingDp) }
    var useSerif by remember { mutableStateOf(initialPrefs.useSerif) }
    var paletteIndex by remember { mutableIntStateOf(initialPrefs.paletteIndex) }
    var customFontPath by remember { mutableStateOf(initialPrefs.customFontPath) }
    var scriptMode by remember { mutableStateOf(initialPrefs.scriptMode) }
    var manualCharsetIdx by remember { mutableIntStateOf(0) }
    var customChapterRegex by remember(item.id) { mutableStateOf(runCatching { prefs.loadChapterRegex(item.id) }.getOrDefault("")) }
    var autoScrollActive by remember { mutableStateOf(false) }
    var horizontalPaging by remember { mutableStateOf(initialPrefs.horizontalPaging) }
    val initialIntra = remember(item.id) {
        if (!persistIntraChapterPosition) 0 to 0 else
            runCatching { prefs.loadIntraChapterPosition(item.id, item.lastPosition.toInt().coerceAtLeast(0)) }
                .getOrDefault(0 to 0)
    }
    var currentPageInChapter by remember(item.id) { mutableIntStateOf(initialIntra.first) }
    val pendingScrollY = initialIntra.second
    var preferTwoColumns by rememberSaveable { mutableStateOf(true) }
    var loadedChapter by remember(engine) { mutableIntStateOf(-1) }
    var hasRestoredInitialIntra by remember(item.id) { mutableStateOf(false) }
    var landOnLastPageAfterChapterLoad by remember { mutableStateOf(false) }
    val swipeAnimX = remember { Animatable(0f) }
    val textMeasurer = rememberTextMeasurer()
    var bodyAreaSize by remember { mutableStateOf(IntSize.Zero) }

    val bookmarks by remember(database, item.id) {
        database.bookmarkDao().observeForItem(item.id).catch { emit(emptyList()) }
    }.collectAsState(initial = emptyList())

    // HUD & Panels
    var showHud by remember { mutableStateOf(true) }
    var showAssistant by remember { mutableStateOf(false) }
    var showTocSheet by remember { mutableStateOf(false) }
    var showTabletTocRail by rememberSaveable(item.id) { mutableStateOf(false) }
    var showTypographySheet by remember { mutableStateOf(false) }
    var showSearchDialog by remember { mutableStateOf(false) }
    var showPurifyDialog by remember { mutableStateOf(false) }
    var showBookmarkSheet by remember { mutableStateOf(false) }
    var showAnnotateDialog by remember { mutableStateOf(false) }
    var showRegexDialog by remember { mutableStateOf(false) }
    var showTtsSettingsSheet by remember { mutableStateOf(false) }
    var purifyRules by remember { mutableStateOf<List<PurificationRule>>(emptyList()) }
    val focusRequester = remember { FocusRequester() }

    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val savedPath = withContext(Dispatchers.IO) {
                runCatching {
                    val fontsDir = File(context.filesDir, "fonts").apply { mkdirs() }
                    val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                        ?.takeIf { it.isNotBlank() }
                        ?: "custom_font.ttf"
                    val out = File(fontsDir, "${System.currentTimeMillis()}_${name.replace(Regex("""[^\w.\-]"""), "_")}")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(out).use { output -> input.copyTo(output) }
                    } ?: return@runCatching null
                    out.absolutePath
                }.getOrNull()
            }
            if (savedPath != null) {
                customFontPath = savedPath
                Toast.makeText(context, "已导入并启用自定义字体", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "导入字体失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    val scrollState = rememberScrollState()

    val ttsManager = remember {
        TtsReadAloudManager(context) {
            scope.launch {
                if (currentChapterIndex + 1 < chapters.size) {
                    chapterDirection = 1
                    currentPageInChapter = 0
                    currentChapterIndex += 1
                }
            }
        }
    }
    val isSpeaking by ttsManager.isSpeaking.collectAsState()
    val ttsRate by ttsManager.speechRate.collectAsState()
    val ttsPitch by ttsManager.pitch.collectAsState()
    val ttsEngines by ttsManager.engines.collectAsState()
    val ttsVoices by ttsManager.voices.collectAsState()
    val selectedEngine by ttsManager.selectedEngine.collectAsState()
    val selectedVoice by ttsManager.selectedVoice.collectAsState()
    val sleepMinutes by ttsManager.sleepRemainingMinutes.collectAsState()
    var ttsPluginEndpoint by remember { mutableStateOf(initialPrefs.ttsPluginEndpoint) }
    var ttsPluginVoice by remember { mutableStateOf(initialPrefs.ttsPluginVoice) }

    LaunchedEffect(ttsManager) {
        ttsManager.setRate(initialPrefs.ttsRate)
        ttsManager.setPitch(initialPrefs.ttsPitch)
        if (initialPrefs.ttsEnginePackage.isNotBlank()) ttsManager.initEngine(initialPrefs.ttsEnginePackage)
        if (initialPrefs.ttsVoiceName.isNotBlank()) ttsManager.applyVoice(initialPrefs.ttsVoiceName)
        ttsManager.setPluginConfig(TtsPluginConfig(initialPrefs.ttsPluginEndpoint, initialPrefs.ttsPluginVoice, initialPrefs.ttsRate, initialPrefs.ttsPitch))
    }

    DisposableEffect(ttsManager) {
        onDispose { ttsManager.release() }
    }

    LaunchedEffect(fontSizeSp, lineHeightMultiplier, horizontalPaddingDp, useSerif, paletteIndex, horizontalPaging, customFontPath, scriptMode, ttsRate, ttsPitch, selectedEngine, selectedVoice, ttsPluginEndpoint, ttsPluginVoice) {
        prefs.saveSettings(
            initialPrefs.copy(
                fontSizeSp = fontSizeSp,
                lineHeightMultiplier = lineHeightMultiplier,
                horizontalPaddingDp = horizontalPaddingDp,
                useSerif = useSerif,
                paletteIndex = paletteIndex,
                horizontalPaging = horizontalPaging,
                customFontPath = customFontPath,
                scriptMode = scriptMode,
                ttsRate = ttsRate,
                ttsPitch = ttsPitch,
                ttsEnginePackage = selectedEngine,
                ttsVoiceName = selectedVoice,
                ttsPluginEndpoint = ttsPluginEndpoint,
                ttsPluginVoice = ttsPluginVoice
            )
        )
    }

    LaunchedEffect(engine, manualCharsetIdx, customChapterRegex) {
        indexing = true
        val chosen = TextBookEngine.SupportedManualCharsets.getOrNull(manualCharsetIdx)?.second
        try {
            readError = null
            val indexed = engine.openAndIndex(overrideCharset = chosen, customChapterRegex = customChapterRegex)
            chapters = indexed
            tocEntries = engine.tocEntries
            currentChapterIndex = currentChapterIndex.coerceIn(0, indexed.lastIndex.coerceAtLeast(0))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            chapters = emptyList()
            tocEntries = emptyList()
            readError = e.message ?: "无法读取文件"
        }
        indexing = false
    }

    LaunchedEffect(engine, currentChapterIndex, chapters, purifyRules) {
        if (chapters.isNotEmpty()) {
            try {
                val content = engine.loadChapterContent(currentChapterIndex, purifyRules)
                richBlocks = if (item.resolvedType() == MediaType.EPUB) {
                    engine.loadEpubRichBlocks(currentChapterIndex, purifyRules)
                } else emptyList()
                chapterText = content
                readError = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                readError = e.message ?: "无法读取章节"
                return@LaunchedEffect
            }
            val restoreY = if (hasRestoredInitialIntra) 0 else pendingScrollY
            if (!horizontalPaging && restoreY > 0) androidx.compose.runtime.withFrameNanos { }
            scrollState.scrollTo(restoreY)
            hasRestoredInitialIntra = true
            loadedChapter = currentChapterIndex
            if (isSpeaking) {
                val titleForTts = ChineseScriptConverter.convert(
                    chapters.getOrNull(currentChapterIndex)?.title ?: item.title,
                    scriptMode
                )
                ttsManager.speakText(
                    ChineseScriptConverter.convert(chapterText, scriptMode),
                    "$titleForTts · ${item.title}"
                )
            }
        }
    }

    if (loadedChapter >= 0) {
        PageProgressEffect(item.id, chapters.size, database, persistLocalProgress, onRemoteProgressUpdate) { loadedChapter }
    }
    LaunchedEffect(item.id, scrollState, persistIntraChapterPosition) {
        if (!persistIntraChapterPosition) return@LaunchedEffect
        trackReaderPosition({
            if (loadedChapter == currentChapterIndex && hasRestoredInitialIntra) {
                Triple(currentChapterIndex, currentPageInChapter, scrollState.value)
            } else null
        }) { (chapter, page, offset) ->
            prefs.saveIntraChapterPosition(item.id, chapter, page, offset)
        }
    }

    // Smooth auto-scroll coroutine
    LaunchedEffect(autoScrollActive, currentChapterIndex, loadedChapter, readError) {
        if (loadedChapter != currentChapterIndex || readError != null) return@LaunchedEffect
        while (autoScrollActive && loadedChapter == currentChapterIndex) {
            if (scrollState.value < scrollState.maxValue) {
                scrollState.scrollTo(scrollState.value + 2)
            } else if (currentChapterIndex + 1 < chapters.size) {
                chapterDirection = 1
                currentPageInChapter = 0
                currentChapterIndex++
            } else {
                autoScrollActive = false
            }
            delay(28L)
        }
    }

    val preset = ReadingPresets[paletteIndex]
    val textColor = preset.text ?: MaterialTheme.colorScheme.onBackground
    val activeFontFamily = remember(useSerif, customFontPath) {
        TextReaderPrefs.resolveFontFamily(useSerif, customFontPath)
    }
    val rawTitle = chapters.getOrNull(currentChapterIndex)?.title ?: item.title
    val currentTitle = remember(rawTitle, scriptMode) { ChineseScriptConverter.convert(rawTitle, scriptMode) }
    val displayChapterText = remember(chapterText, scriptMode) { ChineseScriptConverter.convert(chapterText, scriptMode) }
    val bodyTextStyle = remember(activeFontFamily, fontSizeSp, lineHeightMultiplier) {
        TextStyle(
            fontFamily = activeFontFamily,
            fontSize = fontSizeSp.sp,
            lineHeight = (fontSizeSp * lineHeightMultiplier).sp
        )
    }
    val density = LocalDensity.current
    val columnGap = 28.dp
    val twoColumns = horizontalPaging && isExpandedScreen && preferTwoColumns &&
        bodyAreaSize.width >= with(density) { 680.dp.roundToPx() }
    val pageStep = if (twoColumns) 2 else 1
    val columnWidth = if (twoColumns) (bodyAreaSize.width - with(density) { columnGap.roundToPx() }) / 2 else bodyAreaSize.width
    val chapterPages = remember(currentTitle, displayChapterText, columnWidth, bodyAreaSize.height, bodyTextStyle, textMeasurer, horizontalPaging) {
        if (!horizontalPaging) return@remember listOf(displayChapterText)
        paginateWithTextMeasurer(
            title = currentTitle,
            body = displayChapterText,
            textMeasurer = textMeasurer,
            textStyle = bodyTextStyle,
            maxWidthPx = columnWidth,
            maxHeightPx = bodyAreaSize.height
        )
    }

    LaunchedEffect(currentChapterIndex, loadedChapter, richBlocks, pendingHit) {
        val hit = pendingHit ?: return@LaunchedEffect
        if (hit.chapterIndex != currentChapterIndex) pendingHit = null
        else if (!horizontalPaging && loadedChapter == currentChapterIndex && richBlocks.isNotEmpty()) {
            androidx.compose.runtime.withFrameNanos { }
            val fraction = hit.charOffset.toFloat() / chapterText.length.coerceAtLeast(1)
            scrollState.scrollTo((scrollState.maxValue * fraction.coerceIn(0f, 1f)).toInt())
            pendingHit = null
        }
    }

    // Anchor reflow to the first visible character when the rail, font or column count changes.
    var previousPages by remember(item.id, currentChapterIndex) { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(chapterPages, currentChapterIndex, loadedChapter, pageStep, horizontalPaging, bodyAreaSize, pendingHit) {
        if (!horizontalPaging || loadedChapter != currentChapterIndex || bodyAreaSize.width <= 80 || bodyAreaSize.height <= 80) {
            return@LaunchedEffect
        }
        val hit = pendingHit?.takeIf { it.chapterIndex == currentChapterIndex }
        val target = when {
            hit != null -> pageForMatch(chapterPages, currentTitle, displayChapterText, hit.charOffset)
            landOnLastPageAfterChapterLoad -> chapterPages.lastIndex
            previousPages.isNotEmpty() && previousPages != chapterPages -> {
                var offset = previousPages.take(currentPageInChapter).sumOf { it.length }
                var index = 0
                while (index < chapterPages.lastIndex && offset >= chapterPages[index].length) {
                    offset -= chapterPages[index++].length
                }
                index
            }
            else -> currentPageInChapter.coerceIn(0, chapterPages.lastIndex.coerceAtLeast(0))
        }
        landOnLastPageAfterChapterLoad = false
        currentPageInChapter = target / pageStep * pageStep
        previousPages = chapterPages
        pendingHit = null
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
        if (horizontalPaging && currentPageInChapter + pageStep < chapterPages.size) {
            currentPageInChapter += pageStep
        } else {
            nextChapter()
        }
    }

    fun prevPageOrChapter() {
        if (horizontalPaging && currentPageInChapter > 0) {
            currentPageInChapter = (currentPageInChapter - pageStep).coerceAtLeast(0)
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
                        Text("目录 (${tocEntries.size} 项)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(8.dp))
                        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                            items(tocEntries) { toc ->
                                val active = toc.chapterIndex == currentChapterIndex
                                Text(
                                    text = ChineseScriptConverter.convert(toc.title, scriptMode),
                                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            currentPageInChapter = 0
                                            currentChapterIndex = toc.chapterIndex
                                        }
                                        .padding(start = (toc.depth * 14).dp, top = 10.dp, bottom = 10.dp)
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
            } else if (readError != null) {
                Text(readError.orEmpty(), modifier = Modifier.align(Alignment.Center).padding(16.dp), color = textColor)
            } else if (horizontalPaging) {
                val safePageIdx = currentPageInChapter.coerceIn(0, chapterPages.lastIndex.coerceAtLeast(0))
                val pageLabel = if (twoColumns && safePageIdx < chapterPages.lastIndex) {
                    "${safePageIdx + 1}–${safePageIdx + 2}"
                } else "${safePageIdx + 1}"
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(chapters.size, currentChapterIndex, safePageIdx, chapterPages.size, pageStep, tapLayout) {
                            detectTapGestures(
                                onTap = { tap ->
                                    val fx = tap.x / size.width.coerceAtLeast(1)
                                    val fy = tap.y / size.height.coerceAtLeast(1)
                                    when (readerTapAction(tapLayout, fx, fy, edge = 0.32f)) {
                                        ReaderTapAction.NEXT -> nextPageOrChapter()
                                        ReaderTapAction.PREVIOUS -> prevPageOrChapter()
                                        ReaderTapAction.CONTROLS -> showHud = !showHud
                                    }
                                }
                            )
                        }
                        .horizontalSwipeWithoutBlockingVerticalScroll(
                            chapters.size, currentChapterIndex, safePageIdx, chapterPages.size, pageStep,
                            onSwipeDrag = { dx ->
                                scope.launch { swipeAnimX.snapTo(dx * 0.78f) }
                            },
                            onSwipeCancel = {
                                scope.launch { swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) }
                            },
                            onSwipeAction = { direction ->
                                val canMove = if (direction > 0) {
                                    safePageIdx + pageStep < chapterPages.size || currentChapterIndex + 1 < chapters.size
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
                            .widthIn(max = if (isExpandedScreen && preferTwoColumns) 1440.dp else 760.dp)
                            .fillMaxSize()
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
                        val chapterBookmarks = remember(bookmarks, currentChapterIndex) {
                            bookmarks.filter { it.position.toInt() == currentChapterIndex }
                        }
                        Row(
                            modifier = Modifier.weight(1f).fillMaxWidth().onSizeChanged { bodyAreaSize = it },
                            horizontalArrangement = Arrangement.spacedBy(columnGap)
                        ) {
                            repeat(pageStep) { column ->
                                val pageText = chapterPages.getOrNull(safePageIdx + column).orEmpty()
                                Text(
                                    text = buildHighlightedAnnotated(pageText, chapterBookmarks),
                                    style = bodyTextStyle,
                                    color = textColor.copy(alpha = 0.93f),
                                    modifier = Modifier.weight(1f).fillMaxHeight()
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (twoColumns) "双栏 · 左右滑动翻页" else "左右滑动翻页",
                                style = MaterialTheme.typography.labelSmall,
                                color = textColor.copy(alpha = 0.48f)
                            )
                            Text(
                                text = "第 $pageLabel / ${chapterPages.size} 页 · 第 ${currentChapterIndex + 1}/${chapters.size.coerceAtLeast(1)} 章",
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
                            .pointerInput(chapters.size, currentChapterIndex, tapLayout) {
                                detectTapGestures(
                                    onTap = { tap ->
                                        val fx = tap.x / size.width.coerceAtLeast(1)
                                        val fy = tap.y / size.height.coerceAtLeast(1)
                                        when (readerTapAction(tapLayout, fx, fy, edge = 0.28f)) {
                                            ReaderTapAction.NEXT -> {
                                                if (scrollState.value < scrollState.maxValue - 24) {
                                                    scope.launch {
                                                        scrollState.animateScrollTo(
                                                            (scrollState.value + (size.height * 0.82f).toInt())
                                                                .coerceAtMost(scrollState.maxValue)
                                                        )
                                                    }
                                                } else nextChapter()
                                            }
                                            ReaderTapAction.PREVIOUS -> {
                                                if (scrollState.value > 24) {
                                                    scope.launch {
                                                        scrollState.animateScrollTo(
                                                            (scrollState.value - (size.height * 0.82f).toInt())
                                                                .coerceAtLeast(0)
                                                        )
                                                    }
                                                } else prevChapter()
                                            }
                                            ReaderTapAction.CONTROLS -> showHud = !showHud
                                        }
                                    }
                                )
                            },
                        contentAlignment = Alignment.TopCenter
                    ) {
                        Column(
                            modifier = Modifier
                                .widthIn(max = 760.dp)
                                .fillMaxWidth()
                                .statusBarsPadding()
                                .navigationBarsPadding()
                                .padding(horizontal = horizontalPaddingDp.dp, vertical = 56.dp)
                                .graphicsLayer { translationX = swipeAnimX.value }
                        ) {
                        Text(
                            text = chapTitle.let { ChineseScriptConverter.convert(it, scriptMode) },
                            fontFamily = activeFontFamily,
                            fontSize = (fontSizeSp + 4f).sp,
                            fontWeight = FontWeight.SemiBold,
                            color = textColor,
                            lineHeight = ((fontSizeSp + 4f) * 1.4f).sp
                        )
                        Spacer(Modifier.height(22.dp))
                        val chapBookmarks = remember(bookmarks, chapIdx) {
                            bookmarks.filter { it.position.toInt() == chapIdx }
                        }
                        if (item.resolvedType() == MediaType.EPUB && richBlocks.isNotEmpty() && chapIdx == currentChapterIndex) {
                            richBlocks.forEach { block ->
                                when (block) {
                                    is EpubRichBlock.Image -> {
                                        var imgBmp by remember(block.entryName) { mutableStateOf<Bitmap?>(null) }
                                        LaunchedEffect(block.entryName) {
                                            imgBmp = withContext(Dispatchers.IO) {
                                                engine.loadEpubImageBytes(block.entryName)?.let { bytes ->
                                                    SafeBitmapDecoder.decodeByteArray(
                                                        bytes = bytes,
                                                        maxWidth = 1600,
                                                        maxHeight = 1600,
                                                        maxPixels = 2_500_000
                                                    )
                                                }
                                            }
                                        }
                                        imgBmp?.let { bmp ->
                                            Image(
                                                bitmap = bmp.asImageBitmap(),
                                                contentDescription = block.alt,
                                                contentScale = ContentScale.Fit,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .heightIn(max = 360.dp)
                                                    .padding(vertical = 8.dp)
                                                    .clip(RoundedCornerShape(8.dp))
                                            )
                                        }
                                    }
                                    is EpubRichBlock.Paragraph -> {
                                        val rendered = ChineseScriptConverter.convert(block.text, scriptMode)
                                        Text(
                                            text = buildHighlightedAnnotated(rendered, chapBookmarks),
                                            fontFamily = activeFontFamily,
                                            fontSize = if (block.isHeading) (fontSizeSp + (4 - block.headingLevel).coerceIn(1, 5)).sp else fontSizeSp.sp,
                                            fontWeight = if (block.isHeading || block.isBold) FontWeight.SemiBold else FontWeight.Normal,
                                            fontStyle = if (block.isItalic || block.isQuote) FontStyle.Italic else FontStyle.Normal,
                                            lineHeight = (fontSizeSp * lineHeightMultiplier).sp,
                                            color = if (block.isQuote) textColor.copy(alpha = 0.74f) else textColor.copy(alpha = 0.92f),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(
                                                    start = if (block.isQuote) 12.dp else 0.dp,
                                                    top = if (block.isHeading) 10.dp else 4.dp,
                                                    bottom = 8.dp
                                                )
                                        )
                                    }
                                }
                            }
                        } else {
                            val requester = remember { BringIntoViewRequester() }
                            var layout by remember { mutableStateOf<androidx.compose.ui.text.TextLayoutResult?>(null) }
                            LaunchedEffect(pendingHit, layout, loadedChapter) {
                                val hit = pendingHit ?: return@LaunchedEffect
                                val lines = layout ?: return@LaunchedEffect
                                if (hit.chapterIndex != chapIdx || loadedChapter != chapIdx || currentChapterIndex != chapIdx) return@LaunchedEffect
                                val length = lines.layoutInput.text.length
                                if (length > 0) {
                                    androidx.compose.runtime.withFrameNanos { }
                                    requester.bringIntoView(lines.getBoundingBox(hit.charOffset.coerceIn(0, length - 1)))
                                }
                                pendingHit = null
                            }
                            SelectionContainer {
                                Text(
                                    modifier = Modifier.bringIntoViewRequester(requester),
                                    onTextLayout = { layout = it },
                                    text = buildHighlightedAnnotated(
                                        ChineseScriptConverter.convert(bodyText.ifBlank { "（本章暂无内容）" }, scriptMode),
                                        chapBookmarks
                                    ),
                                    fontFamily = activeFontFamily,
                                    fontSize = fontSizeSp.sp,
                                    lineHeight = (fontSizeSp * lineHeightMultiplier).sp,
                                    color = textColor.copy(alpha = 0.92f)
                                )
                            }
                        }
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
                        IconButton(onClick = { showAnnotateDialog = true }) {
                            Icon(Icons.Rounded.EditNote, "划线批注")
                        }
                        IconButton(onClick = { showBookmarkSheet = true }) {
                            Icon(Icons.Rounded.Bookmark, "书签与笔记")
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
                            Icon(Icons.Rounded.BookmarkAdd, "快速书签")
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
                        ReaderTapPicker(tapLayout, setTapLayout, chrome, setChrome)
                        PageNavigator(currentChapterIndex, chapters.size, "章") { chapter ->
                            if (chapter != currentChapterIndex) {
                                currentPageInChapter = 0
                                landOnLastPageAfterChapterLoad = false
                                currentChapterIndex = chapter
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
                            if (!chrome.compact || isSpeaking) ReaderActionPill(
                                icon = if (isSpeaking) Icons.Rounded.Stop else Icons.Rounded.Headphones,
                                label = if (isSpeaking) "停听书" else "听书",
                                active = isSpeaking,
                                onClick = {
                                    if (isSpeaking) ttsManager.stop()
                                    else ttsManager.speakText(displayChapterText, "$currentTitle · ${item.title}")
                                }
                            )
                            if (!chrome.compact) ReaderActionPill(
                                icon = Icons.Rounded.TextFields,
                                label = "声源",
                                active = showTtsSettingsSheet || sleepMinutes > 0,
                                onClick = { showTtsSettingsSheet = true }
                            )
                            if (!chrome.compact || autoScrollActive) ReaderActionPill(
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
                Text("目录 (${tocEntries.size} 项)", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(10.dp))
                LazyColumn(
                    modifier = Modifier.height(420.dp),
                    contentPadding = PaddingValues(bottom = 24.dp)
                ) {
                    items(tocEntries) { toc ->
                        val active = toc.chapterIndex == currentChapterIndex
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    currentPageInChapter = 0
                                    currentChapterIndex = toc.chapterIndex
                                    showTocSheet = false
                                }
                                .padding(start = (toc.depth * 14).dp, top = 12.dp, bottom = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = ChineseScriptConverter.convert(toc.title, scriptMode),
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

                if (isExpandedScreen && horizontalPaging) {
                    FilterChip(
                        selected = preferTwoColumns,
                        onClick = { preferTwoColumns = !preferTwoColumns },
                        label = { Text("宽屏自动双栏") }
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilterChip(
                        selected = customFontPath == null && useSerif,
                        onClick = { customFontPath = null; useSerif = true },
                        label = { Text("典雅宋体/衬线") }
                    )
                    FilterChip(
                        selected = customFontPath == null && !useSerif,
                        onClick = { customFontPath = null; useSerif = false },
                        label = { Text("现代黑体/无衬线") }
                    )
                    OutlinedButton(onClick = { fontPicker.launch(arrayOf("font/*", "application/octet-stream")) }) {
                        Text(if (customFontPath != null) "更换自定义字体" else "导入 TTF/OTF")
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("简繁：", style = MaterialTheme.typography.bodyMedium)
                    ChineseScriptMode.entries.forEach { m ->
                        FilterChip(
                            selected = scriptMode == m,
                            onClick = { scriptMode = m },
                            label = { Text(m.label) }
                        )
                    }
                }

                if (item.resolvedType() == MediaType.TEXT) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "文本编码（${engine.detectedCharset.name()}）",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        TextButton(onClick = { showRegexDialog = true }) {
                            Text("自定义分章正则")
                        }
                    }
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
        val maxSearchHits = 50
        var query by remember { mutableStateOf("") }
        var hits by remember { mutableStateOf<List<TextSearchHit>>(emptyList()) }
        var searching by remember { mutableStateOf(false) }
        var hasSearched by remember { mutableStateOf(false) }
        var searchError by remember { mutableStateOf<String?>(null) }
        var searchJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
        var searchToken by remember { mutableIntStateOf(0) }
        var dialogActive by remember { mutableStateOf(true) }

        DisposableEffect(Unit) {
            onDispose {
                dialogActive = false
                searchToken++
                searchJob?.cancel()
                searchJob = null
            }
        }

        fun dismissSearch() {
            dialogActive = false
            searchToken++
            searchJob?.cancel()
            searchJob = null
            showSearchDialog = false
        }

        fun startSearch() {
            val trimmed = query.trim()
            searchJob?.cancel()
            searchJob = null
            val token = ++searchToken
            if (trimmed.isEmpty()) {
                hits = emptyList()
                searching = false
                hasSearched = false
                searchError = "请输入关键词"
                return
            }
            hits = emptyList()
            searchError = null
            hasSearched = false
            searching = true
            val activeRules = purifyRules.toList()
            searchJob = scope.launch {
                try {
                    val result = engine.searchText(
                        query = trimmed,
                        maxHits = maxSearchHits,
                        purifyRules = activeRules
                    )
                    if (dialogActive && searchToken == token) {
                        hits = result
                        hasSearched = true
                        searchError = null
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (dialogActive && searchToken == token) {
                        hits = emptyList()
                        hasSearched = true
                        searchError = "检索失败，请检查文件是否可读后重试"
                    }
                } finally {
                    if (dialogActive && searchToken == token) {
                        searching = false
                        searchJob = null
                    }
                }
            }
        }

        AlertDialog(
            onDismissRequest = { dismissSearch() },
            title = { Text("全文检索") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = {
                                if (query != it) {
                                    searchToken++
                                    searchJob?.cancel()
                                    searching = false
                                    hasSearched = false
                                    searchError = null
                                    hits = emptyList()
                                    query = it.take(250)
                                }
                            },
                            placeholder = { Text("输入关键词") },
                            singleLine = true,
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                imeAction = androidx.compose.ui.text.input.ImeAction.Search
                            ),
                            keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                                onSearch = { startSearch() }
                            ),
                            modifier = Modifier.weight(1f)
                        )
                        Button(onClick = { startSearch() }) { Text("搜") }
                    }
                    if (searching) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text(
                                "正在检索全文…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    val currentError = searchError
                    if (currentError != null) {
                        Text(
                            currentError,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error
                        )
                    } else if (!searching && hasSearched && hits.isEmpty()) {
                        Text(
                            "未找到匹配内容",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else if (!searching && hits.isNotEmpty()) {
                        Text(
                            if (hits.size >= maxSearchHits) {
                                "共找到 ${hits.size} 条结果（最多显示 $maxSearchHits 条）"
                            } else {
                                "共找到 ${hits.size} 条结果"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    LazyColumn(modifier = Modifier.height(220.dp)) {
                        itemsIndexed(hits, key = { idx, hit -> "${hit.chapterIndex}:${hit.charOffset}:$idx" }) { _, hit ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        autoScrollActive = false
                                        landOnLastPageAfterChapterLoad = false
                                        pendingHit = hit
                                        currentPageInChapter = 0
                                        currentChapterIndex = hit.chapterIndex
                                        dismissSearch()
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
            confirmButton = { TextButton(onClick = { dismissSearch() }) { Text("关闭") } }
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

    // Bookmark & Underline Annotation Manager Sheet
    if (showBookmarkSheet) {
        var bmTab by remember { mutableIntStateOf(0) }
        val notes = remember(bookmarks) { bookmarks.filter { it.note.isNotBlank() || it.label.startsWith("[划线]") } }
        val marks = remember(bookmarks) { bookmarks.filterNot { it.label.startsWith("[划线]") } }
        ModalBottomSheet(onDismissRequest = { showBookmarkSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(420.dp)
                    .padding(horizontal = 18.dp)
            ) {
                TabRow(selectedTabIndex = bmTab) {
                    Tab(selected = bmTab == 0, onClick = { bmTab = 0 }, text = { Text("书签 (${marks.size})") })
                    Tab(selected = bmTab == 1, onClick = { bmTab = 1 }, text = { Text("划线笔记 (${notes.size})") })
                }
                Spacer(Modifier.height(8.dp))
                val shown = if (bmTab == 0) marks else notes
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (shown.isEmpty()) {
                        item {
                            Text(
                                if (bmTab == 0) "暂无书签，点击右上角书签即可添加。" else "暂无划线与批注，点击右上角笔记图标可对摘录添加下划线与批注。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 14.dp)
                            )
                        }
                    }
                    items(shown, key = { it.id }) { bm ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    currentPageInChapter = 0
                                    currentChapterIndex = bm.position.toInt().coerceIn(0, chapters.lastIndex.coerceAtLeast(0))
                                    showBookmarkSheet = false
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(bm.label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                                    if (bm.excerpt.isNotBlank()) {
                                        Text(bm.excerpt, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (bm.note.isNotBlank()) {
                                        Text("批注：${bm.note}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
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

    if (showAssistant && !item.isPrivate) {
        ReadingAssistantDialog(
            "AI 伴读",
            AssistantAction.entries.filter { it != AssistantAction.NOTES },
            { showAssistant = false },
            onOpenReference = { reference ->
                reference.position?.toInt()?.takeIf { it in chapters.indices }?.let { chapter ->
                    showAssistant = false
                    if (currentChapterIndex != chapter) {
                        currentPageInChapter = 0
                        currentChapterIndex = chapter
                    }
                }
            }
        ) { action, input, includeUnread ->
            if (action == AssistantAction.DEFINE || action == AssistantAction.TRANSLATE) AssistantEvidence(input)
            else {
                val position = currentChapterIndex
                val currentText = if (loadedChapter != position) "" else if (includeUnread) chapterText.take(16_000)
                    else if (horizontalPaging) chapterPages.take(currentPageInChapter).joinToString("\n").takeLast(3500)
                    else ""
                val current = chapters.getOrNull(position)?.let { chapter ->
                    AssistantReference(chapter.title, currentText, position.toLong())
                }
                val indices = when {
                    action == AssistantAction.CHAPTER -> emptyList()
                    includeUnread && action == AssistantAction.BOOK && chapters.size > 16 ->
                        List(16) { (chapters.lastIndex.toLong() * it / 15).toInt() }
                    includeUnread && action == AssistantAction.BOOK -> chapters.indices.toList()
                    else -> recapIndices(position, chapters.size, limit = 12).toList()
                }
                val samples = indices.filter { it != position }.map { index ->
                    val body = engine.loadChapterContent(index, purifyRules)
                    val brief = if (action == AssistantAction.RECAP) body.takeLast(1400) else body.take(1100)
                    AssistantReference(chapters[index].title, brief, index.toLong())
                }
                prepareAssistantEvidence((samples + listOfNotNull(current)).sortedBy { it.position })
            }
        }
    }

    // Add Highlight + Note Dialog
    if (showAnnotateDialog) {
        val pagePreview = chapterPages.getOrNull(currentPageInChapter).orEmpty().take(48).replace('\n', ' ').trim()
        var excerptInput by remember(currentChapterIndex, currentPageInChapter) { mutableStateOf(pagePreview) }
        var noteInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAnnotateDialog = false },
            title = { Text("添加下划线高亮与批注") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = excerptInput,
                        onValueChange = { excerptInput = it },
                        label = { Text("要高亮下划线的原文片段") },
                        maxLines = 3
                    )
                    OutlinedTextField(
                        value = noteInput,
                        onValueChange = { noteInput = it },
                        label = { Text("批注笔记（可选）") },
                        maxLines = 3
                    )
                    if (!item.isPrivate) {
                        TextButton(onClick = { showAnnotateDialog = false; showAssistant = true }) { Text("AI 伴读") }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val ex = excerptInput.trim()
                    if (ex.isNotEmpty()) {
                        scope.launch {
                            database.bookmarkDao().insert(
                                BookmarkEntity(
                                    itemId = item.id,
                                    label = "[划线] $currentTitle",
                                    position = currentChapterIndex.toLong(),
                                    excerpt = ex,
                                    note = noteInput.trim()
                                )
                            )
                            Toast.makeText(context, "已保存划线批注", Toast.LENGTH_SHORT).show()
                        }
                    }
                    showAnnotateDialog = false
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showAnnotateDialog = false }) { Text("取消") }
            }
        )
    }

    // Custom TXT Chapter Split Regex Dialog
    if (showRegexDialog) {
        var regexDraft by remember { mutableStateOf(customChapterRegex) }
        AlertDialog(
            onDismissRequest = { showRegexDialog = false },
            title = { Text("自定义 TXT 分章正则表达式") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("留空恢复默认中文/英文章节识别；自定义正则将对整行匹配并重新构建目录。", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = regexDraft,
                        onValueChange = { regexDraft = it },
                        label = { Text("例如：^第[0-9]+节.*$") },
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val trimmed = regexDraft.trim()
                    if (trimmed.isNotEmpty() && runCatching { Regex(trimmed) }.isFailure) {
                        Toast.makeText(context, "正则表达式语法无效", Toast.LENGTH_SHORT).show()
                    } else {
                        customChapterRegex = trimmed
                        prefs.saveChapterRegex(item.id, trimmed)
                        showRegexDialog = false
                    }
                }) { Text("应用分章") }
            },
            dismissButton = {
                TextButton(onClick = {
                    customChapterRegex = ""
                    prefs.saveChapterRegex(item.id, "")
                    showRegexDialog = false
                }) { Text("恢复默认") }
            }
        )
    }

    // Enhanced TTS Engine / Voice / Pitch / Sleep / HTTP-Edge Plugin Settings Sheet
    if (showTtsSettingsSheet) {
        ModalBottomSheet(onDismissRequest = { showTtsSettingsSheet = false }) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 20.dp, vertical = 10.dp)
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("TTS 听书引擎与音色设置", style = MaterialTheme.typography.titleLarge)

                Text("语速：${"%.2f".format(ttsRate)}x", style = MaterialTheme.typography.bodyMedium)
                Slider(value = ttsRate, onValueChange = { ttsManager.setRate(it) }, valueRange = 0.6f..2.2f)

                Text("音调：${"%.2f".format(ttsPitch)}", style = MaterialTheme.typography.bodyMedium)
                Slider(value = ttsPitch, onValueChange = { ttsManager.setPitch(it) }, valueRange = 0.6f..1.8f)

                Text(
                    if (sleepMinutes > 0) "定时关闭：剩余 $sleepMinutes 分钟" else "定时关闭：已关闭",
                    style = MaterialTheme.typography.bodyMedium
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0 to "关闭", 15 to "15分", 30 to "30分", 60 to "60分").forEach { (min, lbl) ->
                        FilterChip(
                            selected = sleepMinutes == min,
                            onClick = { ttsManager.setSleepTimerMinutes(min) },
                            label = { Text(lbl) }
                        )
                    }
                }

                if (ttsEngines.isNotEmpty()) {
                    Text("系统 TTS 引擎 (${ttsEngines.size})", style = MaterialTheme.typography.bodyMedium)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(ttsEngines, key = { it.packageName }) { eng ->
                            FilterChip(
                                selected = selectedEngine == eng.packageName || (selectedEngine.isBlank() && ttsEngines.firstOrNull() == eng),
                                onClick = { ttsManager.initEngine(eng.packageName) },
                                label = { Text(eng.label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            )
                        }
                    }
                }

                if (ttsVoices.isNotEmpty()) {
                    Text("音色 (${ttsVoices.size})", style = MaterialTheme.typography.bodyMedium)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(ttsVoices.take(24), key = { it.name }) { v ->
                            FilterChip(
                                selected = selectedVoice == v.name,
                                onClick = { ttsManager.applyVoice(v.name) },
                                label = { Text("${v.localeTag} · ${v.name.takeLast(14)}") }
                            )
                        }
                    }
                }

                HorizontalDivider()
                Text("自定义 HTTP / Edge-TTS 插件接口（可选）", style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = ttsPluginEndpoint,
                    onValueChange = { ttsPluginEndpoint = it },
                    label = { Text("HTTP POST 音频合成接口 URL（留空用系统引擎）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = ttsPluginVoice,
                    onValueChange = { ttsPluginVoice = it },
                    label = { Text("插件音色 ID（如 zh-CN-XiaoxiaoNeural）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = {
                        ttsManager.setPluginConfig(TtsPluginConfig(ttsPluginEndpoint, ttsPluginVoice, ttsRate, ttsPitch))
                        showTtsSettingsSheet = false
                        Toast.makeText(context, "TTS 听书设置已应用", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("应用设置")
                }
                Spacer(Modifier.height(10.dp))
            }
        }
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
