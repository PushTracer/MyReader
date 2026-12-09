package com.myreader.feature.bookshelf

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Slideshow
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.myreader.core.cloud.GitHubSyncManager
import com.myreader.core.lan.LanCatalogItem
import com.myreader.core.lan.LanDiscoveredPeer
import com.myreader.core.lan.LanHandoffItem
import com.myreader.core.lan.LanSyncClient
import com.myreader.core.lan.LanSyncServer
import com.myreader.core.lan.SavedLanRepository
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import com.myreader.core.tasks.BackgroundTaskManager
import com.myreader.core.tasks.TaskKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    var selectedFolder by mutableStateOf<String?>(null)
    var selectedRemoteFolder by mutableStateOf<String?>(null)
    var selectedFilter by mutableStateOf<MediaType?>(null)
    var searchExpanded by mutableStateOf(false)
    var searchQuery by mutableStateOf("")
    var listMode by mutableStateOf(runCatching { prefs.getBoolean("list_mode", false) }.getOrDefault(false))
        private set
    var hideCovers by mutableStateOf(runCatching { prefs.getBoolean("hide_covers", false) }.getOrDefault(false))
        private set

    val remoteCatalogCache = mutableStateMapOf<String, List<LanCatalogItem>>()
    val gridState = LazyGridState()

    fun toggleListMode() {
        listMode = !listMode
        runCatching { prefs.edit().putBoolean("list_mode", listMode).apply() }
    }

    fun toggleHideCovers() {
        hideCovers = !hideCovers
        runCatching { prefs.edit().putBoolean("hide_covers", hideCovers).apply() }
    }

    fun updateRemoteItemProgress(
        baseUrl: String,
        remoteItemId: String,
        position: Long,
        total: Long,
        progress: Float,
        openedAt: Long = System.currentTimeMillis()
    ) {
        val current = remoteCatalogCache[baseUrl] ?: return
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
        remoteCatalogCache[baseUrl] = updated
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
    val allItems by publicItemsFlow.collectAsState(initial = emptyList())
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
        val repo = activeRepo ?: return@LaunchedEffect
        val oldKey = state.selectedRepoUrl?.lowercase().orEmpty()
        val newKey = repo.baseUrl.lowercase()
        if (oldKey.isNotEmpty() && oldKey != newKey) {
            state.remoteCatalogCache[oldKey]?.let { oldCache ->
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
    var remoteLoading by remember { mutableStateOf(false) }
    var remoteError by remember { mutableStateOf<String?>(null) }

    // Bidirectional cross-device handoff suggestion (lightweight GET /api/handoff/latest)
    var peerHandoff by remember { mutableStateOf<Pair<SavedLanRepository, LanHandoffItem>?>(null) }
    var dismissedHandoffKey by remember { mutableStateOf<String?>(null) }

    // Batch multi-select mode (works on BOTH Local Shelf and Remote PC Shelf!)
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showBatchMoveDialog by remember { mutableStateOf(false) }
    var showBatchDeleteConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(activeRepo?.baseUrl) {
        selectionMode = false
        selectedIds = emptySet()
    }

    LaunchedEffect(savedRepos, allItems.firstOrNull()?.lastOpenedAt, activeRepo) {
        if (activeRepo != null || savedRepos.isEmpty()) {
            peerHandoff = null
            return@LaunchedEffect
        }
        val localLatestTs = allItems.maxOfOrNull { it.lastOpenedAt } ?: 0L
        var best: Pair<SavedLanRepository, LanHandoffItem>? = null
        for (repo in savedRepos.sortedByDescending { it.isPcHost }.take(3)) {
            val hit = lanClient.fetchPeerLatestHandoff(repo.baseUrl).getOrNull() ?: continue
            if (hit.lastOpenedAt > localLatestTs && hit.itemId.isNotBlank()) {
                if (best == null || hit.lastOpenedAt > best.second.lastOpenedAt) {
                    best = repo to hit
                }
            }
        }
        peerHandoff = best
    }

    val listMode = state.listMode
    val hideCovers = state.hideCovers
    val selectedFolder = state.selectedFolder
    val selectedRemoteFolder = state.selectedRemoteFolder
    val selectedFilter = state.selectedFilter
    val searchExpanded = state.searchExpanded
    val searchQuery = state.searchQuery

    // Clean Modal Sheets & Dialogs (eliminates 3-row chip clutter)
    var showRepoSheet by remember { mutableStateOf(false) }
    var showStorageLocationSheet by remember { mutableStateOf(false) }
    var showFolderSheet by remember { mutableStateOf(false) }
    var showCreateFolderDialog by remember { mutableStateOf(false) }
    var renamingItem by remember { mutableStateOf<LibraryItemEntity?>(null) }
    var movingItem by remember { mutableStateOf<LibraryItemEntity?>(null) }
    var inspectingItem by remember { mutableStateOf<LibraryItemEntity?>(null) }
    var transferringItem by remember { mutableStateOf<LibraryItemEntity?>(null) }
    val currentStoragePath by libraryManager.currentStoragePath.collectAsState()

    fun loadActiveRemoteCatalog(repo: SavedLanRepository, silent: Boolean = false) {
        scope.launch {
            val cacheKey = repo.baseUrl.lowercase()
            if (!silent || state.remoteCatalogCache[cacheKey].isNullOrEmpty()) {
                remoteLoading = true
            }
            remoteError = null
            lanClient.fetchDeviceInfo(repo.baseUrl).onSuccess { info ->
                lanClient.saveConnectedRepository(repo.baseUrl, info)
            }
            lanClient.fetchCatalog(repo.baseUrl)
                .onSuccess { list ->
                    state.remoteCatalogCache[cacheKey] = list
                    remoteError = null
                }
                .onFailure { err ->
                    if (state.remoteCatalogCache[cacheKey].isNullOrEmpty()) {
                        remoteError = err.message ?: "无法连接到该仓库"
                    }
                }
            remoteLoading = false
        }
    }

    LaunchedEffect(activeRepo?.baseUrl) {
        val repo = activeRepo
        if (repo != null) {
            val hasCache = !state.remoteCatalogCache[repo.baseUrl.lowercase()].isNullOrEmpty()
            loadActiveRemoteCatalog(repo, silent = hasCache)
        } else {
            remoteError = null
        }
    }

    val localFolderCategories = remember(savedFolders, allItems) {
        buildLocalFolderCategories(savedFolders, allItems)
    }
    val allFolders = remember(localFolderCategories) {
        localFolderCategories.map { it.name }
    }

    val remoteFolderCategories = remember(remoteCatalog) {
        buildRemoteFolderCategories(remoteCatalog)
    }
    val remoteFolders = remember(remoteFolderCategories) {
        remoteFolderCategories.map { it.name }
    }

    var ftsMatchedIds by remember { mutableStateOf<Set<String>?>(null) }
    LaunchedEffect(searchQuery, activeRepo, allItems.size) {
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

    val filteredItems = remember(allItems, selectedFolder, selectedFilter, searchQuery, ftsMatchedIds) {
        val trimmed = searchQuery.trim()
        allItems.filter { item ->
            val matchFolder = selectedFolder == null || item.folderTag == selectedFolder
            val matchType = selectedFilter == null || item.resolvedType() == selectedFilter
            val matchQuery = trimmed.isBlank() ||
                (ftsMatchedIds?.contains(item.id) == true) ||
                item.title.contains(trimmed, ignoreCase = true) ||
                item.folderTag.contains(trimmed, ignoreCase = true)
            matchFolder && matchType && matchQuery
        }
    }

    val filteredRemoteItems = remember(remoteCatalog, selectedRemoteFolder, selectedFilter, searchQuery) {
        remoteCatalog.filter { item ->
            val folder = item.folderTag.ifBlank { "默认书架" }
            val matchFolder = selectedRemoteFolder == null || folder == selectedRemoteFolder
            val matchType = selectedFilter == null || MediaType.fromWireName(item.mediaType) == selectedFilter
            val matchQuery = searchQuery.isBlank() ||
                item.title.contains(searchQuery.trim(), ignoreCase = true) ||
                folder.contains(searchQuery.trim(), ignoreCase = true)
            matchFolder && matchType && matchQuery
        }
    }

    val recentHero = remember(allItems, selectedFolder, selectedFilter, searchQuery, activeRepo) {
        if (activeRepo == null && selectedFolder == null && selectedFilter == null && searchQuery.isBlank()) {
            allItems.firstOrNull()
        } else null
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

    val gridColumns = when {
        listMode && isExpandedScreen -> 2
        listMode -> 1
        isExpandedScreen -> 4
        else -> 2
    }

    LazyVerticalGrid(
        state = state.gridState,
        columns = GridCells.Fixed(gridColumns),
        contentPadding = PaddingValues(
            start = if (isExpandedScreen) 28.dp else 18.dp,
            end = if (isExpandedScreen) 28.dp else 18.dp,
            top = 12.dp,
            bottom = 116.dp
        ),
        horizontalArrangement = Arrangement.spacedBy(if (listMode) 12.dp else 14.dp),
        verticalArrangement = Arrangement.spacedBy(if (listMode) 10.dp else 18.dp),
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
    ) {
        // 1. Clean Workspace Top Bar with Interactive Repository Switcher Dropdown
        item(span = { GridItemSpan(gridColumns) }) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    // Workspace / Repository Switcher Pill (Notion / Plex / Infuse Pattern)
                    Surface(
                        onClick = { showRepoSheet = true },
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                        border = BorderStroke(
                            0.8.dp,
                            if (activeRepo != null) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                            else MaterialTheme.colorScheme.outline
                        ),
                        modifier = Modifier.weight(1f, fill = false)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when {
                                            activeRepo != null && remoteError == null -> Color(0xFF28A765)
                                            discoveredPeers.isNotEmpty() -> Color(0xFF28A765)
                                            else -> MaterialTheme.colorScheme.primary
                                        }
                                    )
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f, fill = false)) {
                                Text(
                                    text = activeRepo?.deviceName ?: "本机书库",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = when {
                                        activeRepo != null -> "${remoteCatalog.size} 项 · 实时预览零占用"
                                        discoveredPeers.isNotEmpty() -> "${allItems.size} 藏品 · 发现 ${discoveredPeers.size} 台设备"
                                        savedRepos.isNotEmpty() -> "${allItems.size} 藏品 · ${savedRepos.size} 个同步仓库"
                                        else -> "${allItems.size} 部藏品 · 点击切换仓库"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(Modifier.width(6.dp))
                            Icon(
                                Icons.Rounded.KeyboardArrowDown,
                                contentDescription = "切换书库仓库",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    Spacer(Modifier.width(8.dp))

                    // Minimalist Action Cluster
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        HeaderIconPill(
                            icon = if (searchExpanded) Icons.Rounded.Close else Icons.Rounded.Search,
                            contentDescription = "搜索",
                            active = searchExpanded,
                            onClick = {
                                state.searchExpanded = !searchExpanded
                                if (!state.searchExpanded) state.searchQuery = ""
                            }
                        )
                        HeaderIconPill(
                            icon = if (hideCovers) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            contentDescription = if (hideCovers) "显示封面" else "隐藏封面",
                            active = hideCovers,
                            onClick = {
                                state.toggleHideCovers()
                                Toast.makeText(
                                    context,
                                    if (state.hideCovers) "已开启隐藏封面模式" else "已恢复显示封面",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        )
                        HeaderIconPill(
                            icon = Icons.Rounded.Checklist,
                            contentDescription = if (selectionMode) "退出多选" else "批量多选",
                            active = selectionMode,
                            onClick = {
                                selectionMode = !selectionMode
                                if (!selectionMode) selectedIds = emptySet()
                            }
                        )
                        HeaderIconPill(
                            icon = if (listMode) Icons.Rounded.GridView else Icons.AutoMirrored.Rounded.ViewList,
                            contentDescription = "切换视图",
                            active = listMode,
                            onClick = { state.toggleListMode() }
                        )
                        if (activeRepo != null) {
                            HeaderIconPill(
                                icon = Icons.Rounded.Refresh,
                                contentDescription = "刷新远程仓库",
                                active = false,
                                onClick = { loadActiveRemoteCatalog(activeRepo) }
                            )
                        } else {
                            Surface(
                                onClick = { multiImportLauncher.launch(arrayOf("*/*")) },
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(40.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Icons.Rounded.Add,
                                        contentDescription = "导入文件",
                                        tint = MaterialTheme.colorScheme.onPrimary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                AnimatedVisibility(visible = searchExpanded) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { state.searchQuery = it },
                        placeholder = { Text(if (activeRepo != null) "搜索「${activeRepo.deviceName}」中的文件…" else "搜索书名、文档或视频…") },
                        leadingIcon = { Icon(Icons.Rounded.Search, null, Modifier.size(18.dp)) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                // Clear Current-Location Breadcrumb Status Strip
                CurrentLocationBreadcrumbBar(
                    activeRepoName = activeRepo?.deviceName,
                    isRemoteRepo = activeRepo != null,
                    folderName = if (activeRepo == null) selectedFolder else selectedRemoteFolder,
                    filterBadge = selectedFilter?.badge,
                    hideCovers = hideCovers,
                    onJumpToLocalRoot = {
                        state.selectedRepoUrl = null
                        state.selectedRepoDeviceId = null
                        state.selectedFolder = null
                        state.selectedRemoteFolder = null
                        state.selectedFilter = null
                    },
                    onClearFolder = {
                        if (activeRepo == null) state.selectedFolder = null
                        else state.selectedRemoteFolder = null
                    },
                    onClearFilter = { state.selectedFilter = null }
                )

                // Batch Multi-Select Inline Action Bar (Zero overlap with NavigationRail or Bottom Dock!)
                AnimatedVisibility(visible = selectionMode) {
                    val currentVisibleIds = if (activeRepo != null) {
                        filteredRemoteItems.map { it.id }
                    } else {
                        filteredItems.map { it.id }
                    }
                    val allSelected = currentVisibleIds.isNotEmpty() && currentVisibleIds.all { it in selectedIds }
                    val primaryPcRepo = savedRepos.sortedByDescending { it.isPcHost }.firstOrNull()

                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.11f),
                        border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "已选 ${selectedIds.size} 项",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            TextButton(
                                onClick = {
                                    selectedIds = if (allSelected) emptySet() else currentVisibleIds.toSet()
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) { Text(if (allSelected) "全不选" else "全选") }

                            Spacer(Modifier.weight(1f))

                            if (activeRepo != null) {
                                Button(
                                    enabled = selectedIds.isNotEmpty(),
                                    onClick = {
                                        val targets = filteredRemoteItems.filter { it.id in selectedIds }
                                        if (targets.isNotEmpty()) {
                                            taskManager.enqueue(
                                                title = "批量下载 ${targets.size} 项到本机",
                                                kind = TaskKind.LAN_DOWNLOAD,
                                                initialDetail = "从 ${activeRepo.deviceName} 下载并同步进度"
                                            ) { reporter ->
                                                var ok = 0
                                                targets.forEachIndexed { idx, rItem ->
                                                    reporter.update(idx.toFloat() / targets.size, "正在下载 ${idx + 1}/${targets.size} · ${rItem.title}")
                                                    val res = lanClient.saveItemToLocalWithProgress(activeRepo.baseUrl, rItem)
                                                    if (res.isSuccess) ok++
                                                }
                                                "批量下载完成：成功保存 $ok/${targets.size} 项到本机书库"
                                            }
                                            Toast.makeText(context, "已加入后台批量下载队列 (${targets.size} 项)", Toast.LENGTH_SHORT).show()
                                            selectionMode = false
                                            selectedIds = emptySet()
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                ) { Text("下载到本机") }
                            } else {
                                OutlinedButton(
                                    enabled = selectedIds.isNotEmpty(),
                                    onClick = { showBatchMoveDialog = true },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) { Text("移动分类") }

                                if (primaryPcRepo != null) {
                                    OutlinedButton(
                                        enabled = selectedIds.isNotEmpty(),
                                        onClick = {
                                            val targets = filteredItems.filter { it.id in selectedIds }
                                            if (targets.isNotEmpty()) {
                                                taskManager.enqueue(
                                                    title = "批量转存 ${targets.size} 项到 ${primaryPcRepo.deviceName}",
                                                    kind = TaskKind.PC_UPLOAD_OFFLOAD,
                                                    initialDetail = "准备批量传输…"
                                                ) { reporter ->
                                                    var ok = 0
                                                    targets.forEachIndexed { idx, lItem ->
                                                        reporter.update(idx.toFloat() / targets.size, "正在转存 ${idx + 1}/${targets.size} · ${lItem.title}")
                                                        val res = lanClient.uploadItemToPcHost(primaryPcRepo.baseUrl, lItem, offloadAndFreeLocalSpace = false)
                                                        if (res.isSuccess) ok++
                                                    }
                                                    "已批量备份 $ok/${targets.size} 项到 ${primaryPcRepo.deviceName}"
                                                }
                                                Toast.makeText(context, "已开始批量转存 ${targets.size} 项到 ${primaryPcRepo.deviceName}", Toast.LENGTH_SHORT).show()
                                                selectionMode = false
                                                selectedIds = emptySet()
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                    ) { Text("传电脑") }
                                }

                                TextButton(
                                    enabled = selectedIds.isNotEmpty(),
                                    onClick = { showBatchDeleteConfirm = true },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) { Text("删除", color = MaterialTheme.colorScheme.error) }
                            }
                        }
                    }
                }
            }
        }

        // 2. Compact Editorial Continue-Reading Strip (Local Home) OR Remote Sync Action Strip
        if (activeRepo != null) {
            item(span = { GridItemSpan(gridColumns) }) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
                    border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            if (activeRepo.isPcHost) Icons.Rounded.Computer else Icons.Rounded.WifiTethering,
                            null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (activeRepo.freeSpaceBytes > 0L)
                                    "电脑剩余 ${LocalLibraryManager.formatBytes(activeRepo.freeSpaceBytes)} · 点按直看视频/PDF/Word"
                                else "实时流式仓库 · 点按直看视频/PDF/Word",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Surface(
                            onClick = {
                                scope.launch {
                                    lanClient.syncProgressBidirectional(activeRepo.baseUrl)
                                        .onSuccess { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
                                        .onFailure { Toast.makeText(context, "同步失败：${it.message}", Toast.LENGTH_SHORT).show() }
                                }
                            },
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Icon(Icons.Rounded.Sync, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(4.dp))
                                Text("同步进度", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        } else {
            val handoffPair = peerHandoff
            val handoffKey = handoffPair?.let { "${it.first.baseUrl}_${it.second.itemId}_${it.second.lastOpenedAt}" }
            if (handoffPair != null && handoffKey != dismissedHandoffKey) {
                item(span = { GridItemSpan(gridColumns) }) {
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
                                    text = "跨设备接力 · ${handoffRepo.deviceName} 刚刚在看",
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
                                onClick = { dismissedHandoffKey = handoffKey },
                                modifier = Modifier.size(24.dp)
                            ) {
                                Icon(Icons.Rounded.Close, "忽略", modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            if (recentHero != null) {
                item(span = { GridItemSpan(gridColumns) }) {
                    CompactContinueStrip(item = recentHero, hideCovers = hideCovers, onClick = { onOpenItem(recentHero) })
                }
            }
        }

        // 3. ONE Single Clean Filter Bar (Folder Picker Pill + Sleek Format Pills — works on BOTH Local & Remote PC!)
        item(span = { GridItemSpan(gridColumns) }) {
            val activeFolderLabel = if (activeRepo == null) selectedFolder else selectedRemoteFolder
            val showFolderPill = activeRepo == null || remoteFolders.size > 1 || selectedRemoteFolder != null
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
                                    text = activeFolderLabel ?: "全部文件夹",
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
                        onClick = { state.selectedFilter = null }
                    )
                }

                items(MediaType.entries, key = { it.name }) { type ->
                    val count = if (activeRepo != null) {
                        remoteCatalog.count {
                            (selectedRemoteFolder == null || it.folderTag.ifBlank { "默认书架" } == selectedRemoteFolder) &&
                                MediaType.fromWireName(it.mediaType) == type
                        }
                    } else {
                        allItems.count { (selectedFolder == null || it.folderTag == selectedFolder) && it.resolvedType() == type }
                    }
                    if (count > 0 || selectedFilter == type) {
                        MinimalFilterPill(
                            label = "${type.badge} $count",
                            selected = selectedFilter == type,
                            onClick = { state.selectedFilter = if (selectedFilter == type) null else type }
                        )
                    }
                }
            }
        }

        // 4. Unified Content Area (Remote OR Local, Grid OR List)
        if (activeRepo != null) {
            when {
                remoteLoading -> {
                    item(span = { GridItemSpan(gridColumns) }) {
                        Box(modifier = Modifier.fillMaxWidth().padding(vertical = 56.dp), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                CircularProgressIndicator()
                                Text("正在载入「${activeRepo.deviceName}」书库…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                remoteError != null -> {
                    item(span = { GridItemSpan(gridColumns) }) {
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)
                        ) {
                            Column(
                                modifier = Modifier.padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text("仓库暂时离线：$remoteError", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Medium)
                                Text("请确认电脑端 MyReaderDesktop.exe 已打开且与手机在同一 Wi-Fi。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Button(onClick = { loadActiveRemoteCatalog(activeRepo) }) { Text("重试连接") }
                            }
                        }
                    }
                }
                filteredRemoteItems.isEmpty() -> {
                    item(span = { GridItemSpan(gridColumns) }) {
                        EmptyShelfCard(
                            title = "当前远程仓库暂无匹配内容",
                            subtitle = "可切换上方格式筛选，或在电脑端拖入视频、PDF、Word 与漫画文件。",
                            actionLabel = "刷新仓库",
                            onAction = { loadActiveRemoteCatalog(activeRepo) }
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
                        val thumbUrl = lanClient.buildThumbUrl(activeRepo.baseUrl, remoteItem.id, activeRepo.isPcHost)
                        val repoAuthHeaders = remember(activeRepo.baseUrl, activeRepo.authToken) {
                            lanClient.authHeadersFor(activeRepo.baseUrl)
                        }
                        val thumbModel = remember(thumbUrl, repoAuthHeaders) {
                            ImageRequest.Builder(context)
                                .data(thumbUrl)
                                .apply { repoAuthHeaders.forEach { (k, v) -> addHeader(k, v) } }
                                .build()
                        }
                        val isSelected = remoteItem.id in selectedIds
                        val toggleSelect: () -> Unit = {
                            selectedIds = if (isSelected) selectedIds - remoteItem.id else selectedIds + remoteItem.id
                        }
                        if (listMode) {
                            EditorialRemoteListRow(
                                remote = remoteItem,
                                thumbModel = thumbModel,
                                hideCovers = hideCovers,
                                selectionMode = selectionMode,
                                selected = isSelected,
                                onLivePreview = { if (selectionMode) toggleSelect() else onLivePreviewRemoteItem(activeRepo.baseUrl, remoteItem) },
                                onSaveLocal = onSaveLocal
                            )
                        } else {
                            EditorialRemotePosterCard(
                                remote = remoteItem,
                                thumbModel = thumbModel,
                                hideCovers = hideCovers,
                                selectionMode = selectionMode,
                                selected = isSelected,
                                onLivePreview = { if (selectionMode) toggleSelect() else onLivePreviewRemoteItem(activeRepo.baseUrl, remoteItem) },
                                onSaveLocal = onSaveLocal
                            )
                        }
                    }
                }
            }
        } else {
            if (filteredItems.isEmpty()) {
                item(span = { GridItemSpan(gridColumns) }) {
                    EmptyShelfCard(
                        title = when {
                            searchQuery.isNotBlank() -> "未找到匹配作品"
                            selectedFolder != null -> "文件夹「$selectedFolder」为空"
                            else -> "书库静候佳作"
                        },
                        subtitle = "点按右上角「+」批量导入 PDF、小说、Word、PPT、漫画与视频，或点左上角切换电脑仓库实时直看。",
                        actionLabel = if (searchQuery.isBlank()) "批量导入本地文件" else null,
                        onAction = { multiImportLauncher.launch(arrayOf("*/*")) }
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
                    val toggleSelect: () -> Unit = {
                        selectedIds = if (isSelected) selectedIds - item.id else selectedIds + item.id
                    }
                    if (listMode) {
                        EditorialLocalListRow(
                            item = item,
                            hideCovers = hideCovers,
                            selectionMode = selectionMode,
                            selected = isSelected,
                            onClick = { if (selectionMode) toggleSelect() else onOpenItem(item) },
                            onTransferToPc = { transferringItem = item },
                            onRename = { renamingItem = item },
                            onMoveFolder = { movingItem = item },
                            onCompressPdf = if (item.resolvedType() == MediaType.PDF) ({ onCompressPdf(item) }) else null,
                            onShowDetails = { inspectingItem = item },
                            onUploadGitHub = onUploadGh,
                            onDelete = { scope.launch { libraryManager.deleteItem(item) } }
                        )
                    } else {
                        EditorialLocalPosterCard(
                            item = item,
                            hideCovers = hideCovers,
                            selectionMode = selectionMode,
                            selected = isSelected,
                            onClick = { if (selectionMode) toggleSelect() else onOpenItem(item) },
                            onTransferToPc = { transferringItem = item },
                            onRename = { renamingItem = item },
                            onMoveFolder = { movingItem = item },
                            onCompressPdf = if (item.resolvedType() == MediaType.PDF) ({ onCompressPdf(item) }) else null,
                            onShowDetails = { inspectingItem = item },
                            onUploadGitHub = onUploadGh,
                            onDelete = { scope.launch { libraryManager.deleteItem(item) } }
                        )
                    }
                }
            }
        }
    }

    // === Modal Sheet 1: Workspace & Repository Switcher ===
    if (showRepoSheet) {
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
            onDismissRequest = { if (!connecting) showRepoSheet = false },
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
                Text("切换书库仓库", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    text = "在本地书库与已连接的电脑/设备仓库间无缝切换，远程视频、PDF、Word 等格式直接实时预览零占用。",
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
                        state.selectedRepoUrl = null
                        state.selectedRepoDeviceId = null
                        state.selectedRemoteFolder = null
                        showRepoSheet = false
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
                                append("免防火墙反向隧道已就绪")
                            } else {
                                append(repo.baseUrl)
                            }
                            if (repo.freeSpaceBytes > 0L) append(" · 余 ${LocalLibraryManager.formatBytes(repo.freeSpaceBytes)}")
                        },
                        selected = isSelected,
                        trailingAction = {
                            IconButton(onClick = {
                                lanClient.removeSavedRepository(repo.baseUrl)
                                if (repo.deviceId.isNotBlank()) {
                                    lanServer.revokePairedPeer(repo.deviceId)
                                }
                                if (isSelected) {
                                    state.selectedRepoUrl = null
                                    state.selectedRepoDeviceId = null
                                    state.selectedRemoteFolder = null
                                }
                            }) {
                                Icon(Icons.Rounded.LinkOff, "移除", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                            }
                        },
                        onClick = {
                            state.selectedRepoUrl = repo.baseUrl
                            state.selectedRepoDeviceId = repo.deviceId.takeIf { it.isNotBlank() }
                            state.selectedRemoteFolder = null
                            state.selectedFilter = null
                            showRepoSheet = false
                        }
                    )
                }

                // Auto-Discovered LAN Devices
                if (unsavedDiscovered.isNotEmpty()) {
                    Text("局域网自动发现（点击即连）", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    unsavedDiscovered.forEach { peer ->
                        RepoSheetRow(
                            icon = Icons.Rounded.WifiTethering,
                            title = peer.deviceName,
                            subtitle = "${peer.host}:${peer.port} · ${peer.itemCount} 项",
                            selected = false,
                            onClick = {
                                connecting = true
                                scope.launch {
                                    lanClient.connectAndSaveRepository("${peer.host}:${peer.port}", lanServerPort, pairingCodeInput)
                                        .onSuccess { saved ->
                                            state.selectedRepoUrl = saved.baseUrl
                                            state.selectedRepoDeviceId = saved.deviceId.takeIf { it.isNotBlank() }
                                            state.selectedRemoteFolder = null
                                            state.selectedFilter = null
                                            showRepoSheet = false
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
                            scope.launch {
                                lanClient.connectAndSaveRepository(manualHost, lanServerPort, pairingCodeInput)
                                    .onSuccess { saved ->
                                        state.selectedRepoUrl = saved.baseUrl
                                        state.selectedRepoDeviceId = saved.deviceId.takeIf { it.isNotBlank() }
                                        state.selectedRemoteFolder = null
                                        state.selectedFilter = null
                                        showRepoSheet = false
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
                    Text("管理本机共享与大文件转存到电脑 →")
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
                                onClick = { state.selectedRemoteFolder = null; showFolderSheet = false }
                            )
                        }
                        items(remoteFolderCategories, key = { "remote_${it.name}" }) { entry ->
                            RepoSheetRow(
                                icon = Icons.Rounded.Folder,
                                title = entry.name,
                                subtitle = "${entry.count} 项内容",
                                selected = selectedRemoteFolder == entry.name,
                                onClick = { state.selectedRemoteFolder = entry.name; showFolderSheet = false }
                            )
                        }
                    } else {
                        item(key = "__all_local_folders__") {
                            RepoSheetRow(
                                icon = Icons.Rounded.FolderOpen,
                                title = "全部文件夹",
                                subtitle = "共 ${allItems.size} 部作品",
                                selected = selectedFolder == null,
                                onClick = { state.selectedFolder = null; showFolderSheet = false }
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
                                            if (selectedFolder == folder) state.selectedFolder = null
                                        }
                                    }) {
                                        Icon(Icons.Rounded.DeleteOutline, "删除文件夹", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                                    }
                                }) else null,
                                onClick = { state.selectedFolder = folder; showFolderSheet = false }
                            )
                        }
                    }
                }
            }
        }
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
                                scope.launch {
                                    targets.forEach { item -> database.libraryDao().updateFolder(item.id, folder) }
                                    Toast.makeText(context, "已移动 ${targets.size} 项到「$folder」", Toast.LENGTH_SHORT).show()
                                    selectionMode = false
                                    selectedIds = emptySet()
                                    showBatchMoveDialog = false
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

    // Batch Delete Confirm Dialog
    if (showBatchDeleteConfirm) {
        val targets = filteredItems.filter { it.id in selectedIds }
        AlertDialog(
            onDismissRequest = { showBatchDeleteConfirm = false },
            title = { Text("确认批量删除") },
            text = { Text("确定要从本机书库移出并删除选中的 ${targets.size} 项文件吗？此操作不可撤销。") },
            confirmButton = {
                Button(
                    onClick = {
                        scope.launch {
                            targets.forEach { item -> libraryManager.deleteItem(item) }
                            Toast.makeText(context, "已删除 ${targets.size} 项", Toast.LENGTH_SHORT).show()
                            selectionMode = false
                            selectedIds = emptySet()
                            showBatchDeleteConfirm = false
                        }
                    }
                ) { Text("确认删除") }
            },
            dismissButton = { TextButton(onClick = { showBatchDeleteConfirm = false }) { Text("取消") } }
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
                            state.selectedFolder = trimmed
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
                    activeRepo?.let { loadActiveRemoteCatalog(it) }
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

@Composable
private fun HeaderIconPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.75.dp, if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
        modifier = Modifier.size(40.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                icon,
                contentDescription = contentDescription,
                tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(19.dp)
            )
        }
    }
}

@Composable
private fun MinimalFilterPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
        border = BorderStroke(0.7.dp, if (selected) Color.Transparent else MaterialTheme.colorScheme.outline)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
        )
    }
}

@Composable
private fun RepoSheetRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    selected: Boolean,
    trailingAction: (@Composable () -> Unit)? = null,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        border = BorderStroke(0.8.dp, if (selected) MaterialTheme.colorScheme.primary else Color.Transparent),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                icon,
                null,
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (selected) {
                Icon(Icons.Rounded.Check, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            }
            trailingAction?.invoke()
        }
    }
}

@Composable
private fun CurrentLocationBreadcrumbBar(
    activeRepoName: String?,
    isRemoteRepo: Boolean,
    folderName: String?,
    filterBadge: String?,
    hideCovers: Boolean,
    onJumpToLocalRoot: () -> Unit,
    onClearFolder: () -> Unit,
    onClearFilter: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
        border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (isRemoteRepo) Color(0xFF28A765) else MaterialTheme.colorScheme.primary)
            )
            Text(
                text = "当前位置：",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = activeRepoName ?: "本机书库",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (isRemoteRepo) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable(enabled = folderName != null || filterBadge != null) {
                    onClearFolder()
                    onClearFilter()
                }
            )
            if (!folderName.isNullOrBlank()) {
                Text("›", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    text = folderName,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable { onClearFilter() }
                )
            }
            if (!filterBadge.isNullOrBlank()) {
                Text("›", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Surface(
                    onClick = onClearFilter,
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                ) {
                    Text(
                        text = "$filterBadge ×",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            if (hideCovers) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.14f)
                ) {
                    Text(
                        text = "无图防窥",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            if (isRemoteRepo) {
                Text(
                    text = "返回本机",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable(onClick = onJumpToLocalRoot)
                )
            }
        }
    }
}

@Composable
private fun CompactContinueStrip(
    item: LibraryItemEntity,
    hideCovers: Boolean = false,
    onClick: () -> Unit
) {
    val type = item.resolvedType()
    val coverFile = remember(item.coverPath) { item.coverPath?.takeIf { it.isNotBlank() }?.let { File(it) } }
    val pct = (item.progress.coerceIn(0f, 1f) * 100).toInt()

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline),
        shadowElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BookSpineCoverBox(
                type = type,
                imageModel = coverFile,
                hideCover = hideCovers,
                modifier = Modifier.size(width = 46.dp, height = 62.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    text = "继续上次 · ${type.badge}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                LinearProgressIndicator(
                    progress = { item.progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(99.dp))
                )
            }
            Spacer(Modifier.width(12.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primary
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Icon(Icons.Rounded.PlayArrow, null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(2.dp))
                    Text("${pct}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun BookSpineCoverBox(
    type: MediaType,
    imageModel: Any?,
    hideCover: Boolean = false,
    modifier: Modifier = Modifier
) {
    val gradient = coverGradientFor(type)
    var imageLoadFailed by remember(imageModel) { mutableStateOf(false) }
    val showImage = !hideCover && imageModel != null && !imageLoadFailed

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Brush.linearGradient(gradient))
    ) {
        // Always show clean centered format icon underneath / when hidden or 404!
        Icon(
            imageVector = typeIconFor(type),
            contentDescription = null,
            tint = Color.White.copy(alpha = if (hideCover) 0.42f else 0.30f),
            modifier = Modifier.size(36.dp).align(Alignment.Center)
        )
        if (showImage) {
            AsyncImage(
                model = imageModel,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                onError = { imageLoadFailed = true },
                onSuccess = { imageLoadFailed = false },
                modifier = Modifier.fillMaxSize()
            )
        }
        // Subtle editorial book-spine sheen on left edge
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .width(8.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(Color.White.copy(alpha = 0.22f), Color.Transparent)
                    )
                )
        )
    }
}

@Composable
private fun EditorialLocalPosterCard(
    item: LibraryItemEntity,
    hideCovers: Boolean = false,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onClick: () -> Unit,
    onTransferToPc: () -> Unit,
    onRename: () -> Unit,
    onMoveFolder: () -> Unit,
    onCompressPdf: (() -> Unit)?,
    onShowDetails: () -> Unit,
    onUploadGitHub: () -> Unit,
    onDelete: () -> Unit
) {
    val type = item.resolvedType()
    val coverFile = remember(item.coverPath) { item.coverPath?.takeIf { it.isNotBlank() }?.let { File(it) } }
    var menuOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        // Full-bleed 2:3 Editorial Cover Poster
        Surface(
            shape = RoundedCornerShape(14.dp),
            shadowElevation = 4.dp,
            border = BorderStroke(
                if (selected) 2.2.dp else 0.5.dp,
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)
            ),
            modifier = Modifier.fillMaxWidth().aspectRatio(0.70f)
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                BookSpineCoverBox(type = type, imageModel = coverFile, hideCover = hideCovers, modifier = Modifier.fillMaxSize())

                // Floating Frosted Format Badge
                Surface(
                    color = Color.Black.copy(alpha = 0.56f),
                    shape = RoundedCornerShape(7.dp),
                    modifier = Modifier.align(Alignment.TopStart).padding(8.dp)
                ) {
                    Text(
                        text = type.badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }

                // Tucked Top-Right Overflow Pill OR Selection Checkmark
                if (selectionMode) {
                    Surface(
                        shape = CircleShape,
                        color = if (selected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.45f),
                        border = BorderStroke(1.2.dp, Color.White),
                        modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).size(26.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            if (selected) {
                                Icon(Icons.Rounded.Check, "已选中", tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                } else {
                    Box(modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)) {
                        Surface(
                            onClick = { menuOpen = true },
                            shape = CircleShape,
                            color = Color.Black.copy(alpha = 0.44f),
                            modifier = Modifier.size(28.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Rounded.MoreVert, "更多", tint = Color.White, modifier = Modifier.size(16.dp))
                            }
                        }
                        LocalItemMenu(
                            expanded = menuOpen,
                            onDismiss = { menuOpen = false },
                            onTransferToPc = onTransferToPc,
                            onRename = onRename,
                            onMoveFolder = onMoveFolder,
                            onCompressPdf = onCompressPdf,
                            onShowDetails = onShowDetails,
                            onUploadGitHub = onUploadGitHub,
                            onDelete = onDelete
                        )
                    }
                }

                if (item.progress > 0.01f) {
                    LinearProgressIndicator(
                        progress = { item.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(3.dp).align(Alignment.BottomCenter)
                    )
                }
            }
        }

        // Clean Editorial Metadata Underneath (Zero button clutter)
        Column(modifier = Modifier.padding(horizontal = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "${LocalLibraryManager.formatBytes(item.fileSizeBytes)} · ${(item.progress * 100).toInt()}%",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun EditorialLocalListRow(
    item: LibraryItemEntity,
    hideCovers: Boolean = false,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onClick: () -> Unit,
    onTransferToPc: () -> Unit,
    onRename: () -> Unit,
    onMoveFolder: () -> Unit,
    onCompressPdf: (() -> Unit)?,
    onShowDetails: () -> Unit,
    onUploadGitHub: () -> Unit,
    onDelete: () -> Unit
) {
    val type = item.resolvedType()
    val coverFile = remember(item.coverPath) { item.coverPath?.takeIf { it.isNotBlank() }?.let { File(it) } }
    var menuOpen by remember { mutableStateOf(false) }

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.08f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            if (selected) 1.5.dp else 0.7.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BookSpineCoverBox(type = type, imageModel = coverFile, hideCover = hideCovers, modifier = Modifier.size(width = 48.dp, height = 66.dp))
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(item.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = "${type.badge} · ${item.folderTag} · ${LocalLibraryManager.formatBytes(item.fileSizeBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                LinearProgressIndicator(
                    progress = { item.progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(0.75f).height(3.dp).clip(RoundedCornerShape(99.dp))
                )
            }
            if (selectionMode) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = if (selected) "已选中" else "未选中",
                    tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(horizontal = 8.dp).size(22.dp)
                )
            } else {
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Rounded.MoreVert, "更多", modifier = Modifier.size(19.dp))
                    }
                    LocalItemMenu(
                        expanded = menuOpen,
                        onDismiss = { menuOpen = false },
                        onTransferToPc = onTransferToPc,
                        onRename = onRename,
                        onMoveFolder = onMoveFolder,
                        onCompressPdf = onCompressPdf,
                        onShowDetails = onShowDetails,
                        onUploadGitHub = onUploadGitHub,
                        onDelete = onDelete
                    )
                }
            }
        }
    }
}

@Composable
private fun LocalItemMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onTransferToPc: () -> Unit,
    onRename: () -> Unit,
    onMoveFolder: () -> Unit,
    onCompressPdf: (() -> Unit)?,
    onShowDetails: () -> Unit,
    onUploadGitHub: () -> Unit,
    onDelete: () -> Unit
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text("转存到电脑 / 设备", fontWeight = FontWeight.SemiBold) },
            leadingIcon = { Icon(Icons.Rounded.Computer, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp)) },
            onClick = { onDismiss(); onTransferToPc() }
        )
        DropdownMenuItem(
            text = { Text("重命名") },
            leadingIcon = { Icon(Icons.Rounded.DriveFileRenameOutline, null, Modifier.size(18.dp)) },
            onClick = { onDismiss(); onRename() }
        )
        DropdownMenuItem(
            text = { Text("移动到文件夹") },
            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.DriveFileMove, null, Modifier.size(18.dp)) },
            onClick = { onDismiss(); onMoveFolder() }
        )
        if (onCompressPdf != null) {
            DropdownMenuItem(
                text = { Text("高画质压缩瘦身") },
                leadingIcon = { Icon(Icons.Rounded.Compress, null, Modifier.size(18.dp)) },
                onClick = { onDismiss(); onCompressPdf() }
            )
        }
        DropdownMenuItem(
            text = { Text("文件位置与详情") },
            leadingIcon = { Icon(Icons.Rounded.Info, null, Modifier.size(18.dp)) },
            onClick = { onDismiss(); onShowDetails() }
        )
        DropdownMenuItem(
            text = { Text("上传到 GitHub 云端") },
            leadingIcon = { Icon(Icons.Rounded.Upload, null, Modifier.size(18.dp)) },
            onClick = { onDismiss(); onUploadGitHub() }
        )
        DropdownMenuItem(
            text = { Text("移出书库并删除") },
            leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, Modifier.size(18.dp)) },
            onClick = { onDismiss(); onDelete() }
        )
    }
}

