package com.myreader.feature.tools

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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.Collections
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.LocalFireDepartment
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.myreader.core.cloud.GitHubSyncManager
import com.myreader.core.lan.LanSyncServer
import com.myreader.core.privacy.PrivacyVaultManager
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.tasks.BackgroundTaskManager
import com.myreader.core.tasks.TaskCenterModalSheet
import com.myreader.core.tasks.TaskStatus
import com.myreader.feature.bookshelf.StorageLocationModalSheet
import com.myreader.feature.insights.ReadingStatsManager

@Composable
fun ToolsHubScreen(
    isExpandedScreen: Boolean,
    activeSkinName: String,
    statsManager: ReadingStatsManager,
    vaultManager: PrivacyVaultManager,
    syncManager: GitHubSyncManager,
    lanSyncServer: LanSyncServer,
    libraryManager: LocalLibraryManager,
    taskManager: BackgroundTaskManager,
    onOpenSkinStudio: () -> Unit,
    onOpenImageToPdf: () -> Unit,
    onOpenPdfCompressor: () -> Unit,
    onCreateWordDoc: () -> Unit,
    onOpenReadingInsights: () -> Unit,
    onOpenStorageSense: () -> Unit,
    onOpenPrivacyVault: () -> Unit,
    onOpenLanSync: () -> Unit,
    onOpenGitHubSync: () -> Unit,
    onOpenNotebook: () -> Unit = {}
) {
    val cols = if (isExpandedScreen) 2 else 1
    val vaultConfigured = remember { vaultManager.isPinConfigured() }
    val ghConfig = remember { syncManager.loadConfig() }
    val lanRunning by lanSyncServer.isRunning.collectAsState()
    val tasks by taskManager.tasks.collectAsState()
    val stats by statsManager.summary.collectAsState()
    val currentStoragePath by libraryManager.currentStoragePath.collectAsState()
    val runningCount = remember(tasks) { tasks.count { it.status == TaskStatus.RUNNING } }
    val failedCount = tasks.count { it.status == TaskStatus.FAILED }
    var showTaskCenter by remember { mutableStateOf(false) }
    var showStorageLocationSheet by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { statsManager.refresh() }

    LazyVerticalGrid(
        columns = GridCells.Fixed(cols),
        contentPadding = PaddingValues(
            start = if (isExpandedScreen) 28.dp else 18.dp,
            end = if (isExpandedScreen) 28.dp else 18.dp,
            top = 14.dp,
            bottom = 116.dp
        ),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
    ) {
        // Editorial Header + Task Center Pill
        item(span = { GridItemSpan(cols) }) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "工坊",
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "阅读洞察 · 主题外观 · 存储感知与跨端工具",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Surface(
                    onClick = { showTaskCenter = true },
                    shape = RoundedCornerShape(14.dp),
                    color = if (runningCount > 0) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                    else MaterialTheme.colorScheme.surface,
                    border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Icon(
                            Icons.Rounded.Sync,
                            null,
                            tint = if (runningCount > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = if (runningCount > 0) "任务 ($runningCount)" else if (failedCount > 0) "待检查 ($failedCount)" else "任务中心",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }
        }

        item(span = { GridItemSpan(cols) }) {
            androidx.compose.material3.OutlinedButton(onClick = onOpenNotebook) {
                Text("笔记中心")
            }
        }

        item(span = { GridItemSpan(cols) }) { com.myreader.DisplayPerformanceCard() }

        // Top Bento Highlight Row: Reading Insights Live Heatmap + Skin Studio
        item(span = { GridItemSpan(cols) }) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                // Bento 1: Live Reading Insights & Mini Heatmap
                Surface(
                    onClick = onOpenReadingInsights,
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline),
                    shadowElevation = 2.dp,
                    modifier = Modifier.weight(1.35f)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Rounded.LocalFireDepartment,
                                null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(5.dp))
                            Text("阅读洞察", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.weight(1f))
                            Text(
                                "${stats.streakDays} 天",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Text(
                            text = "今日 ${ReadingStatsManager.formatDuration(stats.todaySeconds)} · 笔记导出",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        // Mini 14-day heatmap bar
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            stats.heatmap28.takeLast(14).forEach { day ->
                                val c = when (day.level) {
                                    0 -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                                    1 -> MaterialTheme.colorScheme.primary.copy(alpha = 0.30f)
                                    2 -> MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                                    3 -> MaterialTheme.colorScheme.primary.copy(alpha = 0.78f)
                                    else -> MaterialTheme.colorScheme.primary
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .aspectRatio(1f)
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(c)
                                )
                            }
                        }
                    }
                }

                // Bento 2: Appearance & Skin Studio
                Surface(
                    onClick = onOpenSkinStudio,
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.11f),
                    border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.38f)),
                    modifier = Modifier.weight(1f)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.primary),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Rounded.AutoAwesome,
                                null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Text("皮肤工坊", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "当前：$activeSkinName",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        item(span = { GridItemSpan(cols) }) {
            SectionLabel("跨设备仓库与存储空间")
        }

        item {
            ToolFeatureCard(
                icon = Icons.Rounded.WifiTethering,
                tint = Color(0xFF1D8A7B),
                title = "电脑仓库与局域网同步",
                subtitle = "管理跨设备共享主机、电脑存储池配对与手机大文件一键转存",
                badge = if (lanRunning) "共享中" else "跨端直连",
                onClick = onOpenLanSync
            )
        }

        item {
            ToolFeatureCard(
                icon = Icons.Rounded.FolderOpen,
                tint = Color(0xFF3E6BB3),
                title = "修改书库仓库位置",
                subtitle = "当前：$currentStoragePath（切换时可选自动搬运文件）",
                badge = "路径迁移",
                onClick = { showStorageLocationSheet = true }
            )
        }

        item {
            ToolFeatureCard(
                icon = Icons.Rounded.Storage,
                tint = Color(0xFFD08A28),
                title = "存储感知与清理",
                subtitle = "分类占用图表、清理残余缓存与重复文件、大文件一键瘦身",
                badge = "空间管家",
                onClick = onOpenStorageSense
            )
        }

        item {
            ToolFeatureCard(
                icon = Icons.Rounded.CloudSync,
                tint = Color(0xFF6953A8),
                title = "GitHub 云端与加密直看",
                subtitle = "公开进度同步 + 零知识加密云空间，跨设备口令解密在线看",
                badge = if (ghConfig.isConfigured) "${ghConfig.owner}/${ghConfig.repo}" else "云同步",
                onClick = onOpenGitHubSync
            )
        }

        item {
            ToolFeatureCard(
                icon = Icons.Rounded.Shield,
                tint = Color(0xFF2F7A5B),
                title = "隐私空间安全设置",
                subtitle = "64KB 分块 AES-256-GCM 硬件加密、视频零落盘硬解与伪装密码",
                badge = if (vaultConfigured) "已保护" else "待设置",
                onClick = onOpenPrivacyVault
            )
        }

        item(span = { GridItemSpan(cols) }) {
            SectionLabel("文档创作与大体积瘦身")
        }

        item {
            ToolFeatureCard(
                icon = Icons.Rounded.Compress,
                tint = Color(0xFFC96A2B),
                title = "大体积 PDF 高画质压缩",
                subtitle = "针对 500MB–1GB 扫描/图片 PDF 逐页流式防 OOM 保真瘦身",
                badge = "后台任务",
                onClick = onOpenPdfCompressor
            )
        }

        item {
            ToolFeatureCard(
                icon = Icons.Rounded.Collections,
                tint = Color(0xFFB84A39),
                title = "多图流式拼接 PDF",
                subtitle = "按拍摄时间与自然序号批量合成高清电子书，切换页面不中断",
                badge = "流式封装",
                onClick = onOpenImageToPdf
            )
        }

        item {
            ToolFeatureCard(
                icon = Icons.Rounded.EditNote,
                tint = Color(0xFF2D66A3),
                title = "新建 Word (.docx) 文档",
                subtitle = "即时创建原生 OOXML 富文本文档，支持标题、样式与表格保真保存",
                badge = "原生编辑",
                onClick = onCreateWordDoc
            )
        }
    }

    if (showTaskCenter) {
        TaskCenterModalSheet(
            taskManager = taskManager,
            onDismiss = { showTaskCenter = false }
        )
    }

    if (showStorageLocationSheet) {
        StorageLocationModalSheet(
            libraryManager = libraryManager,
            taskManager = taskManager,
            onDismiss = { showStorageLocationSheet = false }
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 6.dp, bottom = 0.dp)
    )
}

@Composable
private fun ToolFeatureCard(
    icon: ImageVector,
    tint: Color,
    title: String,
    subtitle: String,
    badge: String,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline),
        shadowElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(tint.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = title, tint = tint, modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Surface(
                        color = tint.copy(alpha = 0.12f),
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = badge,
                            style = MaterialTheme.typography.labelSmall,
                            color = tint,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(6.dp))
            Icon(
                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
