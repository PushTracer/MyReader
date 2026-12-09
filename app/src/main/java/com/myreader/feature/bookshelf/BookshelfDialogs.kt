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

@Composable
internal fun TransferToPcDialog(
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
