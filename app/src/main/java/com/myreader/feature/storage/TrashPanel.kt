package com.myreader.feature.storage

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import kotlinx.coroutines.launch

@Composable
internal fun LibraryTrashPanel(libraryManager: LocalLibraryManager, onChanged: () -> Unit) {
    val entries by remember(libraryManager) { libraryManager.trashItems }.collectAsState(emptyList())
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var show by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf<LibraryItemEntity?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun act(item: LibraryItemEntity, permanent: Boolean) {
        if (busy) return
        busy = true
        target = null
        scope.launch {
            try {
                if (permanent) libraryManager.purgeItem(item) else libraryManager.restoreItem(item)
                Toast.makeText(context, if (permanent) "已从回收站移除" else "已恢复至原分类", Toast.LENGTH_SHORT).show()
                if (entries.size <= 1) show = false
                onChanged()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(context, "操作未完成，请检查文件是否被移动或更改", Toast.LENGTH_LONG).show()
            } finally {
                busy = false
            }
        }
    }

    OutlinedCard(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("书库回收站 · ${entries.size} 项", style = MaterialTheme.typography.titleMedium)
                Text(if (entries.isEmpty()) "保留文件、进度和书签" else
                    "原文件合计 ${LocalLibraryManager.formatBytes(entries.sumOf { it.fileSizeBytes })} · 不自动清空",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { show = true }, enabled = entries.isNotEmpty()) { Text("管理") }
        }
    }
    val selected = target
    if (selected != null) {
        AlertDialog(onDismissRequest = { target = null }, title = { Text("永久移除？") },
            text = { Text("「${selected.title}」的记录、书签和独占的书库文件将被删除，无法撤销。外部文件、共享文件与原始文件夹会保留。") },
            confirmButton = { TextButton(onClick = { act(selected, true) }) { Text("永久移除", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { target = null }) { Text("取消") } })
    } else if (show) {
        AlertDialog(onDismissRequest = { show = false }, title = { Text("书库回收站") },
            text = {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                    items(entries, key = { it.id }) { item ->
                        Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                            Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text("${item.folderTag} · ${LocalLibraryManager.formatBytes(item.fileSizeBytes)}",
                                style = MaterialTheme.typography.bodySmall)
                            Row {
                                TextButton(onClick = { act(item, false) }, enabled = !busy) { Text("恢复") }
                                TextButton(onClick = { target = item }, enabled = !busy) { Text("永久移除", color = MaterialTheme.colorScheme.error) }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }, confirmButton = { TextButton(onClick = { show = false }) { Text("关闭") } })
    }
}

@Composable
internal fun DuplicateReview(group: DuplicateGroup, onDismiss: () -> Unit, onSubmit: (String) -> Unit) {
    var keep by remember(group) { mutableStateOf(group.items.first().id) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("选择要保留的文件") },
        text = {
            LazyColumn(Modifier.heightIn(max = 460.dp)) {
                item { Text("内容一致，阅读进度和书签可能不同。其余 ${group.items.size - 1} 项将移入回收站，暂不释放空间。") }
                items(group.items, key = { it.id }) { item ->
                    Row(Modifier.fillMaxWidth().clickable { keep = item.id }.padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = keep == item.id, onClick = { keep = item.id })
                        Column(Modifier.weight(1f)) {
                            Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text("${item.folderTag} · 已读 ${(item.progress * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                            Text(item.filePath, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSubmit(keep) }) { Text("移入其余项") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}
