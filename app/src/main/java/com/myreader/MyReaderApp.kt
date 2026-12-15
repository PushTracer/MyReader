package com.myreader

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.DashboardCustomize
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.windowsizeclass.WindowHeightSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import com.myreader.core.lan.LanBrowserState
import com.myreader.core.lan.PreviewBar
import com.myreader.core.lan.PreviewController
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.Lifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.myreader.core.cloud.CloudEncryptedVaultItem
import com.myreader.core.cloud.GitHubSyncScreen
import com.myreader.core.cloud.RemoteEncryptedStreamSpec
import com.myreader.core.effects.SkinBackgroundScaffold
import com.myreader.core.external.ExternalSourceStore
import com.myreader.core.lan.LanCatalogItem
import com.myreader.core.lan.LanProgressUpdate
import com.myreader.core.lan.LanSyncScreen
import com.myreader.core.privacy.PrivacyVaultScreen
import com.myreader.core.skin.MyReaderTheme
import com.myreader.core.skin.SkinStudioScreen
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.ReaderDocument
import com.myreader.core.tasks.GlobalTaskFloatingOverlay
import com.myreader.core.tasks.TaskCenterModalSheet
import com.myreader.core.tasks.TaskStatus
import com.myreader.feature.audio.AudiobookPlayerScreen
import com.myreader.feature.bookshelf.BookshelfScreen
import com.myreader.feature.bookshelf.BookshelfViewState
import com.myreader.feature.knowledge.NotebookScreen
import com.myreader.feature.bookshelf.ExternalBrowserState
import com.myreader.feature.bookshelf.ExternalSourcesScreen
import com.myreader.feature.comic.ComicReaderScreen
import com.myreader.feature.image.ImageViewerScreen
import com.myreader.feature.insights.ReadingInsightsScreen
import com.myreader.feature.pdf.ImageToPdfScreen
import com.myreader.feature.pdf.PdfCompressorScreen
import com.myreader.feature.pdf.PdfReaderScreen
import com.myreader.feature.ppt.PptxViewerScreen
import com.myreader.feature.reader.TextReaderScreen
import com.myreader.feature.reader.scraper.OnlineReadingStore
import com.myreader.feature.reader.scraper.WebNovelScreen
import com.myreader.feature.storage.StorageSenseScreen
import com.myreader.feature.tablet.LocalTabletNoteAccess
import com.myreader.feature.tablet.TabletNoteAccess
import com.myreader.feature.tablet.tabletNoteIdentity
import com.myreader.feature.tools.ToolsHubScreen
import com.myreader.feature.video.VideoPlayerScreen
import com.myreader.feature.word.DocxBlock
import com.myreader.feature.word.DocxEngine
import com.myreader.feature.word.WordEditorScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

