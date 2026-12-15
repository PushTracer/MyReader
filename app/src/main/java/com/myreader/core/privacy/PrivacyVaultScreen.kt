package com.myreader.core.privacy

import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.myreader.core.cloud.GitHubSyncManager
import com.myreader.core.effects.SkinBackgroundScaffold
import com.myreader.core.skin.LocalSkinConfig
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import com.myreader.core.tasks.BackgroundTaskManager
import com.myreader.core.tasks.TaskKind
import com.myreader.feature.bookshelf.FileLocationDetailsDialog
import com.myreader.feature.bookshelf.coverGradientFor
import com.myreader.feature.bookshelf.typeIconFor
import kotlinx.coroutines.launch

private enum class VaultCategoryFilter(val label: String) {
    ALL("全部"),
    VIDEO("视频"),
    IMAGE("图片"),
    PDF("PDF"),
    DOCS("文档/小说")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PrivacyVaultScreen(
    vaultManager: PrivacyVaultManager,
    syncManager: GitHubSyncManager,
    database: MyReaderDatabase,
    taskManager: BackgroundTaskManager,
    isExpandedScreen: Boolean = false,
    onOpenPrivateItem: (LibraryItemEntity) -> Unit,
    onOpenCloudEncryptedVault: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val skin = LocalSkinConfig.current

    var pinConfigured by remember { mutableStateOf(vaultManager.isPinConfigured()) }
    // Session state is hosted inside PrivacyVaultManager so returning from private video/PDF stays unlocked!
    val unlockState by vaultManager.unlockState.collectAsState()
    val secureStorageError by vaultManager.secureStorageError.collectAsState()
    val autoLockTimeoutSec by vaultManager.autoLockTimeoutSec.collectAsState()

    var selectedCategory by remember { mutableStateOf(VaultCategoryFilter.ALL) }
    var showSecurityNote by remember { mutableStateOf(false) }

    var backupId by remember { mutableStateOf<String?>(null) }
    var transfer by remember { mutableStateOf<Pair<Uri, String?>?>(null) }
    val createBackup = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val id = backupId
        backupId = null
        if (uri != null && id != null) transfer = uri to id
    }
    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) transfer = uri to null
    }
    var pendingExportItem by remember { mutableStateOf<LibraryItemEntity?>(null) }
    var renamingItem by remember { mutableStateOf<LibraryItemEntity?>(null) }
    var inspectingItem by remember { mutableStateOf<LibraryItemEntity?>(null) }
    var cloudUploadItem by remember { mutableStateOf<LibraryItemEntity?>(null) }

    val privateItems by database.libraryDao().observePrivateItems().collectAsState(initial = emptyList())

    var showStorage by remember(unlockState) { mutableStateOf(false) }
    var pendingDelete by remember(unlockState) { mutableStateOf<LibraryItemEntity?>(null) }
    var interrupted by remember(unlockState) { mutableStateOf(false) }
    if (unlockState == UnlockResult.UNLOCKED_REAL) {
        LaunchedEffect(Unit) {
            interrupted = runCatching { vaultManager.takeInterruptedImportNotice() }.getOrDefault(false)
        }
    }
    var residualCount by remember(unlockState) { mutableStateOf(0) }
    if (unlockState == UnlockResult.UNLOCKED_REAL && !showStorage) {
        LaunchedEffect(Unit) {
            residualCount = runCatching { vaultManager.inspectVault().candidates.size }.getOrDefault(0)
        }
    }

    // Tasks survive screen changes. Process death is handled by the on-unlock inspection.
    val multiImportToVaultLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            taskManager.enqueue(
                title = "加密导入 ${uris.size} 个私密文件",
                kind = TaskKind.IMPORT_VAULT,
                initialDetail = "AES-256-GCM 后台分块加密中（切换页面不丢失进度）"
            ) { reporter ->
                val imported = vaultManager.importUrisToVault(uris) { done, tot ->
                    val frac = done.toFloat() / tot.coerceAtLeast(1)
                    reporter.update(frac, "正在加密写入 $done / $tot …")
                }
                check(imported.size == uris.size) {
                    "已导入 ${imported.size}/${uris.size} 项。请检查剩余空间和原文件后重试未完成项。"
                }
                "已安全加密导入 ${imported.size}/${uris.size} 个私密文件"
            }
            Toast.makeText(context, "已加入后台加密导入任务，切页不中断", Toast.LENGTH_SHORT).show()
        }
    }

    val exportDecryptedLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { uri: Uri? ->
        val target = pendingExportItem
        if (uri != null && target != null) {
            scope.launch {
                vaultManager.exportDecryptedToUri(target, uri)
                    .onSuccess { Toast.makeText(context, "已解密导出", Toast.LENGTH_SHORT).show() }
                    .onFailure { Toast.makeText(context, "导出失败：${it.message}", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    fun triggerBiometricUnlock() {
        val fragAct = context as? FragmentActivity ?: return
        val bm = BiometricManager.from(context)
        val canAuth = bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK)
        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
            Toast.makeText(context, "当前设备未启用生物识别，请使用密码解锁", Toast.LENGTH_SHORT).show()
            return
        }
        val prompt = BiometricPrompt(
            fragAct,
            ContextCompat.getMainExecutor(context),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    vaultManager.unlockViaBiometric()
                }
            }
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("解锁 MyReader 隐私空间")
            .setSubtitle("验证指纹或面容以访问硬件级加密文件")
            .setNegativeButtonText("使用 PIN 密码")
            .build()
        prompt.authenticate(info)
    }

    val gridCols = if (isExpandedScreen) 4 else 2

    SkinBackgroundScaffold(skin = skin) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                title = {
                    Column {
                        Text("硬件加密隐私空间")
                        Text(
                            text = if (unlockState == UnlockResult.UNLOCKED_REAL) {
                                "防截屏已开启 · 播放返回免重复输密码"
                            } else {
                                "AES-256-GCM 分块流式加密 · 零明文落盘"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回")
                    }
                },
                actions = {
                    if (unlockState == UnlockResult.UNLOCKED_REAL) {
                        IconButton(onClick = onOpenCloudEncryptedVault) {
                            Icon(Icons.Rounded.Cloud, "查看云端加密内容")
                        }
                        IconButton(onClick = { showSecurityNote = !showSecurityNote }) {
                            Icon(Icons.Rounded.Info, "隐私安全说明")
                        }
                        IconButton(onClick = {
                            vaultManager.lockVault()
                            Toast.makeText(context, "隐私空间已锁定", Toast.LENGTH_SHORT).show()
                        }) {
                            Icon(Icons.Rounded.Lock, "立即上锁")
                        }
                        IconButton(

                            onClick = { multiImportToVaultLauncher.launch(arrayOf("*/*")) }
                        ) {
                            Icon(Icons.Rounded.Add, "多选加密导入")
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent)
            )

            when {
                secureStorageError != null -> {
                    SecureStorageRecoveryCard(
                        errorMessage = secureStorageError.orEmpty(),
                        onReset = {
                            vaultManager.resetSecureStorage()
                                .onSuccess {
                                    pinConfigured = vaultManager.isPinConfigured()
                                    Toast.makeText(context, "已重建硬件加密存储，请重新设置 PIN", Toast.LENGTH_SHORT).show()
                                }
                                .onFailure { err ->
                                    Toast.makeText(context, "重置失败：${err.message}", Toast.LENGTH_LONG).show()
                                }
                        }
                    )
                }

                !pinConfigured -> {
                    SetupVaultPinCard(
                        onConfigured = { realPin, decoyPin ->
                            runCatching {
                                vaultManager.configurePins(realPin, decoyPin)
                                pinConfigured = true
                            }.onFailure { err ->
                                Toast.makeText(context, "初始化失败：${err.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    )
                }

                unlockState == null || unlockState == UnlockResult.INVALID_PIN || unlockState == UnlockResult.LOCKED_OUT -> {
                    UnlockVaultCard(
                        unlockState = unlockState,
                        vaultManager = vaultManager,
                        onUnlockWithPin = { pin -> vaultManager.verifyPin(pin) },
                        onBiometric = { triggerBiometricUnlock() }
                    )
                }

                else -> {
                    val baseItems = if (unlockState == UnlockResult.UNLOCKED_DECOY) emptyList() else privateItems
                    val filteredItems = remember(baseItems, selectedCategory) {
                        when (selectedCategory) {
                            VaultCategoryFilter.ALL -> baseItems
                            VaultCategoryFilter.VIDEO -> baseItems.filter { it.resolvedType() == MediaType.VIDEO }
                            VaultCategoryFilter.IMAGE -> baseItems.filter { it.resolvedType() == MediaType.IMAGE }
                            VaultCategoryFilter.PDF -> baseItems.filter { it.resolvedType() == MediaType.PDF }
                            VaultCategoryFilter.DOCS -> baseItems.filter {
                                it.resolvedType() in setOf(MediaType.TEXT, MediaType.EPUB, MediaType.WORD, MediaType.PPT)
                            }
                        }
                    }
                    val totalSizeBytes = remember(baseItems) { baseItems.sumOf { it.fileSizeBytes } }

                    LazyVerticalGrid(
                        columns = GridCells.Fixed(gridCols),
                        contentPadding = PaddingValues(
                            start = if (isExpandedScreen) 26.dp else 16.dp,
                            end = if (isExpandedScreen) 26.dp else 16.dp,
                            top = 8.dp,
                            bottom = 32.dp
                        ),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        // Vault Status Summary & Batch Import Progress
                        item(span = { GridItemSpan(gridCols) }) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Surface(
                                    shape = MaterialTheme.shapes.medium,
                                    color = MaterialTheme.colorScheme.surface,
                                    border = BorderStroke(0.7.dp, MaterialTheme.colorScheme.outline),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = "私密资产 · ${baseItems.size} 项",
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                            Text(
                                                text = "原文件 ${LocalLibraryManager.formatBytes(totalSizeBytes)}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        if (unlockState == UnlockResult.UNLOCKED_REAL) {
                                            Button(

                                                onClick = { multiImportToVaultLauncher.launch(arrayOf("*/*")) },
                                                shape = RoundedCornerShape(12.dp)
                                            ) {
                                                Icon(Icons.Rounded.Add, null, Modifier.size(16.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text("批量导入")
                                            }
                                        }
                                    }
                                }

                                if (unlockState == UnlockResult.UNLOCKED_REAL) {
                                    if (interrupted) {
                                        Text(
                                            "上次导入意外中断。已完成的文件仍在列表中，请检查残留并重新选择未完成的原文件。",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    OutlinedButton(onClick = { openBackup.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                                        Text("从加密备份恢复")
                                    }
                                    OutlinedButton(onClick = { showStorage = true }, modifier = Modifier.fillMaxWidth()) {
                                        Text(if (residualCount > 0) "空间管理 · 有 $residualCount 项待检查" else "空间管理")
                                    }
                                }

                                AnimatedVisibility(visible = showSecurityNote) {
                                    Surface(
                                        shape = MaterialTheme.shapes.medium,
                                        color = MaterialTheme.colorScheme.surface,
                                        border = BorderStroke(0.7.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Text(
                                                text = "所有导入文件与视频/图片预览图均采用 64KB 分块 AES-256-GCM 加密（含文件头 AAD 完整性校验）存入应用私有目录（含 .nomedia 隔离），全部私密阅读器均强制防截屏；离开隐私空间或切后台超时后自动上锁并清空内存缓存。",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            Text(
                                                text = "切后台自动上锁时间",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.Medium
                                            )
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                listOf(
                                                    0 to "立即",
                                                    30 to "30秒",
                                                    120 to "2分钟",
                                                    -1 to "关闭"
                                                ).forEach { (sec, label) ->
                                                    FilterChip(
                                                        selected = autoLockTimeoutSec == sec,
                                                        onClick = { vaultManager.setAutoLockTimeoutSec(sec) },
                                                        label = { Text(label) }
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }


                                // Category Filter Chips
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(VaultCategoryFilter.entries) { cat ->
                                        FilterChip(
                                            selected = selectedCategory == cat,
                                            onClick = { selectedCategory = cat },
                                            label = { Text(cat.label) }
                                        )
                                    }
                                }
                            }
                        }

                        if (filteredItems.isEmpty()) {
                            item(span = { GridItemSpan(gridCols) }) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 48.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Icon(
                                            Icons.Rounded.Shield,
                                            null,
                                            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
                                            modifier = Modifier.size(48.dp)
                                        )
                                        Spacer(Modifier.height(10.dp))
                                        Text(
                                            if (baseItems.isEmpty()) "隐私空间暂无加密文件" else "当前分类下暂无内容",
                                            style = MaterialTheme.typography.titleMedium
                                        )
                                        if (unlockState == UnlockResult.UNLOCKED_REAL && baseItems.isEmpty()) {
                                            Spacer(Modifier.height(10.dp))
                                            Button(onClick = { multiImportToVaultLauncher.launch(arrayOf("*/*")) }) {
                                                Text("多选加密导入私密文件")
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            items(filteredItems, key = { it.id }) { item ->
                                VaultMediaCard(
                                    item = item,
                                    vaultManager = vaultManager,
                                    onClick = { onOpenPrivateItem(item) },
                                    onRename = { renamingItem = item },
                                    onInspect = { inspectingItem = item },
                                    onCloudUpload = { cloudUploadItem = item },
                                    onBackup = {
                                        backupId = item.id
                                        createBackup.launch("MyReader-${System.currentTimeMillis()}.mrb")
                                    },
                                    onExport = {
                                        pendingExportItem = item
                                        val ext = LocalLibraryManager.defaultExtension(item.resolvedType())
                                        exportDecryptedLauncher.launch("${item.title}.$ext")
                                    },
                                    onDelete = {
                                        pendingDelete = item
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (unlockState == UnlockResult.UNLOCKED_REAL) {
        transfer?.let { (uri, id) ->
            PortableVaultDialog(vaultManager, uri, id) { transfer = null }
        }
        if (showStorage) VaultStorageDialog(vaultManager) { showStorage = false }
        pendingDelete?.let { item ->
            AlertDialog(
                onDismissRequest = { pendingDelete = null },
                title = { Text("永久删除私密文件？") },
                text = { Text("将删除「${item.title}」及本地书签。此操作无法撤销。") },
                dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } },
                confirmButton = {
                    TextButton(onClick = {
                        pendingDelete = null
                        scope.launch {
                            runCatching { vaultManager.deletePrivateItem(item) }.onFailure {
                                val hint = if (it is VaultBusyException) "文件处理中，请稍后重试" else "删除未完成，已保留记录，请刷新后重试"
                                Toast.makeText(context, hint, Toast.LENGTH_LONG).show()
                            }
                        }
                    }) { Text("永久删除", color = MaterialTheme.colorScheme.error) }
                }
            )
        }
    }

    // Rename Private Item Dialog
    renamingItem?.let { target ->
        var newTitle by remember(target.id) { mutableStateOf(target.title) }
        AlertDialog(
            onDismissRequest = { renamingItem = null },
            title = { Text("重命名私密文件") },
            text = {
                OutlinedTextField(
                    value = newTitle,
                    onValueChange = { newTitle = it },
                    label = { Text("新名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    enabled = newTitle.isNotBlank(),
                    onClick = {
                        scope.launch {
                            vaultManager.renamePrivateItem(target.id, newTitle)
                            Toast.makeText(context, "已重命名", Toast.LENGTH_SHORT).show()
                            renamingItem = null
                        }
                    }
                ) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { renamingItem = null }) { Text("取消") } }
        )
    }

    // File Location & Details Dialog
    inspectingItem?.let { target ->
        FileLocationDetailsDialog(
            item = target,
            onDismiss = { inspectingItem = null }
        )
    }

    // Zero-Knowledge Cloud Encrypted Upload Dialog
    cloudUploadItem?.let { target ->
        var passphrase by remember { mutableStateOf(syncManager.loadCloudVaultPassphrase()) }
        var uploading by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!uploading) cloudUploadItem = null },
            title = { Text("零知识加密上传至云端") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "将以 64KB 分块 AES-256-GCM 流式重加密上传「${target.title}」至 GitHub `vault/`，其他设备输入相同口令即可云端直看。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = { passphrase = it },
                        label = { Text("云端加密口令（≥ 4 位）") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (uploading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !uploading && passphrase.length >= 4,
                    onClick = {
                        uploading = true
                        scope.launch {
                            syncManager.uploadPrivateItemToCloudVault(
                                item = target,
                                localMasterKey = vaultManager.getOrCreateMasterKey(),
                                cloudPassphrase = passphrase
                            ).onSuccess { msg ->
                                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                cloudUploadItem = null
                            }.onFailure { err ->
                                Toast.makeText(context, "上传失败：${err.message}", Toast.LENGTH_LONG).show()
                            }
                            uploading = false
                        }
                    }
                ) { Text(if (uploading) "加密上传中…" else "开始加密上传") }
            },
            dismissButton = {
                TextButton(enabled = !uploading, onClick = { cloudUploadItem = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun VaultMediaCard(
    item: LibraryItemEntity,
    vaultManager: PrivacyVaultManager,
    onClick: () -> Unit,
    onRename: () -> Unit,
    onInspect: () -> Unit,
    onCloudUpload: () -> Unit,
    onExport: () -> Unit,
    onBackup: () -> Unit,
    onDelete: () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }
    var thumbBitmap by remember(item.id, item.coverPath) { mutableStateOf<Bitmap?>(null) }
    val type = item.resolvedType()

    LaunchedEffect(item.id, item.coverPath) {
        thumbBitmap = vaultManager.loadDecryptedThumbnail(item)
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline),
        shadowElevation = 2.dp,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(if (type == MediaType.VIDEO) 1.35f else 0.88f)
                    .background(Brush.linearGradient(coverGradientFor(type)))
            ) {
                val bmp = thumbBitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = item.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.Black.copy(alpha = 0.22f), Color.Transparent, Color.Black.copy(alpha = 0.55f))
                                )
                            )
                    )
                } else {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(
                            typeIconFor(type),
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.8f),
                            modifier = Modifier.size(34.dp)
                        )
                    }
                }

                // Centered Play Emblem for Videos
                if (type == MediaType.VIDEO) {
                    Surface(
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.54f),
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(42.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Rounded.PlayArrow, null, tint = Color.White, modifier = Modifier.size(26.dp))
                        }
                    }
                }

                // Top-left Format + Lock Badge
                Surface(
                    color = Color.Black.copy(alpha = 0.6f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                    ) {
                        Icon(Icons.Rounded.Lock, null, tint = Color(0xFF4BE3D4), modifier = Modifier.size(11.dp))
                        Spacer(Modifier.width(3.dp))
                        Text(type.badge, color = Color.White, style = MaterialTheme.typography.labelSmall)
                    }
                }

                // Bottom-right Video Duration Pill
                if (type == MediaType.VIDEO && item.totalUnits > 0L) {
                    Surface(
                        color = Color.Black.copy(alpha = 0.68f),
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(8.dp)
                    ) {
                        Text(
                            text = formatDurationMs(item.totalUnits),
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }

                if (item.progress > 0.01f) {
                    LinearProgressIndicator(
                        progress = { item.progress.coerceIn(0f, 1f) },
                        color = Color(0xFF4BE3D4),
                        trackColor = Color.Black.copy(alpha = 0.4f),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(3.dp)
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 10.dp, end = 2.dp, top = 8.dp, bottom = 9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = LocalLibraryManager.formatBytes(item.fileSizeBytes),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Box {
                    IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Rounded.MoreVert, "更多", modifier = Modifier.size(18.dp))
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("重命名") },
                            leadingIcon = { Icon(Icons.Rounded.DriveFileRenameOutline, null, Modifier.size(18.dp)) },
                            onClick = { menuOpen = false; onRename() }
                        )
                        DropdownMenuItem(
                            text = { Text("查看文件位置与详情") },
                            leadingIcon = { Icon(Icons.Rounded.Info, null, Modifier.size(18.dp)) },
                            onClick = { menuOpen = false; onInspect() }
                        )
                        DropdownMenuItem(
                            text = { Text("加密上传至 GitHub 云端") },
                            leadingIcon = { Icon(Icons.Rounded.CloudUpload, null, Modifier.size(18.dp)) },
                            onClick = { menuOpen = false; onCloudUpload() }
                        )
                        DropdownMenuItem(
                            text = { Text("创建口令加密备份") },
                            leadingIcon = { Icon(Icons.Rounded.FileDownload, null, Modifier.size(18.dp)) },
                            onClick = { menuOpen = false; onBackup() }
                        )
                        DropdownMenuItem(
                            text = { Text("解密导出到本地") },
                            leadingIcon = { Icon(Icons.Rounded.FileDownload, null, Modifier.size(18.dp)) },
                            onClick = { menuOpen = false; onExport() }
                        )
                        DropdownMenuItem(
                            text = { Text("彻底删除") },
                            leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, Modifier.size(18.dp)) },
                            onClick = { menuOpen = false; onDelete() }
                        )
                    }
                }
            }
        }
    }
}

private fun formatDurationMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s) else String.format(java.util.Locale.ROOT, "%02d:%02d", m, s)
}

@Composable
private fun SetupVaultPinCard(onConfigured: (realPin: String, decoyPin: String?) -> Unit) {
    var realPin by remember { mutableStateOf("") }
    var decoyPin by remember { mutableStateOf("") }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(Icons.Rounded.Shield, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(36.dp))
                Text("初始化加密隐私空间", style = MaterialTheme.typography.headlineMedium)
                Text(
                    "设置隐私空间主密码（至少 4 位），还可配置可选的“访客伪装密码”（输入后进入空空间）。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = realPin,
                    onValueChange = { realPin = it },
                    label = { Text("主解锁 PIN 码（≥ 4 位）") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = decoyPin,
                    onValueChange = { decoyPin = it },
                    label = { Text("伪装访客密码（可选）") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    enabled = realPin.length >= 4,
                    onClick = { onConfigured(realPin, decoyPin.takeIf { it.length >= 4 }) },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                ) {
                    Text("启用硬件级加密隐私空间", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun SecureStorageRecoveryCard(
    errorMessage: String,
    onReset: () -> Unit
) {
    var confirmReset by remember { mutableStateOf(false) }
    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("重置加密配置？") },
            text = { Text("这会删除原密钥，已有私密文件可能永久无法解密，且不会释放存储空间。请先尝试重启设备。") },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = { confirmReset = false; onReset() }) {
                    Text("确认重置", color = MaterialTheme.colorScheme.error)
                }
            }
        )
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(0.9.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(Icons.Rounded.Shield, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(36.dp))
                Text("硬件密钥库不可用", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "请先重启设备。重置会删除原密钥，可能导致私密文件永久无法恢复。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = { confirmReset = true },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("重置硬件加密存储")
                }
            }
        }
    }
}

@Composable
private fun UnlockVaultCard(
    unlockState: UnlockResult?,
    vaultManager: PrivacyVaultManager,
    onUnlockWithPin: (String) -> UnlockResult,
    onBiometric: () -> Unit
) {
    var pin by remember { mutableStateOf("") }
    var remainingSec by remember { mutableStateOf(vaultManager.remainingLockoutSeconds()) }
    val showError = unlockState == UnlockResult.INVALID_PIN
    val isLockedOut = unlockState == UnlockResult.LOCKED_OUT || remainingSec > 0L

    LaunchedEffect(unlockState, remainingSec) {
        if (isLockedOut) {
            while (true) {
                val sec = vaultManager.remainingLockoutSeconds()
                remainingSec = sec
                if (sec <= 0L) break
                kotlinx.coroutines.delay(1000L)
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(Icons.Rounded.Lock, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(40.dp))
                Text("验证身份进入隐私空间", style = MaterialTheme.typography.titleLarge)
                val remainingAttempts = (5 - vaultManager.failedAttemptCount()).coerceAtLeast(1)
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it },
                    enabled = !isLockedOut,
                    label = { Text("输入 PIN 码") },
                    isError = showError || isLockedOut,
                    supportingText = when {
                        isLockedOut -> {{ Text("连续输错过多，请在 ${remainingSec.coerceAtLeast(1L)} 秒后重试") }}
                        showError -> {{ Text("密码错误，还可尝试 $remainingAttempts 次") }}
                        else -> null
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        enabled = !isLockedOut && pin.length >= 4,
                        onClick = {
                            val res = onUnlockWithPin(pin)
                            if (res == UnlockResult.LOCKED_OUT) {
                                remainingSec = vaultManager.remainingLockoutSeconds()
                            }
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f).height(48.dp)
                    ) {
                        Text(if (isLockedOut) "已锁定 (${remainingSec}s)" else "解锁")
                    }
                    OutlinedButton(
                        enabled = !isLockedOut,
                        onClick = onBiometric,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.height(48.dp)
                    ) {
                        Icon(Icons.Rounded.Fingerprint, "指纹解锁")
                    }
                }
            }
        }
    }
}
