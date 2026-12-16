package com.myreader.feature.reader.scraper

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Storage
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import com.myreader.feature.reader.trackReaderPosition
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WebNovelScreen(
    database: MyReaderDatabase,
    libraryManager: LocalLibraryManager,
    taskManager: BackgroundTaskManager,
    isPrimaryTab: Boolean = false,
    isExpandedScreen: Boolean = false,
    onBookDownloaded: (LibraryItemEntity) -> Unit,
    resumeRequestKey: String? = null,
    onResumeRequestConsumed: () -> Unit = {},
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val skin = LocalSkinConfig.current
    val focus = LocalFocusManager.current
    val bottomInset = if (isPrimaryTab && (!isExpandedScreen || LocalConfiguration.current.screenHeightDp < 480)) 84.dp else 0.dp
    val resultsState = rememberLazyListState()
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
    val enabledSourcesOfType = remember(sourcesOfType) { sourcesOfType.filter { it.enabled && it.baseUrl.isNotBlank() } }
    val novelCount = remember(savedSources) { savedSources.count { !it.isComicSource } }
    val comicCount = remember(savedSources) { savedSources.count { it.isComicSource } }
    val trackingRecordsOfType = remember(readingRecords, activeSourceType) {
        readingRecords.filter { it.sourceType == activeSourceType }
    }

    var keywordOrUrl by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var searchSourceId by remember { mutableStateOf<String?>(null) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var searchReport by remember { mutableStateOf<MultiSourceSearchReport?>(null) }
    var sourceTotal by remember { mutableIntStateOf(0) }
    val searchResults = searchReport?.results.orEmpty()
    var catalogMessage by remember { mutableStateOf<String?>(null) }
    var chapterError by remember { mutableStateOf<String?>(null) }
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
    var cachedReaderOnly by remember { mutableStateOf(false) }
    var activeInitialPageOffset by remember { mutableIntStateOf(0) }
    var comicPage by remember { mutableIntStateOf(0) }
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

    fun leaveReader() {
        chapterJob?.cancel()
        activeChapterIdx = -1
        cachedReaderOnly = false
        chapterMedia = null
        chapterLoading = false
        chapterError = null
        showReaderTocSheet = false
        showNovelTypoBar = false
    }

    fun leaveBook() {
        leaveReader()
        catalogJob?.cancel()
        activeBook = null
        catalog = emptyList()
        catalogLoading = false
        catalogMessage = null
    }

    fun clearSearch() {
        searchJob?.cancel()
        searching = false
        searchReport = null
        searchError = null
        searchQuery = ""
        searchSourceId = null
        filterSourceName = null
    }

    fun changeType(type: Int) {
        if (type == activeSourceType) return
        focus.clearFocus()
        leaveBook()
        clearSearch()
        keywordOrUrl = ""
        activeSourceType = type
        scope.launch { resultsState.scrollToItem(0) }
    }

    BackHandler(enabled = activeChapterIdx >= 0 || activeBook != null || searchQuery.isNotEmpty()) {
        when {
            activeChapterIdx >= 0 -> leaveReader()
            activeBook != null -> leaveBook()
            else -> clearSearch()
        }
    }

    // Source edits invalidate both a running request and its source filters.
    LaunchedEffect(savedSources) {
        if (searchQuery.isNotEmpty()) clearSearch()
    }

    val filteredResults = remember(searchResults, filterSourceName) {
        if (filterSourceName == null) searchResults
        else searchResults.filter { it.sourceName == filterSourceName }
    }

    val resultSourceCounts = remember(searchResults) {
        searchResults.groupingBy { it.sourceName }.eachCount()
    }

    fun openChapter(
        index: Int,
        initialOffset: Int = 0,
        overrideQuality: String? = null,
        cachedOnly: Boolean = cachedReaderOnly
    ) {
        val chap = catalog.getOrNull(index) ?: return
        val book = activeBook ?: return
        val quality = overrideQuality ?: mangaDexQuality
        cachedReaderOnly = cachedOnly
        activeChapterIdx = index
        activeInitialPageOffset = initialOffset.coerceAtLeast(0)
        comicPage = activeInitialPageOffset
        chapterLoading = true
        chapterMedia = null
        chapterError = null
        chapterJob?.cancel()
        chapterJob = scope.launch {
            try {
                val media = chapterCache.cached(book, chap.url, quality)
                    ?: if (cachedOnly) error("这一章未完成缓存。返回目录后可选择联网补齐，原续读位置不会改变。")
                    else scraper.fetchChapterMedia(chap.url, book.sourceRule, mangaDexQuality = quality).getOrThrow()
                ensureActive()
                if (book.isComic || media.isComic) {
                    check(media.imageUrls.isNotEmpty()) { "没有可显示的图片，请尝试其他章节或书源" }
                } else {
                    check(media.text.isNotBlank()) { "正文为空，请尝试其他章节或书源" }
                }
                chapterMedia = media
            } catch (e: Exception) {
                ensureActive()
                chapterError = e.message?.take(140) ?: "请检查网络或更换书源"
            } finally {
                if (isActive) chapterLoading = false
            }
        }
    }

    fun openBookDetail(
        book: ScrapedSearchResult,
        autoResumeRecord: OnlineReadingRecord? = null,
        overrideLang: String? = null
    ) {
        focus.clearFocus()
        val resolvedRule = book.sourceRule ?: savedSources.firstOrNull { it.id == book.sourceId }
            ?: if (book.isComic) DiscoveryLinks.direct(book.bookUrl, savedSources, book.sourceType)?.sourceRule else null
        val resolvedBook = if (resolvedRule != null && book.sourceRule == null) book.copy(sourceRule = resolvedRule) else book
        leaveBook()
        activeBook = resolvedBook
        catalogLoading = true
        val chosenLang = overrideLang ?: mangaDexLang
        catalogJob = scope.launch {
            val recordKey = autoResumeRecord?.key
                ?: OnlineReadingStore.buildKey(resolvedBook.sourceId, resolvedBook.bookUrl)
            val offline = chapterCache.savedCatalog(recordKey, chosenLang)
            val resumeUrl = autoResumeRecord?.lastChapterUrl.orEmpty()
            val savedIndex = offline.indexOfFirst { resumeUrl.isNotBlank() && it.url == resumeUrl }
            if (autoResumeRecord != null && savedIndex >= 0 &&
                chapterCache.cached(resolvedBook, resumeUrl, mangaDexQuality) != null
            ) {
                ensureActive()
                catalog = offline
                catalogLoading = false
                catalogMessage = "已打开本机离线目录，可手动刷新书源"
                openChapter(savedIndex, autoResumeRecord.lastOffset, cachedOnly = true)
                return@launch
            }
            val fetched = try {
                scraper.fetchCatalog(resolvedBook.bookUrl, resolvedBook.sourceRule, mangaDexLang = chosenLang)
            } catch (e: Exception) {
                Result.failure(e)
            }
            ensureActive()
            val online = fetched.getOrNull().orEmpty()
            val chapters = online.ifEmpty { offline }
            ensureActive()
            catalog = chapters
            catalogLoading = false
            catalogMessage = when {
                chapters.isEmpty() -> fetched.exceptionOrNull()?.message?.take(160) ?: "没有找到章节，请检查作品链接或切换书源"
                online.isEmpty() -> "正在使用离线目录，未缓存的章节需要联网"
                else -> null
            }
            if (autoResumeRecord != null && chapters.isNotEmpty() && autoResumeRecord.lastChapterUrl.isNotBlank()) {
                val index = chapters.indexOfFirst { it.url == autoResumeRecord.lastChapterUrl }
                if (index >= 0) openChapter(index, autoResumeRecord.lastOffset, cachedOnly = online.isEmpty())
                else catalogMessage = "原章节不在当前目录中，请选择章节；未改动已保存位置"
            }
        }
    }

    LaunchedEffect(resumeRequestKey) {
        val key = resumeRequestKey ?: return@LaunchedEffect
        val record = readingStore.records.value.firstOrNull { it.key == key }
        if (record != null) {
            val source = savedSources.firstOrNull { it.id == record.sourceId }
                ?: withContext(Dispatchers.IO) {
                    database.bookSourceDao().observeAll().catch { emit(emptyList()) }.first()
                        .firstOrNull { it.id == record.sourceId }
                }
            activeSourceType = record.sourceType
            openBookDetail(record.toSearchResult(source), record)
        }
        onResumeRequestConsumed()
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

    fun isUnmeteredWiFi(): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = manager.getNetworkCapabilities(manager.activeNetwork ?: return false) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    fun cacheIndices(
        book: ScrapedSearchResult, chapters: List<ScrapedChapter>, record: OnlineReadingRecord, indices: List<Int>,
        prepare: Boolean = false, autoWiFi: Boolean = false
    ) {
        val lang = mangaDexLang
        val quality = mangaDexQuality
        taskManager.enqueue(title = "离线缓存：《${book.title}》", kind = TaskKind.IMPORT_LIBRARY) { reporter ->
            val count = chapterCache.cacheSelected(record, book, chapters, lang, quality, scraper, indices,
                budget = if (prepare) OfflinePreparationBudget() else null,
                mayFetch = if (autoWiFi) ::isUnmeteredWiFi else null) { done, total, title ->
                reporter.update(done.toFloat() / total.coerceAtLeast(1), "$done/$total · $title")
            }
            "已确认 $count 章可离线阅读"
        }
    }

    fun triggerSearch(query: String = keywordOrUrl, sourceId: String? = null) {
        val q = query.trim()
        if (q.isEmpty()) return
        focus.clearFocus()
        leaveBook()
        clearSearch()
        keywordOrUrl = q
        scope.launch { resultsState.scrollToItem(0) }
        if (isDiscoveryLink(q)) {
            val direct = DiscoveryLinks.direct(q, savedSources, activeSourceType)
            if (direct == null) {
                searchQuery = q
                searchError = "无效的作品链接，请粘贴完整的 HTTP 或 HTTPS 地址"
                return
            }
            activeSourceType = direct.sourceType
            openBookDetail(direct)
            return
        }

        searchQuery = q
        searchSourceId = sourceId
        val sources = enabledSourcesOfType.filter { sourceId == null || it.id == sourceId }
        sourceTotal = sources.size
        if (sources.isEmpty()) {
            searchError = "没有可用的书源，请在书源管理中启用或导入"
            return
        }
        searching = true
        searchJob = scope.launch {
            suspend fun publish(report: MultiSourceSearchReport) {
                currentCoroutineContext().ensureActive()
                searchReport = report
            }
            try {
                val finalReport = scraper.searchMultipleSources(sources, q, onProgress = { report -> publish(report) })
                publish(finalReport)
                if (sourceId != null && activeBook == null) {
                    finalReport.results.singleOrNull { it.title == q }?.let { openBookDetail(it) }
                }
            } catch (e: Exception) {
                ensureActive()
                searchError = e.message?.take(140) ?: "网络异常，请稍后重试"
            } finally {
                if (isActive) searching = false
            }
        }
    }

    fun enqueueDownloadBook(book: ScrapedSearchResult, chapters: List<ScrapedChapter>, range: IntRange) {
        if (range.isEmpty() || range.first < 1 || range.last > chapters.size || range.last - range.first >= book.offlineLimit) return
        val targetChaps = chapters.subList(range.first - 1, range.last).toList()
        val unit = if (book.isComic) "话" else "章"
        val title = "${book.title} · 第${range.first}–${range.last}$unit"
        if (book.isComic) {
            taskManager.enqueue(
                title = "下载漫画《$title》(${targetChaps.size} 话)",
                kind = TaskKind.IMPORT_LIBRARY,
                initialDetail = "正在抓取漫画图片并打包 .cbz"
            ) { reporter ->
                val id = UUID.randomUUID().toString()
                val outFile = File(libraryManager.libraryDir, "$id.cbz")
                scraper.downloadComicToCbz(title, targetChaps, outFile, book.sourceRule) { done, total, detail ->
                    reporter.update(done.toFloat() / total.coerceAtLeast(1), detail)
                }.getOrThrow()
                val entity = libraryManager.registerLocalFile(
                    file = outFile,
                    title = title,
                    mediaType = MediaType.COMIC,
                    folderTag = "漫画订阅",
                    id = id
                )
                withContext(Dispatchers.Main) { onBookDownloaded(entity) }
                "已打包漫画《$title》(.cbz) 存入书库"
            }
            Toast.makeText(context, "已加入后台漫画打包任务，可自由切页", Toast.LENGTH_SHORT).show()
        } else {
            taskManager.enqueue(
                title = "缓存小说《$title》(${targetChaps.size} 章)",
                kind = TaskKind.IMPORT_LIBRARY,
                initialDetail = "正在抓取正文生成本地 TXT"
            ) { reporter ->
                val id = UUID.randomUUID().toString()
                val outFile = File(libraryManager.libraryDir, "$id.txt")
                scraper.downloadBookToTxt(title, targetChaps, outFile, book.sourceRule) { done, total, current ->
                    reporter.update(done.toFloat() / total.coerceAtLeast(1), "$done/$total · $current")
                }.getOrThrow()
                val entity = libraryManager.registerLocalFile(
                    file = outFile,
                    title = title,
                    mediaType = MediaType.TEXT,
                    folderTag = "网文下载",
                    id = id
                )
                withContext(Dispatchers.Main) { onBookDownloaded(entity) }
                "已缓存小说《$title》存入书库"
            }
            Toast.makeText(context, "已加入后台小说缓存任务，可自由切页", Toast.LENGTH_SHORT).show()
        }
    }

    // === Full-Screen Inline Chapter Reader (Novel OR Online Comic!) ===
    if (activeChapterIdx >= 0 && activeBook != null) {
        val currentChap = catalog.getOrNull(activeChapterIdx)
        val book = activeBook!!
        val request = chapterJob
        val readingChapter = activeChapterIdx
        val chapterCount = catalog.size
        val comic = book.isComic || chapterMedia?.isComic == true
        val novelScrollState = key(request) { rememberScrollState(activeInitialPageOffset) }
        val position = remember(request) { mutableIntStateOf(activeInitialPageOffset) }
        if (chapterMedia != null && currentChap != null) {
            LaunchedEffect(request) {
                trackReaderPosition({ if (comic) position.intValue else novelScrollState.value }) { offset ->
                    withContext(Dispatchers.IO) {
                        if (chapterJob == request) {
                            readingStore.saveProgress(book, readingChapter, currentChap.title, currentChap.url, chapterCount, offset)
                        }
                    }
                }
            }
        }
        val isMangaDexBook = book.bookUrl.contains("api.mangadex.org", ignoreCase = true) ||
            currentChap?.url?.contains("api.mangadex.org", ignoreCase = true) == true
        if (comic) {
            val loader = remember(book.sourceRule) { scraper.comicImageLoader(context, book.sourceRule) }
            DisposableEffect(loader) { onDispose { loader.shutdown() } }
            Box(Modifier.fillMaxSize().navigationBarsPadding().padding(bottom = bottomInset)) {
                OnlineComicChapterViewer(
                    loader = loader,
                    bookTitle = book.title,
                    chapterTitle = currentChap?.title ?: "漫画阅读",
                    chapterIndex = activeChapterIdx,
                    totalChapters = catalog.size,
                    initialPageOffset = activeInitialPageOffset,
                    loading = chapterLoading,
                    error = chapterError,
                    onRetry = { openChapter(readingChapter, activeInitialPageOffset) },
                    imageUrls = chapterMedia?.imageUrls.orEmpty(),
                    referer = chapterMedia?.referer ?: currentChap?.url.orEmpty(),
                    isMangaDex = isMangaDexBook,
                    mangaDexQuality = mangaDexQuality,
                    onToggleQuality = {
                        val nextQ = if (mangaDexQuality == "data") "data-saver" else "data"
                        mangaDexQuality = nextQ
                        runCatching { discoveryPrefs.edit().putString("mangadex_quality", nextQ).apply() }
                        openChapter(activeChapterIdx, initialOffset = comicPage, overrideQuality = nextQ)
                    },
                    onPageChanged = { page ->
                        if (chapterJob == request) {
                            position.intValue = page
                            comicPage = page
                        }
                    },
                    onOpenToc = { showReaderTocSheet = true },
                    onPrevChapter = {
                        if (chapterJob == request && activeChapterIdx == readingChapter) {
                            if (readingChapter > 0) openChapter(readingChapter - 1)
                            else Toast.makeText(context, "已是第一话", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onNextChapter = {
                        if (chapterJob == request && activeChapterIdx == readingChapter) {
                            if (readingChapter < catalog.lastIndex) openChapter(readingChapter + 1)
                            else Toast.makeText(context, "已是最新一话", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onBack = ::leaveReader
                )
            }
        } else {
            val novelSwipeAnimX = remember(request) { Animatable(0f) }
            SkinBackgroundScaffold(skin = skin, isReadingSurface = true) {
                androidx.compose.foundation.layout.BoxWithConstraints(
                    Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(bottom = bottomInset)
                ) {
                    val showCatalog = maxWidth >= 780.dp
                    val showResults = maxWidth >= 1050.dp && filteredResults.isNotEmpty()
                    Row(Modifier.fillMaxSize()) {
                        if (showResults) {
                            LazyColumn(Modifier.width(248.dp).fillMaxHeight(),
                                contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                item { Text("搜索结果 · ${filteredResults.size}", style = MaterialTheme.typography.titleSmall) }
                                items(filteredResults) { result ->
                                    Surface(
                                        onClick = {
                                            if (result.bookUrl != book.bookUrl || result.sourceId != book.sourceId) {
                                                chapterJob?.cancel()
                                                activeChapterIdx = -1
                                                chapterMedia = null
                                                showReaderTocSheet = false
                                                openBookDetail(result)
                                            }
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        color = if (result.bookUrl == book.bookUrl && result.sourceId == book.sourceId)
                                            MaterialTheme.colorScheme.surfaceVariant else Color.Transparent
                                    ) {
                                        Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                            Text(result.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                            Text(result.sourceName, style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                            }
                        }
                        if (showCatalog) {
                            val toc = rememberLazyListState(activeChapterIdx.coerceAtLeast(0))
                            LaunchedEffect(activeChapterIdx) {
                                if (toc.layoutInfo.visibleItemsInfo.none { it.index == activeChapterIdx })
                                    toc.scrollToItem(activeChapterIdx.coerceAtLeast(0))
                            }
                            Column(Modifier.width(218.dp).fillMaxHeight().padding(horizontal = 10.dp)) {
                                Text("目录 · ${catalog.size} 章", Modifier.padding(12.dp), style = MaterialTheme.typography.titleSmall)
                                LazyColumn(state = toc) {
                                    itemsIndexed(catalog) { idx, chapter ->
                                        Surface(
                                            onClick = { if (idx != activeChapterIdx) openChapter(idx) }, shape = RoundedCornerShape(10.dp),
                                            color = if (idx == activeChapterIdx) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
                                        ) {
                                            Text(chapter.title, Modifier.fillMaxWidth().padding(12.dp),
                                                style = MaterialTheme.typography.bodyMedium,
                                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                }
                            }
                        }
                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                IconButton(onClick = ::leaveReader) {
                                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回目录")
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(currentChap?.title ?: book.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${book.title} · 第 ${activeChapterIdx + 1}/${catalog.size.coerceAtLeast(1)} 章 · ${book.sourceName}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                IconButton(onClick = { showNovelTypoBar = !showNovelTypoBar }) {
                                    Icon(Icons.Rounded.TextFields, "字号与行距")
                                }
                                if (!showCatalog) IconButton(onClick = { showReaderTocSheet = true }) {
                                    Icon(Icons.AutoMirrored.Rounded.FormatListBulleted, "目录")
                                }
                            }
                            AnimatedVisibility(visible = showNovelTypoBar) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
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
                            } else if (chapterError != null) {
                                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("本章加载失败", style = MaterialTheme.typography.titleMedium)
                                    Text(chapterError.orEmpty(), color = MaterialTheme.colorScheme.error)
                                    Button(onClick = { openChapter(readingChapter, activeInitialPageOffset) }) { Text("重试") }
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
                                                    if (chapterJob != request || activeChapterIdx != readingChapter) return@launch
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
                                        .padding(horizontal = if (showCatalog) 28.dp else if (isExpandedScreen) 52.dp else 22.dp, vertical = 20.dp)
                                ) {
                                    Text(
                                        text = chapterMedia?.text.orEmpty().ifBlank { "（本章正文为空，可切换书源重试）" },
                                        fontSize = novelFontSizeSp.sp,
                                        lineHeight = (novelFontSizeSp * novelLineHeightMult).sp,
                                        color = MaterialTheme.colorScheme.onBackground
                                    )
                                    Spacer(Modifier.height(28.dp))
                                }
                            }
                            ChapterControls(
                                comic = false, index = readingChapter, count = chapterCount,
                                onPrevious = { openChapter(readingChapter - 1) },
                                onCatalog = { showReaderTocSheet = true },
                                onNext = { openChapter(readingChapter + 1) }
                            )
                        }
                    }
                }
            }
        }
        var showReaderRange by remember(request) { mutableStateOf(false) }
        if (showReaderRange) {
            OfflineRangeDialog(book, catalog, readingChapter + 1,
                onDismiss = { showReaderRange = false },
                onConfirm = { range ->
                    showReaderRange = false
                    enqueueDownloadBook(book, catalog, range)
                })
        }
        if (showReaderTocSheet) {
            ModalBottomSheet(onDismissRequest = { showReaderTocSheet = false }) {
                Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${book.title} · 目录 (${catalog.size})", Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        TextButton(onClick = { showReaderTocSheet = false; showReaderRange = true }) {
                            Text("离线保存")
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    LazyColumn(state = rememberLazyListState(activeChapterIdx.coerceAtLeast(0)), modifier = Modifier.height(420.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        itemsIndexed(catalog) { idx, chap ->
                            val isCurrent = idx == activeChapterIdx
                            Surface(
                                onClick = { showReaderTocSheet = false; if (!isCurrent) openChapter(idx) },
                                shape = RoundedCornerShape(10.dp),
                                color = if (isCurrent) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "${idx + 1} · ${chap.title}",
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

    SkinBackgroundScaffold(skin = skin) {
        androidx.compose.foundation.layout.BoxWithConstraints(
            Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(bottom = bottomInset)
        ) {
            val split = isExpandedScreen && maxWidth >= 740.dp
            val selected = activeBook
            val comic = activeSourceType == BookSourceEntity.SOURCE_TYPE_COMIC
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (split || selected == null) {
                    Column(
                        Modifier.fillMaxWidth(if (split) 0.44f else 1f).fillMaxHeight().padding(horizontal = 12.dp)
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            if (!isPrimaryTab) {
                                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回") }
                            }
                            DiscoveryModePill("小说", !comic) { changeType(BookSourceEntity.SOURCE_TYPE_NOVEL) }
                            DiscoveryModePill("漫画", comic) { changeType(BookSourceEntity.SOURCE_TYPE_COMIC) }
                            Spacer(Modifier.weight(1f))
                            IconButton(onClick = { showImportLegadoSheet = true }) {
                                Icon(Icons.Rounded.CloudDownload, "导入书源")
                            }
                            IconButton(onClick = { showSourcesSheet = true }) {
                                Icon(Icons.Rounded.Storage, "管理书源")
                            }
                        }
                        DiscoverySearchBox(
                            value = keywordOrUrl,
                            onValueChange = {
                                keywordOrUrl = it
                                if (it.trim() != searchQuery) clearSearch()
                            },
                            placeholder = if (comic) "漫画名或作品链接" else "书名、作者或作品链接",
                            searching = searching,
                            onSearch = { triggerSearch() }
                        )
                        LazyColumn(
                            state = resultsState, modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            if (searchQuery.isNotEmpty()) {
                                item {
                                    SearchFeedback(
                                        searchQuery, searching, searchReport, sourceTotal, searchError,
                                        onRetry = { triggerSearch(searchQuery, searchSourceId) },
                                        onClose = { clearSearch() },
                                        onSources = { showSourcesSheet = true }
                                    )
                                }
                                if (resultSourceCounts.size > 1) {
                                    item {
                                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            item {
                                                FilterChip(selected = filterSourceName == null, onClick = { filterSourceName = null },
                                                    label = { Text("全部 ${searchResults.size}") })
                                            }
                                            items(resultSourceCounts.entries.toList()) { (name, count) ->
                                                FilterChip(selected = filterSourceName == name,
                                                    onClick = { filterSourceName = if (filterSourceName == name) null else name },
                                                    label = { Text("${name.substringBefore("（")} $count") })
                                            }
                                        }
                                    }
                                }
                                items(filteredResults, key = { "${it.sourceId.length}:${it.sourceId}${it.bookUrl}" }) { book ->
                                    DiscoveryResultCard(book,
                                        selected = selected != null && selected.bookUrl == book.bookUrl && selected.sourceId == book.sourceId,
                                        onClick = { openBookDetail(book) })
                                }
                            }
                            if (searchQuery.isEmpty() || (!searching && searchResults.isEmpty())) {
                                if (trackingRecordsOfType.isNotEmpty()) {
                                    item {
                                        OnlineTrackingStrip(
                                            trackingRecordsOfType, chapterUpdates, mangaDexLang, checkingUpdates,
                                            onCheck = ::checkSubscriptions,
                                            onResume = { rec ->
                                                val src = savedSources.firstOrNull { it.id == rec.sourceId }
                                                openBookDetail(rec.toSearchResult(src), rec)
                                            },
                                            onRemove = { rec -> scope.launch(Dispatchers.IO) { readingStore.remove(rec.key) } }
                                        )
                                    }
                                }
                                item {
                                    DiscoveryRecommendations(
                                        comic, enabledSourcesOfType, onSearch = ::triggerSearch,
                                        onManage = { showSourcesSheet = true },
                                        onImport = { showImportLegadoSheet = true }
                                    )
                                }
                            }
                        }
                    }
                }
                if (selected != null) {
                    val record = remember(readingRecords, selected) { readingStore.find(selected.sourceId, selected.bookUrl) }
                    Surface(Modifier.weight(1f).fillMaxHeight(), shape = RoundedCornerShape(18.dp)) {
                        key(selected.sourceId, selected.bookUrl, mangaDexLang) {
                            val revision by chapterCache.cacheRevision.collectAsState()
                            var cached by remember(catalog, mangaDexQuality) { mutableStateOf<Set<Int>?>(null) }
                            val autoKey = record?.takeIf { it.isFavorite }?.let { "offline_auto_wifi:${it.key}" }
                            var autoWiFi by remember(autoKey) { mutableStateOf(autoKey != null && discoveryPrefs.getBoolean(autoKey, false)) }
                            var autoPrepared by remember(autoKey) { mutableStateOf(false) }
                            LaunchedEffect(autoWiFi, cached, record?.key, catalog) {
                                val checked = cached
                                if (!autoWiFi || autoPrepared || record == null || checked == null || !isUnmeteredWiFi()) return@LaunchedEffect
                                val indices = planOfflinePreparation(catalog, record.lastChapterUrl, checked)?.missingInBatch.orEmpty()
                                if (indices.isNotEmpty()) {
                                    autoPrepared = true
                                    cacheIndices(selected, catalog, record, indices, prepare = true, autoWiFi = true)
                                }
                            }
                            LaunchedEffect(revision, catalog, mangaDexQuality) {
                                if (revision > 0) kotlinx.coroutines.delay(300L)
                                cached = chapterCache.cachedIndices(selected, catalog, mangaDexQuality)
                            }
                            DiscoveryDetailPane(
                                book = selected,
                                catalog = catalog,
                                loading = catalogLoading,
                                columns = if (split) 2 else 1,
                                message = catalogMessage,
                                onRetry = { openBookDetail(selected) },
                                savedRecord = record,
                                readingAnchors = record?.let { readingStore.anchors(it.key) }.orEmpty(),
                                onRestoreAnchor = { anchor ->
                                    record?.let { openBookDetail(selected, anchor.restoreRequest(it)) }
                                },
                                mangaDexLang = mangaDexLang,
                                onSelectMangaDexLang = { lang ->
                                    mangaDexLang = lang
                                    runCatching { discoveryPrefs.edit().putString("mangadex_lang", lang).apply() }
                                    openBookDetail(selected, overrideLang = lang)
                                },
                                onToggleFavorite = { toggleSubscription(selected) },
                                pendingUpdates = record?.let { chapterUpdates[OnlineChapterCache.updateKey(it.key, mangaDexLang)]?.pending } ?: 0,
                                cached = cached.orEmpty(),
                                cacheChecked = cached != null,
                                onCacheRange = record?.takeIf { it.isFavorite }?.let { rec ->
                                    { range -> cacheIndices(selected, catalog, rec, range.map { it - 1 }) }
                                },
                                onPrepareOffline = record?.takeIf { it.isFavorite }?.let { rec ->
                                    { indices -> cacheIndices(selected, catalog, rec, indices, prepare = true) }
                                },
                                autoPrepareWiFi = autoWiFi,
                                onAutoPrepareWiFi = autoKey?.let { preference ->
                                    { enabled ->
                                        autoWiFi = enabled
                                        if (!enabled) autoPrepared = false
                                        discoveryPrefs.edit().putBoolean(preference, enabled).apply()
                                    }
                                },
                                onOpenOffline = { idx ->
                                    val offset = record?.takeIf { it.lastChapterUrl == catalog.getOrNull(idx)?.url }?.lastOffset ?: 0
                                    openChapter(idx, offset, cachedOnly = true)
                                },
                                onCacheLatest = record?.takeIf { it.isFavorite }?.let { rec ->
                                    { cacheLatest(selected, catalog, rec) }
                                },
                                onBack = ::leaveBook,
                                onOpenChapter = { idx ->
                                    val offset = record?.takeIf { it.lastChapterUrl == catalog.getOrNull(idx)?.url }?.lastOffset ?: 0
                                    openChapter(idx, offset)
                                },
                                onDownload = { range -> enqueueDownloadBook(selected, catalog, range) }
                            )
                        }
                    }
                } else if (split) {
                    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(if (comic) Icons.Rounded.Collections else Icons.AutoMirrored.Rounded.MenuBook,
                                null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
                            Text("选择作品查看目录", style = MaterialTheme.typography.titleMedium)
                            Text("支持在线阅读、追更和离线保存", style = MaterialTheme.typography.bodySmall)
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
        var sourceFilterType by remember { mutableStateOf<Int?>(activeSourceType) }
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
                Column(Modifier.fillMaxWidth()) {
                    Text("书源仓库", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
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

                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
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