@Composable
fun MyReaderApp(
    container: AppContainer,
    widthSizeClass: WindowWidthSizeClass,
    initialExternalItem: LibraryItemEntity? = null,
    heightSizeClass: WindowHeightSizeClass = WindowHeightSizeClass.Medium
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val scope = rememberCoroutineScope()
    val isExpanded = widthSizeClass != WindowWidthSizeClass.Compact
    val useReaderSidebar = widthSizeClass == WindowWidthSizeClass.Expanded &&
        heightSizeClass != WindowHeightSizeClass.Compact
    val compactNavigation = widthSizeClass == WindowWidthSizeClass.Compact ||
        heightSizeClass == WindowHeightSizeClass.Compact

    LaunchedEffect(Unit) {
        runCatching { container.skinRepository.initialize() }
        runCatching { withContext(Dispatchers.IO) { container.lanSyncServer.start() } }
        runCatching { container.lanSyncClient.startDiscovery() }
    }

    var pendingCrashReport by remember { mutableStateOf(CrashGuard.readPendingCrashReport(context)) }

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    LaunchedEffect(container) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val permission = Manifest.permission.POST_NOTIFICATIONS
                val preferences = context.getSharedPreferences("myreader_permissions", Context.MODE_PRIVATE)
                val alreadyRequested = runCatching { preferences.getBoolean("task_notifications_requested", false) }.getOrDefault(false)
                if (ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED &&
                    !alreadyRequested
                ) {
                    container.backgroundTaskManager.tasks.first { tasks -> tasks.any { it.status == TaskStatus.RUNNING } }
                    preferences.edit().putBoolean("task_notifications_requested", true).apply()
                    notificationPermission.launch(permission)
                }
            }
        }
    }

    val activeSkin by container.skinRepository.activeSkin.collectAsState()
    val publicImagesFlow = remember(container) {
        container.database.libraryDao()
            .observePublicByType(MediaType.IMAGE.name)
            .catch { emit(emptyList()) }
    }
    val publicImages by publicImagesFlow.collectAsState(initial = emptyList())

    val navigation: MyReaderNavigation = viewModel()
    val activeTab by navigation.activeTab.collectAsState()
    val onlineReadingStore = remember(context) { OnlineReadingStore.shared(context) }
    val onlineReads by onlineReadingStore.records.collectAsState()
    val onlineResume = remember(onlineReads) {
        onlineReads.filter { it.lastChapterUrl.isNotBlank() }
            .maxByOrNull { if (it.lastReadAt > 0) it.lastReadAt else it.updatedAt }
    }
    var requestedOnlineResume by remember { mutableStateOf<String?>(null) }
    var activeSubRoute by bindState(navigation.activeSubRoute, navigation::open)
    var gitHubEncryptedTabActive by remember { mutableStateOf(false) }
    val vaultUnlockState by container.privacyVaultManager.unlockState.collectAsState()
    // Hoisted above reader/tool sub-routes so exiting a remote PC video restores exact repository, filter & scroll!
    val lanBrowser = remember { LanBrowserState() }
    val preview = remember(activeTab, activeSubRoute) { PreviewController(scope) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(preview, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) preview.cancel()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            preview.cancel()
        }
    }
    val bookshelfNavState = remember(context) { BookshelfViewState(context) }
    val externalStore = remember(context) { ExternalSourceStore(context) }
    val externalBrowserState = remember { ExternalBrowserState() }

    val shouldSecureWindow = activeTab == PrimaryTab.VAULT ||
        activeSubRoute == SubRoute.PrivacyVault ||
        (activeSubRoute is SubRoute.GitHubSync && gitHubEncryptedTabActive) ||
        (activeSubRoute is SubRoute.OpenItem && (
            (activeSubRoute as SubRoute.OpenItem).item.isPrivate ||
                (activeSubRoute as SubRoute.OpenItem).returnToVault ||
                (activeSubRoute as SubRoute.OpenItem).returnToCloudVault ||
                (activeSubRoute as SubRoute.OpenItem).remoteEncryptedStreamSpec != null
            ))

    DisposableEffect(activity, shouldSecureWindow) {
        if (shouldSecureWindow) {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    fun selectPrimaryTab(target: PrimaryTab) {
        if (activeTab == PrimaryTab.VAULT && target != PrimaryTab.VAULT) {
            container.privacyVaultManager.lockVault()
        }
        navigation.selectTab(target)
    }

    fun openLibraryItem(item: LibraryItemEntity, fromVault: Boolean = false) {
        if (item.isPrivate && item.resolvedType() != MediaType.VIDEO) {
            scope.launch {
                container.privacyVaultManager.openEphemeralDecryptedCopy(item)
                    .onSuccess { tempFile ->
                        activeSubRoute = SubRoute.OpenItem(item, tempFile, returnToVault = fromVault)
                    }
                    .onFailure {
                        Toast.makeText(context, "解密打开失败：${it.message}", Toast.LENGTH_SHORT).show()
                    }
            }
        } else {
            activeSubRoute = SubRoute.OpenItem(item, File(item.filePath), returnToVault = fromVault)
        }
    }

    fun openLanLivePreview(baseUrl: String, remote: LanCatalogItem, returnToLanSync: Boolean = true) {
        val type = MediaType.fromWireName(remote.mediaType)
        val streamUrl = container.lanSyncClient.buildFileStreamUrl(baseUrl, remote.id)
        val matchedDeviceId = container.lanSyncClient.savedRepositories.value
            .firstOrNull { it.baseUrl.equals(baseUrl.trimEnd('/'), ignoreCase = true) }
            ?.deviceId
            .orEmpty()
        val ephemeralEntity = LibraryItemEntity(
            id = "lan_preview_${remote.id}",
            title = remote.title,
            filePath = "",
            mediaType = type.name,
            fileSizeBytes = remote.fileSizeBytes,
            lastPosition = remote.lastPosition,
            totalUnits = remote.totalUnits,
            progress = remote.progress,
            folderTag = remote.folderTag,
            isPrivate = false,
            createdAt = remote.createdAt,
            lastOpenedAt = remote.lastOpenedAt
        )

        if (type == MediaType.VIDEO || type == MediaType.IMAGE || type == MediaType.AUDIO) {
            // Direct HTTP Range streaming — ZERO local file written!
            val authHeaders = container.lanSyncClient.authHeadersFor(baseUrl)
            activeSubRoute = SubRoute.OpenItem(
                item = ephemeralEntity,
                resolvedFile = File(""),
                returnToLanSync = returnToLanSync,
                isEphemeralLanPreview = true,
                remoteBaseUrl = baseUrl,
                remoteDeviceId = matchedDeviceId,
                remoteOriginalItemId = remote.id,
                remoteStreamUrl = streamUrl,
                remoteStreamHeaders = authHeaders
            )
        } else {
            preview.start(remote.title, remote.fileSizeBytes, { allocated, report ->
                container.lanSyncClient.prepareEphemeralPreviewFile(baseUrl, remote, allocated, report)
            }) { file ->
                activeSubRoute = SubRoute.OpenItem(
                    item = ephemeralEntity.copy(filePath = file.absolutePath),
                    resolvedFile = file, returnToLanSync = returnToLanSync, isEphemeralLanPreview = true,
                    remoteBaseUrl = baseUrl, remoteDeviceId = matchedDeviceId, remoteOriginalItemId = remote.id
                )
            }
        }
    }

    fun buildRemoteProgressCallback(sub: SubRoute.OpenItem): ((Long, Long, Float) -> Unit)? {
        val baseUrl = sub.remoteBaseUrl ?: return null
        val remoteId = sub.remoteOriginalItemId ?: return null
        return { pos, total, progress ->
            val now = System.currentTimeMillis()
            bookshelfNavState.updateRemoteItemProgress(
                baseUrl = baseUrl,
                remoteItemId = remoteId,
                position = pos,
                total = total,
                progress = progress,
                openedAt = now
            )
            scope.launch(Dispatchers.IO) {
                container.lanSyncClient.pushProgressWithRetry(
                    baseUrl = baseUrl,
                    deviceId = sub.remoteDeviceId,
                    update = LanProgressUpdate(
                        itemId = remoteId,
                        title = sub.item.title,
                        mediaType = sub.item.mediaType,
                        fileSizeBytes = sub.item.fileSizeBytes,
                        lastPosition = pos,
                        totalUnits = total,
                        progress = progress,
                        lastOpenedAt = now
                    )
                )
            }
        }
    }

    fun openCloudEncryptedItem(cloudItem: CloudEncryptedVaultItem, cloudPassphrase: String) {
        val type = runCatching { MediaType.valueOf(cloudItem.mediaType) }.getOrDefault(MediaType.PDF)
        val ephemeralEntity = LibraryItemEntity(
            id = "cloud_vault_${cloudItem.id}",
            title = cloudItem.title,
            filePath = "",
            mediaType = cloudItem.mediaType,
            fileSizeBytes = cloudItem.fileSizeBytes,
            lastPosition = cloudItem.lastPosition,
            totalUnits = cloudItem.totalUnits,
            progress = cloudItem.progress,
            folderTag = "加密云空间",
            isPrivate = true,
            createdAt = cloudItem.uploadedAt,
            lastOpenedAt = System.currentTimeMillis()
        )
        if (type == MediaType.VIDEO) {
            val spec = container.gitHubSyncManager.buildCloudEncryptedStreamSpec(cloudItem, cloudPassphrase)
            activeSubRoute = SubRoute.OpenItem(
                item = ephemeralEntity,
                resolvedFile = File(""),
                returnToCloudVault = true,
                remoteEncryptedStreamSpec = spec
            )
        } else {
            scope.launch {
                Toast.makeText(context, "正在云端解密直看（退出即自动销毁缓存）…", Toast.LENGTH_SHORT).show()
                val dir = File(context.cacheDir, "vault_ephemeral")
                container.gitHubSyncManager.decryptCloudItemToEphemeralFile(cloudItem, cloudPassphrase, dir)
                    .onSuccess { tempFile ->
                        activeSubRoute = SubRoute.OpenItem(
                            item = ephemeralEntity.copy(filePath = tempFile.absolutePath),
                            resolvedFile = tempFile,
                            returnToCloudVault = true
                        )
                    }
                    .onFailure {
                        Toast.makeText(context, "云端解密查看失败：${it.message}", Toast.LENGTH_LONG).show()
                    }
            }
        }
    }

    fun openLanVaultLivePreview(baseUrl: String, remote: LanCatalogItem, vaultPassphrase: String) {
        val type = runCatching { MediaType.valueOf(remote.mediaType) }.getOrDefault(MediaType.PDF)
        val ephemeralEntity = LibraryItemEntity(
            id = "lan_vault_${remote.id}",
            title = remote.title,
            filePath = "",
            mediaType = remote.mediaType,
            fileSizeBytes = remote.fileSizeBytes,
            lastPosition = remote.lastPosition,
            totalUnits = remote.totalUnits,
            progress = remote.progress,
            folderTag = "局域网加密预览",
            isPrivate = true,
            createdAt = remote.createdAt,
            lastOpenedAt = remote.lastOpenedAt
        )
        if (type == MediaType.VIDEO) {
            val spec = container.lanSyncClient.buildLanVaultEncryptedStreamSpec(baseUrl, remote.id, vaultPassphrase)
            activeSubRoute = SubRoute.OpenItem(
                item = ephemeralEntity,
                resolvedFile = File(""),
                returnToLanSync = true,
                remoteEncryptedStreamSpec = spec
            )
        } else {
            preview.start("加密文档", remote.fileSizeBytes, { allocated, report ->
                container.lanSyncClient.prepareEphemeralVaultPreviewFile(baseUrl, remote, vaultPassphrase, allocated, report)
            }) { file ->
                activeSubRoute = SubRoute.OpenItem(
                    item = ephemeralEntity.copy(filePath = file.absolutePath),
                    resolvedFile = file, returnToLanSync = true, isEphemeralLanPreview = true
                )
            }
        }
    }

    fun closeSubRoute() {
        when (val current = activeSubRoute) {
            is SubRoute.OpenItem -> {
                val durationSec = ((System.currentTimeMillis() - current.openedAtMs) / 1000L).coerceAtLeast(0L)
                if (!current.item.isPrivate && !current.noteReferenceOnly && durationSec >= 5L) {
                    container.readingStatsManager.recordSession(
                        itemId = current.item.id,
                        title = current.item.title,
                        mediaType = current.item.mediaType,
                        durationSeconds = durationSec
                    )
                }
                if (current.isEphemeralLanPreview && current.resolvedFile.path.isNotEmpty()) {
                    val owned = current.resolvedFile
                    scope.launch(Dispatchers.IO) { owned.delete() }
                } else if (current.item.isPrivate && !current.returnToLanSync) {
                    container.privacyVaultManager.wipeEphemeralCache()
                }
            }
            SubRoute.PrivacyVault -> container.privacyVaultManager.lockVault()
            SubRoute.LanSync -> lanBrowser.reset()
            is SubRoute.GitHubSync -> {
                gitHubEncryptedTabActive = false
                container.gitHubSyncManager.clearCloudThumbCache()
                container.privacyVaultManager.wipeEphemeralCache()
            }
            else -> Unit
        }
        navigation.back()
    }

    LaunchedEffect(vaultUnlockState, activeSubRoute) {
        val current = activeSubRoute
        if (vaultUnlockState == null &&
            current is SubRoute.OpenItem &&
            current.item.isPrivate &&
            !current.returnToCloudVault &&
            !current.returnToLanSync
        ) {
            closeSubRoute()
        }
    }

    fun createAndOpenWordDoc() {
        scope.launch {
            val id = UUID.randomUUID().toString()
            val file = File(container.libraryManager.libraryDir, "$id.docx")
            val initialBlocks = listOf(
                DocxBlock.Paragraph(text = "新建文档", headingLevel = 1),
                DocxBlock.Paragraph(text = "在此记录灵感、读书笔记或会议纪要…")
            )
            DocxEngine.saveDocx(initialBlocks, null, file).onSuccess {
                val entity = container.libraryManager.registerLocalFile(
                    file = it,
                    title = "随笔_${System.currentTimeMillis().toString().takeLast(4)}",
                    mediaType = MediaType.WORD,
                    folderTag = "Word 文档",
                    id = id
                )
                openLibraryItem(entity)
            }
        }
    }

    LaunchedEffect(initialExternalItem?.id) {
        if (initialExternalItem != null) {
            openLibraryItem(initialExternalItem)
        }
    }

    // Unified system back gesture handler:
    // 1. Inside any full-screen reader or sub-tool -> return cleanly to parent screen/tab
    // 2. On NOVEL / TOOLS / SKIN primary tab -> return cleanly to BOOKSHELF first
    BackHandler(enabled = activeSubRoute != null || activeTab != PrimaryTab.BOOKSHELF) {
        if (activeSubRoute != null) {
            closeSubRoute()
        } else {
            selectPrimaryTab(PrimaryTab.BOOKSHELF)
        }
    }

    MyReaderTheme(skin = activeSkin) {
        Column(Modifier.fillMaxSize()) {
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            when (val sub = activeSubRoute) {
            is SubRoute.OpenItem -> ReaderDestination(
                sub, container, useReaderSidebar, isExpanded, publicImages, externalStore,
                ::buildRemoteProgressCallback, ::closeSubRoute
            )

            SubRoute.ExternalSources -> ExternalSourcesScreen(
                store = externalStore,
                state = externalBrowserState,
                onOpen = { reading ->
                    activeSubRoute = SubRoute.OpenItem(
                        item = reading.item,
                        resolvedFile = reading.file ?: File(""),
                        document = reading.document,
                        returnToExternalSources = true
                    )
                },
                onBack = { closeSubRoute() }
            )

            SubRoute.ImageToPdf -> ImageToPdfScreen(
                libraryManager = container.libraryManager,
                taskManager = container.backgroundTaskManager,
                onPdfCreated = { id -> container.database.libraryDao().getById(id)?.let { openLibraryItem(it) } },
                onBack = { closeSubRoute() }
            )

            is SubRoute.PdfCompressor -> PdfCompressorScreen(
                database = container.database,
                libraryManager = container.libraryManager,
                taskManager = container.backgroundTaskManager,
                preselectedItemId = sub.preselectedItemId,
                onBack = { closeSubRoute() }
            )

            SubRoute.StorageSense -> StorageSenseScreen(
                analyzer = container.storageAnalyzer,
                libraryManager = container.libraryManager,
                onCompressPdf = { pdf -> activeSubRoute = SubRoute.PdfCompressor(preselectedItemId = pdf.id) },
                onOpenPcOffload = { activeSubRoute = SubRoute.LanSync },
                onBack = { closeSubRoute() }
            )

            SubRoute.Notebook -> NotebookScreen(
                database = container.database,
                onOpenSource = { row ->
                    scope.launch {
                        val current = withContext(Dispatchers.IO) {
                            container.database.libraryDao().getById(row.book.id)?.takeIf {
                                !it.isPrivate && it.resolvedType() == row.book.resolvedType() && File(it.filePath).isFile
                            }
                        }
                        if (activeSubRoute != SubRoute.Notebook) return@launch
                        if (current == null || row.mark.position < 0) {
                            Toast.makeText(context, "原文已移除或无法定位", Toast.LENGTH_SHORT).show()
                        } else {
                            activeSubRoute = SubRoute.OpenItem(
                                current.copy(lastPosition = row.mark.position),
                                File(current.filePath),
                                noteReferenceOnly = true
                            )
                            Toast.makeText(context, "查看原文，不改动阅读进度", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onBack = { closeSubRoute() }
            )

            SubRoute.ReadingInsights -> SkinBackgroundScaffold(skin = activeSkin) {
                ReadingInsightsScreen(
                    statsManager = container.readingStatsManager,
                    database = container.database,
                    libraryManager = container.libraryManager,
                    onBack = { closeSubRoute() }
                )
            }

            SubRoute.SkinStudio -> SkinStudioScreen(
                skinRepository = container.skinRepository,
                isPrimaryTab = false,
                isExpandedScreen = isExpanded,
                onBack = { closeSubRoute() }
            )

            SubRoute.PrivacyVault -> PrivacyVaultScreen(
                vaultManager = container.privacyVaultManager,
                syncManager = container.gitHubSyncManager,
                database = container.database,
                taskManager = container.backgroundTaskManager,
                isExpandedScreen = isExpanded,
                onOpenPrivateItem = { item -> openLibraryItem(item, fromVault = true) },
                onOpenCloudEncryptedVault = { activeSubRoute = SubRoute.GitHubSync(startEncryptedTab = true) },
                onBack = { closeSubRoute() }
            )

            SubRoute.LanSync -> LanSyncScreen(
                browser = lanBrowser,
                server = container.lanSyncServer,
                client = container.lanSyncClient,
                database = container.database,
                taskManager = container.backgroundTaskManager,
                onLivePreviewRemoteItem = { baseUrl, remote -> openLanLivePreview(baseUrl, remote) },
                onLivePreviewLanVaultItem = { baseUrl, remote, pass -> openLanVaultLivePreview(baseUrl, remote, pass) },
                onBack = { closeSubRoute() }
            )

            is SubRoute.GitHubSync -> GitHubSyncScreen(
                syncManager = container.gitHubSyncManager,
                libraryManager = container.libraryManager,
                vaultManager = container.privacyVaultManager,
                initialEncryptedTab = sub.startEncryptedTab,
                onEncryptedTabChanged = { gitHubEncryptedTabActive = it },
                onCloudViewEncryptedItem = { item, pass -> openCloudEncryptedItem(item, pass) },
                onBack = { closeSubRoute() }
            )

            null -> {
                // Persistent 4-Tab Adaptive Shell (Tablet Left Rail / Phone Floating Glass Dock)
                val tabContent: @Composable () -> Unit = {
                    MyReaderTabHost(activeTab = activeTab) { tab ->
                        when (tab) {
                            PrimaryTab.BOOKSHELF -> SkinBackgroundScaffold(skin = activeSkin) {
                                BookshelfScreen(
                                    isExpandedScreen = isExpanded,
                                    database = container.database,
                                    libraryManager = container.libraryManager,
                                    syncManager = container.gitHubSyncManager,
                                    lanServer = container.lanSyncServer,
                                    lanClient = container.lanSyncClient,
                                    taskManager = container.backgroundTaskManager,
                                    navState = bookshelfNavState,
                                    onOpenItem = { openLibraryItem(it) },
                                    onlineResume = onlineResume,
                                    onResumeOnline = { key ->
                                        requestedOnlineResume = key
                                        selectPrimaryTab(PrimaryTab.NOVEL)
                                    },
                                    onLivePreviewRemoteItem = { baseUrl, remote ->
                                        openLanLivePreview(baseUrl, remote, returnToLanSync = false)
                                    },
                                    onOpenLanSync = { activeSubRoute = SubRoute.LanSync },
                                    onOpenExternalSources = { activeSubRoute = SubRoute.ExternalSources },
                                    onCompressPdf = { pdf -> activeSubRoute = SubRoute.PdfCompressor(preselectedItemId = pdf.id) }
                                )
                            }

                            PrimaryTab.NOVEL -> WebNovelScreen(
                                database = container.database,
                                libraryManager = container.libraryManager,
                                taskManager = container.backgroundTaskManager,
                                isPrimaryTab = true,
                                isExpandedScreen = isExpanded,
                                onBookDownloaded = { downloaded -> openLibraryItem(downloaded) },
                                resumeRequestKey = requestedOnlineResume,
                                onResumeRequestConsumed = { requestedOnlineResume = null },
                                onBack = { selectPrimaryTab(PrimaryTab.BOOKSHELF) }
                            )

                            PrimaryTab.VAULT -> PrivacyVaultScreen(
                                vaultManager = container.privacyVaultManager,
                                syncManager = container.gitHubSyncManager,
                                database = container.database,
                                taskManager = container.backgroundTaskManager,
                                isExpandedScreen = isExpanded,
                                onOpenPrivateItem = { item -> openLibraryItem(item, fromVault = true) },
                                onOpenCloudEncryptedVault = { activeSubRoute = SubRoute.GitHubSync(startEncryptedTab = true) },
                                onBack = { selectPrimaryTab(PrimaryTab.BOOKSHELF) }
                            )

                            PrimaryTab.TOOLS -> SkinBackgroundScaffold(skin = activeSkin) {
                                ToolsHubScreen(
                                    isExpandedScreen = isExpanded,
                                    activeSkinName = activeSkin.name,
                                    statsManager = container.readingStatsManager,
                                    vaultManager = container.privacyVaultManager,
                                    syncManager = container.gitHubSyncManager,
                                    lanSyncServer = container.lanSyncServer,
                                    libraryManager = container.libraryManager,
                                    taskManager = container.backgroundTaskManager,
                                    onOpenSkinStudio = { activeSubRoute = SubRoute.SkinStudio },
                                    onOpenImageToPdf = { activeSubRoute = SubRoute.ImageToPdf },
                                    onOpenPdfCompressor = { activeSubRoute = SubRoute.PdfCompressor() },
                                    onCreateWordDoc = { createAndOpenWordDoc() },
                                    onOpenReadingInsights = { activeSubRoute = SubRoute.ReadingInsights },
                                    onOpenStorageSense = { activeSubRoute = SubRoute.StorageSense },
                                    onOpenPrivacyVault = { selectPrimaryTab(PrimaryTab.VAULT) },
                                    onOpenLanSync = { activeSubRoute = SubRoute.LanSync },
                                    onOpenGitHubSync = { activeSubRoute = SubRoute.GitHubSync(startEncryptedTab = false) },
                                    onOpenNotebook = { activeSubRoute = SubRoute.Notebook }
                                )
                            }
                        }
                    }
                }

                if (!compactNavigation) {
                    Row(modifier = Modifier.fillMaxSize()) {
                        NavigationRail(
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                            modifier = Modifier.fillMaxHeight()
                        ) {
                            PrimaryTab.entries.forEach { tab ->
                                NavigationRailItem(
                                    selected = activeTab == tab,
                                    onClick = { selectPrimaryTab(tab) },
                                    icon = { Icon(tab.icon, contentDescription = tab.label) },
                                    label = { Text(tab.label, style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }
                        Box(modifier = Modifier.weight(1f)) {
                            tabContent()
                        }
                    }
                } else {
                    Box(modifier = Modifier.fillMaxSize()) {
                        tabContent()

                        // Sleek Floating 4-Tab Glass Dock
                        Surface(
                            shape = RoundedCornerShape(28.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                            border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outline),
                            shadowElevation = 10.dp,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .navigationBarsPadding()
                                .padding(horizontal = 8.dp, vertical = 14.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                PrimaryTab.entries.forEach { tab ->
                                    val selected = activeTab == tab
                                    Surface(
                                        onClick = { selectPrimaryTab(tab) },
                                        modifier = Modifier.weight(1f),
                                        shape = RoundedCornerShape(20.dp),
                                        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                                        else Color.Transparent
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                                            modifier = Modifier.padding(vertical = 9.dp)
                                        ) {
                                            Icon(
                                                imageVector = tab.icon,
                                                contentDescription = tab.label,
                                                tint = if (selected) MaterialTheme.colorScheme.primary
                                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(20.dp)
                                            )
                                            if (selected) {
                                                Text(
                                                    text = tab.label,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    maxLines = 1
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }

            // Persistent Global Floating Task Capsule anchored cleanly away from NavigationRail & Top Bar
            if (activeSubRoute !is SubRoute.OpenItem) GlobalTaskFloatingOverlay(
                taskManager = container.backgroundTaskManager,
                isExpandedScreen = !compactNavigation,
                hasBottomDock = compactNavigation && activeSubRoute == null,
                modifier = Modifier.align(if (compactNavigation) Alignment.BottomCenter else Alignment.BottomEnd)
            )

        }
        PreviewBar(preview)
            // Copyable crash diagnostic report if previous run crashed unexpectedly
            pendingCrashReport?.let { report ->
                AlertDialog(
                    onDismissRequest = {
                        CrashGuard.clearPendingCrashReport(context)
                        pendingCrashReport = null
                    },
                    title = { Text("上次异常退出诊断报告") },
                    text = {
                        androidx.compose.foundation.layout.Column(
                            modifier = Modifier.verticalScroll(rememberScrollState())
                        ) {
                            Text(
                                text = report.take(2600),
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    },
                    confirmButton = {
                        Button(onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("myreader_crash", report))
                            Toast.makeText(context, "已复制崩溃堆栈日志", Toast.LENGTH_SHORT).show()
                            CrashGuard.clearPendingCrashReport(context)
                            pendingCrashReport = null
                        }) { Text("复制日志") }
                    },
                    dismissButton = {
                        TextButton(onClick = {
                            CrashGuard.clearPendingCrashReport(context)
                            pendingCrashReport = null
                        }) { Text("关闭") }
                    }
                )
            }
        }
    }
}
