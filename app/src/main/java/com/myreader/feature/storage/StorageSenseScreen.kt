package com.myreader.feature.storage

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.myreader.core.effects.SkinBackgroundScaffold
import com.myreader.core.skin.LocalSkinConfig
import com.myreader.core.skin.argb
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StorageSenseScreen(
    analyzer: StorageAnalyzer,
    libraryManager: LocalLibraryManager,
    onCompressPdf: (LibraryItemEntity) -> Unit,
    onOpenPcOffload: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val skin = LocalSkinConfig.current

    var report by remember { mutableStateOf<StorageReport?>(null) }
    var scanning by remember { mutableStateOf(true) }
    var cleaning by remember { mutableStateOf(false) }

    fun refresh() {
        scanning = true
        scope.launch {
            report = analyzer.analyze()
            scanning = false
        }
    }

    LaunchedEffect(Unit) { refresh() }

    SkinBackgroundScaffold(skin = skin) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                title = {
                    Column {
                        Text("存储感知与清理")
                        Text(
                            text = "精准测量各分类占用 · 一键清理缓存 · 大 PDF 压缩与电脑转存",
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
                    IconButton(onClick = { refresh() }) {
                        Icon(Icons.Rounded.Refresh, "重新扫描")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent)
            )

            val data = report
            if (scanning && data == null) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(10.dp))
                        Text("正在全面扫描本地书库与缓存…")
                    }
                }
                return@Column
            }

            if (data == null) return@Column

            LazyColumn(
                contentPadding = PaddingValues(18.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                // 1. Visual Storage Breakdown Card
                item {
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outline),
                        shadowElevation = 2.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.Bottom
                            ) {
                                Column {
                                    Text("MyReader 已用空间", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(
                                        text = LocalLibraryManager.formatBytes(data.appTotalBytes),
                                        style = MaterialTheme.typography.displaySmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text("手机剩余可用", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(
                                        text = "${LocalLibraryManager.formatBytes(data.deviceFreeBytes)} / ${LocalLibraryManager.formatBytes(data.deviceTotalBytes)}",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }

                            // Segmented Proportional Bar
                            val totalForBar = data.appTotalBytes.coerceAtLeast(1L).toFloat()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(14.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                            ) {
                                data.buckets.filter { it.bytes > 0L }.forEach { bucket ->
                                    val w = (bucket.bytes / totalForBar).coerceAtLeast(0.02f)
                                    Box(
                                        modifier = Modifier
                                            .weight(w)
                                            .fillMaxHeight()
                                            .background(argb(bucket.colorHex))
                                    )
                                }
                            }

                            // Legend Breakdown Rows
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                data.buckets.forEach { bucket ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(10.dp)
                                                .clip(CircleShape)
                                                .background(argb(bucket.colorHex))
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Text(
                                            text = bucket.label + if (bucket.itemCount > 0) " (${bucket.itemCount})" else "",
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Text(
                                            text = LocalLibraryManager.formatBytes(bucket.bytes),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                            }

                            if (data.buckets.any { it.id == "vault" && it.bytes > 0L }) {
                                Text(
                                    "隐私空间按实际文件统计，含缩略图和中断的导入。请解锁隐私空间，进入「空间管理」检查。清理缓存不会删除这些文件。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            // Action Row: Clean Cache + Jump to PC Storage Offload
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(
                                    enabled = !cleaning && data.reclaimableCacheBytes > 0L,
                                    onClick = {
                                        cleaning = true
                                        scope.launch {
                                            val freed = analyzer.cleanReclaimableCaches()
                                            cleaning = false
                                            Toast.makeText(
                                                context,
                                                "已清理 ${LocalLibraryManager.formatBytes(freed)} 缓存与孤立残余",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                            refresh()
                                        }
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.CleaningServices, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        if (data.reclaimableCacheBytes > 0L)
                                            "清理缓存 (${LocalLibraryManager.formatBytes(data.reclaimableCacheBytes)})"
                                        else "缓存已洁净"
                                    )
                                }
                                OutlinedButton(
                                    onClick = onOpenPcOffload,
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Icon(Icons.Rounded.Devices, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text("转存电脑")
                                }
                            }
                        }
                    }
                }

                // 2. Duplicate Files Detection Section
                if (data.duplicateGroups.isNotEmpty()) {
                    item {
                        Text(
                            text = "疑似重复文件 (${data.duplicateGroups.size} 组)",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    items(data.duplicateGroups) { group ->
                        val wasteBytes = group.sizeBytes * (group.items.size - 1)
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(0.7.dp, Color(0xFFD99536).copy(alpha = 0.5f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${group.items.first().title} 等 ${group.items.size} 份同大小文件",
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "单份 ${LocalLibraryManager.formatBytes(group.sizeBytes)} · 删除多余副本可省 ${LocalLibraryManager.formatBytes(wasteBytes)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            // Keep the most recently opened copy; delete duplicates
                                            group.items.drop(1).forEach { dup -> libraryManager.deleteItem(dup) }
                                            Toast.makeText(context, "已清理多余副本，释放 ${LocalLibraryManager.formatBytes(wasteBytes)}", Toast.LENGTH_SHORT).show()
                                            refresh()
                                        }
                                    },
                                    shape = RoundedCornerShape(10.dp)
                                ) { Text("去重") }
                            }
                        }
                    }
                }

                // 3. Top Largest Files Actionable List
                item {
                    Text(
                        text = "大文件排行（Top ${data.largestPublicItems.size} · 支持压缩瘦身或转存电脑）",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                if (data.largestPublicItems.isEmpty()) {
                    item {
                        Text(
                            text = "书架暂无公开文件。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    items(data.largestPublicItems, key = { it.id }) { item ->
                        val type = item.resolvedType()
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(0.65.dp, MaterialTheme.colorScheme.outline),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.title,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${type.badge} · ${LocalLibraryManager.formatBytes(item.fileSizeBytes)} · ${item.folderTag}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (type == MediaType.PDF) {
                                    OutlinedButton(
                                        onClick = { onCompressPdf(item) },
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                    ) {
                                        Icon(Icons.Rounded.Compress, null, Modifier.size(15.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("压缩", style = MaterialTheme.typography.labelLarge)
                                    }
                                    Spacer(Modifier.width(4.dp))
                                }
                                IconButton(
                                    onClick = {
                                        scope.launch {
                                            libraryManager.deleteItem(item)
                                            Toast.makeText(context, "已删除「${item.title}」", Toast.LENGTH_SHORT).show()
                                            refresh()
                                        }
                                    }
                                ) {
                                    Icon(Icons.Rounded.DeleteOutline, "删除", Modifier.size(20.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
