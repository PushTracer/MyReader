package com.myreader.feature.insights

import com.myreader.feature.tablet.isInkNote
import com.myreader.feature.tablet.readerNoteLabel

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.LocalFireDepartment
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.myreader.core.storage.BookmarkEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ReadingInsightsScreen(
    statsManager: ReadingStatsManager,
    database: MyReaderDatabase,
    libraryManager: LocalLibraryManager,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val summary by statsManager.summary.collectAsState()
    val publicItems by database.libraryDao().observePublicItems().collectAsState(initial = emptyList())
    val itemTitleById = remember(publicItems) { publicItems.associate { it.id to it.title } }

    var allBookmarks by remember { mutableStateOf<List<BookmarkEntity>>(emptyList()) }
    var noteQuery by remember { mutableStateOf("") }

    suspend fun reloadBookmarks() {
        allBookmarks = withContext(Dispatchers.IO) { database.bookmarkDao().getNotebookSnapshot() }
    }

    LaunchedEffect(Unit) {
        statsManager.refresh()
        reloadBookmarks()
    }

    val filteredBookmarks = remember(allBookmarks, noteQuery, itemTitleById) {
        val q = noteQuery.trim().lowercase()
        if (q.isEmpty()) allBookmarks
        else allBookmarks.filter { bm ->
            bm.readerNoteLabel.lowercase().contains(q) ||
                (!bm.isInkNote && bm.excerpt.lowercase().contains(q)) ||
                bm.note.lowercase().contains(q) ||
                (itemTitleById[bm.itemId] ?: "").lowercase().contains(q)
        }
    }

    LazyColumn(
        contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 10.dp, bottom = 36.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回")
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text("阅读统计与笔记导出", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                    Text("28 天阅读热力图 · 连续打卡 · 书签笔记 Markdown 一键导出", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        // Top KPI Metric Row
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatKpiCard(
                    label = "今日阅读",
                    value = ReadingStatsManager.formatDuration(summary.todaySeconds),
                    modifier = Modifier.weight(1f)
                )
                StatKpiCard(
                    label = "累计阅读",
                    value = ReadingStatsManager.formatDuration(summary.totalSeconds),
                    modifier = Modifier.weight(1f)
                )
                StatKpiCard(
                    label = "连续阅读",
                    value = "${summary.streakDays} 天",
                    highlight = summary.streakDays > 0,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // 28-Day GitHub-Style Reading Heatmap
        item {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.LocalFireDepartment, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("近 28 天阅读热力图", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.weight(1f))
                        Text("共 ${summary.totalSessions} 次阅读", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    val weeks = summary.heatmap28.chunked(7)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        weeks.forEach { week ->
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                week.forEach { day ->
                                    val cellColor = when (day.level) {
                                        0 -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                                        1 -> MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
                                        2 -> MaterialTheme.colorScheme.primary.copy(alpha = 0.52f)
                                        3 -> MaterialTheme.colorScheme.primary.copy(alpha = 0.76f)
                                        else -> MaterialTheme.colorScheme.primary
                                    }
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .aspectRatio(1.45f)
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(cellColor)
                                    )
                                }
                            }
                        }
                    }
                    if (summary.byMediaType.isNotEmpty()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            summary.byMediaType.entries.sortedByDescending { it.value }.take(4).forEach { (type, sec) ->
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f)
                                ) {
                                    Text(
                                        text = "$type ${ReadingStatsManager.formatDuration(sec)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Notes & Bookmarks Export Card
        item {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Bookmark, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("全部书签与笔记 (${allBookmarks.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                scope.launch {
                                    val md = ReadingStatsManager.buildNotesMarkdown(publicItems, allBookmarks)
                                    val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                                    val file = File(libraryManager.libraryDir, "MyReader_Notes_$stamp.md")
                                    withContext(Dispatchers.IO) { file.writeText(md, Charsets.UTF_8) }
                                    libraryManager.registerLocalFile(
                                        file = file,
                                        title = "阅读笔记导出_$stamp",
                                        mediaType = MediaType.TEXT,
                                        folderTag = "阅读笔记"
                                    )
                                    Toast.makeText(context, "已导出 Markdown 笔记到书架「阅读笔记」", Toast.LENGTH_LONG).show()
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.FileDownload, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("导出 .md 到书架")
                        }
                        OutlinedButton(
                            onClick = {
                                val md = ReadingStatsManager.buildNotesMarkdown(publicItems, allBookmarks)
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("MyReader Notes", md))
                                Toast.makeText(context, "已复制全部 Markdown 笔记", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.ContentCopy, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("复制 Markdown")
                        }
                    }
                    OutlinedTextField(
                        value = noteQuery,
                        onValueChange = { noteQuery = it },
                        singleLine = true,
                        label = { Text("检索书名、摘录或笔记") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        if (filteredBookmarks.isEmpty()) {
            item {
                Text(
                    text = "暂无匹配的书签或笔记。阅读 PDF、小说或漫画时点击右上角书签即可收集。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }
        } else {
            items(filteredBookmarks, key = { it.id }) { bm ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = itemTitleById[bm.itemId] ?: "已归档文档",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(bm.readerNoteLabel, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            if (bm.isInkNote) {
                                Text("位置 ${bm.position + 1}", style = MaterialTheme.typography.bodySmall)
                            } else if (bm.excerpt.isNotBlank()) {
                                Text(
                                    text = bm.excerpt,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (bm.note.isNotBlank()) {
                                Text(text = "笔记：${bm.note}", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        IconButton(onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) { database.bookmarkDao().delete(bm) }
                                reloadBookmarks()
                            }
                        }) {
                            Icon(Icons.Rounded.DeleteOutline, "删除", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatKpiCard(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    highlight: Boolean = false
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (highlight) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.75.dp, if (highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = if (highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
