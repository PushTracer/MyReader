package com.myreader.core.lan

import androidx.compose.material3.AlertDialog
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.TextButton
import kotlinx.coroutines.flow.catch
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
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
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.myreader.core.effects.SkinBackgroundScaffold
import com.myreader.core.skin.LocalSkinConfig
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import com.myreader.core.tasks.BackgroundTaskManager
import com.myreader.core.tasks.TaskKind
import com.myreader.feature.bookshelf.coverGradientFor
import com.myreader.feature.bookshelf.typeIconFor
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class LanBrowserState {
    val address = mutableStateOf("")
    val url = mutableStateOf<String?>(null)
    val device = mutableStateOf<SavedLanRepository?>(null)
    val catalog = mutableStateOf<List<LanCatalogItem>>(emptyList())
    val filter = mutableStateOf<MediaType?>(null)
    val status = mutableStateOf("同一网络下，点击设备进行配对。也可以扫描二维码或输入地址。")
    val expanded = mutableStateOf(true)
    var scroll = LazyListState()
    fun reset() {
        address.value = ""
        url.value = null
        device.value = null
        catalog.value = emptyList()
        filter.value = null
        status.value = "选择设备，或输入对端地址"
        expanded.value = true
        scroll = LazyListState()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LanSyncScreen(
    browser: LanBrowserState,
    server: LanSyncServer,
    client: LanSyncClient,
    database: MyReaderDatabase,
    taskManager: BackgroundTaskManager,
    onLivePreviewRemoteItem: (baseUrl: String, remoteItem: LanCatalogItem) -> Unit,
    onLivePreviewLanVaultItem: (baseUrl: String, remoteItem: LanCatalogItem, vaultPassphrase: String) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val skin = LocalSkinConfig.current

    val serverRunning by server.isRunning.collectAsState()
    val vaultSharingEnabled by server.vaultSharingEnabled.collectAsState()
    val pairingCode by server.pairingCode.collectAsState()
    val serverPort by server.listeningPort.collectAsState()
    val localIps by server.localAddresses.collectAsState()
    val discoveredPeers by client.discoveredPeers.collectAsState()
    val localBooks by remember(database) { database.libraryDao().observePublicItems().catch { emit(emptyList()) } }
        .collectAsState(initial = emptyList())

    val hideCovers = remember(context) {
        runCatching { context.getSharedPreferences("myreader_bookshelf_ui", Context.MODE_PRIVATE)
            .getBoolean("hide_covers", false) }.getOrDefault(true)
    }
    var hostVaultPassphrase by remember { mutableStateOf("") }
    var peerVaultPassphrase by remember { mutableStateOf("") }
    var viewingRemoteVault by remember { mutableStateOf(false) }
    var remoteVaultCatalog by remember { mutableStateOf<List<LanCatalogItem>>(emptyList()) }

    // Ensure UDP discovery listener is active
    LaunchedEffect(Unit) {
        client.startDiscovery()
    }

    var manualAddress by browser.address
    var peerPairingCode by remember { mutableStateOf("") }
    var connectedBaseUrl by browser.url
    var connectedDeviceInfo by browser.device
    val connectedDeviceName = connectedDeviceInfo?.deviceName.orEmpty()
    var remoteCatalog by browser.catalog
    var filterType by browser.filter
    var interrupted by remember { mutableStateOf<List<LanCatalogItem>>(emptyList()) }
    LaunchedEffect(connectedDeviceInfo, remoteCatalog) {
        val id = connectedDeviceInfo?.deviceId.orEmpty()
        val snapshot = remoteCatalog
        interrupted = withContext(Dispatchers.IO) { client.interruptedDownloads(id, snapshot) }
    }
    var connectionJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var connecting by remember { mutableStateOf(false) }
    var switching by remember { mutableStateOf(false) }
    var showOffloadSheet by remember { mutableStateOf(false) }
    var statusText by browser.status
    var expanded by browser.expanded
    var transferLabel by remember { mutableStateOf<String?>(null) }

    fun connectToPeer(rawUrl: String, code: String = peerPairingCode) {
        if (connecting) return
        connecting = true
        statusText = "正在连接并验证配对…"
        connectionJob = scope.launch {
            try {
                val raw = rawUrl.trim()
                val saved = if (raw.startsWith("{")) client.connectWithPairingCode(raw, serverPort).getOrThrow()
                    else client.connectAndSaveRepository(raw, serverPort, code).getOrThrow()
                statusText = "已连接，正在读取目录…"
                val items = client.fetchCatalog(saved.baseUrl).getOrThrow()
                val changed = connectedDeviceInfo?.deviceId != saved.deviceId || connectedBaseUrl != saved.baseUrl
                if (changed) {
                    filterType = null
                    peerVaultPassphrase = ""
                    remoteVaultCatalog = emptyList()
                    viewingRemoteVault = false
                }
                connectedBaseUrl = saved.baseUrl
                connectedDeviceInfo = saved.copy(authToken = "")
                remoteCatalog = items
                if (items.none { MediaType.fromWireName(it.mediaType) == filterType }) filterType = null
                manualAddress = saved.baseUrl.removePrefix("http://")
                peerPairingCode = ""
                expanded = false
                statusText = if (items.isEmpty()) "已连接，暂无可用文件。请检查对端原件是否可读。"
                    else "已连接 · ${items.size} 项可用内容"
                if (changed) browser.scroll.scrollToItem(0)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                statusText = lanFailure(e) + if (connectedBaseUrl != null) "。仍显示上次成功获取的目录" else ""
                Toast.makeText(context, statusText, Toast.LENGTH_SHORT).show()
            } finally {
                connecting = false
                connectionJob = null
            }
        }
    }

    fun cancelConnection() {
        connectionJob?.cancel()
        statusText = if (connectedBaseUrl != null) "已取消，仍显示上次获取的目录" else "已取消连接"
    }
    androidx.activity.compose.BackHandler(enabled = connectionJob != null) { cancelConnection() }

    val qrImage = remember {
        java.io.File(context.cacheDir, "pairing_qr").apply { mkdirs() }.resolve("pairing.jpg")
    }
    val qrUri = remember(qrImage) {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", qrImage)
    }
    val qrCamera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { captured ->
        if (captured) scope.launch {
            val code = withContext(Dispatchers.IO) {
                try {
                    runCatching { decodePairingQr(context, qrUri) }
                } finally {
                    qrImage.delete()
                }
            }
            code.onSuccess { connectToPeer(it) }.onFailure { statusText = "未识别到配对二维码，请重新拍摄或粘贴配对码" }
        } else {
            qrImage.delete()
        }
    }
    var preferFurthest by remember { mutableStateOf(client.preferFurthestProgress) }
    val recoverablePositions by client.positionRecovery.receipts.collectAsState()
    var showPositionRecovery by remember { mutableStateOf(false) }
    var recoveringPosition by remember { mutableStateOf(false) }

    val displayedCatalog = remember(remoteCatalog, filterType) {
        if (filterType == null) remoteCatalog
        else remoteCatalog.filter { MediaType.fromWireName(it.mediaType) == filterType }
    }

    SkinBackgroundScaffold(skin = skin) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                title = {
                    Column {
                        Text("局域网同步与实时预览")
                        Text(
                            text = "媒体直连 · 文档临时缓存 · 可保存进度与书签",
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
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent)
            )

            val devices: LazyListScope.() -> Unit = {
                // 1. Local Host Sharing Service Card
                item {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(
                            width = if (serverRunning) 1.2.dp else 0.7.dp,
                            color = if (serverRunning) MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
                            else MaterialTheme.colorScheme.outline
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(CircleShape)
                                            .background(
                                                if (serverRunning) Color(0xFF2E9E6B).copy(alpha = 0.16f)
                                                else MaterialTheme.colorScheme.surfaceVariant
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            Icons.Rounded.WifiTethering,
                                            null,
                                            tint = if (serverRunning) Color(0xFF2E9E6B) else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Spacer(Modifier.width(12.dp))
                                    Column {
                                        Text("本机局域网共享服务", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            text = if (serverRunning) "运行中 · 支持同 Wi-Fi 自动发现与浏览器访问"
                                            else "开启后其他设备可实时预览或同步本机书架",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                Switch(
                                    checked = serverRunning,
                                    enabled = !switching,
                                    onCheckedChange = { enable ->
                                        switching = true
                                        scope.launch {
                                            try {
                                                withContext(Dispatchers.IO) {
                                                    if (enable) server.start().getOrThrow() else server.stop()
                                                }
                                            } catch (e: Exception) {
                                                Toast.makeText(context, lanFailure(e), Toast.LENGTH_SHORT).show()
                                            } finally { switching = false }
                                        }
                                    }
                                )
                            }

                            AnimatedVisibility(visible = serverRunning) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    val urls = localIps.ifEmpty { listOf("127.0.0.1") }.map { "http://$it:$serverPort" }
                                    urls.forEach { url ->
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                            border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = url,
                                                    fontFamily = FontFamily.Monospace,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                IconButton(
                                                    onClick = {
                                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                                        cm.setPrimaryClip(ClipData.newPlainText("lan_url", url))
                                                        Toast.makeText(context, "已复制局域网地址", Toast.LENGTH_SHORT).show()
                                                    },
                                                    modifier = Modifier.size(30.dp)
                                                ) {
                                                    Icon(Icons.Rounded.ContentCopy, "复制地址", Modifier.size(16.dp))
                                                }
                                            }
                                        }
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                                        border = BorderStroke(0.7.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text("本机 6 位配对码（新设备连接需验证）", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                Text(
                                                    text = pairingCode,
                                                    fontFamily = FontFamily.Monospace,
                                                    style = MaterialTheme.typography.titleLarge,
                                                    fontWeight = FontWeight.Bold,
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                            IconButton(
                                                onClick = {
                                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                                    cm.setPrimaryClip(ClipData.newPlainText("pairing_code", pairingCode))
                                                    Toast.makeText(context, "已复制配对码", Toast.LENGTH_SHORT).show()
                                                },
                                                modifier = Modifier.size(32.dp)
                                            ) {
                                                Icon(Icons.Rounded.ContentCopy, "复制配对码", Modifier.size(16.dp))
                                            }
                                            IconButton(
                                                onClick = {
                                                    server.rotatePairingCode()
                                                    Toast.makeText(context, "已刷新配对码", Toast.LENGTH_SHORT).show()
                                                },
                                                modifier = Modifier.size(32.dp)
                                            ) {
                                                Icon(Icons.Rounded.Refresh, "刷新配对码", Modifier.size(17.dp))
                                            }
                                        }
                                    }
                                    Text(
                                        text = "默认仅共享公开书架（需配对令牌鉴权）；如需跨设备实时观看加密内容，可下方手动开启口令鉴权密文共享。",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text("允许局域网口令查看隐私空间", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                        Switch(
                                            checked = vaultSharingEnabled,
                                            onCheckedChange = { wantEnable ->
                                                if (wantEnable) {
                                                    if (hostVaultPassphrase.trim().length < 4) {
                                                        Toast.makeText(context, "请先在下方输入至少 4 位的临时共享口令", Toast.LENGTH_SHORT).show()
                                                    } else {
                                                        server.configureVaultSharing(true, hostVaultPassphrase)
                                                    }
                                                } else {
                                                    server.configureVaultSharing(false, "")
                                                }
                                            }
                                        )
                                    }

                                    OutlinedTextField(
                                        value = hostVaultPassphrase,
                                        onValueChange = {
                                            hostVaultPassphrase = it
                                            if (vaultSharingEnabled) server.configureVaultSharing(it.trim().length >= 4, it)
                                        },
                                        label = { Text("本机加密共享口令（≥ 4 位，不开启可留空）") },
                                        visualTransformation = PasswordVisualTransformation(),
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }
                    }
                }

                // 2. Peer Discovery & Manual Connect Card
                item {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(Icons.Rounded.Wifi, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                                Text("发现局域网设备 (${discoveredPeers.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            }

                            if (discoveredPeers.isNotEmpty()) {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(discoveredPeers, key = { it.baseUrl }) { peer ->
                                        val selected = connectedBaseUrl == peer.baseUrl
                                        FilterChip(
                                            selected = selected,
                                            enabled = !connecting,
                                            onClick = {
                                                manualAddress = peer.baseUrl.removePrefix("http://")
                                                connectToPeer(peer.baseUrl)
                                            },
                                            leadingIcon = { Icon(Icons.Rounded.Devices, null, Modifier.size(16.dp)) },
                                            label = { Text("${peer.deviceName} (${peer.itemCount})") }
                                        )
                                    }
                                }
                            } else {
                                Text(
                                    text = "正在自动监听同 Wi-Fi 下的 MyReader 设备… 也可直接在下方输入对端 IP 连接",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            OutlinedTextField(
                                value = peerPairingCode,
                                onValueChange = { peerPairingCode = it.filter(Char::isDigit).take(6) },
                                label = { Text("首次连接输入 6 位配对码") },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            )

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = manualAddress,
                                    onValueChange = { manualAddress = it },
                                    label = { Text("对端 IP、地址或完整配对码") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                )
                                Button(
                                    enabled = connectionJob != null || (!connecting && manualAddress.isNotBlank()),
                                    onClick = { if (connectionJob != null) cancelConnection() else connectToPeer(manualAddress) },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.height(52.dp)
                                ) {
                                    if (connectionJob != null) Text("取消")
                                    else Text("连接")
                                }
                            }

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    enabled = !connecting,
                                    onClick = {
                                        runCatching { qrCamera.launch(qrUri) }.onFailure {
                                            statusText = "无法打开相机，请粘贴电脑端配对码"
                                        }
                                    }
                                ) { Text("拍摄配对二维码") }
                                OutlinedButton(
                                    onClick = {
                                        preferFurthest = !preferFurthest
                                        client.preferFurthestProgress = preferFurthest
                                    }
                                ) { Text(if (preferFurthest) "同步较远进度" else "同步最新进度") }
                            }
                            if (recoverablePositions.isNotEmpty()) {
                                TextButton(onClick = { showPositionRecovery = true }) { Text("查看与恢复同步前位置") }
                            }
                            if (showPositionRecovery) {
                                AlertDialog(onDismissRequest = { if (!recoveringPosition) showPositionRecovery = false },
                                    title = { Text("同步前的阅读位置") },
                                    text = {
                                        Column(Modifier.verticalScroll(rememberScrollState()),
                                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text("仅在文件和位置仍一致时恢复。之后的同步仍沿用当前规则。",
                                                style = MaterialTheme.typography.bodySmall)
                                            recoverablePositions.forEach { receipt ->
                                                TextButton(enabled = !recoveringPosition, onClick = {
                                                    recoveringPosition = true
                                                    scope.launch {
                                                        statusText = if (client.restoreSyncedPosition(receipt.id))
                                                            "已恢复同步前的位置" else "之后的位置或文件已变化，未覆盖当前记录"
                                                        recoveringPosition = false
                                                        showPositionRecovery = false
                                                    }
                                                }) {
                                                    Text("${receipt.title} · ${(receipt.before.percent * 100).toInt()}% → ${(receipt.after.percent * 100).toInt()}%")
                                                }
                                            }
                                        }
                                    },
                                    confirmButton = { TextButton(onClick = { showPositionRecovery = false },
                                        enabled = !recoveringPosition) { Text("关闭") } })
                            }
                            val lastConflict = client.lastSyncConflict
                            if (lastConflict.isNotBlank()) {
                                Text(lastConflict, style = MaterialTheme.typography.labelSmall)
                            }

                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            AnimatedVisibility(visible = transferLabel != null) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(transferLabel.orEmpty(), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }
                    }
                }

            }
            val catalog: LazyListScope.() -> Unit = {
                val activeUrl = connectedBaseUrl
                if (activeUrl != null) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "对端书架 · $connectedDeviceName (${remoteCatalog.size})",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                if (connectionJob != null) {
                                    TextButton(onClick = { cancelConnection() }) { Text("取消") }
                                } else IconButton(enabled = !connecting, onClick = { connectToPeer(activeUrl, "") }) {
                                    Icon(Icons.Rounded.Refresh, "刷新对端目录")
                                }
                            }

                            Text(statusText, style = MaterialTheme.typography.bodySmall)
                            if (interrupted.isNotEmpty()) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("未完成 ${interrupted.size} 项", Modifier.weight(1f))
                                    TextButton(onClick = {
                                        client.dismissInterrupted(connectedDeviceInfo?.deviceId.orEmpty(), interrupted)
                                        interrupted = emptyList()
                                    }) { Text("忽略") }
                                    Button(onClick = {
                                        val missing = interrupted
                                        interrupted = emptyList()
                                        taskManager.enqueue("恢复下载", TaskKind.LAN_DOWNLOAD) { reporter ->
                                            missing.forEachIndexed { index, item ->
                                                client.saveItemToLocalWithProgress(activeUrl, item) { done, total ->
                                                    val part = done.toFloat() / total.coerceAtLeast(1)
                                                    reporter.update((index + part) / missing.size, item.title)
                                                }.getOrThrow()
                                            }
                                            "已恢复 ${missing.size} 项"
                                        }
                                    }) { Text("继续下载") }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                OutlinedButton(
                                    enabled = transferLabel == null,
                                    onClick = {
                                        scope.launch {
                                            transferLabel = "正在双向比对并同步阅读进度…"
                                            client.syncProgressBidirectional(activeUrl)
                                                .onSuccess { msg ->
                                                    statusText = msg
                                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                                }
                                                .onFailure { err ->
                                                    Toast.makeText(context, "进度同步失败：${err.message}", Toast.LENGTH_SHORT).show()
                                                }
                                            transferLabel = null
                                        }
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.Sync, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text("双向同步进度")
                                }

                                Button(
                                    enabled = transferLabel == null && remoteCatalog.isNotEmpty(),
                                    onClick = {
                                        val snap = remoteCatalog.toList()
                                        taskManager.enqueue(
                                            title = "批量下载 ${snap.size} 项到本地（含进度）",
                                            kind = TaskKind.LAN_DOWNLOAD,
                                            initialDetail = "后台保存中（切页不中断）"
                                        ) { reporter ->
                                            var saved = 0
                                            var failure = ""
                                            snap.forEachIndexed { idx, item ->
                                                reporter.update(
                                                    idx.toFloat() / snap.size.coerceAtLeast(1),
                                                    "(${idx + 1}/${snap.size}) ${item.title}"
                                                )
                                                client.saveItemToLocalWithProgress(activeUrl, item).onSuccess { saved++ }
                                                    .onFailure { failure = lanFailure(it) }
                                            }
                                            check(saved == snap.size) { "已保存 $saved/${snap.size} 项。$failure" }
                                            "已批量保存 $saved/${snap.size} 项到本地（含进度与书签）"
                                        }
                                        Toast.makeText(context, "已加入后台下载任务中心", Toast.LENGTH_SHORT).show()
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.Download, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text("整架存本地")
                                }
                            }

                            if (connectedDeviceInfo?.isPcHost == true) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.11f),
                                    border = BorderStroke(0.7.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text("电脑辅助存储已就绪", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                                            val freeInfo = connectedDeviceInfo?.freeSpaceBytes?.takeIf { it > 0L }
                                                ?.let { "电脑磁盘剩余 ${LocalLibraryManager.formatBytes(it)}" } ?: "可承接手机大视频与大 PDF"
                                            Text(freeInfo, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        Button(
                                            onClick = { showOffloadSheet = true },
                                            shape = RoundedCornerShape(10.dp)
                                        ) {
                                            Icon(Icons.Rounded.Upload, null, Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("转存到电脑")
                                        }
                                    }
                                }
                            }

                            // Switch between Public Bookshelf & Passphrase-Protected Encrypted Vault on Peer
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(
                                    selected = !viewingRemoteVault,
                                    onClick = { viewingRemoteVault = false },
                                    label = { Text("公开书架 (${remoteCatalog.size})") }
                                )
                                FilterChip(
                                    selected = viewingRemoteVault,
                                    onClick = { viewingRemoteVault = true },
                                    leadingIcon = { Icon(Icons.Rounded.Shield, null, Modifier.size(15.dp)) },
                                    label = { Text("加密 (${remoteVaultCatalog.size})") }
                                )
                            }

                            AnimatedVisibility(visible = viewingRemoteVault) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    OutlinedTextField(
                                        value = peerVaultPassphrase,
                                        onValueChange = { peerVaultPassphrase = it },
                                        label = { Text("输入对端加密共享口令") },
                                        visualTransformation = PasswordVisualTransformation(),
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(
                                        enabled = peerVaultPassphrase.trim().length >= 4 && !connecting,
                                        onClick = {
                                            connecting = true
                                            scope.launch {
                                                client.fetchVaultCatalog(activeUrl, peerVaultPassphrase)
                                                    .onSuccess { list ->
                                                        remoteVaultCatalog = list
                                                        statusText = "已解锁对端加密列表，共 ${list.size} 项加密内容"
                                                    }
                                                    .onFailure { err ->
                                                        statusText = err.message ?: "口令验证失败"
                                                        Toast.makeText(context, statusText, Toast.LENGTH_SHORT).show()
                                                    }
                                                connecting = false
                                            }
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.height(52.dp)
                                    ) { Text("解锁") }
                                }
                            }

                            if (!viewingRemoteVault) {
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                item {
                                    FilterChip(
                                        selected = filterType == null,
                                        onClick = { filterType = null },
                                        label = { Text("全部 (${remoteCatalog.size})") }
                                    )
                                }
                                items(MediaType.entries) { type ->
                                    val c = remoteCatalog.count { MediaType.fromWireName(it.mediaType) == type }
                                    if (c > 0) {
                                        FilterChip(
                                            selected = filterType == type,
                                            onClick = { filterType = if (filterType == type) null else type },
                                            label = { Text("${type.badge} $c") }
                                        )
                                    }
                                }
                            }
                            }
                        }
                    }

                    if (viewingRemoteVault) {
                        items(remoteVaultCatalog, key = { "v_${it.id}" }) { vaultItem ->
                            val type = runCatching { MediaType.valueOf(vaultItem.mediaType) }.getOrDefault(MediaType.PDF)
                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Rounded.Lock, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                                    Spacer(Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(vaultItem.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            "${type.badge} · ${LocalLibraryManager.formatBytes(vaultItem.fileSizeBytes)} · 局域网加密流",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Button(
                                        onClick = { onLivePreviewLanVaultItem(activeUrl, vaultItem, peerVaultPassphrase) },
                                        shape = RoundedCornerShape(10.dp)
                                    ) {
                                        Icon(Icons.Rounded.PlayCircleOutline, null, Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("实时看")
                                    }
                                }
                            }
                        }
                    } else {
                        if (displayedCatalog.isEmpty()) item {
                            Text("暂无匹配文件，请切换筛选或刷新目录", Modifier.padding(vertical = 20.dp))
                        }
                        items(displayedCatalog, key = { it.id }) { remoteItem ->
                            val peerAuthHeaders = remember(activeUrl, remoteItem.id) { client.authHeadersFor(activeUrl) }
                            RemoteLanBookCard(
                                remote = remoteItem,
                                coverUrl = if (!hideCovers && remoteItem.hasCover) client.buildCoverUrl(activeUrl, remoteItem.id) else null,
                                authHeaders = peerAuthHeaders,
                                busy = transferLabel != null,
                                onLivePreview = { onLivePreviewRemoteItem(activeUrl, remoteItem) },
                                onSaveLocal = {
                                    taskManager.enqueue(
                                        title = "下载到本地：${remoteItem.title}",
                                        kind = TaskKind.LAN_DOWNLOAD,
                                        initialDetail = "后台保存（含阅读进度与书签，切页不中断）"
                                    ) { reporter ->
                                        client.saveItemToLocalWithProgress(activeUrl, remoteItem) { done, tot ->
                                            val frac = if (tot > 0L) done.toFloat() / tot.toFloat() else 0.5f
                                            reporter.update(
                                                frac,
                                                "${LocalLibraryManager.formatBytes(done)} / ${LocalLibraryManager.formatBytes(tot)}"
                                            )
                                        }.getOrThrow()
                                        "已保存「${remoteItem.title}」到本地（进度 ${(remoteItem.progress * 100).toInt()}%）"
                                    }
                                    Toast.makeText(context, "已加入后台下载队列，切页继续传输", Toast.LENGTH_SHORT).show()
                                }
                            )
                        }
                    }
                }
            }
            BoxWithConstraints(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
                val split = maxWidth >= 840.dp && connectedBaseUrl != null
                val gap = Arrangement.spacedBy(14.dp)
                if (split) {
                    Row(Modifier.fillMaxSize()) {
                        LazyColumn(Modifier.width(364.dp), contentPadding = PaddingValues(14.dp),
                            verticalArrangement = gap, content = devices)
                        LazyColumn(Modifier.weight(1f), state = browser.scroll, verticalArrangement = gap,
                            contentPadding = PaddingValues(18.dp), content = catalog)
                    }
                } else {
                    LazyColumn(Modifier.fillMaxSize(), state = browser.scroll,
                        contentPadding = PaddingValues(14.dp), verticalArrangement = gap) {
                        if (connectedBaseUrl != null) item {
                            TextButton(onClick = { expanded = !expanded }) {
                                Text(if (expanded) "收起共享与连接设置" else "切换设备与共享设置")
                            }
                        }
                        if (expanded || connectedBaseUrl == null) devices()
                        catalog()
                    }
                }
            }
        }
    }

    // Phone -> PC Offload Sheet (Stream large local files to PC storage & optionally free phone space!)
    if (showOffloadSheet && connectedBaseUrl != null) {
        val pcUrl = connectedBaseUrl!!
        var deleteLocalAfter by remember { mutableStateOf(true) }
        val sortedLocal = remember(localBooks) { localBooks.sortedByDescending { it.fileSizeBytes } }

        ModalBottomSheet(onDismissRequest = { showOffloadSheet = false }) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 18.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("转存手机大文件至电脑 ($connectedDeviceName)", style = MaterialTheme.typography.titleLarge)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("转存成功后自动释放手机空间", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text("保留进度与书签存入电脑，之后可随时通过局域网实时预览", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = deleteLocalAfter, onCheckedChange = { deleteLocalAfter = it })
                }

                LazyColumn(
                    modifier = Modifier.height(340.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(sortedLocal, key = { it.id }) { local ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                            border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(local.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "${local.resolvedType().badge} · ${LocalLibraryManager.formatBytes(local.fileSizeBytes)} · ${local.folderTag}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Button(
                                    onClick = {
                                        val freeLocal = deleteLocalAfter
                                        taskManager.enqueue(
                                            title = "转存至电脑：${local.title}",
                                            kind = TaskKind.PC_UPLOAD_OFFLOAD,
                                            initialDetail = "流式上传中（${LocalLibraryManager.formatBytes(local.fileSizeBytes)}，切页不中断）"
                                        ) { reporter ->
                                            val msg = client.uploadItemToPcHost(
                                                baseUrl = pcUrl,
                                                item = local,
                                                offloadAndFreeLocalSpace = freeLocal
                                            ) { sent, tot ->
                                                val frac = sent.toFloat() / tot.coerceAtLeast(1L)
                                                reporter.update(
                                                    frac,
                                                    "${LocalLibraryManager.formatBytes(sent)} / ${LocalLibraryManager.formatBytes(tot)}"
                                                )
                                            }.getOrThrow()
                                            msg
                                        }
                                        Toast.makeText(context, "已加入后台转存任务", Toast.LENGTH_SHORT).show()
                                        showOffloadSheet = false
                                    },
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Text(if (deleteLocalAfter) "转存并释放" else "备份到电脑")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoteLanBookCard(
    remote: LanCatalogItem,
    coverUrl: String?,
    authHeaders: Map<String, String> = emptyMap(),
    busy: Boolean,
    onLivePreview: () -> Unit,
    onSaveLocal: () -> Unit
) {
    val context = LocalContext.current
    val type = MediaType.fromWireName(remote.mediaType)
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.7.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(width = 52.dp, height = 68.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(Brush.linearGradient(coverGradientFor(type)))
                        .clickable(enabled = !busy, onClick = onLivePreview),
                    contentAlignment = Alignment.Center
                ) {
                    if (coverUrl != null) {
                        val model = remember(coverUrl, authHeaders) {
                            ImageRequest.Builder(context)
                                .data(coverUrl)
                                .apply { authHeaders.forEach { (k, v) -> addHeader(k, v) } }
                                .build()
                        }
                        AsyncImage(
                            model = model,
                            contentDescription = remote.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Icon(typeIconFor(type), null, tint = Color.White.copy(alpha = 0.85f), modifier = Modifier.size(22.dp))
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = remote.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${type.badge} · ${remote.folderTag} · ${LocalLibraryManager.formatBytes(remote.fileSizeBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "对端阅读进度 ${(remote.progress * 100).toInt()}%" +
                            if (remote.bookmarkCount > 0) " · ${remote.bookmarkCount} 条书签" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    enabled = !busy,
                    onClick = onLivePreview,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.PlayCircleOutline, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("实时预览(不落盘)")
                }
                Button(
                    enabled = !busy,
                    onClick = onSaveLocal,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.Download, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("存本地(含进度)")
                }
            }
        }
    }
}
