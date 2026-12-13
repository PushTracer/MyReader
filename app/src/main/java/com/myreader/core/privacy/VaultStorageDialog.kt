package com.myreader.core.privacy

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun bytes(size: Long) = LocalLibraryManager.formatBytes(size)

private fun VaultCandidate.label(): String {
    val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(modified.toMillis()))
    return "$date · ${bytes(bytes)}"
}

@Composable
internal fun VaultStorageDialog(manager: PrivacyVaultManager, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var inventory by remember { mutableStateOf<VaultInventory?>(null) }
    var busy by remember { mutableStateOf(true) }
    var status by remember { mutableStateOf("正在核对文件与书架记录…") }
    var deleting by remember { mutableStateOf<List<VaultCandidate>?>(null) }
    var restoring by remember { mutableStateOf<VaultCandidate?>(null) }
    val selection = deleting
    val recovery = restoring
    val data = inventory
    val errorColor = MaterialTheme.colorScheme.error

    suspend fun refresh() {
        inventory = manager.inspectVault()
    }

    fun perform(message: String, failure: String, action: suspend () -> String) {
        busy = true
        status = message
        deleting = null
        restoring = null
        inventory = null
        scope.launch {
            try {
                status = action()
                refresh()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: VaultBusyException) {
                status = "有文件正在写入或处理，请稍后重新检查。"
            } catch (_: Exception) {
                status = failure
            } finally {
                busy = false
            }
        }
    }

    fun scan() = perform("正在检查…", "无法读取文件或书架记录，请重试。") { "" }
    LaunchedEffect(Unit) { scan() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(when {
                selection != null -> "确认永久删除？"
                recovery != null -> "选择原文件类型"
                else -> "空间管理"
            })
        },
        text = {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when {
                    selection != null -> item {
                        val whole = selection.singleOrNull()?.takeIf { it.kind == VaultFileKind.UNINDEXED }
                        val target = whole?.let { "这份可能仍可恢复的加密文件（${it.label()}）" }
                            ?: "${selection.size} 个未完成文件和无记录的缩略图（${bytes(selection.sumOf { it.bytes })}）"
                        Text("将删除$target。此操作无法撤销，请先确认原文件仍在或已不再需要。")
                    }
                    recovery != null -> {
                        item { Text("${recovery.label()}\n原文件名和类型已丢失。选择后将逐块验证，全部通过后才会重新加入隐私空间。") }
                        items(MediaType.entries) { type ->
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    perform("正在验证全部内容，请保持解锁…", "未能恢复。请重新检查空间，暂时保留这份文件。") {
                                        manager.recoverVaultFile(recovery, type)
                                        "已加入隐私空间，可在列表中重命名。"
                                    }
                                }
                            ) { Text(type.label) }
                        }
                    }
                    else -> {
                        if (status.isNotEmpty()) item { Text(status) }
                        if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                        if (data != null) {
                            item {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("实际占用 ${bytes(data.totalBytes)}", style = MaterialTheme.typography.titleMedium)
                                    Text("已登记文件及封面  ${bytes(data.indexedBytes)}")
                                    if (data.otherBytes > 0) Text("无法识别，已保留  ${bytes(data.otherBytes)}")
                                    if (data.candidates.isEmpty()) Text("未发现可处理的残留文件。")
                                }
                            }
                            if (data.fragments.isNotEmpty()) item {
                                val count = data.fragments.count { it.kind == VaultFileKind.INCOMPLETE }
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    HorizontalDivider()
                                    Text("未完成文件 $count 份 · 多余缩略图 ${data.fragments.size - count} 张")
                                    Text("中断的导入无法续传。需要保留的内容请用原文件重新导入。", style = MaterialTheme.typography.bodySmall)
                                    OutlinedButton(onClick = { deleting = data.fragments }) {
                                        Text("清理残留  ${bytes(data.fragments.sumOf { it.bytes })}")
                                    }
                                }
                            }
                            if (data.unindexed.isNotEmpty()) {
                                item {
                                    HorizontalDivider()
                                    Text("可能可恢复 · ${data.unindexed.size} 份", style = MaterialTheme.typography.titleSmall)
                                    Text("这些文件长度完整，但没有书架记录。上方清理会保留它们。", style = MaterialTheme.typography.bodySmall)
                                }
                                items(data.unindexed, key = { it.file.name }) { file ->
                                    Column {
                                        Text(file.label())
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            TextButton(onClick = { restoring = file }) { Text("验证并恢复") }
                                            TextButton(onClick = { deleting = listOf(file) }) { Text("删除", color = errorColor) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            when {
                selection != null -> TextButton(onClick = {
                    perform("正在核对并清理…", "清理未完成，请重新检查剩余文件。") {
                        val result = manager.cleanVault(selection)
                        "已删除 ${result.deleted} 项，释放 ${bytes(result.bytes)}。" +
                            if (result.skipped > 0) "另有 ${result.skipped} 项已变化或无法删除。" else ""
                    }
                }) { Text("永久删除", color = errorColor) }
                recovery == null && !busy -> TextButton(onClick = { scan() }) { Text("重新检查") }
            }
        },
        dismissButton = {
            TextButton(onClick = {
                if (selection != null || recovery != null) {
                    deleting = null
                    restoring = null
                } else onDismiss()
            }) { Text(if (selection != null || recovery != null) "取消" else "关闭") }
        }
    )
}
