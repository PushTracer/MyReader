package com.myreader.feature.bookshelf

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.request.ImageRequest
import com.myreader.core.cloud.GitHubSyncManager
import com.myreader.core.lan.LanCatalogItem
import com.myreader.core.lan.LanHandoffItem
import com.myreader.core.lan.LanSyncClient
import com.myreader.core.lan.LanSyncServer
import com.myreader.core.lan.SavedLanRepository
import com.myreader.core.storage.BundledDemoLibrary
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import com.myreader.core.tasks.BackgroundTaskManager
import com.myreader.core.tasks.TaskKind
import java.io.File
import com.myreader.feature.reader.scraper.OnlineReadingRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Hoisted bookshelf navigation, filter, cover-privacy, remote catalog cache, and scroll state.
 * Kept alive above reader routes in `MyReaderApp` so exiting a remote PC video or document
 * returns the user to the exact repository, folder, filter, and scroll position.
 */
@Stable
class BookshelfViewState(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("myreader_bookshelf_ui", Context.MODE_PRIVATE)

    var selectedRepoUrl by mutableStateOf<String?>(null)
    var selectedRepoDeviceId by mutableStateOf<String?>(null)
    private val locations = mutableMapOf<String, ShelfLocation>()
    internal fun location(key: String) = locations.getOrPut(key) { ShelfLocation() }
    internal var density by mutableStateOf(
        runCatching { ShelfDensity.valueOf(prefs.getString("density", null).orEmpty()) }
            .getOrDefault(ShelfDensity.STANDARD)
    )
        private set
    internal var showRecommendations by mutableStateOf(
        runCatching { prefs.getBoolean("recommendations", true) }.getOrDefault(true)
    )
        private set
    internal var dismissedHandoffKey by mutableStateOf<String?>(null)

    internal fun changeDensity(value: ShelfDensity) {
        density = value
        runCatching { prefs.edit().putString("density", value.name).apply() }
    }

    internal fun toggleRecommendations() {
        showRecommendations = !showRecommendations
        runCatching { prefs.edit().putBoolean("recommendations", showRecommendations).apply() }
    }

    var listMode by mutableStateOf(runCatching { prefs.getBoolean("list_mode", false) }.getOrDefault(false))
        private set
    var hideCovers by mutableStateOf(runCatching { prefs.getBoolean("hide_covers", false) }.getOrDefault(false))
        private set
    var showFolderSidebar by mutableStateOf(
        runCatching { prefs.getBoolean("show_folder_sidebar", true) }.getOrDefault(true)
    )
        private set

    val remoteCatalogCache = mutableStateMapOf<String, List<LanCatalogItem>>()


    fun toggleListMode() {
        listMode = !listMode
        runCatching { prefs.edit().putBoolean("list_mode", listMode).apply() }
    }

    fun toggleHideCovers() {
        hideCovers = !hideCovers
        runCatching { prefs.edit().putBoolean("hide_covers", hideCovers).apply() }
    }

    fun toggleFolderSidebar() {
        showFolderSidebar = !showFolderSidebar
        runCatching { prefs.edit().putBoolean("show_folder_sidebar", showFolderSidebar).apply() }
    }

    fun updateRemoteItemProgress(
        baseUrl: String,
        remoteItemId: String,
        position: Long,
        total: Long,
        progress: Float,
        openedAt: Long = System.currentTimeMillis()
    ) {
        val current = remoteCatalogCache[baseUrl.lowercase()] ?: return
        val idx = current.indexOfFirst { it.id == remoteItemId }
        if (idx < 0) return
        val updated = current.toMutableList()
        val old = updated[idx]
        updated[idx] = old.copy(
            lastPosition = position,
            totalUnits = if (total > 0L) total else old.totalUnits,
            progress = progress.coerceIn(0f, 1f),
            lastOpenedAt = openedAt
        )
        remoteCatalogCache[baseUrl.lowercase()] = updated
    }
}

internal data class FolderCategoryEntry(
    val name: String,
    val count: Int
)

internal fun buildLocalFolderCategories(
    savedFolders: List<String>,
    items: List<LibraryItemEntity>
): List<FolderCategoryEntry> {
    val countsByFolder = items.groupingBy { it.folderTag.trim() }.eachCount()
    return (savedFolders + items.map { it.folderTag })
        .asSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .map { folder -> FolderCategoryEntry(name = folder, count = countsByFolder[folder] ?: 0) }
        .toList()
}

