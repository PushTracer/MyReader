package com.myreader.core.cloud

import android.graphics.Bitmap
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.myreader.core.effects.SkinBackgroundScaffold
import com.myreader.core.privacy.PrivacyVaultManager
import com.myreader.core.skin.LocalSkinConfig
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.feature.bookshelf.coverGradientFor
import com.myreader.feature.bookshelf.typeIconFor
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GitHubSyncScreen(
    syncManager: GitHubSyncManager,
    libraryManager: LocalLibraryManager,
    vaultManager: PrivacyVaultManager,
    initialEncryptedTab: Boolean = false,
    onEncryptedTabChanged: (Boolean) -> Unit = {},
    onCloudViewEncryptedItem: (item: CloudEncryptedVaultItem, cloudPassphrase: String) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val skin = LocalSkinConfig.current

    var activeSection by remember(initialEncryptedTab) { mutableIntStateOf(if (initialEncryptedTab) 1 else 0) }
    var config by remember { mutableStateOf(syncManager.loadConfig()) }
    var statusText by remember { mutableStateOf("支持公开书架同步，以及零知识 AES-256-GCM 加密云端直看") }
    var busy by remember { mutableStateOf(false) }
    var remoteFiles by remember { mutableStateOf<List<RemoteCloudFile>>(emptyList()) }
    val secureStorageError by syncManager.secureStorageError.collectAsState()

    // Encrypted Cloud Vault state
    var cloudPassphrase by remember { mutableStateOf(syncManager.loadCloudVaultPassphrase()) }
    var encryptedItems by remember { mutableStateOf<List<CloudEncryptedVaultItem>>(emptyList()) }
    var vaultLoaded by remember { mutableStateOf(false) }

    fun saveConfig(): Boolean {
        val previous = syncManager.loadConfig()
        return syncManager.saveConfig(config).onSuccess {
            config = syncManager.loadConfig()
            if (config != previous) {
                remoteFiles = emptyList()
                encryptedItems = emptyList()
                vaultLoaded = false
            }
        }.onFailure { statusText = it.message ?: "无法保存 GitHub 配置" }.isSuccess
    }

    LaunchedEffect(activeSection) {
        onEncryptedTabChanged(activeSection == 1)
    }

    DisposableEffect(Unit) {
        onDispose {
            onEncryptedTabChanged(false)
            syncManager.clearCloudThumbCache()
        }
    }

    SkinBackgroundScaffold(skin = skin) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                title = {
                    Column {
                        Text(if (activeSection == 1) "加密内容云端查看" else "GitHub 云存储")
                        Text(
                            text = if (activeSection == 1) "零知识端到端加密 · 云端按块流式解密直看" else "公开进度同步 · 仓库文件存取",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent)
            )

            // Clean Mode Switcher: Public Cloud Sync vs Zero-Knowledge Encrypted Cloud Viewer
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilterChip(
                    selected = activeSection == 0,
                    onClick = { activeSection = 0 },
                    leadingIcon = { Icon(Icons.Rounded.CloudSync, null, Modifier.size(16.dp)) },
                    label = { Text("公开云同步") }
                )
                FilterChip(
                    selected = activeSection == 1,
                    onClick = { activeSection = 1 },
                    leadingIcon = { Icon(Icons.Rounded.Shield, null, Modifier.size(16.dp)) },
                    label = { Text("加密云端查看") }
                )
            }

            if (secureStorageError != null) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                    border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 6.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = secureStorageError.orEmpty(),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        OutlinedButton(
                            onClick = {
                                syncManager.resetSecureStorage()
                                    .onSuccess {
                                        config = syncManager.loadConfig()
                                        cloudPassphrase = syncManager.loadCloudVaultPassphrase()
                                        remoteFiles = emptyList()
                                        encryptedItems = emptyList()
                                        vaultLoaded = false
                                        Toast.makeText(context, "已重建加密凭证存储", Toast.LENGTH_SHORT).show()
                                    }
                                    .onFailure { err ->
                                        Toast.makeText(context, "重置失败：${err.message}", Toast.LENGTH_LONG).show()
                                    }
                            }
                        ) {
                            Text("重置加密凭证存储")
                        }
                    }
                }
            }

            if (activeSection == 0) {
                LazyColumn(
                    contentPadding = PaddingValues(20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    item {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outline),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(18.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Text("仓库凭证配置（本地加密保存）", style = MaterialTheme.typography.titleMedium)
                                OutlinedTextField(
                                    value = config.token,
                                    onValueChange = { config = config.copy(token = it) },
                                    label = { Text("GitHub Personal Access Token (PAT)") },
                                    visualTransformation = PasswordVisualTransformation(),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    OutlinedTextField(
                                        value = config.owner,
                                        onValueChange = { config = config.copy(owner = it) },
                                        label = { Text("Owner") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    OutlinedTextField(
                                        value = config.repo,
                                        onValueChange = { config = config.copy(repo = it) },
                                        label = { Text("Repo 仓库名") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                OutlinedTextField(
                                    value = config.branch,
                                    onValueChange = { config = config.copy(branch = it) },
                                    label = { Text("分支 (默认 main)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )

                                OutlinedTextField(
                                    value = config.proxyEndpoint,
                                    onValueChange = { config = config.copy(proxyEndpoint = it) },
                                    label = { Text("HTTP CONNECT 代理（可选）") },
                                    placeholder = { Text("127.0.0.1:7890") },
                                    supportingText = { Text("留空使用系统网络设置") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Button(
                                        enabled = !busy,
                                        onClick = {
                                            if (saveConfig()) {
                                                Toast.makeText(context, "已安全保存 GitHub 配置", Toast.LENGTH_SHORT).show()
                                            }
                                        },
                                        shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Text("保存配置")
                                    }
                                    OutlinedButton(
                                        enabled = !busy,
                                        onClick = sync@ {
                                            if (!saveConfig()) return@sync
                                            busy = true
                                            scope.launch {
                                                syncManager.syncReadingProgress()
                                                    .onSuccess { statusText = it }
                                                    .onFailure { statusText = "同步失败：${it.message}" }
                                                busy = false
                                            }
                                        },
                                        shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Icon(Icons.Rounded.CloudSync, contentDescription = null)
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("同步进度和书签")
                                    }
                                }

                                Text(
                                    text = statusText,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("云端 books/ 公开文件", style = MaterialTheme.typography.titleMedium)
                            OutlinedButton(
                                enabled = !busy,
                                onClick = refresh@ {
                                    if (!saveConfig()) return@refresh
                                    busy = true
                                    scope.launch {
                                        syncManager.listRemoteBooks()
                                            .onSuccess {
                                                remoteFiles = it
                                                statusText = "已获取 ${it.size} 个云端公开文件"
                                            }
                                            .onFailure { statusText = "拉取失败：${it.message}" }
                                        busy = false
                                    }
                                }
                            ) {
                                if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                else Icon(Icons.Rounded.Refresh, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("刷新云端")
                            }
                        }
                    }

                    items(remoteFiles, key = { it.path }) { remote ->
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(remote.name, style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        LocalLibraryManager.formatBytes(remote.size),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(
                                    enabled = !busy,
                                    onClick = {
                                        busy = true
                                        scope.launch {
                                            val type = remote.mediaType?.let { MediaType.fromWireName(it) }
                                                ?: LocalLibraryManager.detectMediaType(remote.name, "")
                                            val ext = remote.name.substringAfterLast('.', "")
                                                .takeIf { it.matches(Regex("[A-Za-z0-9]{1,12}")) }
                                                ?: LocalLibraryManager.defaultExtension(type)
                                            val dest = File(libraryManager.libraryDir, "${UUID.randomUUID()}.$ext")
                                            syncManager.downloadRemoteFile(remote, dest)
                                                .onSuccess { file ->
                                                    libraryManager.registerLocalFile(
                                                        file = file,
                                                        title = remote.title ?: remote.name.substringBeforeLast('.'),
                                                        mediaType = type,
                                                        folderTag = "GitHub 云端"
                                                    )
                                                    Toast.makeText(context, "已下载并加入书架", Toast.LENGTH_SHORT).show()
                                                }
                                                .onFailure {
                                                    Toast.makeText(context, "下载失败：${it.message}", Toast.LENGTH_SHORT).show()
                                                }
                                            busy = false
                                        }
                                    }
                                ) {
                                    Icon(Icons.Rounded.CloudDownload, contentDescription = "下载到书架")
                                }
                            }
                        }
                    }
                }
            } else {
                // Zero-Knowledge Encrypted Cloud Vault Viewer Tab
                LazyColumn(
                    contentPadding = PaddingValues(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    item {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Rounded.Lock, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("零知识云端隐私空间", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                }
                                Text(
                                    text = "文件和封面以分块 AES-256-GCM 加密后上传，大文件使用 GitHub Release 资产。可凭口令查看内容或存入本地私密空间。",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                OutlinedTextField(
                                    value = cloudPassphrase,
                                    onValueChange = { cloudPassphrase = it },
                                    label = { Text("云端加密口令（≥ 4 位）") },
                                    visualTransformation = PasswordVisualTransformation(),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Button(
                                    enabled = !busy && cloudPassphrase.length >= 4,
                                    onClick = load@ {
                                        if (!saveConfig()) return@load
                                        busy = true
                                        scope.launch {
                                            syncManager.listCloudEncryptedVault(cloudPassphrase)
                                                .onSuccess { list ->
                                                    encryptedItems = list
                                                    vaultLoaded = true
                                                    statusText = if (list.isEmpty()) "云端隐私空间暂无文件，可在「隐私空间」中一键加密上传"
                                                    else "已解密云端加密清单，共 ${list.size} 项加密资产"
                                                }
                                                .onFailure { err ->
                                                    statusText = "拉取失败：${err.message}"
                                                    Toast.makeText(context, err.message ?: "解密失败", Toast.LENGTH_LONG).show()
                                                }
                                            busy = false
                                        }
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                    else Icon(Icons.Rounded.LockOpen, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("解密并拉取云端加密内容")
                                }
                                Text(statusText, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }

                    if (vaultLoaded && encryptedItems.isEmpty()) {
                        item {
                            Text(
                                text = "提示：进入「工坊 → 硬件加密隐私空间」，点击任意加密文件右上角菜单选择「加密上传至 GitHub 云端」即可在此跨设备实时查看。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    items(encryptedItems, key = { it.id }) { item ->
                        CloudEncryptedItemCard(
                            item = item,
                            syncManager = syncManager,
                            cloudPassphrase = cloudPassphrase,
                            busy = busy,
                            onCloudView = {
                                if (item.assetId != null && MediaType.fromWireName(item.mediaType) == MediaType.VIDEO) {
                                    busy = true
                                    val passphrase = cloudPassphrase
                                    scope.launch {
                                        val result = syncManager.checkCloudVideoRange(item)
                                        busy = false
                                        result.onSuccess { onCloudViewEncryptedItem(item, passphrase) }
                                            .onFailure { error ->
                                                Toast.makeText(context, error.message ?: "无法播放云端视频", Toast.LENGTH_LONG).show()
                                            }
                                    }
                                } else {
                                    onCloudViewEncryptedItem(item, cloudPassphrase)
                                }
                            },
                            onDownloadToLocalVault = {
                                busy = true
                                scope.launch {
                                    syncManager.downloadCloudItemToLocalVault(item, cloudPassphrase, vaultManager)
                                        .onSuccess {
                                            Toast.makeText(context, "已加密同步至本机隐私空间：${it.title}", Toast.LENGTH_SHORT).show()
                                        }
                                        .onFailure { err ->
                                            Toast.makeText(context, "同步失败：${err.message}", Toast.LENGTH_LONG).show()
                                        }
                                    busy = false
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CloudEncryptedItemCard(
    item: CloudEncryptedVaultItem,
    syncManager: GitHubSyncManager,
    cloudPassphrase: String,
    busy: Boolean,
    onCloudView: () -> Unit,
    onDownloadToLocalVault: () -> Unit
) {
    val type = MediaType.fromWireName(item.mediaType)
    var thumbBmp by remember(item, cloudPassphrase) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(item, cloudPassphrase) {
        if (item.hasThumb) {
            thumbBmp = syncManager.loadCloudDecryptedThumbnail(item, cloudPassphrase)
        }
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(width = 58.dp, height = 70.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Brush.linearGradient(coverGradientFor(type))),
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = thumbBmp
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = item.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Icon(typeIconFor(type), null, tint = Color.White.copy(alpha = 0.85f), modifier = Modifier.size(24.dp))
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Rounded.Lock, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(14.dp))
                        Text(
                            text = item.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        text = "${type.badge} · ${LocalLibraryManager.formatBytes(item.fileSizeBytes)} · AES-256-GCM",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    enabled = !busy,
                    onClick = onCloudView,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.PlayCircleOutline, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("云端直看(不落盘)")
                }
                OutlinedButton(
                    enabled = !busy,
                    onClick = onDownloadToLocalVault,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.CloudDownload, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("存本地隐私")
                }
            }
        }
    }
}
