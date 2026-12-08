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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WebNovelScreen(
    database: MyReaderDatabase,
    libraryManager: LocalLibraryManager,
    taskManager: BackgroundTaskManager,
    isPrimaryTab: Boolean = false,
    isExpandedScreen: Boolean = false,
    onBookDownloaded: (LibraryItemEntity) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val skin = LocalSkinConfig.current
    val scraper = remember(context) { NovelScraperEngine.shared(context) }
    val chapterCache = remember(context) { OnlineChapterCache.shared(context) }
    val chapterUpdates by chapterCache.updates.collectAsState()
    val readingStore = remember(context) { OnlineReadingStore.shared(context) }
    val discoveryPrefs = remember(context) {
        context.applicationContext.getSharedPreferences("myreader_discovery_prefs", Context.MODE_PRIVATE)
    }

    val savedSources by remember(database) { database.bookSourceDao().observeAll().catch { emit(emptyList()) } }
        .collectAsState(initial = emptyList())
    val readingRecords by readingStore.records.collectAsState()
    var activeSourceType by remember { mutableIntStateOf(BookSourceEntity.SOURCE_TYPE_NOVEL) }

    val sourcesOfType = remember(savedSources, activeSourceType) {
        savedSources.filter { it.sourceType == activeSourceType }
    }
    val enabledSourcesOfType = remember(sourcesOfType) { sourcesOfType.filter { it.enabled } }
    val novelCount = remember(savedSources) { savedSources.count { !it.isComicSource } }
    val comicCount = remember(savedSources) { savedSources.count { it.isComicSource } }
    val trackingRecordsOfType = remember(readingRecords, activeSourceType) {
        readingRecords.filter { it.sourceType == activeSourceType }
    }

    var keywordOrUrl by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf("兼容阅读（Legado 3.0）小说源与漫画源：支持网络链接 / JSON 一键导入、追更记忆与聚合搜书") }

    var searchResults by remember { mutableStateOf<List<ScrapedSearchResult>>(emptyList()) }
    var filterSourceName by remember { mutableStateOf<String?>(null) }
    var activeBook by remember { mutableStateOf<ScrapedSearchResult?>(null) }
    var catalog by remember { mutableStateOf<List<ScrapedChapter>>(emptyList()) }
    var catalogLoading by remember { mutableStateOf(false) }

    // Persisted online reader preferences
    var mangaDexLang by remember {
        mutableStateOf(runCatching { discoveryPrefs.getString("mangadex_lang", "auto") }.getOrNull() ?: "auto")
    }
    var mangaDexQuality by remember {
        mutableStateOf(runCatching { discoveryPrefs.getString("mangadex_quality", "data-saver") }.getOrNull() ?: "data-saver")
    }
    var novelFontSizeSp by remember {
        mutableFloatStateOf(runCatching { discoveryPrefs.getFloat("online_novel_font_sp", 18.5f) }.getOrDefault(18.5f))
    }
    var novelLineHeightMult by remember {
        mutableFloatStateOf(runCatching { discoveryPrefs.getFloat("online_novel_line_height", 1.75f) }.getOrDefault(1.75f))
    }

    // Inline chapter viewer state (supports both Novel text & Online Comic images!)
    var activeChapterIdx by remember { mutableIntStateOf(-1) }
    var activeInitialPageOffset by remember { mutableIntStateOf(0) }
    var chapterMedia by remember { mutableStateOf<ScrapedChapterMedia?>(null) }
    var chapterLoading by remember { mutableStateOf(false) }
    var chapterJob by remember { mutableStateOf<Job?>(null) }
    var catalogJob by remember { mutableStateOf<Job?>(null) }
    var checkingUpdates by remember { mutableStateOf(false) }
    var showReaderTocSheet by remember { mutableStateOf(false) }
    var showNovelTypoBar by remember { mutableStateOf(false) }

    // Source Health Diagnostics state
    val healthMap = remember { mutableStateMapOf<String, SourceHealthDiagnostic>() }
    var healthChecking by remember { mutableStateOf(false) }
    var healthProgressText by remember { mutableStateOf("") }

    // Sheets & Dialogs
    var showImportLegadoSheet by remember { mutableStateOf(false) }
    var showSourcesSheet by remember { mutableStateOf(false) }
    var editingSource by remember { mutableStateOf<BookSourceEntity?>(null) }
    var showSourceEditorDialog by remember { mutableStateOf(false) }
    var sourceLoginUrl by remember { mutableStateOf<HttpUrl?>(null) }

    // Auto-seed / upgrade curated Web Novel & Japanese Manga built-in sources (preserves user-imported Legado sources)
    LaunchedEffect(Unit) {
        runCatching {
            val prefs = context.getSharedPreferences("myreader_discovery_prefs", android.content.Context.MODE_PRIVATE)
            val seeded = runCatching { prefs.getBoolean("builtin_sources_seeded_v2", false) }.getOrDefault(false)
            if (!seeded) {
                database.bookSourceDao().seedMissing(BuiltinBookSources.all())
                prefs.edit().putBoolean("builtin_sources_seeded_v2", true).apply()
            }
        }
    }

    BackHandler(enabled = activeChapterIdx >= 0 || (!isExpandedScreen && activeBook != null)) {
        when {
            activeChapterIdx >= 0 -> {
                activeChapterIdx = -1
                chapterMedia = null
            }
            !isExpandedScreen && activeBook != null -> {
                activeBook = null
                catalog = emptyList()
            }
        }
    }

    val filteredResults = remember(searchResults, filterSourceName) {
        if (filterSourceName == null) searchResults
        else searchResults.filter { it.sourceName == filterSourceName }
    }

    val resultSourceCounts = remember(searchResults) {
        searchResults.groupingBy { it.sourceName }.eachCount()
    }

    fun openChapter(index: Int, initialOffset: Int = 0, overrideQuality: String? = null) {
        val chap = catalog.getOrNull(index) ?: return
        val book = activeBook ?: return
        val quality = overrideQuality ?: mangaDexQuality
        activeChapterIdx = index
        activeInitialPageOffset = initialOffset.coerceAtLeast(0)
        chapterLoading = true
        chapterMedia = null
        readingStore.saveProgress(
            book = book,
            chapterIndex = index,
            chapterTitle = chap.title,
            chapterUrl = chap.url,
            totalChapters = catalog.size,
            offset = initialOffset.coerceAtLeast(0)
        )
        chapterJob?.cancel()
        chapterJob = scope.launch {
            val cached = chapterCache.cached(book, chap.url, quality)
            (cached?.let { Result.success(it) } ?: scraper.fetchChapterMedia(chap.url, book.sourceRule, mangaDexQuality = quality))
                .onSuccess { media -> chapterMedia = media }
                .onFailure { Toast.makeText(context, "加载失败：${it.message}", Toast.LENGTH_SHORT).show() }
            chapterLoading = false
        }
    }

    fun openBookDetail(
        book: ScrapedSearchResult,
        autoResumeRecord: OnlineReadingRecord? = null,
        overrideLang: String? = null
    ) {
        val resolvedRule = book.sourceRule ?: savedSources.firstOrNull { it.id == book.sourceId }
        val resolvedBook = if (resolvedRule != null && book.sourceRule == null) book.copy(sourceRule = resolvedRule) else book
        activeBook = resolvedBook
        catalog = emptyList()
        catalogLoading = true
        val chosenLang = overrideLang ?: mangaDexLang
        catalogJob?.cancel()
        catalogJob = scope.launch {
            val fetched = scraper.fetchCatalog(resolvedBook.bookUrl, resolvedBook.sourceRule, mangaDexLang = chosenLang)
            val fallback = if (fetched.isFailure) chapterCache.savedCatalog(
                autoResumeRecord?.key ?: OnlineReadingStore.buildKey(resolvedBook.sourceId, resolvedBook.bookUrl),
                chosenLang
            ) else emptyList()
            (if (fallback.isNotEmpty()) Result.success(fallback) else fetched)
                .onSuccess { list ->
                    catalog = list
                    statusMsg = "已加载《${resolvedBook.title}》目录（${list.size} 话/章）"
                    if (autoResumeRecord != null && list.isNotEmpty()) {
                        val matchIdx = list.indexOfFirst { it.url == autoResumeRecord.lastChapterUrl }
                            .takeIf { it >= 0 }
                            ?: autoResumeRecord.lastChapterIndex.coerceIn(0, list.lastIndex)
                        openChapter(matchIdx, initialOffset = autoResumeRecord.lastOffset)
                    }
                }
                .onFailure {
                    statusMsg = "目录加载失败：${it.message}"
                    Toast.makeText(context, "目录加载失败：${it.message}", Toast.LENGTH_SHORT).show()
                }
            catalogLoading = false
        }
    }

    fun toggleSubscription(book: ScrapedSearchResult) {
        val chapters = catalog
        val lang = mangaDexLang
        scope.launch {
            val record = withContext(Dispatchers.IO) { readingStore.toggleFavorite(book) }
            if (record.isFavorite) runCatching { chapterCache.subscribe(record, chapters, lang) }
            Toast.makeText(context, if (record.isFavorite) "已加入追更书架" else "已取消追更", Toast.LENGTH_SHORT).show()
        }
    }

    fun checkSubscriptions() {
        if (checkingUpdates) return
        checkingUpdates = true
        scope.launch {
            try {
                chapterCache.check(trackingRecordsOfType, savedSources.filter { it.enabled }.associateBy { it.id },
                    scraper, mangaDexLang, force = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(context, "暂时无法检查更新", Toast.LENGTH_SHORT).show()
            } finally {
                checkingUpdates = false
            }
        }
    }

    fun cacheLatest(book: ScrapedSearchResult, chapters: List<ScrapedChapter>, record: OnlineReadingRecord) {
        val lang = mangaDexLang
        val quality = mangaDexQuality
        taskManager.enqueue(title = "缓存更新：《${book.title}》", kind = TaskKind.IMPORT_LIBRARY) { reporter ->
            val current = scraper.fetchCatalog(book.bookUrl, book.sourceRule, mangaDexLang = lang).getOrNull()
                ?.takeIf { it.isNotEmpty() } ?: chapterCache.savedCatalog(record.key, lang).ifEmpty { chapters }
            val done = chapterCache.cacheLatest(record, book, current, lang, quality, scraper) { completed, total, title ->
                reporter.update(completed.toFloat() / total.coerceAtLeast(1), "$completed/$total · $title")
            }
            "已缓存 $done 话/章，可从追更书架离线打开"
        }
    }

    fun triggerSearch(overrideQuery: String? = null) {
        val q = (overrideQuery ?: keywordOrUrl).trim()
        if (overrideQuery != null) keywordOrUrl = q
        if (q.isBlank()) return
        searching = true
        filterSourceName = null
        if (!isExpandedScreen) {
            activeBook = null
            catalog = emptyList()
        }

        scope.launch {
            if (q.startsWith("http://", true) || q.startsWith("https://", true)) {
                val hostName = q.substringAfter("://").substringBefore('/')
                val matchingRule = savedSources.firstOrNull {
                    q.contains(it.baseUrl.removePrefix("https://").removePrefix("http://"), true)
                }
                val direct = ScrapedSearchResult(
                    title = hostName,
                    bookUrl = q,
                    sourceId = matchingRule?.id.orEmpty(),
                    sourceName = matchingRule?.name ?: hostName,
                    sourceType = matchingRule?.sourceType ?: activeSourceType,
                    sourceRule = matchingRule
                )
                searching = false
                openBookDetail(direct)
                return@launch
            }

            if (enabledSourcesOfType.isEmpty()) {
                val label = if (activeSourceType == BookSourceEntity.SOURCE_TYPE_COMIC) "漫画源" else "小说源"
                statusMsg = "当前没有已启用的$label，请先点击「导入 Legado 书源」"
                showImportLegadoSheet = true
                searching = false
                return@launch
            }

            val report = scraper.searchMultipleSources(enabledSourcesOfType, q)
            searchResults = report.results
            statusMsg = buildString {
                append("共检索 ${enabledSourcesOfType.size.coerceAtMost(24)} 个源，命中 ${report.results.size} 条结果")
                if (report.failedSources.isNotEmpty()) append("（${report.failedSources.size} 个超时/跳过）")
            }
            if (isExpandedScreen && report.results.isNotEmpty() && activeBook == null) {
                openBookDetail(report.results.first())
            }
            searching = false
        }
    }

    fun enqueueDownloadBook(book: ScrapedSearchResult, chapters: List<ScrapedChapter>) {
        if (chapters.isEmpty()) return
        if (book.isComic) {
            val targetChaps = chapters.take(15)
            taskManager.enqueue(
                title = "下载漫画《${book.title}》(${targetChaps.size} 话)",
                kind = TaskKind.IMPORT_LIBRARY,
                initialDetail = "正在抓取漫画图片并打包 .cbz"
            ) { reporter ->
                val id = UUID.randomUUID().toString()
                val outFile = File(libraryManager.libraryDir, "$id.cbz")
                scraper.downloadComicToCbz(book.title, targetChaps, outFile, book.sourceRule) { done, total, detail ->
                    reporter.update(done.toFloat() / total.coerceAtLeast(1), detail)
                }.getOrThrow()
                val entity = libraryManager.registerLocalFile(
                    file = outFile,
                    title = book.title,
                    mediaType = MediaType.COMIC,
                    folderTag = "漫画订阅",
                    id = id
                )
                withContext(Dispatchers.Main) { onBookDownloaded(entity) }
                "已打包漫画《${book.title}》(.cbz) 存入书库"
            }
            Toast.makeText(context, "已加入后台漫画打包任务，可自由切页", Toast.LENGTH_SHORT).show()
        } else {
            val targetChaps = chapters.take(80)
            taskManager.enqueue(
                title = "缓存小说《${book.title}》(${targetChaps.size} 章)",
                kind = TaskKind.IMPORT_LIBRARY,
                initialDetail = "正在抓取正文生成本地 TXT"
            ) { reporter ->
                val id = UUID.randomUUID().toString()
                val outFile = File(libraryManager.libraryDir, "$id.txt")
                scraper.downloadBookToTxt(book.title, targetChaps, outFile, book.sourceRule) { done, total, current ->
                    reporter.update(done.toFloat() / total.coerceAtLeast(1), "$done/$total · $current")
                }.getOrThrow()
                val entity = libraryManager.registerLocalFile(
                    file = outFile,
                    title = book.title,
                    mediaType = MediaType.TEXT,
                    folderTag = "网文下载",
                    id = id
                )
                withContext(Dispatchers.Main) { onBookDownloaded(entity) }
                "已缓存小说《${book.title}》存入书库"
            }
            Toast.makeText(context, "已加入后台小说缓存任务，可自由切页", Toast.LENGTH_SHORT).show()
        }
    }

    // === Full-Screen Inline Chapter Reader (Novel OR Online Comic!) ===
    if (activeChapterIdx >= 0 && activeBook != null) {
        val currentChap = catalog.getOrNull(activeChapterIdx)
        val book = activeBook!!
        val isMangaDexBook = book.bookUrl.contains("api.mangadex.org", ignoreCase = true) ||
            currentChap?.url?.contains("api.mangadex.org", ignoreCase = true) == true
        if (book.isComic || chapterMedia?.isComic == true) {
            val loader = remember(book.sourceRule) { scraper.comicImageLoader(context, book.sourceRule) }
            DisposableEffect(loader) { onDispose { loader.shutdown() } }
            OnlineComicChapterViewer(
                loader = loader,
                bookTitle = book.title,
                chapterTitle = currentChap?.title ?: "漫画阅读",
                chapterIndex = activeChapterIdx,
                totalChapters = catalog.size,
                initialPageOffset = activeInitialPageOffset,
                loading = chapterLoading,
                imageUrls = chapterMedia?.imageUrls.orEmpty(),
                referer = chapterMedia?.referer ?: currentChap?.url.orEmpty(),
                isMangaDex = isMangaDexBook,
                mangaDexQuality = mangaDexQuality,
                onToggleQuality = {
                    val nextQ = if (mangaDexQuality == "data") "data-saver" else "data"
                    mangaDexQuality = nextQ
                    runCatching { discoveryPrefs.edit().putString("mangadex_quality", nextQ).apply() }
                    openChapter(activeChapterIdx, initialOffset = activeInitialPageOffset, overrideQuality = nextQ)
                },
                onPageChanged = { page ->
                    activeInitialPageOffset = page
                    if (currentChap != null) {
                        readingStore.saveProgress(
                            book = book,
                            chapterIndex = activeChapterIdx,
                            chapterTitle = currentChap.title,
                            chapterUrl = currentChap.url,
                            totalChapters = catalog.size,
                            offset = page
                        )
                    }
                },
                onOpenToc = { showReaderTocSheet = true },
                onPrevChapter = { if (activeChapterIdx > 0) openChapter(activeChapterIdx - 1) else Toast.makeText(context, "已是第一话", Toast.LENGTH_SHORT).show() },
                onNextChapter = { if (activeChapterIdx + 1 < catalog.size) openChapter(activeChapterIdx + 1) else Toast.makeText(context, "已是最新一话", Toast.LENGTH_SHORT).show() },
                onBack = { activeChapterIdx = -1; chapterMedia = null; showReaderTocSheet = false }
            )
        } else {
            val novelScrollState = rememberScrollState()
            val novelSwipeAnimX = remember { Animatable(0f) }
            LaunchedEffect(activeChapterIdx) {
                novelScrollState.scrollTo(0)
            }
            SkinBackgroundScaffold(skin = skin, isReadingSurface = true) {
                Column(modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { activeChapterIdx = -1; chapterMedia = null; showReaderTocSheet = false }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回目录")
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(currentChap?.title ?: book.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${book.title} · 第 ${activeChapterIdx + 1}/${catalog.size.coerceAtLeast(1)} 章 · ${book.sourceName}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        IconButton(onClick = { showNovelTypoBar = !showNovelTypoBar }) {
                            Icon(Icons.Rounded.TextFields, "字号与行距")
                        }
                        IconButton(onClick = { showReaderTocSheet = true }) {
                            Icon(Icons.AutoMirrored.Rounded.FormatListBulleted, "目录")
                        }
                    }
                    AnimatedVisibility(visible = showNovelTypoBar) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("字号", style = MaterialTheme.typography.labelMedium)
                            OutlinedButton(
                                onClick = {
                                    novelFontSizeSp = (novelFontSizeSp - 1.5f).coerceIn(14f, 28f)
                                    runCatching { discoveryPrefs.edit().putFloat("online_novel_font_sp", novelFontSizeSp).apply() }
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) { Text("A-") }
                            Text("${novelFontSizeSp.toInt()}", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                            OutlinedButton(
                                onClick = {
                                    novelFontSizeSp = (novelFontSizeSp + 1.5f).coerceIn(14f, 28f)
                                    runCatching { discoveryPrefs.edit().putFloat("online_novel_font_sp", novelFontSizeSp).apply() }
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) { Text("A+") }
                            Spacer(Modifier.weight(1f))
                            val lhLabel = when {
                                novelLineHeightMult <= 1.55f -> "紧凑"
                                novelLineHeightMult >= 2.0f -> "舒朗"
                                else -> "标准"
                            }
                            FilterChip(
                                selected = true,
                                onClick = {
                                    novelLineHeightMult = when {
                                        novelLineHeightMult <= 1.55f -> 1.75f
                                        novelLineHeightMult < 2.0f -> 2.05f
                                        else -> 1.5f
                                    }
                                    runCatching { discoveryPrefs.edit().putFloat("online_novel_line_height", novelLineHeightMult).apply() }
                                },
                                label = { Text("行距：$lhLabel") }
                            )
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                    if (chapterLoading) {
                        Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .horizontalSwipeWithoutBlockingVerticalScroll(
                                    activeChapterIdx, catalog.size,
                                    onSwipeDrag = { dx -> scope.launch { novelSwipeAnimX.snapTo(dx * 0.45f) } },
                                    onSwipeCancel = { scope.launch { novelSwipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) } },
                                    onSwipeAction = { dir ->
                                        scope.launch {
                                            novelSwipeAnimX.animateTo(if (dir > 0) -140f else 140f, tween(80))
                                            if (dir > 0) {
                                                if (activeChapterIdx + 1 < catalog.size) openChapter(activeChapterIdx + 1)
                                                else Toast.makeText(context, "已是最新一章", Toast.LENGTH_SHORT).show()
                                            } else {
                                                if (activeChapterIdx > 0) openChapter(activeChapterIdx - 1)
                                                else Toast.makeText(context, "已是第一章", Toast.LENGTH_SHORT).show()
                                            }
                                            novelSwipeAnimX.snapTo(0f)
                                        }
                                    }
                                )
                                .graphicsLayer { translationX = novelSwipeAnimX.value }
                                .verticalScroll(novelScrollState)
                                .padding(horizontal = if (isExpandedScreen) 72.dp else 22.dp, vertical = 20.dp)
                        ) {
                            Text(
                                text = chapterMedia?.text.orEmpty().ifBlank { "（本章正文为空，可切换书源重试）" },
                                fontSize = novelFontSizeSp.sp,
                                lineHeight = (novelFontSizeSp * novelLineHeightMult).sp,
                                color = MaterialTheme.colorScheme.onBackground
                            )
                            Spacer(Modifier.height(28.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                OutlinedButton(enabled = activeChapterIdx > 0, onClick = { openChapter(activeChapterIdx - 1) }) { Text("← 上一章") }
                                TextButton(onClick = { showReaderTocSheet = true }) { Text("目录 (${activeChapterIdx + 1}/${catalog.size})") }
                                Button(enabled = activeChapterIdx + 1 < catalog.size, onClick = { openChapter(activeChapterIdx + 1) }) { Text("下一章 →") }
                            }
                        }
                    }
                }
            }
        }
        if (showReaderTocSheet) {
            ModalBottomSheet(onDismissRequest = { showReaderTocSheet = false }) {
                Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp)) {
                    Text("${book.title} · 目录 (${catalog.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    LazyColumn(modifier = Modifier.height(420.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        itemsIndexed(catalog) { idx, chap ->
                            val isCurrent = idx == activeChapterIdx
                            Surface(
                                onClick = { showReaderTocSheet = false; openChapter(idx) },
                                shape = RoundedCornerShape(10.dp),
                                color = if (isCurrent) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = chap.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                    color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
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
        return
    }

    // === Main Tablet-Adaptive Discovery Hub (Novels + Comics Unified) ===
    SkinBackgroundScaffold(skin = skin) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(bottom = if (isPrimaryTab && !isExpandedScreen) 84.dp else 0.dp)
        ) {
            // 1. Clean Discovery Header + Novel/Comic Segmented Toggle + Legado Importer
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = if (isExpandedScreen) 24.dp else 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (!isPrimaryTab) {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回") }
                }

                // Segmented Mode Pill: 小说 vs 漫画
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline)
                ) {
                    Row(modifier = Modifier.padding(3.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        DiscoveryModePill(
                            label = "小说 ($novelCount)",
                            selected = activeSourceType == BookSourceEntity.SOURCE_TYPE_NOVEL,
                            onClick = {
                                if (activeSourceType != BookSourceEntity.SOURCE_TYPE_NOVEL) {
                                    activeSourceType = BookSourceEntity.SOURCE_TYPE_NOVEL
                                    searchResults = emptyList()
                                    activeBook = null
                                }
                            }
                        )
                        DiscoveryModePill(
                            label = "漫画 ($comicCount)",
                            selected = activeSourceType == BookSourceEntity.SOURCE_TYPE_COMIC,
                            onClick = {
                                if (activeSourceType != BookSourceEntity.SOURCE_TYPE_COMIC) {
                                    activeSourceType = BookSourceEntity.SOURCE_TYPE_COMIC
                                    searchResults = emptyList()
                                    activeBook = null
                                }
                            }
                        )
                    }
                }

                Spacer(Modifier.weight(1f))

                Surface(
                    onClick = { showImportLegadoSheet = true },
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primary
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp)
                    ) {
                        Icon(Icons.Rounded.CloudDownload, null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("导入书源", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.SemiBold)
                    }
                }

                Surface(
                    onClick = { showSourcesSheet = true },
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.size(38.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Storage, "管理书源仓库", modifier = Modifier.size(18.dp))
                    }
                }
            }

            // 2. Adaptive Layout: Tablet Master-Detail Two-Pane OR Phone Single-Pane
            if (isExpandedScreen) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    // Left Master Pane (Search + Results)
                    Column(
                        modifier = Modifier.width(376.dp).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        DiscoverySearchBox(
                            value = keywordOrUrl,
                            onValueChange = { keywordOrUrl = it },
                            placeholder = if (activeSourceType == BookSourceEntity.SOURCE_TYPE_COMIC)
                                "搜索全网漫画名，或粘贴目录链接…" else "搜索全网小说名、作者，或粘贴链接…",
                            searching = searching,
                            onSearch = { triggerSearch() }
                        )
                        val quickKeywords = if (activeSourceType == BookSourceEntity.SOURCE_TYPE_COMIC) {
                            BuiltinBookSources.COMIC_TEST_KEYWORDS
                        } else {
                            BuiltinBookSources.NOVEL_TEST_KEYWORDS
                        }
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(quickKeywords) { kw ->
                                FilterChip(
                                    selected = keywordOrUrl.equals(kw, ignoreCase = true),
                                    onClick = { triggerSearch(kw) },
                                    label = { Text(kw, style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }
                        Text(statusMsg, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)

                        if (trackingRecordsOfType.isNotEmpty()) {
                            OnlineTrackingStrip(
                                records = trackingRecordsOfType,
                                updates = chapterUpdates,
                                lang = mangaDexLang,
                                checking = checkingUpdates,
                                onCheck = ::checkSubscriptions,
                                onResume = { rec ->
                                    val src = savedSources.firstOrNull { it.id == rec.sourceId }
                                    openBookDetail(rec.toSearchResult(src), autoResumeRecord = rec)
                                },
                                onRemove = { rec -> readingStore.remove(rec.key) }
                            )
                        }

                        if (resultSourceCounts.size > 1) {
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                item {
                                    FilterChip(selected = filterSourceName == null, onClick = { filterSourceName = null }, label = { Text("全部 (${searchResults.size})") })
                                }
                                items(resultSourceCounts.entries.toList(), key = { it.key }) { (srcName, cnt) ->
                                    FilterChip(selected = filterSourceName == srcName, onClick = { filterSourceName = if (filterSourceName == srcName) null else srcName }, label = { Text("$srcName $cnt") })
                                }
                            }
                        }

                        if (filteredResults.isEmpty() && !searching) {
                            DiscoveryEmptyCard(
                                isComic = activeSourceType == BookSourceEntity.SOURCE_TYPE_COMIC,
                                sourceCount = enabledSourcesOfType.size,
                                onImportLegado = { showImportLegadoSheet = true }
                            )
                        } else {
                            LazyColumn(
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                contentPadding = PaddingValues(bottom = 24.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                items(filteredResults, key = { "${it.sourceId}_${it.bookUrl}" }) { book ->
                                    DiscoveryResultCard(
                                        book = book,
                                        selected = activeBook?.bookUrl == book.bookUrl,
                                        onClick = { openBookDetail(book) }
                                    )
                                }
                            }
                        }
                    }

                    // Right Detail Pane (Selected Book / Comic Detail + 2-Column Chapter Grid)
                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    ) {
                        val selected = activeBook
                        if (selected == null) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Icon(
                                        if (activeSourceType == BookSourceEntity.SOURCE_TYPE_COMIC) Icons.Rounded.Collections else Icons.AutoMirrored.Rounded.MenuBook,
                                        null,
                                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f),
                                        modifier = Modifier.size(48.dp)
                                    )
                                    Text("在左侧搜索并选择作品以查看目录与在线阅读", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text("支持导入 Legado (阅读 3.0) 小说源与漫画源 JSON 链接", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        } else {
                            val activeRecord = readingRecords.firstOrNull {
                                it.key == OnlineReadingStore.buildKey(selected.sourceId, selected.bookUrl) ||
                                    it.bookUrl == selected.bookUrl
                            }
                            DiscoveryDetailPane(
                                book = selected,
                                catalog = catalog,
                                loading = catalogLoading,
                                columns = 2,
                                showBackButton = false,
                                savedRecord = activeRecord,
                                mangaDexLang = mangaDexLang,
                                onSelectMangaDexLang = { lang ->
                                    mangaDexLang = lang
                                    runCatching { discoveryPrefs.edit().putString("mangadex_lang", lang).apply() }
                                    openBookDetail(selected, overrideLang = lang)
                                },
                                onToggleFavorite = { toggleSubscription(selected) },
                                pendingUpdates = activeRecord?.let { chapterUpdates[OnlineChapterCache.updateKey(it.key, mangaDexLang)]?.pending } ?: 0,
                                onCacheLatest = activeRecord?.takeIf { it.isFavorite }?.let { record ->
                                    { cacheLatest(selected, catalog, record) }
                                },
                                onBack = {},
                                onOpenChapter = { idx ->
                                    val offset = if (activeRecord != null && activeRecord.lastChapterIndex == idx) activeRecord.lastOffset else 0
                                    openChapter(idx, initialOffset = offset)
                                },
                                onDownloadAll = { enqueueDownloadBook(selected, catalog) }
                            )
                        }
                    }
                }
            } else {
                // Phone Single-Pane Mode
                val selected = activeBook
                if (selected != null) {
                    val activeRecord = readingRecords.firstOrNull {
                        it.key == OnlineReadingStore.buildKey(selected.sourceId, selected.bookUrl) ||
                            it.bookUrl == selected.bookUrl
                    }
                    DiscoveryDetailPane(
                        book = selected,
                        catalog = catalog,
                        loading = catalogLoading,
                        columns = 1,
                        showBackButton = true,
                        savedRecord = activeRecord,
                        mangaDexLang = mangaDexLang,
                        onSelectMangaDexLang = { lang ->
                            mangaDexLang = lang
                            runCatching { discoveryPrefs.edit().putString("mangadex_lang", lang).apply() }
                            openBookDetail(selected, overrideLang = lang)
                        },
                        onToggleFavorite = { toggleSubscription(selected) },
                        pendingUpdates = activeRecord?.let { chapterUpdates[OnlineChapterCache.updateKey(it.key, mangaDexLang)]?.pending } ?: 0,
                        onCacheLatest = activeRecord?.takeIf { it.isFavorite }?.let { record ->
                            { cacheLatest(selected, catalog, record) }
                        },
                        onBack = { activeBook = null; catalog = emptyList() },
                        onOpenChapter = { idx ->
                            val offset = if (activeRecord != null && activeRecord.lastChapterIndex == idx) activeRecord.lastOffset else 0
                            openChapter(idx, initialOffset = offset)
                        },
                        onDownloadAll = { enqueueDownloadBook(selected, catalog) }
                    )
                } else {
                    Column(
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        DiscoverySearchBox(
                            value = keywordOrUrl,
                            onValueChange = { keywordOrUrl = it },
                            placeholder = if (activeSourceType == BookSourceEntity.SOURCE_TYPE_COMIC)
                                "搜索全网漫画名，或粘贴目录链接…" else "搜索全网小说名、作者，或粘贴链接…",
                            searching = searching,
                            onSearch = { triggerSearch() }
                        )
                        val quickPhoneKeywords = if (activeSourceType == BookSourceEntity.SOURCE_TYPE_COMIC) {
                            BuiltinBookSources.COMIC_TEST_KEYWORDS
                        } else {
                            BuiltinBookSources.NOVEL_TEST_KEYWORDS
                        }
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(quickPhoneKeywords) { kw ->
                                FilterChip(
                                    selected = keywordOrUrl.equals(kw, ignoreCase = true),
                                    onClick = { triggerSearch(kw) },
                                    label = { Text(kw, style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }
                        Text(statusMsg, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                        if (trackingRecordsOfType.isNotEmpty()) {
                            OnlineTrackingStrip(
                                records = trackingRecordsOfType,
                                updates = chapterUpdates,
                                lang = mangaDexLang,
                                checking = checkingUpdates,
                                onCheck = ::checkSubscriptions,
                                onResume = { rec ->
                                    val src = savedSources.firstOrNull { it.id == rec.sourceId }
                                    openBookDetail(rec.toSearchResult(src), autoResumeRecord = rec)
                                },
                                onRemove = { rec -> readingStore.remove(rec.key) }
                            )
                        }

                        if (resultSourceCounts.size > 1) {
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                item {
                                    FilterChip(selected = filterSourceName == null, onClick = { filterSourceName = null }, label = { Text("全部 (${searchResults.size})") })
                                }
                                items(resultSourceCounts.entries.toList(), key = { it.key }) { (srcName, cnt) ->
                                    FilterChip(selected = filterSourceName == srcName, onClick = { filterSourceName = if (filterSourceName == srcName) null else srcName }, label = { Text("$srcName $cnt") })
                                }
                            }
                        }

                        if (filteredResults.isEmpty() && !searching) {
                            DiscoveryEmptyCard(
                                isComic = activeSourceType == BookSourceEntity.SOURCE_TYPE_COMIC,
                                sourceCount = enabledSourcesOfType.size,
                                onImportLegado = { showImportLegadoSheet = true }
                            )
                        } else {
                            LazyColumn(
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                contentPadding = PaddingValues(bottom = 24.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                items(filteredResults, key = { "${it.sourceId}_${it.bookUrl}" }) { book ->
                                    DiscoveryResultCard(
                                        book = book,
                                        selected = false,
                                        onClick = { openBookDetail(book) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // === Modal Sheet 1: Legado 3.0 One-Click Importer (URL / Paste JSON / Local File) ===
    if (showImportLegadoSheet) {
        var importUrl by remember { mutableStateOf("") }
        var importJsonText by remember { mutableStateOf("") }
        var importing by remember { mutableStateOf(false) }

        val jsonFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                importing = true
                scope.launch {
                    val raw = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    }
                    val parsed = LegadoRuleEngine.parseLegadoJson(raw)
                    if (parsed.sources.isNotEmpty()) {
                        database.bookSourceDao().upsertAll(parsed.sources)
                        showImportLegadoSheet = false
                        Toast.makeText(
                            context,
                            "已导入 ${parsed.sources.size} 个书源（小说 ${parsed.novelCount} · 漫画 ${parsed.comicCount}）",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(context, "未识别到有效的 Legado 书源 JSON", Toast.LENGTH_LONG).show()
                    }
                    importing = false
                }
            }
        }

        ModalBottomSheet(onDismissRequest = { if (!importing) showImportLegadoSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 6.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("导入 Legado（阅读 3.0）书源", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    text = "兼容 liufuyou/read 等标准 Legado JSON 书源合集，自动识别小说源 (type=0) 与漫画源 (type=2)，支持直接粘贴 GitHub 链接自动转为 Raw 源地址。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                // Method 1: Network URL
                OutlinedTextField(
                    value = importUrl,
                    onValueChange = { importUrl = it },
                    label = { Text("方式一：粘贴网络书源 JSON 链接") },
                    placeholder = { Text("https://raw.githubusercontent.com/.../source.json") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    enabled = importUrl.isNotBlank() && !importing,
                    onClick = {
                        importing = true
                        scope.launch {
                            val normalizedUrl = convertGithubBlobToRaw(importUrl.trim())
                            scraper.importLegadoFromUrl(normalizedUrl)
                                .onSuccess { res ->
                                    database.bookSourceDao().upsertAll(res.sources)
                                    showImportLegadoSheet = false
                                    Toast.makeText(
                                        context,
                                        "导入成功：小说源 ${res.novelCount} 个，漫画源 ${res.comicCount} 个",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                                .onFailure { err ->
                                    Toast.makeText(context, "网络导入失败：${err.message}", Toast.LENGTH_LONG).show()
                                }
                            importing = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.Link, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (importing) "正在拉取解析…" else "从网络链接导入")
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

                // Method 2: Paste JSON
                OutlinedTextField(
                    value = importJsonText,
                    onValueChange = { importJsonText = it },
                    label = { Text("方式二：直接粘贴 Legado JSON 文本") },
                    minLines = 3,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        enabled = importJsonText.isNotBlank() && !importing,
                        onClick = {
                            importing = true
                            scope.launch {
                                val res = LegadoRuleEngine.parseLegadoJson(importJsonText)
                                if (res.sources.isNotEmpty()) {
                                    database.bookSourceDao().upsertAll(res.sources)
                                    showImportLegadoSheet = false
                                    Toast.makeText(
                                        context,
                                        "已导入 ${res.sources.size} 个源（小说 ${res.novelCount} · 漫画 ${res.comicCount}）",
                                        Toast.LENGTH_LONG
                                    ).show()
                                } else {
                                    Toast.makeText(context, "JSON 中未找到有效书源", Toast.LENGTH_SHORT).show()
                                }
                                importing = false
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("导入粘贴文本") }

                    OutlinedButton(
                        enabled = !importing,
                        onClick = { jsonFilePicker.launch(arrayOf("application/json", "text/plain", "*/*")) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.FileOpen, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("选本地 .json")
                    }
                }

                TextButton(
                    onClick = {
                        showImportLegadoSheet = false
                        editingSource = null
                        showSourceEditorDialog = true
                    },
                    modifier = Modifier.align(Alignment.End)
                ) {
                    Icon(Icons.Rounded.Add, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("手动新建单个小说/漫画源")
                }
                Spacer(Modifier.height(10.dp))
            }
        }
    }

    // === Modal Sheet 2: Source Warehouse Manager ===
    if (showSourcesSheet) {
        var sourceFilterType by remember { mutableStateOf<Int?>(null) }
        var sourceQuery by remember { mutableStateOf("") }
        val visibleSources = remember(savedSources, sourceFilterType, sourceQuery) {
            val kw = sourceQuery.trim().lowercase()
            savedSources.filter { s ->
                val matchType = sourceFilterType == null || s.sourceType == sourceFilterType
                val matchQ = kw.isEmpty() || s.name.lowercase().contains(kw) || s.groupTag.lowercase().contains(kw) || s.baseUrl.lowercase().contains(kw)
                matchType && matchQ
            }
        }

        ModalBottomSheet(onDismissRequest = { showSourcesSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 18.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("书源仓库 (${savedSources.size})", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = {
                            scope.launch {
                                val builtins = BuiltinBookSources.all()
                                database.bookSourceDao().upsertAll(builtins)
                                Toast.makeText(context, "已恢复 ${builtins.size} 个内置小说与漫画推荐源", Toast.LENGTH_SHORT).show()
                            }
                        }) { Text("恢复内置源") }
                        TextButton(onClick = { showSourcesSheet = false; showImportLegadoSheet = true }) { Text("导入") }
                        TextButton(onClick = { showSourcesSheet = false; editingSource = null; showSourceEditorDialog = true }) { Text("＋ 添加") }
                    }
                }

                OutlinedTextField(
                    value = sourceQuery,
                    onValueChange = { sourceQuery = it },
                    placeholder = { Text("检索书源名、分组或域名…") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(selected = sourceFilterType == null, onClick = { sourceFilterType = null }, label = { Text("全部 ${savedSources.size}") })
                    FilterChip(selected = sourceFilterType == BookSourceEntity.SOURCE_TYPE_NOVEL, onClick = { sourceFilterType = BookSourceEntity.SOURCE_TYPE_NOVEL }, label = { Text("小说 $novelCount") })
                    FilterChip(selected = sourceFilterType == BookSourceEntity.SOURCE_TYPE_COMIC, onClick = { sourceFilterType = BookSourceEntity.SOURCE_TYPE_COMIC }, label = { Text("漫画 $comicCount") })
                    Spacer(Modifier.weight(1f))
                    OutlinedButton(
                        enabled = !healthChecking && visibleSources.isNotEmpty(),
                        onClick = {
                            healthChecking = true
                            healthProgressText = "正在测活 0/${visibleSources.size}…"
                            scope.launch {
                                scraper.validateSourcesBatch(visibleSources) { done, total, diag ->
                                    healthMap[diag.sourceId] = diag
                                    healthProgressText = "正在测活 $done/$total · ${diag.sourceName}"
                                }
                                val okCnt = visibleSources.count { healthMap[it.id]?.status == "ok" }
                                healthProgressText = "测活完成：$okCnt/${visibleSources.size} 可用"
                                healthChecking = false
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Rounded.HealthAndSafety, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (healthChecking) "检测中…" else "一键测活", style = MaterialTheme.typography.labelSmall)
                    }
                }

                val failedIds = visibleSources.filter { s ->
                    val st = healthMap[s.id]?.status
                    st == "error" || st == "timeout"
                }.map { it.id }

                if (healthProgressText.isNotBlank() || failedIds.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = healthProgressText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (failedIds.isNotEmpty() && !healthChecking) {
                            TextButton(onClick = {
                                scope.launch {
                                    failedIds.forEach { id -> database.bookSourceDao().setEnabled(id, false) }
                                    Toast.makeText(context, "已停用 ${failedIds.size} 个失效/超时书源", Toast.LENGTH_SHORT).show()
                                }
                            }) {
                                Text("停用失效源 (${failedIds.size})", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }

                LazyColumn(
                    modifier = Modifier.height(340.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 16.dp)
                ) {
                    items(visibleSources, key = { it.id }) { src ->
                        val diag = healthMap[src.id]
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(src.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = if (src.isComicSource) Color(0xFF8E3B6E).copy(alpha = 0.16f) else MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                        ) {
                                            Text(
                                                text = if (src.isComicSource) "漫画" else "小说",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (src.isComicSource) Color(0xFF8E3B6E) else MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                            )
                                        }
                                        if (diag != null) {
                                            val (badgeBg, badgeFg, badgeText) = when (diag.status) {
                                                "ok" -> Triple(Color(0xFF1D7A4C).copy(alpha = 0.16f), Color(0xFF1D7A4C), "可用 ${diag.latencyMs}ms")
                                                "empty" -> Triple(Color(0xFFB7791F).copy(alpha = 0.16f), Color(0xFFB7791F), "无结果")
                                                "timeout" -> Triple(Color(0xFFC53030).copy(alpha = 0.16f), Color(0xFFC53030), "超时")
                                                else -> Triple(Color(0xFFC53030).copy(alpha = 0.16f), Color(0xFFC53030), "异常")
                                            }
                                            Surface(shape = RoundedCornerShape(6.dp), color = badgeBg) {
                                                Text(badgeText, style = MaterialTheme.typography.labelSmall, color = badgeFg, modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp))
                                            }
                                        }
                                        if (src.usesJs) {
                                            Text("含JS", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                    Text(
                                        text = diag?.message?.takeIf { it.isNotBlank() } ?: src.baseUrl,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Switch(
                                    checked = src.enabled,
                                    onCheckedChange = { checked -> scope.launch { database.bookSourceDao().setEnabled(src.id, checked) } }
                                )
                                IconButton(onClick = { editingSource = src; showSourceEditorDialog = true }) {
                                    Icon(Icons.Rounded.Edit, "编辑", modifier = Modifier.size(18.dp))
                                }
                                IconButton(onClick = { scope.launch { database.bookSourceDao().delete(src) } }) {
                                    Icon(Icons.Rounded.DeleteOutline, "删除", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // === Dialog: Manual Source Editor (Novel or Comic) ===
    if (showSourceEditorDialog) {
        val target = editingSource
        var name by remember(target?.id) { mutableStateOf(target?.name.orEmpty()) }
        var baseUrl by remember(target?.id) { mutableStateOf(target?.baseUrl.orEmpty()) }
        var searchUrl by remember(target?.id) { mutableStateOf(target?.searchUrlTemplate.orEmpty()) }
        var listSel by remember(target?.id) { mutableStateOf(target?.searchResultSelector.orEmpty()) }
        var titleSel by remember(target?.id) { mutableStateOf(target?.titleSelector.orEmpty()) }
        var linkSel by remember(target?.id) { mutableStateOf(target?.linkSelector.orEmpty()) }
        val oldToc = LegadoRuleEngine.decodeTocRule4(target?.tocSelector.orEmpty())
        val (oldContent, nextContentRule) = LegadoRuleEngine.decodeContentRule(target?.contentSelector.orEmpty())
        var tocSel by remember(target?.id) { mutableStateOf(oldToc.listRule) }
        var contentSel by remember(target?.id) { mutableStateOf(oldContent) }
        var srcType by remember(target?.id) { mutableIntStateOf(target?.sourceType ?: activeSourceType) }
        var pickerField by remember { mutableStateOf<String?>(null) }
        var showTest by remember { mutableStateOf(false) }
        val customId = remember { "custom_${UUID.randomUUID().toString().take(8)}" }
        val draft = (target ?: BookSourceEntity(
            id = customId, name = "", baseUrl = "", searchUrlTemplate = "", searchResultSelector = "",
            titleSelector = "", linkSelector = "", tocSelector = "", contentSelector = ""
        )).copy(
            name = name.trim(),
            baseUrl = baseUrl.trim().trimEnd('/'),
            searchUrlTemplate = searchUrl.trim(),
            searchResultSelector = listSel.trim(),
            titleSelector = titleSel.trim(),
            linkSelector = linkSel.trim(),
            tocSelector = LegadoRuleEngine.encodeTocRule(tocSel, oldToc.nameRule, oldToc.urlRule, oldToc.nextTocUrlRule),
            contentSelector = LegadoRuleEngine.encodeContentRule(contentSel, nextContentRule),
            sourceType = srcType,
            updatedAt = System.currentTimeMillis(),
            usesJs = target?.usesJs == true || listOf(searchUrl, listSel, titleSel, linkSel, tocSel, contentSel)
                .any { LegadoJavaScript.parse(it) != null }
        )

        AlertDialog(
            onDismissRequest = { showSourceEditorDialog = false },
            title = { Text(if (target == null) "新建搜索源" else "编辑搜索源") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = srcType == BookSourceEntity.SOURCE_TYPE_NOVEL, onClick = { srcType = BookSourceEntity.SOURCE_TYPE_NOVEL }, label = { Text("小说源") })
                        FilterChip(selected = srcType == BookSourceEntity.SOURCE_TYPE_COMIC, onClick = { srcType = BookSourceEntity.SOURCE_TYPE_COMIC }, label = { Text("漫画源") })
                    }
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("源名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = baseUrl, onValueChange = { baseUrl = it }, label = { Text("站点域名 (https://...)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = searchUrl, onValueChange = { searchUrl = it }, label = { Text("搜索地址模板（可选，用 {{key}} 占位）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = listSel, onValueChange = { listSel = it }, label = { Text("结果列表规则（CSS / XPath / JSONPath）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = titleSel, onValueChange = { titleSel = it }, label = { Text("标题规则") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = linkSel, onValueChange = { linkSel = it }, label = { Text("详情链接规则") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = tocSel, onValueChange = { tocSel = it }, label = { Text("目录规则（留空自动启发式识别）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = contentSel, onValueChange = { contentSel = it }, label = { Text(if (srcType == BookSourceEntity.SOURCE_TYPE_COMIC) "漫画图片规则" else "正文规则") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    val pageUrl = baseUrl.trim().toHttpUrlOrNull()
                    LazyRow {
                        items(listOf("结果列表", "目录", "正文")) { field ->
                            TextButton(enabled = pageUrl != null, onClick = { pickerField = field }) { Text("点选$field") }
                        }
                    }
                    Row {
                        TextButton(enabled = pageUrl != null, onClick = { showTest = true }) { Text("测试书源") }
                        TextButton(enabled = pageUrl?.isHttps == true, onClick = { sourceLoginUrl = pageUrl }) { Text("登录或验证") }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = name.isNotBlank() && baseUrl.isNotBlank(),
                    onClick = {
                        scope.launch {
                            database.bookSourceDao().upsert(draft)
                            showSourceEditorDialog = false
                        }
                    }
                ) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showSourceEditorDialog = false }) { Text("取消") } }
        )
        pickerField?.let { field ->
            SourceElementPicker(scraper, baseUrl.trim(), onSelect = { element ->
                when (field) {
                    "结果列表" -> listSel = element.selector
                    "目录" -> tocSel = element.selector
                    else -> contentSel = element.selector
                }
                pickerField = null
            }, onDismiss = { pickerField = null })
        }
        if (showTest) SourceSearchTest(draft, scraper) { showTest = false }
    }
    sourceLoginUrl?.let { url -> SourceLoginDialog(url) { sourceLoginUrl = null } }
}

private fun convertGithubBlobToRaw(url: String): String {
    val re = Regex("""^https?://github\.com/([^/]+)/([^/]+)/blob/(.+)$""", RegexOption.IGNORE_CASE)
    val match = re.find(url) ?: return url
    val (owner, repo, path) = match.destructured
    return "https://raw.githubusercontent.com/$owner/$repo/$path"
}

@Composable
private fun DiscoveryModePill(label: String, selected: Boolean, onClick: () -> Unit) {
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
private fun DiscoverySearchBox(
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
private fun DiscoveryResultCard(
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
private fun OnlineTrackingStrip(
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
private fun DiscoveryDetailPane(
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
private fun DiscoveryEmptyCard(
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

/**
 * Full-screen Online Manga / Comic Chapter Viewer supporting:
 * - Webtoon vertical scroll mode (条漫竖滑)
 * - 120Hz Horizontal Swipe mode (日漫左右滑动翻页 + RTL toggle + 5x pinch zoom)
 * - Anti-hotlink Referer header injection for Coil
 */
@Composable
private fun OnlineComicChapterViewer(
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
    var pageIdx by remember(chapterTitle, imageUrls.size) {
        mutableIntStateOf(initialPageOffset.coerceIn(0, (imageUrls.size - 1).coerceAtLeast(0)))
    }
    val webtoonListState = rememberLazyListState(
        initialFirstVisibleItemIndex = initialPageOffset.coerceIn(0, (imageUrls.size - 1).coerceAtLeast(0))
    )
    var showHud by remember { mutableStateOf(true) }
    var scale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    val swipeAnimX = remember { Animatable(0f) }

    // Preload next 2 pages in Coil cache for instant page turns
    LaunchedEffect(pageIdx, webtoonListState.firstVisibleItemIndex, imageUrls) {
        if (imageUrls.isEmpty()) return@LaunchedEffect
        val current = if (webtoonMode) webtoonListState.firstVisibleItemIndex else pageIdx
        val clamped = current.coerceIn(0, imageUrls.lastIndex)
        if (clamped != pageIdx && webtoonMode) pageIdx = clamped
        onPageChanged(clamped)
        for (ahead in 1..2) {
            val nextUrl = imageUrls.getOrNull(clamped + ahead) ?: break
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
                LazyColumn(
                    state = webtoonListState,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) { detectTapGestures(onTap = { showHud = !showHud }) },
                    contentPadding = PaddingValues(top = 64.dp, bottom = 84.dp)
                ) {
                    itemsIndexed(imageUrls) { idx, url ->
                        AsyncImage(
                            imageLoader = loader,
                            model = ImageRequest.Builder(context)
                                .data(url)
                                .addHeader("Referer", referer)
                                .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/128.0.0.0 Mobile Safari/537.36")
                                .crossfade(false)
                                .build(),
                            contentDescription = "第 ${idx + 1} 页",
                            contentScale = ContentScale.FillWidth,
                            modifier = Modifier.fillMaxWidth()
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
                    AsyncImage(
                        imageLoader = loader,
                        model = ImageRequest.Builder(context)
                            .data(imageUrls[safeIdx])
                            .addHeader("Referer", referer)
                            .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/128.0.0.0 Mobile Safari/537.36")
                            .crossfade(false)
                            .build(),
                        contentDescription = "第 ${safeIdx + 1} 页",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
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
                        onClick = { webtoonMode = !webtoonMode },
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