internal fun buildRemoteFolderCategories(
    remoteCatalog: List<LanCatalogItem>
): List<FolderCategoryEntry> {
    val countsByFolder = remoteCatalog
        .groupingBy { it.folderTag.ifBlank { "默认书架" }.trim() }
        .eachCount()
    return countsByFolder.entries
        .filter { it.key.isNotEmpty() }
        .sortedBy { it.key }
        .map { (folder, count) -> FolderCategoryEntry(name = folder, count = count) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookshelfScreen(
    isExpandedScreen: Boolean,
    database: MyReaderDatabase,
    libraryManager: LocalLibraryManager,
    syncManager: GitHubSyncManager,
    lanServer: LanSyncServer,
    lanClient: LanSyncClient,
    taskManager: BackgroundTaskManager,
    navState: BookshelfViewState? = null,
    onOpenItem: (LibraryItemEntity) -> Unit,
    onlineResume: OnlineReadingRecord? = null,
    onResumeOnline: (String) -> Unit = {},
    onLivePreviewRemoteItem: (baseUrl: String, remote: LanCatalogItem) -> Unit = { _, _ -> },
    onOpenLanSync: () -> Unit = {},
    onOpenExternalSources: () -> Unit = {},
    onCompressPdf: (LibraryItemEntity) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state = navState ?: remember(context) { BookshelfViewState(context) }

    val publicItemsFlow = remember(database) {
        database.libraryDao().observePublicItems().catch { emit(emptyList()) }
    }
    val catalog by publicItemsFlow.collectAsState(initial = null)
    val allItems = catalog.orEmpty()
    val savedFolders by libraryManager.customFolders.collectAsState()
    val savedRepos by lanClient.savedRepositories.collectAsState()
    val discoveredPeers by lanClient.discoveredPeers.collectAsState()
    val lanServerRunning by lanServer.isRunning.collectAsState()
    val lanServerPort by lanServer.listeningPort.collectAsState()
    val lanLocalIps by lanServer.localAddresses.collectAsState()

    // Active repository: null = Local Library, non-null = connected remote repo (resolved by deviceId first so IP changes reconnect seamlessly!)
    val activeRepo = remember(state.selectedRepoDeviceId, state.selectedRepoUrl, savedRepos) {
        val byDeviceId = state.selectedRepoDeviceId?.takeIf { it.isNotBlank() }?.let { devId ->
            savedRepos.firstOrNull { it.deviceId.equals(devId, ignoreCase = true) }
        }
        byDeviceId ?: state.selectedRepoUrl?.let { url ->
            savedRepos.firstOrNull { it.baseUrl.equals(url, ignoreCase = true) }
        }
    }
    LaunchedEffect(activeRepo?.baseUrl, activeRepo?.deviceId) {
        if (activeRepo == null) {
            state.selectedRepoUrl = null
            state.selectedRepoDeviceId = null
            return@LaunchedEffect
        }
        val repo = activeRepo
        val oldKey = state.selectedRepoUrl?.lowercase().orEmpty()
        val newKey = repo.baseUrl.lowercase()
        if (oldKey.isNotEmpty() && oldKey != newKey) {
            state.remoteCatalogCache.remove(oldKey)?.let { oldCache ->
                state.remoteCatalogCache[newKey] = oldCache
            }
            state.selectedRepoUrl = repo.baseUrl
        }
        if (repo.deviceId.isNotBlank() && state.selectedRepoDeviceId != repo.deviceId) {
            state.selectedRepoDeviceId = repo.deviceId
        }
    }
    val activeRepoKey = activeRepo?.baseUrl?.lowercase().orEmpty()
    val remoteCatalog = if (activeRepoKey.isNotEmpty()) state.remoteCatalogCache[activeRepoKey].orEmpty() else emptyList()
    val locationKey = activeRepo?.let {
        if (it.deviceId.isBlank()) activeRepoKey else "device:${it.deviceId.lowercase()}"
    } ?: "local"
    val location = remember(state, locationKey) { state.location(locationKey) }
    val selectedFolder = location.folder.takeIf { activeRepo == null }
    val selectedRemoteFolder = location.folder.takeIf { activeRepo != null }
    val selectedFilter = location.filter
    val smart = if (activeRepo == null) location.smart else SmartShelf.ALL
    val searchExpanded = location.searchExpanded
    val searchQuery = location.query
    val listMode = state.listMode
    val hideCovers = state.hideCovers

    var remoteLoading by remember(activeRepoKey) { mutableStateOf(activeRepo != null) }
    var remoteError by remember(activeRepoKey) { mutableStateOf<String?>(null) }
    var refresh by remember(activeRepoKey) { mutableStateOf(0) }
    val cached = state.remoteCatalogCache.containsKey(activeRepoKey)
    LaunchedEffect(activeRepoKey, refresh, activeRepo?.authToken) {
        val repo = activeRepo ?: return@LaunchedEffect
        remoteLoading = true
        try {
            val result = lanClient.fetchCatalog(repo.baseUrl).getOrThrow()
            coroutineContext.ensureActive()
            state.remoteCatalogCache[activeRepoKey] = result
            remoteError = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = e.message.orEmpty()
            remoteError = when {
                "配对" in message || "401" in message -> "配对已失效，请重新连接设备。"
                "404" in message -> "找不到目录，请检查对端共享设置。"
                else -> "无法刷新目录，请检查网络和对端共享服务。"
            }
        } finally {
            remoteLoading = false
        }
    }

    var peerHandoff by remember { mutableStateOf<Pair<SavedLanRepository, LanHandoffItem>?>(null) }
    val home = activeRepo == null && selectedFolder == null && selectedFilter == null && !searchExpanded && smart == SmartShelf.ALL
    val recommendations = home && catalog != null && state.showRecommendations
    val recentHero = remember(allItems) {
        allItems.firstOrNull { (it.progress > 0f || it.lastPosition > 0L) && it.progress < 1f }
    }
    LaunchedEffect(savedRepos, recentHero, recommendations) {
        peerHandoff = null
        if (!recommendations) return@LaunchedEffect
        var latest = recentHero?.lastOpenedAt ?: 0L
        for (repo in savedRepos.sortedByDescending { it.isPcHost }.take(3)) {
            val hit = lanClient.fetchPeerLatestHandoff(repo.baseUrl).getOrNull() ?: continue
            coroutineContext.ensureActive()
            if (hit.lastOpenedAt > latest && hit.itemId.isNotBlank() && hit.progress < 1f &&
                (hit.progress > 0f || hit.lastPosition > 0L)) {
                latest = hit.lastOpenedAt
                peerHandoff = repo to hit
            }
        }
    }

    var selectionMode by remember(location) { mutableStateOf(false) }
    var selectedIds by remember(location) { mutableStateOf<Set<String>>(emptySet()) }
    var showBatchMoveDialog by remember(location) { mutableStateOf(false) }
    var showBatchTransfer by remember(location) { mutableStateOf(false) }
    var deleteTargets by remember(location) { mutableStateOf<List<LibraryItemEntity>>(emptyList()) }
    var showRepoSheet by remember { mutableStateOf(false) }
    var showStorageLocationSheet by remember { mutableStateOf(false) }
    var showFolderSheet by remember { mutableStateOf(false) }
    var showCreateFolderDialog by remember { mutableStateOf(false) }
    var renamingItem by remember { mutableStateOf<LibraryItemEntity?>(null) }
    var movingItem by remember { mutableStateOf<LibraryItemEntity?>(null) }
    var inspectingItem by remember { mutableStateOf<LibraryItemEntity?>(null) }
    var transferringItem by remember { mutableStateOf<LibraryItemEntity?>(null) }
    val currentStoragePath by libraryManager.currentStoragePath.collectAsState()

    fun exitSelection() {
        selectionMode = false
        selectedIds = emptySet()
    }

    fun toggle(id: String) {
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
        selectionMode = selectedIds.isNotEmpty()
    }

    fun switchRepo(repo: SavedLanRepository?) {
        exitSelection()
        if (repo != null && repo.baseUrl == activeRepo?.baseUrl) refresh++
        state.selectedRepoUrl = repo?.baseUrl
        state.selectedRepoDeviceId = repo?.deviceId?.takeIf { it.isNotBlank() }
        showRepoSheet = false
    }

    fun navigateBack() {
        when {
            selectionMode -> exitSelection()
            searchExpanded -> location.closeSearch()
            smart != SmartShelf.ALL -> location.smart = SmartShelf.ALL
            selectedFilter != null -> location.filter = null
            location.folder != null -> location.folder = null
            activeRepo != null -> switchRepo(null)
        }
    }
    val canGoBack = selectionMode || !home
    BackHandler(enabled = canGoBack, onBack = ::navigateBack)

    val localFolderCategories = remember(savedFolders, allItems) {
        buildLocalFolderCategories(savedFolders, allItems)
    }
    val allFolders = remember(localFolderCategories) {
        localFolderCategories.map { it.name }
    }

    val remoteFolderCategories = remember(remoteCatalog) {
        buildRemoteFolderCategories(remoteCatalog)
    }
    var ftsMatchedIds by remember(location, searchQuery) { mutableStateOf<Set<String>?>(null) }
    LaunchedEffect(searchQuery, activeRepoKey, allItems) {
        val trimmed = searchQuery.trim()
        if (activeRepo != null || trimmed.isEmpty()) {
            ftsMatchedIds = null
            return@LaunchedEffect
        }
        delay(80L)
        val ftsQuery = MyReaderDatabase.buildFtsMatchQuery(trimmed)
        val hits = LinkedHashSet<String>()
        if (ftsQuery != null) {
            runCatching { database.libraryDao().searchPublicFts(ftsQuery) }
                .getOrDefault(emptyList())
                .forEach { hits.add(it.id) }
        }
        val escapedLike = trimmed
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
        runCatching { database.libraryDao().searchPublicFallback(escapedLike) }
            .getOrDefault(emptyList())
            .forEach { hits.add(it.id) }
        ftsMatchedIds = hits
    }

    val filteredItems = remember(allItems, selectedFolder, selectedFilter, searchQuery, ftsMatchedIds, smart) {
        val trimmed = searchQuery.trim()
        val now = System.currentTimeMillis()
        val matches = allItems.filter { item ->
            val matchFolder = selectedFolder == null || item.folderTag.trim() == selectedFolder
            val matchType = selectedFilter == null || item.resolvedType() == selectedFilter
            val matchQuery = trimmed.isBlank() ||
                (ftsMatchedIds?.contains(item.id) == true) ||
                item.title.contains(trimmed, ignoreCase = true) ||
                item.folderTag.contains(trimmed, ignoreCase = true)
            matchFolder && matchType && matchQuery &&
                smart.matches(item.progress, item.createdAt, item.lastOpenedAt, item.folderTag, now)
        }
        if (smart == SmartShelf.SERIES) smartSeries(matches) else matches
    }

    val filteredRemoteItems = remember(remoteCatalog, selectedRemoteFolder, selectedFilter, searchQuery) {
        remoteCatalog.filter { item ->
            val folder = item.folderTag.trim().ifBlank { "默认书架" }
            val matchFolder = selectedRemoteFolder == null || folder == selectedRemoteFolder
            val matchType = selectedFilter == null || MediaType.fromWireName(item.mediaType) == selectedFilter
            val matchQuery = searchQuery.isBlank() ||
                item.title.contains(searchQuery.trim(), ignoreCase = true) ||
                folder.contains(searchQuery.trim(), ignoreCase = true)
            matchFolder && matchType && matchQuery
        }
    }

    val visibleIds = remember(activeRepoKey, filteredItems, filteredRemoteItems, selectionMode) {
        when {
            !selectionMode -> emptySet()
            activeRepo != null -> filteredRemoteItems.mapTo(linkedSetOf()) { it.id }
            else -> filteredItems.mapTo(linkedSetOf()) { it.id }
        }
    }
    LaunchedEffect(visibleIds) {
        if (selectionMode && selectedIds.isNotEmpty()) {
            selectedIds = selectedIds.intersect(visibleIds)
            if (selectedIds.isEmpty()) exitSelection()
        }
    }

    val multiImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            val targetFolder = selectedFolder ?: "默认书架"
            taskManager.enqueue(
                title = "导入 ${uris.size} 个文件到「$targetFolder」",
                kind = TaskKind.IMPORT_LIBRARY,
                initialDetail = "后台导入中（切换页面不会中断或丢失进度）"
            ) { reporter ->
                val imported = libraryManager.importUris(
                    uris = uris,
                    folderTag = targetFolder,
                    onFileProgress = { index, count, bytes, totalBytes ->
                        val detail = "正在导入 ${index + 1} / $count · ${LocalLibraryManager.formatBytes(bytes)}"
                        if (totalBytes > 0L) {
                            val fileProgress = (bytes.toDouble() / totalBytes).coerceIn(0.0, 1.0)
                            reporter.update(((index + fileProgress) / count).toFloat(), detail)
                        } else {
                            reporter.updateIndeterminate(detail)
                        }
                    }
                ) { done, count ->
                    reporter.update(done.toFloat() / count, "正在导入 $done / $count …")
                }
                "已成功导入 ${imported.size}/${uris.size} 个文件到「$targetFolder」"
            }
            Toast.makeText(context, "已加入后台导入队列", Toast.LENGTH_SHORT).show()
        }
    }

    fun clearFilters() {
        location.closeSearch()
        location.folder = null
        location.filter = null
        location.smart = SmartShelf.ALL
    }

    var demoLoading by remember { mutableStateOf(false) }
    fun loadBundledDemo() {
        if (demoLoading) return
        demoLoading = true
        scope.launch {
            try {
                val result = BundledDemoLibrary.install(context, libraryManager, database)
                if (state.selectedRepoUrl == null && result.available > 0) {
                    clearFilters()
                    location.folder = BundledDemoLibrary.FOLDER
                    location.grid.scrollToItem(0)
                }
                val detail = when {
                    result.unavailable > 0 -> "可用 ${result.available} 项；缺失或回收站内的样例未重复写入"
                    result.added == 0 -> "测试样例已在书库"
                    else -> "已载入 ${result.added} 个离线样例"
                }
                Toast.makeText(context, detail, Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(context, "未能载入测试样例：${e.message.orEmpty()}", Toast.LENGTH_LONG).show()
            } finally {
                demoLoading = false
            }
        }
    }

    var unavailable by remember(location) { mutableStateOf<LibraryItemEntity?>(null) }
    var relinkTarget by remember { mutableStateOf<LibraryItemEntity?>(null) }
    val locateFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val item = relinkTarget
        relinkTarget = null
        if (uri != null && item != null) {
            taskManager.enqueue("重新定位「${item.title}」", TaskKind.IMPORT_LIBRARY) { reporter ->
                reporter.updateIndeterminate("正在复制并核对文件")
                restoreShelfFile(context.applicationContext, libraryManager, database, item, uri)
                "已重新关联文件，保留原有书签和进度"
            }
        }
    }
    fun openLocal(item: LibraryItemEntity) {
        scope.launch {
            val readable = withContext(Dispatchers.IO) {
                runCatching { File(item.filePath).let { it.canRead() && (it.isFile || it.isDirectory) } }
                    .getOrDefault(false)
            }
            if (state.selectedRepoUrl == null) {
                if (readable) onOpenItem(item) else unavailable = item
            }
        }
    }
    unavailable?.let { item ->
        AlertDialog(
            onDismissRequest = { unavailable = null },
            title = { Text("原文件已移动或不可用") },
            text = { Text("请检查「${item.title}」的存储位置和读取权限。重新定位会将所选原文件复制到本机书库。\n${item.filePath}") },
            confirmButton = {
                TextButton(onClick = {
                    relinkTarget = item
                    unavailable = null
                    locateFile.launch(arrayOf("*/*"))
                }) { Text("重新定位") }
                TextButton(onClick = { unavailable = null; openLocal(item) }) { Text("重试") }
            },
            dismissButton = { TextButton(onClick = { unavailable = null }) { Text("关闭") } }
        )
    }

    val counts = remember(activeRepoKey, location.folder, allItems, remoteCatalog) {
        if (activeRepo == null) {
            allItems.asSequence().filter { selectedFolder == null || it.folderTag.trim() == selectedFolder }
                .groupingBy { it.resolvedType() }.eachCount()
        } else {
            remoteCatalog.asSequence().filter {
                selectedRemoteFolder == null || it.folderTag.trim().ifEmpty { "默认书架" } == selectedRemoteFolder
            }.groupingBy { MediaType.fromWireName(it.mediaType) }.eachCount()
        }
    }

    val shortcutFocus = remember { FocusRequester() }
    val searchFocus = remember { FocusRequester() }
    var searchFocused by remember { mutableStateOf(false) }
    LaunchedEffect(searchExpanded) {
        if (!searchExpanded) {
            searchFocused = false
            runCatching { shortcutFocus.requestFocus() }
        }
    }
    LaunchedEffect(location, location.folder, selectedFilter, searchQuery, smart) { location.resetIfChanged() }
    val density = state.density
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
            .focusRequester(shortcutFocus)
            .onPreviewKeyEvent {
                val isCtrlF = it.key == Key.F &&
                    it.isCtrlPressed &&
                    !it.isAltPressed &&
                    !it.isMetaPressed &&
                    !it.isShiftPressed
                when {
                    isCtrlF && !selectionMode && !searchFocused -> {
                        if (it.type == KeyEventType.KeyDown) {
                            if (!searchExpanded) {
                                location.searchExpanded = true
                            } else {
                                runCatching { searchFocus.requestFocus() }
                            }
                        }
                        true
                    }
                    canGoBack && it.key == Key.Escape && it.type == KeyEventType.KeyUp -> {
                        navigateBack()
                        true
                    }
                    else -> false
                }
            }
            .focusable()
    ) {
        val canShowSidebar = maxWidth >= 720.dp && maxHeight >= 420.dp
        val sidebar = canShowSidebar && state.showFolderSidebar
        val wideActions = maxWidth >= 600.dp
        val dockSpace = if (!isExpandedScreen || maxHeight < 480.dp) 92.dp else 12.dp
        Column(Modifier.fillMaxSize().padding(horizontal = if (canShowSidebar) 20.dp else 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (canGoBack) {
                    IconButton(onClick = ::navigateBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, if (selectionMode) "退出多选" else "返回上一级")
                    }
                }
                when {
                    selectionMode -> {
                        Text("已选 ${selectedIds.size} 项", Modifier.weight(1f), maxLines = 1,
                            overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold)
                        val allSelected = visibleIds.isNotEmpty() && selectedIds.size == visibleIds.size
                        TextButton(onClick = { selectedIds = if (allSelected) emptySet() else visibleIds }) {
                            Text(if (allSelected) "取消全选" else "全选")
                        }
                    }
                    searchExpanded -> {
                        OutlinedTextField(
                            value = searchQuery, onValueChange = { location.query = it },
                            modifier = Modifier
                                .weight(1f)
                                .focusRequester(searchFocus)
                                .onFocusChanged { searchFocused = it.isFocused },
                            placeholder = { Text("搜索书名或文件夹", maxLines = 1) },
                            singleLine = true,
                            trailingIcon = {
                                IconButton(onClick = { if (searchQuery.isEmpty()) location.closeSearch() else location.query = "" }) {
                                    Icon(Icons.Rounded.Close, "清除搜索")
                                }
                            }
                        )
                        LaunchedEffect(searchFocus) { runCatching { searchFocus.requestFocus() } }
                    }
                    else -> {
                        Row(Modifier.weight(1f).clickable { showRepoSheet = true }.padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(activeRepo?.deviceName ?: "本机书库", Modifier.weight(1f, fill = false),
                                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Icon(Icons.Rounded.KeyboardArrowDown, "切换书库")
                        }
                        if (wideActions) {
                            IconButton(onClick = state::toggleListMode) {
                                Icon(
                                    if (listMode) Icons.Rounded.GridView else Icons.AutoMirrored.Rounded.ViewList,
                                    if (listMode) "切换为网格视图" else "切换为列表视图"
                                )
                            }
                        }
                        IconButton(onClick = { location.searchExpanded = true }) { Icon(Icons.Rounded.Search, "搜索") }
                        if (activeRepo == null) {
                            IconButton(onClick = { multiImportLauncher.launch(arrayOf("*/*")) }) {
                                Icon(Icons.Rounded.Add, "导入文件", tint = MaterialTheme.colorScheme.primary)
                            }
                        } else {
                            IconButton(enabled = !remoteLoading, onClick = { refresh++ }) {
                                Icon(Icons.Rounded.Refresh, "刷新远程目录")
                            }
                        }
                        ShelfOptions(state, activeRepo != null,
                            canShowSidebar = canShowSidebar,
                            onSelect = { selectionMode = true },
                            onFolders = { showFolderSheet = true },
                            onSync = {
                                if (activeRepo != null) scope.launch {
                                    lanClient.syncProgressBidirectional(activeRepo.baseUrl)
                                        .onSuccess { refresh++; Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
                                        .onFailure { Toast.makeText(context, "同步失败，请检查连接", Toast.LENGTH_SHORT).show() }
                                }
                            })
                    }
                }
            }

            if (!selectionMode && (location.folder != null || selectedFilter != null || activeRepo != null || hideCovers)) {
                CurrentLocationBreadcrumbBar(
                    activeRepo?.deviceName, activeRepo != null, location.folder, selectedFilter?.badge, hideCovers,
                    onJumpToLocalRoot = { switchRepo(null) },
                    onClearFolder = { location.folder = null }, onClearFilter = { location.filter = null }
                )
            }
            if (activeRepo != null && remoteError != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text((if (cached) "目录可能已过期。" else "") + remoteError.orEmpty(), Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    TextButton(enabled = !remoteLoading, onClick = { refresh++ }) { Text("重试") }
                    TextButton(onClick = { showRepoSheet = true }) { Text("连接") }
                }
            }
            if (BundledDemoLibrary.isPreview && activeRepo == null && !selectionMode) {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("内置离线样例", style = MaterialTheme.typography.labelLarge)
                            Text("含 48 页高清 PDF 漫画", style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = ::loadBundledDemo, enabled = !demoLoading) {
                            Text(if (demoLoading) "载入中…" else "载入测试样例")
                        }
                    }
                }
            }
            if (cached && remoteLoading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Row(Modifier.weight(1f).fillMaxWidth()) {
                if (sidebar) {
                    ShelfFolders(
                        if (activeRepo == null) localFolderCategories else remoteFolderCategories,
                        if (activeRepo == null) allItems.size else remoteCatalog.size, location.folder,
                        onChoose = { exitSelection(); location.folder = it }, onManage = { exitSelection(); showFolderSheet = true }
                    )
                }
                if (activeRepo != null || catalog != null) LazyVerticalGrid(
                    state = location.grid,
                    columns = GridCells.Adaptive(if (listMode) density.listMinWidth(fontScale) else density.width.dp),
                    contentPadding = PaddingValues(top = 6.dp, bottom = if (selectionMode) 8.dp else dockSpace),
                    horizontalArrangement = Arrangement.spacedBy(density.gap.dp),
                    verticalArrangement = Arrangement.spacedBy(density.gap.dp),
                    modifier = Modifier.weight(1f).fillMaxHeight()
                ) {
                    if (!selectionMode) item(span = { GridItemSpan(maxLineSpan) }) {
                        val activeFolderLabel = location.folder
                        val showFolderPill = !sidebar
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (showFolderPill) {
                                item(key = "folder_dropdown") {
                                    Surface(
                                        onClick = { showFolderSheet = true },
                                        shape = RoundedCornerShape(12.dp),
                                        color = if (activeFolderLabel != null) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                        else MaterialTheme.colorScheme.surface,
                                        border = BorderStroke(
                                            0.75.dp,
                                            if (activeFolderLabel != null) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.outline
                                        )
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp)
                                        ) {
                                            Icon(
                                                Icons.Rounded.FolderOpen,
                                                null,
                                                tint = if (activeFolderLabel != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(15.dp)
                                            )
                                            Spacer(Modifier.width(5.dp))
                                            Text(
                                                text = activeFolderLabel ?: "文件夹",
                                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.widthIn(max = 128.dp),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = if (activeFolderLabel != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                                fontWeight = if (activeFolderLabel != null) FontWeight.SemiBold else FontWeight.Normal
                                            )
                                            Spacer(Modifier.width(2.dp))
                                            Icon(
                                                Icons.Rounded.KeyboardArrowDown,
                                                null,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(15.dp)
                                            )
                                        }
                                    }
                                }
                            }

                            item(key = "fmt_all") {
                                MinimalFilterPill(
                                    label = "全部",
                                    selected = selectedFilter == null,
                                    onClick = { location.filter = null }
                                )
                            }

                            items(MediaType.entries, key = { it.name }) { type ->
                                val count = counts[type] ?: 0
                                if (count > 0 || selectedFilter == type) {
                                    MinimalFilterPill(
                                        label = "${type.badge} $count",
                                        selected = selectedFilter == type,
                                        onClick = { location.filter = if (selectedFilter == type) null else type }
                                    )
                                }
                            }
                        }
                    }
                    if (!selectionMode && activeRepo == null) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(SmartShelf.entries) { choice ->
                                    MinimalFilterPill(label = choice.label, selected = choice == smart,
                                        onClick = { location.smart = choice })
                                }
                            }
                        }
                    }
                    if (!selectionMode && recommendations && smart == SmartShelf.ALL) {
                        if (activeRepo == null && onlineResume != null) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                Surface(onClick = { onResumeOnline(onlineResume.key) },
                                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
                                    color = MaterialTheme.colorScheme.secondaryContainer) {
                                    Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                                        Text("发现续读", style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer)
                                        Text(listOf(onlineResume.title, onlineResume.lastChapterTitle).filter { it.isNotBlank() }.joinToString(" · "),
                                            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                        val handoffPair = peerHandoff
                        val handoffKey = handoffPair?.let { "${it.first.baseUrl}_${it.second.itemId}_${it.second.lastOpenedAt}" }
                        if (handoffPair != null && handoffKey != state.dismissedHandoffKey) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                val (handoffRepo, handoffItem) = handoffPair
                                Surface(
                                    onClick = {
                                        val remoteDto = LanCatalogItem(
                                            id = handoffItem.itemId,
                                            title = handoffItem.title,
                                            mediaType = handoffItem.mediaType,
                                            fileSizeBytes = handoffItem.fileSizeBytes,
                                            hasCover = true,
                                            lastPosition = handoffItem.lastPosition,
                                            totalUnits = handoffItem.totalUnits,
                                            progress = handoffItem.progress,
                                            folderTag = handoffItem.folderTag,
                                            createdAt = handoffItem.lastOpenedAt,
                                            lastOpenedAt = handoffItem.lastOpenedAt
                                        )
                                        onLivePreviewRemoteItem(handoffRepo.baseUrl, remoteDto)
                                    },
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                                    border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.38f)),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Icon(Icons.Rounded.Computer, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                text = "跨设备接力 · ${handoffRepo.deviceName} 上次阅读",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                            Text(
                                                text = "${handoffItem.title} · ${(handoffItem.progress * 100).toInt()}%",
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Text("接着看 →", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                        IconButton(
                                            onClick = { state.dismissedHandoffKey = handoffKey },
                                            modifier = Modifier.size(24.dp)
                                        ) {
                                            Icon(Icons.Rounded.Close, "忽略", modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                            }
                        } else if (recentHero != null) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                CompactContinueStrip(item = recentHero, hideCovers = hideCovers, onClick = { openLocal(recentHero) })
                            }
                        }
                    }
                    if (activeRepo != null) {
                        when {
                            !cached && remoteLoading -> item(span = { GridItemSpan(maxLineSpan) }) {
                                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator()
                                }
                            }
                            !cached && remoteError != null -> Unit
                            filteredRemoteItems.isEmpty() -> {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    EmptyShelfCard(
                                        title = if (remoteCatalog.isEmpty()) "远程书库为空" else "没有匹配的文件",
                                        subtitle = if (remoteCatalog.isEmpty()) "在对端添加文件后刷新目录。" else "请更换文件夹或清除筛选。",
                                        actionLabel = if (remoteCatalog.isEmpty()) "刷新目录" else "清除筛选",
                                        onAction = { if (remoteCatalog.isEmpty()) refresh++ else clearFilters() }
                                    )
                                }
                            }
                            else -> {
                                items(filteredRemoteItems, key = { "${activeRepo.baseUrl}_${it.id}" }) { remoteItem ->
                                    val onSaveLocal: () -> Unit = {
                                        taskManager.enqueue(
                                            title = "保存「${remoteItem.title}」到本机",
                                            kind = TaskKind.LAN_DOWNLOAD,
                                            initialDetail = "从 ${activeRepo.deviceName} 下载并同步进度"
                                        ) { reporter ->
                                            lanClient.saveItemToLocalWithProgress(activeRepo.baseUrl, remoteItem) { done, total ->
                                                if (total > 0L) reporter.update((done.toDouble() / total).toFloat(), "${LocalLibraryManager.formatBytes(done)} / ${LocalLibraryManager.formatBytes(total)}")
                                                else reporter.updateIndeterminate("已下载 ${LocalLibraryManager.formatBytes(done)}")
                                            }.getOrThrow()
                                            "已保存到本机书库：${remoteItem.title}"
                                        }
                                        Toast.makeText(context, "已加入后台下载队列", Toast.LENGTH_SHORT).show()
                                    }
                                    val thumbModel = if (hideCovers || !remoteItem.hasCover) null else {
                                        remember(activeRepoKey, activeRepo.authToken, remoteItem.id, remoteItem.metadataUpdatedAt, listMode, refresh) {
                                            ImageRequest.Builder(context)
                                                .data(lanClient.buildThumbUrl(activeRepo.baseUrl, remoteItem.id, activeRepo.isPcHost))
                                                .apply {
                                                    lanClient.authHeadersFor(activeRepo.baseUrl).forEach { (k, v) -> addHeader(k, v) }
                                                }
                                                .size(if (listMode) 180 else 540)
                                                .build()
                                        }
                                    }
                                    val isSelected = remoteItem.id in selectedIds
                                    if (listMode) {
                                        EditorialRemoteListRow(
                                            remote = remoteItem,
                                            thumbModel = thumbModel,
                                            hideCovers = hideCovers,
                                            selectionMode = selectionMode,
                                            selected = isSelected,
                                            onLongClick = { toggle(remoteItem.id) },
                                            onLivePreview = { if (selectionMode) toggle(remoteItem.id) else onLivePreviewRemoteItem(activeRepo.baseUrl, remoteItem) },
                                            onSaveLocal = onSaveLocal
                                        )
                                    } else {
                                        EditorialRemotePosterCard(
                                            remote = remoteItem,
                                            thumbModel = thumbModel,
                                            hideCovers = hideCovers,
                                            selectionMode = selectionMode,
                                            selected = isSelected,
                                            onLongClick = { toggle(remoteItem.id) },
                                            onLivePreview = { if (selectionMode) toggle(remoteItem.id) else onLivePreviewRemoteItem(activeRepo.baseUrl, remoteItem) },
                                            onSaveLocal = onSaveLocal
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        if (filteredItems.isEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                EmptyShelfCard(
                                    title = when {
                                        searchQuery.isNotBlank() || selectedFilter != null || smart != SmartShelf.ALL -> "没有匹配的文件"
                                        selectedFolder != null -> "文件夹「$selectedFolder」为空"
                                        else -> "书库为空"
                                    },
                                    subtitle = if (searchQuery.isNotBlank() || selectedFilter != null || smart != SmartShelf.ALL) "试试其他关键词、格式或阅读状态。"
                                        else "从本机导入文件，或在左上角切换书库。",
                                    actionLabel = if (searchQuery.isNotBlank() || selectedFilter != null || smart != SmartShelf.ALL) "清除筛选" else "导入文件",
                                    onAction = {
                                        if (searchQuery.isNotBlank() || selectedFilter != null || smart != SmartShelf.ALL) clearFilters()
                                        else multiImportLauncher.launch(arrayOf("*/*"))
                                    }
                                )
                            }
                        } else {
                            items(filteredItems, key = { it.id }) { item ->
                                val onUploadGh: () -> Unit = {
                                    scope.launch {
                                        Toast.makeText(context, "正在上传至 GitHub…", Toast.LENGTH_SHORT).show()
                                        syncManager.uploadLocalBook(item)
                                            .onSuccess { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
                                            .onFailure { Toast.makeText(context, "上传失败：${it.message}", Toast.LENGTH_LONG).show() }
                                    }
                                }
                                val isSelected = item.id in selectedIds
                                if (listMode) {
                                    EditorialLocalListRow(
                                        item = item,
                                        hideCovers = hideCovers,
                                        selectionMode = selectionMode,
                                        selected = isSelected,
                                        onLongClick = { toggle(item.id) },
                                        onClick = { if (selectionMode) toggle(item.id) else openLocal(item) },
                                        onTransferToPc = { transferringItem = item },
                                        onRename = { renamingItem = item },
                                        onMoveFolder = { movingItem = item },
                                        onCompressPdf = if (item.resolvedType() == MediaType.PDF) ({ onCompressPdf(item) }) else null,
                                        onShowDetails = { inspectingItem = item },
                                        onUploadGitHub = onUploadGh,
                                        onDelete = { deleteTargets = listOf(item) }
                                    )
                                } else {
                                    EditorialLocalPosterCard(
                                        item = item,
                                        hideCovers = hideCovers,
                                        selectionMode = selectionMode,
                                        selected = isSelected,
                                        onLongClick = { toggle(item.id) },
                                        onClick = { if (selectionMode) toggle(item.id) else openLocal(item) },
                                        onTransferToPc = { transferringItem = item },
                                        onRename = { renamingItem = item },
                                        onMoveFolder = { movingItem = item },
                                        onCompressPdf = if (item.resolvedType() == MediaType.PDF) ({ onCompressPdf(item) }) else null,
                                        onShowDetails = { inspectingItem = item },
                                        onUploadGitHub = onUploadGh,
                                        onDelete = { deleteTargets = listOf(item) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (selectionMode) {
                ShelfBatchBar(
                    enabled = selectedIds.isNotEmpty(), remote = activeRepo != null,
                    onMove = { showBatchMoveDialog = true },
                    onTransfer = { showBatchTransfer = true },
                    onDelete = { deleteTargets = filteredItems.filter { it.id in selectedIds } },
                    onDownload = {
                        val targets = filteredRemoteItems.filter { it.id in selectedIds }
                        if (activeRepo != null && targets.isNotEmpty()) {
                            taskManager.enqueue("保存 ${targets.size} 项到本机", TaskKind.LAN_DOWNLOAD) { reporter ->
                                var completed = 0
                                targets.forEachIndexed { i, item ->
                                    reporter.update(i.toFloat() / targets.size, "正在保存 ${i + 1}/${targets.size} · ${item.title}")
                                    if (lanClient.saveItemToLocalWithProgress(activeRepo.baseUrl, item).isSuccess) completed++
                                }
                                check(completed == targets.size) { "已保存 $completed/${targets.size} 项，请检查连接和可用空间" }
                                "已保存 $completed 项到本机"
                            }
                            exitSelection()
                        }
                    }
                )
                Spacer(Modifier.height(dockSpace))
            }
        }
    }

    // === Modal Sheet 1: Workspace & Repository Switcher ===
    if (showRepoSheet) {
        val sheetScope = rememberCoroutineScope()
        var manualHost by remember { mutableStateOf("") }
        var pairingCodeInput by remember { mutableStateOf("") }
        var connecting by remember { mutableStateOf(false) }
        val localPairingCode by lanServer.pairingCode.collectAsState()
        val unsavedDiscovered = remember(discoveredPeers, savedRepos) {
            val savedSet = savedRepos.map { it.baseUrl.trimEnd('/').lowercase() }.toSet()
            discoveredPeers.filter { lanClient.normalizeBaseUrl("${it.host}:${it.port}").lowercase() !in savedSet }
        }
        val repoSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showRepoSheet = false },
            sheetState = repoSheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("切换书库", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    text = "视频、音频和图片可直接预览。文档和漫画会先下载到临时缓存，需要离线阅读时请选择“保存到本机”。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                // Local Library Option
                val primaryLocalAddr = lanLocalIps.firstOrNull()?.let { "$it:$lanServerPort" }
                RepoSheetRow(
                    icon = Icons.Rounded.PhoneAndroid,
                    title = "本机书库",
                    subtitle = if (lanServerRunning && primaryLocalAddr != null) {
                        "${allItems.size} 部作品 · 连接：$primaryLocalAddr · 配对码 $localPairingCode"
                    } else {
                        "${allItems.size} 部作品 · ${allFolders.size} 个文件夹"
                    },
                    selected = activeRepo == null,
                    trailingAction = if (primaryLocalAddr != null) ({
                        IconButton(onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("lan_addr", primaryLocalAddr))
                            Toast.makeText(context, "已复制手机连接地址：$primaryLocalAddr", Toast.LENGTH_SHORT).show()
                        }) {
                            Icon(Icons.Rounded.ContentCopy, "复制本机地址", modifier = Modifier.size(17.dp))
                        }
                    }) else null,
                    onClick = {
                        switchRepo(null)
                    }
                )

                RepoSheetRow(
                    icon = Icons.Rounded.FolderOpen,
                    title = "外部书源",
                    subtitle = "授权文件夹、WebDAV 与 OPDS",
                    selected = false,
                    onClick = {
                        showRepoSheet = false
                        onOpenExternalSources()
                    }
                )

                // Quick button to relocate local storage folder
                Surface(
                    onClick = { showRepoSheet = false; showStorageLocationSheet = true },
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                    border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Storage, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("修改本机仓库位置", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                            Text(
                                currentStoragePath,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text("更改", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                    }
                }

                // Saved Connected Repositories
                savedRepos.forEach { repo ->
                    val isSelected = activeRepo?.baseUrl.equals(repo.baseUrl, ignoreCase = true)
                    val modeTag = if (repo.connectionMode == "BRIDGE") "反向桥接直通" else "局域网直连"
                    RepoSheetRow(
                        icon = if (repo.isPcHost) Icons.Rounded.Computer else Icons.Rounded.WifiTethering,
                        title = "${repo.deviceName} · $modeTag",
                        subtitle = buildString {
                            if (repo.connectionMode == "BRIDGE") {
                                append("通过设备发起的连接访问")
                            } else {
                                append(repo.baseUrl)
                            }
                            if (repo.freeSpaceBytes > 0L) append(" · 余 ${LocalLibraryManager.formatBytes(repo.freeSpaceBytes)}")
                        },
                        selected = isSelected,
                        trailingAction = {
                            IconButton(onClick = {
                                state.remoteCatalogCache.remove(repo.baseUrl.lowercase())
                                lanClient.removeSavedRepository(repo.baseUrl)
                                if (repo.deviceId.isNotBlank()) {
                                    lanServer.revokePairedPeer(repo.deviceId)
                                }
                                if (isSelected) {
                                    switchRepo(null)
                                }
                            }) {
                                Icon(Icons.Rounded.LinkOff, "移除", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                            }
                        },
                        onClick = {
                            switchRepo(repo)
                        }
                    )
                }

                // Auto-Discovered LAN Devices
                if (unsavedDiscovered.isNotEmpty()) {
                    Text("附近设备（首次连接请先输入配对码）", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    unsavedDiscovered.forEach { peer ->
                        RepoSheetRow(
                            icon = Icons.Rounded.WifiTethering,
                            title = peer.deviceName,
                            subtitle = "${peer.host}:${peer.port} · ${peer.itemCount} 项",
                            selected = false,
                            onClick = {
                                connecting = true
                                sheetScope.launch {
                                    lanClient.connectAndSaveRepository("${peer.host}:${peer.port}", lanServerPort, pairingCodeInput)
                                        .onSuccess { saved ->
                                            coroutineContext.ensureActive()
                                            switchRepo(saved)
                                            Toast.makeText(context, "已切换至 ${saved.deviceName}", Toast.LENGTH_SHORT).show()
                                        }
                                        .onFailure { Toast.makeText(context, "连接失败：${it.message}", Toast.LENGTH_LONG).show() }
                                    connecting = false
                                }
                            }
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

                // Pairing Code & Manual IP:Port Connect
                OutlinedTextField(
                    value = pairingCodeInput,
                    onValueChange = { if (it.length <= 6) pairingCodeInput = it },
                    placeholder = { Text("首次配对需输入对端 6 位配对码") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = manualHost,
                        onValueChange = { manualHost = it },
                        placeholder = { Text("手动输入 IP:端口（如 192.168.1.8:18923）") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        enabled = manualHost.isNotBlank() && !connecting,
                        onClick = {
                            connecting = true
                            sheetScope.launch {
                                lanClient.connectAndSaveRepository(manualHost, lanServerPort, pairingCodeInput)
                                    .onSuccess { saved ->
                                        coroutineContext.ensureActive()
                                        switchRepo(saved)
                                        Toast.makeText(context, "已加入书库：${saved.deviceName}", Toast.LENGTH_SHORT).show()
                                    }
                                    .onFailure { Toast.makeText(context, "连接失败：${it.message}", Toast.LENGTH_LONG).show() }
                                connecting = false
                            }
                        }
                    ) { Text(if (connecting) "连接中" else "连接") }
                }

                TextButton(
                    onClick = { showRepoSheet = false; onOpenLanSync() },
                    modifier = Modifier.align(Alignment.End)
                ) {
                    Text("管理共享和设备")
                }
                Spacer(Modifier.height(10.dp))
            }
        }
    }

    // === Modal Sheet 2: Folder Picker & Manager (Supports BOTH Local & Remote PC!) ===
    if (showFolderSheet) {
        val isRemote = activeRepo != null
        val folderSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showFolderSheet = false },
            sheetState = folderSheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        if (isRemote) "${activeRepo?.deviceName} · 文件夹筛选" else "文件夹分类",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    if (!isRemote) {
                        TextButton(onClick = { showFolderSheet = false; showCreateFolderDialog = true }) {
                            Icon(Icons.Rounded.CreateNewFolder, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("新建文件夹")
                        }
                    }
                }
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 14.dp)
                ) {
                    if (isRemote) {
                        item(key = "__all_remote_folders__") {
                            RepoSheetRow(
                                icon = Icons.Rounded.FolderOpen,
                                title = "全部远程文件夹",
                                subtitle = "共 ${remoteCatalog.size} 项内容",
                                selected = selectedRemoteFolder == null,
                                onClick = { location.folder = null; showFolderSheet = false }
                            )
                        }
                        items(remoteFolderCategories, key = { "remote_${it.name}" }) { entry ->
                            RepoSheetRow(
                                icon = Icons.Rounded.Folder,
                                title = entry.name,
                                subtitle = "${entry.count} 项内容",
                                selected = selectedRemoteFolder == entry.name,
                                onClick = { location.folder = entry.name; showFolderSheet = false }
                            )
                        }
                    } else {
                        item(key = "__all_local_folders__") {
                            RepoSheetRow(
                                icon = Icons.Rounded.FolderOpen,
                                title = "全部文件夹",
                                subtitle = "共 ${allItems.size} 部作品",
                                selected = selectedFolder == null,
                                onClick = { location.folder = null; showFolderSheet = false }
                            )
                        }
                        items(localFolderCategories, key = { "local_${it.name}" }) { entry ->
                            val folder = entry.name
                            RepoSheetRow(
                                icon = Icons.Rounded.Folder,
                                title = folder,
                                subtitle = "${entry.count} 部作品",
                                selected = selectedFolder == folder,
                                trailingAction = if (folder != "默认书架") ({
                                    IconButton(onClick = {
                                        scope.launch {
                                            libraryManager.deleteFolder(folder)
                                            if (selectedFolder == folder) location.folder = null
                                        }
                                    }) {
                                        Icon(Icons.Rounded.DeleteOutline, "删除文件夹", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                                    }
                                }) else null,
                                onClick = { location.folder = folder; showFolderSheet = false }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showBatchTransfer) {
        val targets = filteredItems.filter { it.id in selectedIds }
        AlertDialog(
            onDismissRequest = { showBatchTransfer = false },
            title = { Text("发送 ${targets.size} 项并保留本机副本") },
            text = {
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    if (savedRepos.isEmpty()) item { Text("请先在书库切换菜单中连接设备。") }
                    items(savedRepos) { repo ->
                        RepoSheetRow(
                            Icons.Rounded.Computer, repo.deviceName, repo.baseUrl, false,
                            onClick = {
                                showBatchTransfer = false
                                if (targets.isNotEmpty()) {
                                    taskManager.enqueue("发送到 ${repo.deviceName}", TaskKind.PC_UPLOAD_OFFLOAD) { reporter ->
                                        var completed = 0
                                        targets.forEachIndexed { i, item ->
                                            reporter.update(i.toFloat() / targets.size, "发送 ${i + 1}/${targets.size} · ${item.title}")
                                            if (lanClient.uploadItemToPcHost(repo.baseUrl, item, false).isSuccess) completed++
                                        }
                                        check(completed == targets.size) { "已发送 $completed/${targets.size} 项，请检查连接和可用空间" }
                                        "已发送 $completed 项到 ${repo.deviceName}"
                                    }
                                    exitSelection()
                                }
                            }
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showBatchTransfer = false }) { Text("取消") } }
        )
    }

    // Batch Move Local Items to Folder Dialog
    if (showBatchMoveDialog) {
        val targets = filteredItems.filter { it.id in selectedIds }
        AlertDialog(
            onDismissRequest = { showBatchMoveDialog = false },
            title = { Text("批量移动 ${targets.size} 项到文件夹") },
            text = {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(allFolders, key = { it }) { folder ->
                        Surface(
                            onClick = {
                                showBatchMoveDialog = false
                                exitSelection()
                                scope.launch {
                                    val moved = targets.count { item ->
                                        runCatching { libraryManager.moveItemToFolder(item.id, folder) }.isSuccess
                                    }
                                    Toast.makeText(context, "已移动 $moved/${targets.size} 项到「$folder」", Toast.LENGTH_SHORT).show()
                                }
                            },
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.Folder, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(8.dp))
                                Text(folder, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showBatchMoveDialog = false }) { Text("取消") } }
        )
    }

    if (deleteTargets.isNotEmpty()) {
        val targets = deleteTargets
        AlertDialog(
            onDismissRequest = { deleteTargets = emptyList() },
            title = { Text("移入回收站 · ${targets.size} 项") },
            text = { Text("文件、进度和书签会保留，可在「存储感知与清理」中恢复。\n" + targets.joinToString("\n", limit = 3) { it.title }) },
            confirmButton = {
                Button(onClick = {
                    deleteTargets = emptyList()
                    exitSelection()
                    scope.launch {
                        val removed = targets.count { item -> runCatching { libraryManager.trashItem(item) }.isSuccess }
                        Toast.makeText(context, "已移入回收站 $removed/${targets.size} 项", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("移入回收站") }
            },
            dismissButton = { TextButton(onClick = { deleteTargets = emptyList() }) { Text("取消") } }
        )
    }

    // Create Folder Dialog
    if (showCreateFolderDialog) {
        var folderName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCreateFolderDialog = false },
            title = { Text("新建自定义文件夹") },
            text = {
                OutlinedTextField(
                    value = folderName,
                    onValueChange = { folderName = it },
                    label = { Text("文件夹名称（如：漫画、技术文档、视频）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    enabled = folderName.isNotBlank(),
                    onClick = {
                        val trimmed = folderName.trim()
                        if (libraryManager.createFolder(trimmed)) {
                            location.folder = trimmed
                            Toast.makeText(context, "已创建「$trimmed」", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "文件夹名称已存在", Toast.LENGTH_SHORT).show()
                        }
                        showCreateFolderDialog = false
                    }
                ) { Text("创建") }
            },
            dismissButton = { TextButton(onClick = { showCreateFolderDialog = false }) { Text("取消") } }
        )
    }

    // Rename Item Dialog
    renamingItem?.let { target ->
        var newTitle by remember(target.id) { mutableStateOf(target.title) }
        AlertDialog(
            onDismissRequest = { renamingItem = null },
            title = { Text("重命名") },
            text = {
                OutlinedTextField(
                    value = newTitle,
                    onValueChange = { newTitle = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    enabled = newTitle.isNotBlank(),
                    onClick = {
                        scope.launch { libraryManager.renameItem(target.id, newTitle) }
                        renamingItem = null
                    }
                ) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { renamingItem = null }) { Text("取消") } }
        )
    }

    // Move Item to Folder Dialog
    movingItem?.let { target ->
        var customNewFolder by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { movingItem = null },
            title = { Text("移动到文件夹") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
                        items(allFolders, key = { it }) { folder ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        scope.launch { libraryManager.moveItemToFolder(target.id, folder) }
                                        movingItem = null
                                    }
                                    .padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.Folder, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(10.dp))
                                Text(folder, modifier = Modifier.weight(1f))
                                if (folder == target.folderTag) {
                                    Icon(Icons.Rounded.Check, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = customNewFolder,
                            onValueChange = { customNewFolder = it },
                            placeholder = { Text("或新建文件夹并移入") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            enabled = customNewFolder.isNotBlank(),
                            onClick = {
                                scope.launch { libraryManager.moveItemToFolder(target.id, customNewFolder.trim()) }
                                movingItem = null
                            }
                        ) { Text("移入") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { movingItem = null }) { Text("关闭") } }
        )
    }

    inspectingItem?.let { target ->
        FileLocationDetailsDialog(item = target, onDismiss = { inspectingItem = null })
    }

    transferringItem?.let { target ->
        TransferToPcDialog(
            item = target,
            savedRepos = savedRepos,
            discoveredPeers = discoveredPeers,
            lanClient = lanClient,
            lanServerPort = lanServerPort,
            taskManager = taskManager,
            onDismiss = { transferringItem = null },
            onTransferCompleted = { targetBaseUrl ->
                if (activeRepo?.baseUrl.equals(targetBaseUrl, ignoreCase = true)) {
                    refresh++
                }
            }
        )
    }

    if (showStorageLocationSheet) {
        StorageLocationModalSheet(
            libraryManager = libraryManager,
            taskManager = taskManager,
            onOpenExternalSources = {
                showStorageLocationSheet = false
                onOpenExternalSources()
            },
            onDismiss = { showStorageLocationSheet = false }
        )
    }
}

