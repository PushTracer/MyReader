package com.myreader.core.tasks

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Persistent floating task capsule anchored cleanly out of the way of navigation rails & headers:
 * - On tablets (`isExpandedScreen = true`): compact bottom-right corner capsule (max 360dp).
 * - On phones: compact bottom capsule positioned cleanly above the floating dock.
 * Supports 1-tap minimize into a tiny progress pill so it never obscures content.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlobalTaskFloatingOverlay(
    taskManager: BackgroundTaskManager,
    isExpandedScreen: Boolean = false,
    hasBottomDock: Boolean = false,
    modifier: Modifier = Modifier
) {
    val tasks by taskManager.tasks.collectAsState()
    val runningTasks = remember(tasks) { tasks.filter { it.status == TaskStatus.RUNNING } }
    val activePrimary = runningTasks.firstOrNull()
    var showTaskSheet by remember { mutableStateOf(false) }
    var minimized by remember { mutableStateOf(false) }

    AnimatedVisibility(
        visible = activePrimary != null,
        enter = fadeIn() + slideInVertically { it },
        exit = fadeOut() + slideOutVertically { it },
        modifier = modifier
            .navigationBarsPadding()
            .padding(
                start = if (isExpandedScreen) 16.dp else 14.dp,
                end = if (isExpandedScreen) 22.dp else 14.dp,
                bottom = when {
                    isExpandedScreen -> 18.dp
                    hasBottomDock -> 84.dp
                    else -> 14.dp
                }
            )
    ) {
        activePrimary?.let { task ->
            if (minimized) {
                Surface(
                    onClick = { minimized = false },
                    shape = RoundedCornerShape(99.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                    shadowElevation = 6.dp
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        val pct = if (task.progress >= 0f) " ${(task.progress * 100).toInt()}%" else ""
                        Text(
                            text = "后台任务 (${runningTasks.size})$pct",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                    shadowElevation = 8.dp,
                    modifier = (if (isExpandedScreen) Modifier.widthIn(min = 280.dp, max = 360.dp) else Modifier.fillMaxWidth())
                        .clickable { showTaskSheet = true }
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.2.dp)
                            Column(modifier = Modifier.weight(1f)) {
                                val badge = if (runningTasks.size > 1) "（共 ${runningTasks.size} 项）" else ""
                                Text(
                                    text = "${task.title}$badge",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = task.detail,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (task.progress >= 0f) {
                                Text(
                                    text = "${(task.progress * 100).toInt()}%",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            IconButton(
                                onClick = { minimized = true },
                                modifier = Modifier.size(26.dp)
                            ) {
                                Icon(
                                    Icons.Rounded.KeyboardArrowDown,
                                    contentDescription = "收起悬浮条",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }

                        if (task.progress >= 0f) {
                            LinearProgressIndicator(
                                progress = { task.progress.coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }

    if (showTaskSheet) {
        TaskCenterModalSheet(
            taskManager = taskManager,
            onDismiss = { showTaskSheet = false }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskCenterModalSheet(
    taskManager: BackgroundTaskManager,
    onDismiss: () -> Unit
) {
    val tasks by taskManager.tasks.collectAsState()
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .padding(horizontal = 18.dp)
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("任务中心 (${tasks.size})", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                if (tasks.any { it.status != TaskStatus.RUNNING }) {
                    TextButton(onClick = { taskManager.clearFinished() }) {
                        Text("清理已完成")
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            if (tasks.isEmpty()) {
                Text(
                    text = "暂无任务。切换页面不影响正在运行的任务。局域网下载如意外中断，可重新连接设备查看续传选项。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp)
                )
            } else {
                LazyColumn(
                    modifier = Modifier.height(360.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(tasks, key = { it.id }) { task ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    when (task.status) {
                                        TaskStatus.RUNNING -> Icon(Icons.Rounded.Sync, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                                        TaskStatus.COMPLETED -> Icon(Icons.Rounded.CheckCircle, null, tint = Color(0xFF2E9E6B), modifier = Modifier.size(18.dp))
                                        TaskStatus.FAILED -> Icon(Icons.Rounded.ErrorOutline, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                                        TaskStatus.CANCELLED -> Icon(Icons.Rounded.Cancel, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(task.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            text = "${task.kind.label} · ${task.detail}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (task.status == TaskStatus.RUNNING) {
                                        IconButton(onClick = { taskManager.cancelTask(task.id) }) {
                                            Icon(Icons.Rounded.Close, "取消任务", Modifier.size(18.dp))
                                        }
                                    } else {
                                        IconButton(onClick = { taskManager.dismissTask(task.id) }) {
                                            Icon(Icons.Rounded.Close, "移除记录", Modifier.size(16.dp))
                                        }
                                    }
                                }
                                if (task.status == TaskStatus.RUNNING) {
                                    if (task.progress >= 0f) {
                                        LinearProgressIndicator(
                                            progress = { task.progress.coerceIn(0f, 1f) },
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                    } else {
                                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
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