@Composable
private fun EditorialRemotePosterCard(
    remote: LanCatalogItem,
    thumbModel: Any?,
    hideCovers: Boolean = false,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onLivePreview: () -> Unit,
    onSaveLocal: () -> Unit
) {
    val type = MediaType.fromWireName(remote.mediaType)
    var menuOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onLivePreview),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            shadowElevation = 4.dp,
            border = BorderStroke(
                if (selected) 2.2.dp else 0.5.dp,
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)
            ),
            modifier = Modifier.fillMaxWidth().aspectRatio(0.70f)
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                BookSpineCoverBox(type = type, imageModel = thumbModel, hideCover = hideCovers, modifier = Modifier.fillMaxSize())
                Surface(
                    color = Color.Black.copy(alpha = 0.58f),
                    shape = RoundedCornerShape(7.dp),
                    modifier = Modifier.align(Alignment.TopStart).padding(8.dp)
                ) {
                    Text(
                        text = "${type.badge} · 实时",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                if (selectionMode) {
                    Surface(
                        shape = CircleShape,
                        color = if (selected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.45f),
                        border = BorderStroke(1.2.dp, Color.White),
                        modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).size(26.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            if (selected) {
                                Icon(Icons.Rounded.Check, "已选中", tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                } else {
                    Box(modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)) {
                        Surface(
                            onClick = { menuOpen = true },
                            shape = CircleShape,
                            color = Color.Black.copy(alpha = 0.44f),
                            modifier = Modifier.size(28.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Rounded.MoreVert, "更多", tint = Color.White, modifier = Modifier.size(16.dp))
                            }
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("实时流式预览") },
                                leadingIcon = { Icon(Icons.Rounded.PlayArrow, null, Modifier.size(18.dp)) },
                                onClick = { menuOpen = false; onLivePreview() }
                            )
                            DropdownMenuItem(
                                text = { Text("下载保存到本机") },
                                leadingIcon = { Icon(Icons.Rounded.CloudDownload, null, Modifier.size(18.dp)) },
                                onClick = { menuOpen = false; onSaveLocal() }
                            )
                        }
                    }
                }
                if (remote.progress > 0.01f) {
                    LinearProgressIndicator(
                        progress = { remote.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(3.dp).align(Alignment.BottomCenter)
                    )
                }
            }
        }
        Column(modifier = Modifier.padding(horizontal = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(remote.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                text = "${LocalLibraryManager.formatBytes(remote.fileSizeBytes)} · ${remote.folderTag}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun EditorialRemoteListRow(
    remote: LanCatalogItem,
    thumbModel: Any?,
    hideCovers: Boolean = false,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onLivePreview: () -> Unit,
    onSaveLocal: () -> Unit
) {
    val type = MediaType.fromWireName(remote.mediaType)
    Surface(
        onClick = onLivePreview,
        shape = RoundedCornerShape(16.dp),
        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.08f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            if (selected) 1.5.dp else 0.7.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            BookSpineCoverBox(type = type, imageModel = thumbModel, hideCover = hideCovers, modifier = Modifier.size(width = 48.dp, height = 66.dp))
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(remote.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = "${type.badge} 实时 · ${remote.folderTag.ifBlank { "默认书架" }} · ${LocalLibraryManager.formatBytes(remote.fileSizeBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                LinearProgressIndicator(
                    progress = { remote.progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(0.75f).height(3.dp).clip(RoundedCornerShape(99.dp))
                )
            }
            if (selectionMode) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = if (selected) "已选中" else "未选中",
                    tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(horizontal = 8.dp).size(22.dp)
                )
            } else {
                IconButton(onClick = onSaveLocal) {
                    Icon(Icons.Rounded.CloudDownload, "保存到本机", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

@Composable
private fun EmptyShelfCard(
    title: String,
    subtitle: String,
    actionLabel: String?,
    onAction: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp)
    ) {
        Column(
            modifier = Modifier.padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                Icons.AutoMirrored.Rounded.MenuBook,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.72f),
                modifier = Modifier.size(44.dp)
            )
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (actionLabel != null) {
                Spacer(Modifier.height(4.dp))
                Button(onClick = onAction, shape = RoundedCornerShape(14.dp)) {
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable
fun FileLocationDetailsDialog(
    item: LibraryItemEntity,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val dateFmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("文件位置与详情") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DetailRow("名称", item.title)
                DetailRow("类型", "${item.resolvedType().label} (${item.resolvedType().badge})")
                DetailRow("所属分类", item.folderTag)
                DetailRow("文件大小", LocalLibraryManager.formatBytes(item.fileSizeBytes))
                DetailRow("导入时间", dateFmt.format(Date(item.createdAt)))
                if (item.isPrivate) {
                    DetailRow("安全状态", "AES-256-GCM 64KB 分块加密（应用私有目录）")
                }
                Spacer(Modifier.height(4.dp))
                Text("本地存储路径：", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = item.filePath,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        },
        confirmButton = {
            OutlinedButton(onClick = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("file_path", item.filePath))
                Toast.makeText(context, "已复制文件完整路径", Toast.LENGTH_SHORT).show()
            }) {
                Icon(Icons.Rounded.ContentCopy, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("复制路径")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(12.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

fun coverGradientFor(type: MediaType): List<Color> = when (type) {
    MediaType.PDF -> listOf(Color(0xFF8C3B2B), Color(0xFF471C15))
    MediaType.IMAGE -> listOf(Color(0xFF2E6B6B), Color(0xFF15363B))
    MediaType.TEXT -> listOf(Color(0xFF2D5E4C), Color(0xFF173329))
    MediaType.EPUB -> listOf(Color(0xFF3E4B7A), Color(0xFF1E2540))
    MediaType.WORD -> listOf(Color(0xFF2A5B8C), Color(0xFF163252))
    MediaType.PPT -> listOf(Color(0xFFA84A24), Color(0xFF59220F))
    MediaType.COMIC -> listOf(Color(0xFF8E3B6E), Color(0xFF3E1630))
    MediaType.VIDEO -> listOf(Color(0xFF4B2D66), Color(0xFF1F132E))
    MediaType.AUDIO -> listOf(Color(0xFF285C54), Color(0xFF122C28))
}

fun typeIconFor(type: MediaType) = when (type) {
    MediaType.PDF -> Icons.Rounded.PictureAsPdf
    MediaType.IMAGE -> Icons.Rounded.Image
    MediaType.TEXT, MediaType.EPUB -> Icons.AutoMirrored.Rounded.MenuBook
    MediaType.WORD -> Icons.Rounded.Description
    MediaType.PPT -> Icons.Rounded.Slideshow
    MediaType.COMIC -> Icons.AutoMirrored.Rounded.MenuBook
    MediaType.VIDEO -> Icons.Rounded.Movie
    MediaType.AUDIO -> Icons.Rounded.Headphones
}

@Composable
private fun TransferToPcDialog(
    item: LibraryItemEntity,
    savedRepos: List<SavedLanRepository>,
    discoveredPeers: List<LanDiscoveredPeer>,
    lanClient: LanSyncClient,
    lanServerPort: Int,
    taskManager: BackgroundTaskManager,
    onDismiss: () -> Unit,
    onTransferCompleted: (targetBaseUrl: String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sortedRepos = remember(savedRepos) { savedRepos.sortedByDescending { it.isPcHost } }
    var selectedBaseUrl by remember(sortedRepos) { mutableStateOf(sortedRepos.firstOrNull()?.baseUrl.orEmpty()) }
    var manualAddress by remember { mutableStateOf("") }
    var pairingCodeInput by remember { mutableStateOf("") }
    var connectingManual by remember { mutableStateOf(false) }
    var freeLocalAfterOffload by remember { mutableStateOf(false) }

    val unsavedPeers = remember(discoveredPeers, savedRepos) {
        val savedSet = savedRepos.map { it.baseUrl.trimEnd('/').lowercase() }.toSet()
        discoveredPeers.filter { lanClient.normalizeBaseUrl("${it.host}:${it.port}").lowercase() !in savedSet }
    }

    fun startTransfer(targetUrl: String, targetName: String) {
        taskManager.enqueue(
            title = if (freeLocalAfterOffload) "转存并释放「${item.title}」" else "转存「${item.title}」到 $targetName",
            kind = TaskKind.PC_UPLOAD_OFFLOAD,
            initialDetail = "准备传输 (${LocalLibraryManager.formatBytes(item.fileSizeBytes)})…"
        ) { reporter ->
            val msg = lanClient.uploadItemToPcHost(
                baseUrl = targetUrl,
                item = item,
                offloadAndFreeLocalSpace = freeLocalAfterOffload
            ) { done, total ->
                if (total > 0L) {
                    reporter.update(
                        (done.toDouble() / total).toFloat(),
                        "${LocalLibraryManager.formatBytes(done)} / ${LocalLibraryManager.formatBytes(total)}"
                    )
                } else {
                    reporter.updateIndeterminate("正在传输 ${LocalLibraryManager.formatBytes(done)}…")
                }
            }.getOrThrow()
            onTransferCompleted(targetUrl)
            msg
        }
        Toast.makeText(context, "已开始转存到 $targetName，完成后对端书架将自动刷新", Toast.LENGTH_LONG).show()
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("转存到电脑 / 设备") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(item.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${item.resolvedType().badge} · ${LocalLibraryManager.formatBytes(item.fileSizeBytes)} · 将同步阅读进度与书签",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (sortedRepos.isNotEmpty()) {
                    Text("选择目标设备", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    sortedRepos.forEach { repo ->
                        val selected = selectedBaseUrl.equals(repo.baseUrl, ignoreCase = true)
                        val modeLabel = if (repo.connectionMode == "BRIDGE") "反向桥接直通" else "局域网直连"
                        RepoSheetRow(
                            icon = if (repo.isPcHost) Icons.Rounded.Computer else Icons.Rounded.WifiTethering,
                            title = repo.deviceName,
                            subtitle = buildString {
                                append(modeLabel)
                                if (repo.freeSpaceBytes > 0L) append(" · 剩余 ${LocalLibraryManager.formatBytes(repo.freeSpaceBytes)}")
                            },
                            selected = selected,
                            onClick = { selectedBaseUrl = repo.baseUrl }
                        )
                    }
                }

                if (unsavedPeers.isNotEmpty()) {
                    Text("局域网发现的设备", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    unsavedPeers.forEach { peer ->
                        val url = lanClient.normalizeBaseUrl("${peer.host}:${peer.port}")
                        val selected = selectedBaseUrl.equals(url, ignoreCase = true)
                        RepoSheetRow(
                            icon = Icons.Rounded.WifiTethering,
                            title = peer.deviceName,
                            subtitle = "${peer.host}:${peer.port}",
                            selected = selected,
                            onClick = { selectedBaseUrl = url }
                        )
                    }
                }

                OutlinedTextField(
                    value = pairingCodeInput,
                    onValueChange = { if (it.length <= 6) pairingCodeInput = it },
                    placeholder = { Text("首次配对需输入对端 6 位配对码") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = manualAddress,
                        onValueChange = { manualAddress = it },
                        placeholder = { Text("或输入电脑 IP:端口") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        enabled = manualAddress.isNotBlank() && !connectingManual,
                        onClick = {
                            connectingManual = true
                            scope.launch {
                                lanClient.connectAndSaveRepository(manualAddress, lanServerPort, pairingCodeInput)
                                    .onSuccess { saved ->
                                        selectedBaseUrl = saved.baseUrl
                                        manualAddress = ""
                                        Toast.makeText(context, "已连接 ${saved.deviceName}", Toast.LENGTH_SHORT).show()
                                    }
                                    .onFailure { Toast.makeText(context, "连接失败：${it.message}", Toast.LENGTH_LONG).show() }
                                connectingManual = false
                            }
                        }
                    ) { Text(if (connectingManual) "连接中" else "连接") }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { freeLocalAfterOffload = !freeLocalAfterOffload }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("转存后释放手机空间", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(
                            if (freeLocalAfterOffload) "电脑校验收妥后自动删除本机副本（节省空间）"
                            else "保留手机本地副本，仅向电脑复制一份并自动刷新电脑书架",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(checked = freeLocalAfterOffload, onCheckedChange = { freeLocalAfterOffload = it })
                }
            }
        },
        confirmButton = {
            Button(
                enabled = selectedBaseUrl.isNotBlank(),
                onClick = {
                    val targetName = sortedRepos.firstOrNull { it.baseUrl.equals(selectedBaseUrl, ignoreCase = true) }?.deviceName
                        ?: discoveredPeers.firstOrNull { lanClient.normalizeBaseUrl("${it.host}:${it.port}").equals(selectedBaseUrl, ignoreCase = true) }?.deviceName
                        ?: "电脑端"
                    startTransfer(selectedBaseUrl, targetName)
                }
            ) {
                Text(if (freeLocalAfterOffload) "转存并释放" else "开始转存")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StorageLocationModalSheet(
    libraryManager: LocalLibraryManager,
    taskManager: BackgroundTaskManager,
    onOpenExternalSources: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val currentPath by libraryManager.currentStoragePath.collectAsState()
    val options = remember(currentPath) { libraryManager.availableStorageLocations() }
    var selectedPath by remember(currentPath) { mutableStateOf(currentPath) }
    var customPathInput by remember { mutableStateOf("") }
    var migrateExistingFiles by remember { mutableStateOf(true) }

    val effectiveTargetPath = customPathInput.trim().ifEmpty { selectedPath }
    val isChanged = effectiveTargetPath.isNotBlank() && effectiveTargetPath != currentPath

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("修改本机仓库位置", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(
                "可将书库迁移至手机外部专属目录、外置 SD 卡或自定义文件夹，切换时支持一键自动搬运现有文件并保留全部进度与书签。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("当前仓库路径", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    Text(
                        currentPath,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }

            Text("可选存储位置", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            options.forEach { opt ->
                val isSelected = customPathInput.isBlank() && selectedPath == opt.directory.absolutePath
                RepoSheetRow(
                    icon = Icons.Rounded.Storage,
                    title = if (opt.isCurrent) "${opt.label}（当前）" else opt.label,
                    subtitle = "剩余 ${LocalLibraryManager.formatBytes(opt.freeBytes)} · ${opt.description}",
                    selected = isSelected,
                    onClick = {
                        customPathInput = ""
                        selectedPath = opt.directory.absolutePath
                    }
                )
            }

            OutlinedTextField(
                value = customPathInput,
                onValueChange = { customPathInput = it },
                label = { Text("自定义路径（可选）") },
                placeholder = { Text("/storage/emulated/0/Documents/MyReader") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            if (onOpenExternalSources != null) {
                TextButton(onClick = onOpenExternalSources) { Text("挂载已有文件夹") }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { migrateExistingFiles = !migrateExistingFiles }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("自动搬运现有文件到新位置", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (migrateExistingFiles) "将本机书库全部文件校验拷贝至新目录并更新记录，完成后清理旧位置文件"
                        else "保留原位置文件不动，仅将后续新导入/下载的文件存到新目录",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(10.dp))
                Switch(checked = migrateExistingFiles, onCheckedChange = { migrateExistingFiles = it })
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f)
                ) { Text("取消") }
                Button(
                    enabled = isChanged,
                    onClick = {
                        val dest = File(effectiveTargetPath)
                        val doMigrate = migrateExistingFiles
                        taskManager.enqueue(
                            title = if (doMigrate) "切换仓库位置并搬运文件" else "切换书库仓库位置",
                            kind = TaskKind.STORAGE_MIGRATE,
                            initialDetail = "目标：${dest.absolutePath}"
                        ) { reporter ->
                            val res = libraryManager.relocateLibraryStorage(
                                targetDir = dest,
                                migrateFiles = doMigrate
                            ) { done, total, detail ->
                                reporter.update(done.toFloat() / total.coerceAtLeast(1), detail)
                            }.getOrThrow()
                            if (res.didMigrateFiles) {
                                "已切换至 ${res.newDir.name}，成功搬运 ${res.migratedFiles} 个文件 (${LocalLibraryManager.formatBytes(res.migratedBytes)})"
                            } else {
                                "已切换新书库目录至 ${res.newDir.absolutePath}（原文件保持不动）"
                            }
                        }
                        Toast.makeText(
                            context,
                            if (doMigrate) "已开始后台搬运书库文件，可在任务中心查看进度" else "正在切换书库仓库位置…",
                            Toast.LENGTH_LONG
                        ).show()
                        onDismiss()
                    },
                    modifier = Modifier.weight(1.4f)
                ) {
                    Text(if (migrateExistingFiles) "搬运并切换" else "仅切换路径")
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}
