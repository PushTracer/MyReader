package com.myreader.feature.bookshelf

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.myreader.core.storage.MediaType

internal enum class ShelfDensity(val label: String, val width: Int, val gap: Int) {
    COMPACT("紧凑", 148, 8),
    STANDARD("标准", 156, 12),
    RELAXED("宽松", 180, 16);

    fun listMinWidth(fontScale: Float): Dp = ((width * 2 + 20) * fontScale.coerceAtLeast(1f)).dp
}

@Stable
internal class ShelfLocation {
    var folder by mutableStateOf<String?>(null)
    var filter by mutableStateOf<MediaType?>(null)
    var smart by mutableStateOf(SmartShelf.ALL)
    var searchExpanded by mutableStateOf(false)
    var query by mutableStateOf("")
    val grid = LazyGridState()
    private data class Scope(val folder: String?, val type: MediaType?, val query: String, val smart: SmartShelf)
    private var lastScope: Scope? = null

    fun closeSearch() {
        query = ""
        searchExpanded = false
    }

    // Returning from the reader or switching repositories must not reset this viewport.
    suspend fun resetIfChanged() {
        val next = Scope(folder, filter, query, smart)
        if (lastScope != next) {
            if (lastScope != null) grid.scrollToItem(0)
            lastScope = next
        }
    }
}

@Composable
internal fun ShelfOptions(
    state: BookshelfViewState,
    remote: Boolean,
    canShowSidebar: Boolean = false,
    onSelect: () -> Unit,
    onFolders: () -> Unit,
    onSync: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) { Icon(Icons.Rounded.MoreVert, "更多选项") }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            @Composable
            fun option(label: String, action: () -> Unit) {
                DropdownMenuItem(text = { Text(label) }, onClick = { expanded = false; action() })
            }
            option("多选", onSelect)
            option(if (remote) "选择文件夹" else "管理文件夹", onFolders)
            if (remote) option("同步阅读进度", onSync)
            HorizontalDivider()
            option(if (state.hideCovers) "显示封面" else "隐藏封面", state::toggleHideCovers)
            option(if (state.listMode) "网格视图" else "列表视图", state::toggleListMode)
            if (canShowSidebar) {
                option(if (state.showFolderSidebar) "收起文件夹侧栏" else "展开文件夹侧栏", state::toggleFolderSidebar)
            }
            option(if (state.showRecommendations) "隐藏阅读推荐" else "显示阅读推荐", state::toggleRecommendations)
            HorizontalDivider()
            ShelfDensity.entries.forEach { value ->
                DropdownMenuItem(
                    text = { Text("密度 · ${value.label}") },
                    trailingIcon = { if (state.density == value) Icon(Icons.Rounded.Check, "当前密度") },
                    onClick = { state.changeDensity(value); expanded = false }
                )
            }
        }
    }
}

@Composable
internal fun ShelfFolders(
    entries: List<FolderCategoryEntry>,
    count: Int,
    selected: String?,
    onChoose: (String?) -> Unit,
    onManage: () -> Unit
) {
    Column(Modifier.width(192.dp).fillMaxHeight().padding(end = 12.dp)) {
        TextButton(onClick = onManage) {
            Icon(Icons.Rounded.FolderOpen, null)
            Text("文件夹", Modifier.padding(start = 8.dp))
            Icon(Icons.Rounded.KeyboardArrowDown, null)
        }
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            item { FolderEntry(null, count, selected == null, onChoose) }
            items(entries, key = { it.name }) { entry ->
                FolderEntry(entry.name, entry.count, selected == entry.name, onChoose)
            }
        }
    }
}

@Composable
private fun FolderEntry(name: String?, count: Int, selected: Boolean, onChoose: (String?) -> Unit) {
    Surface(
        onClick = { onChoose(name) },
        shape = RoundedCornerShape(12.dp),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer
            else MaterialTheme.colorScheme.surface.copy(alpha = .65f)
    ) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(name ?: "全部文件", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
            Text(count.toString(), Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
internal fun ShelfBatchBar(
    enabled: Boolean,
    remote: Boolean,
    onDownload: () -> Unit,
    onMove: () -> Unit,
    onTransfer: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(shape = RoundedCornerShape(18.dp), tonalElevation = 4.dp) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            if (remote) {
                TextButton(onClick = onDownload, enabled = enabled) { Text("保存到本机") }
            } else {
                TextButton(onClick = onMove, enabled = enabled) { Text("移动") }
                TextButton(onClick = onTransfer, enabled = enabled) { Text("发送到设备") }
                TextButton(onClick = onDelete, enabled = enabled) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
