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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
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
internal fun ReaderDestination(
    sub: SubRoute.OpenItem,
    container: AppContainer,
    useReaderSidebar: Boolean,
    isExpanded: Boolean,
    publicImages: List<LibraryItemEntity>,
    externalStore: ExternalSourceStore,
    buildRemoteProgressCallback: (SubRoute.OpenItem) -> ((Long, Long, Float) -> Unit)?,
    onClose: () -> Unit
) {
    val taskManager = container.backgroundTaskManager
    val tasks by taskManager.tasks.collectAsState()
    val runningTaskCount = tasks.count { it.status == TaskStatus.RUNNING }
    val inPip = LocalIsInPiPMode.current
    val showTaskFooter = runningTaskCount > 0 && !inPip
    var showReaderTasks by remember { mutableStateOf(false) }
    val noteAccess = remember(sub, container) {
        val remoteScope = sub.remoteOriginalItemId?.let { remoteId ->
            tabletNoteIdentity("lan", sub.remoteDeviceId.ifBlank { sub.remoteBaseUrl.orEmpty().trimEnd('/') }, remoteId)
        }
        val localPrivate = sub.item.isPrivate && sub.returnToVault &&
            !sub.returnToLanSync && !sub.returnToCloudVault
        TabletNoteAccess(
            dao = if (!sub.item.isPrivate || localPrivate) container.database.bookmarkDao() else null,
            storageId = remoteScope?.let { "tablet_note_$it" },
            privateKey = if (localPrivate) container.privacyVaultManager::getOrCreateMasterKey else null,
            sensitive = sub.item.isPrivate
        )
    }
    val externalProgress: ((Long, Long, Float) -> Unit)? = remember(sub.item.id, sub.returnToExternalSources) {
        if (sub.returnToExternalSources) {
            { position, total, fraction -> externalStore.saveProgress(sub.item.id, position, total, fraction) }
        } else null
    }
    val lanProgress = remember(sub.remoteBaseUrl, sub.remoteOriginalItemId) {
        buildRemoteProgressCallback(sub)
    }
    val progressCallback: ((Long, Long, Float) -> Unit)? =
        if (sub.noteReferenceOnly) { _, _, _ -> } else externalProgress ?: lanProgress
    val persistLocalProgress = !sub.returnToExternalSources && !sub.noteReferenceOnly
    Column(Modifier.fillMaxSize()) {
        Box(
            Modifier.weight(1f).fillMaxWidth().then(
                if (showTaskFooter) Modifier.consumeWindowInsets(WindowInsets.navigationBars) else Modifier
            )
        ) {
            key(sub.openedAtMs, sub.item.id) {
                CompositionLocalProvider(LocalTabletNoteAccess provides noteAccess) {
                when (sub.item.resolvedType()) {
                    MediaType.PDF -> PdfReaderScreen(
                        item = sub.item,
                        resolvedFile = sub.resolvedFile,
                        isExpandedScreen = useReaderSidebar,
                        database = container.database,
                        onRemoteProgressUpdate = progressCallback,
                        document = sub.document,
                        persistLocalProgress = persistLocalProgress,
                        onBack = onClose
                    )
                    MediaType.IMAGE -> ImageViewerScreen(
                        initialItem = sub.item,
                        initialResolvedFile = sub.resolvedFile,
                        galleryItems = if (sub.returnToExternalSources || sub.noteReferenceOnly) emptyList() else publicImages,
                        remoteImageUrl = sub.remoteStreamUrl,
                        remoteImageHeaders = sub.remoteStreamHeaders,
                        document = sub.document,
                        onImageRead = externalProgress?.let { { it(0L, 1L, 1f) } },
                        onBack = onClose
                    )
                    MediaType.TEXT, MediaType.EPUB -> TextReaderScreen(
                        item = sub.item,
                        resolvedFile = sub.resolvedFile,
                        isExpandedScreen = isExpanded,
                        database = container.database,
                        onRemoteProgressUpdate = progressCallback,
                        document = sub.document,
                        persistLocalProgress = persistLocalProgress,
                        persistIntraChapterPosition = !sub.noteReferenceOnly,
                        onBack = onClose
                    )
                    MediaType.WORD -> WordEditorScreen(
                        item = sub.item,
                        resolvedFile = sub.resolvedFile,
                        isExpandedScreen = useReaderSidebar,
                        libraryManager = container.libraryManager,
                        document = sub.document,
                        readOnly = sub.returnToExternalSources || sub.noteReferenceOnly || sub.isEphemeralLanPreview || sub.item.isPrivate,
                        onProgress = progressCallback,
                        onBack = onClose
                    )
                    MediaType.PPT -> PptxViewerScreen(
                        item = sub.item,
                        resolvedFile = sub.resolvedFile,
                        isExpandedScreen = useReaderSidebar,
                        database = container.database,
                        onRemoteProgressUpdate = progressCallback,
                        document = sub.document,
                        persistLocalProgress = persistLocalProgress,
                        onBack = onClose
                    )
                    MediaType.COMIC -> ComicReaderScreen(
                        item = sub.item,
                        resolvedFile = sub.resolvedFile,
                        isExpandedScreen = isExpanded,
                        database = container.database,
                        onRemoteProgressUpdate = progressCallback,
                        document = sub.document,
                        persistLocalProgress = persistLocalProgress,
                        onBack = onClose
                    )
                    MediaType.VIDEO -> VideoPlayerScreen(
                        item = sub.item,
                        vaultManager = container.privacyVaultManager,
                        database = container.database,
                        remoteStreamUrl = sub.remoteStreamUrl,
                        remoteStreamHeaders = sub.remoteStreamHeaders,
                        remoteEncryptedStreamSpec = sub.remoteEncryptedStreamSpec,
                        onRemoteProgressUpdate = progressCallback,
                        documentUri = sub.document?.uri,
                        persistLocalProgress = persistLocalProgress,
                        onBack = onClose
                    )
                    MediaType.AUDIO -> AudiobookPlayerScreen(
                        item = sub.item,
                        resolvedFile = sub.resolvedFile,
                        database = container.database,
                        remoteStreamUrl = sub.remoteStreamUrl,
                        remoteStreamHeaders = sub.remoteStreamHeaders,
                        onRemoteProgressUpdate = progressCallback,
                        documentUri = sub.document?.uri,
                        persistLocalProgress = persistLocalProgress,
                        onBack = onClose
                    )
                }
                }
            }
        }
        if (showTaskFooter) {
            Surface(color = MaterialTheme.colorScheme.surface) {
                Row(
                    Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 8.dp),
                    horizontalArrangement = if (isExpanded) Arrangement.End else Arrangement.Center
                ) {
                    TextButton(onClick = { showReaderTasks = true }) {
                        Text("后台任务 ($runningTaskCount)")
                    }
                }
            }
        }
    }
    if (showReaderTasks && !inPip) {
        TaskCenterModalSheet(taskManager, onDismiss = { showReaderTasks = false })
    }
}
