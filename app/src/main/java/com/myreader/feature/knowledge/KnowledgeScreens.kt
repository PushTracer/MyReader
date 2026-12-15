package com.myreader.feature.knowledge

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.myreader.core.storage.MyReaderDatabase
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ReadingAssistantDialog(
    title: String,
    actions: List<AssistantAction>,
    onDismiss: () -> Unit,
    onOpenReference: ((AssistantReference) -> Unit)? = null,
    scopeDescription: String? = null,
    verifyPrepared: suspend (AssistantEvidence) -> Boolean = { true },
    evidence: suspend (AssistantAction, String, Boolean) -> AssistantEvidence
) {
    val context = LocalContext.current
    val assistant = remember(context) { ReadingAssistant(context) }
    val scope = rememberCoroutineScope()
    var settings by remember { mutableStateOf<AssistantSettings?>(null) }
    var options by remember { mutableStateOf(false) }
    var configuring by remember { mutableStateOf(false) }
    var action by remember { mutableStateOf(actions.first()) }
    var input by remember { mutableStateOf("") }
    var answer by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var includeUnread by remember { mutableStateOf(false) }
    var previewShown by remember { mutableStateOf(false) }
    var prepared by remember { mutableStateOf<AssistantEvidence?>(null) }
    fun resetEvidence() {
        prepared = null
        previewShown = false
        answer = ""
        error = ""
    }
    LaunchedEffect(configuring) {
        if (!configuring) {
            try {
                settings = assistant.settings()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "无法读取受保护的 AI 设置"
            }
        }
    }
    if (configuring) {
        AssistantSettingsDialog(assistant, settings) { configuring = false }
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                Modifier.heightIn(max = 450.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (actions.size > 1) {
                    Column {
                        TextButton(enabled = !busy, onClick = { options = true }) { Text(action.label) }
                        DropdownMenu(expanded = options, onDismissRequest = { options = false }) {
                            actions.forEach { choice ->
                                DropdownMenuItem(text = { Text(choice.label) }, onClick = {
                                    action = choice
                                    includeUnread = false
                                    resetEvidence()
                                    options = false
                                })
                            }
                        }
                    }
                }
                val useInput = action in setOf(AssistantAction.DEFINE, AssistantAction.TRANSLATE, AssistantAction.NOTES)
                if (useInput) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = {
                            input = it.take(if (action == AssistantAction.NOTES) 1000 else 4000)
                            resetEvidence()
                        },
                        enabled = !busy,
                        label = { Text(if (action == AssistantAction.NOTES) "关于笔记的问题" else "粘贴或输入划选的原文") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                val scoped = action in setOf(AssistantAction.CHAPTER, AssistantAction.BOOK, AssistantAction.CHARACTERS)
                if (action == AssistantAction.RECAP || scoped) Text("默认只查当前位置之前或已翻过的内容，不发送后续。")
                if (scoped) Row {
                    Checkbox(checked = includeUnread, enabled = !busy, onCheckedChange = {
                        includeUnread = it
                        resetEvidence()
                    })
                    Text("允许查看完整范围（可能剧透）", style = MaterialTheme.typography.bodySmall)
                }
                if (scopeDescription != null) Text(scopeDescription, style = MaterialTheme.typography.bodySmall)
                val destination = settings?.endpoint.orEmpty()
                val model = settings?.model.orEmpty()
                Text(
                    if (destination.isBlank()) "使用前请配置 API 地址和模型。"
                    else "发送目标：${assistantUrl(destination).host} / $model",
                    style = MaterialTheme.typography.bodySmall
                )
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                val reviewed = prepared
                if (reviewed != null) {
                    TextButton(enabled = !busy, onClick = { previewShown = !previewShown }) {
                        Text(if (previewShown) "收起发送资料预览" else "查看本次发送资料")
                    }
                    if (previewShown) SelectionContainer { Text(reviewed.text) }
                }
                if (answer.isNotBlank()) {
                    SelectionContainer { Text(answer) }
                    val citations = citedAssistantReferences(answer, reviewed?.references?.size ?: 0)
                    if (reviewed != null && reviewed.references.isNotEmpty()) {
                        Text(if (citations.isEmpty()) "回答没有有效引用；以下为提供的资料" else "模型引用的资料（不代表已证实）")
                        for (number in citations.ifEmpty { reviewed.references.indices.map { it + 1 } }) {
                            val reference = reviewed.references[number - 1]
                            if (onOpenReference != null) TextButton(onClick = { onOpenReference(reference) }) {
                                Text("[$number] ${reference.label}")
                            } else Text("[$number] ${reference.label}")
                        }
                    }
                }
                Button(
                    enabled = !busy && (reviewed == null || destination.isNotBlank()) && (!useInput || input.isNotBlank()),
                    onClick = {
                        busy = true
                        answer = ""
                        error = ""
                        val question = if (action == AssistantAction.NOTES) input.trim() else ""
                        scope.launch {
                            try {
                                if (reviewed == null) {
                                    val source = evidence(action, input.trim(), includeUnread && scoped)
                                    if (source.text.isBlank()) error = "此范围没有可用资料"
                                    else {
                                        prepared = source
                                        previewShown = true
                                    }
                                } else {
                                    if (!verifyPrepared(reviewed)) {
                                        prepared = null
                                        previewShown = false
                                        error = "有笔记不再可用，请重新预览资料"
                                    } else {
                                        answer = assistant.answer(action, question, reviewed.text,
                                            cite = reviewed.references.isNotEmpty(), expectedEndpoint = destination,
                                            expectedModel = model)
                                        previewShown = false
                                    }
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (problem: Exception) {
                                error = if (problem is IOException) problem.message ?: "AI 请求失败" else "无法完成 AI 请求"
                            } finally {
                                busy = false
                            }
                        }
                    }
                ) { Text(if (busy) "处理中…" else if (reviewed == null) "预览发送资料（仅本机）" else "发送预览中的资料") }
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { resetEvidence(); configuring = true }) { Text("配置 API") } },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}

@Composable
private fun AssistantSettingsDialog(
    assistant: ReadingAssistant,
    settings: AssistantSettings?,
    onDismiss: () -> Unit
) {
    var endpoint by remember { mutableStateOf(settings?.endpoint.orEmpty()) }
    var model by remember { mutableStateOf(settings?.model.orEmpty()) }
    var key by remember { mutableStateOf("") }
    var clearKey by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("AI 服务设置") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(endpoint, { endpoint = it.take(2048) }, label = { Text("API 地址") }, singleLine = true)
                OutlinedTextField(model, { model = it.take(200) }, label = { Text("模型") }, singleLine = true)
                OutlinedTextField(
                    key, { key = it.take(4096); clearKey = false },
                    label = { Text("API 密钥（可选）") }, visualTransformation = PasswordVisualTransformation(),
                    singleLine = true
                )
                if (settings?.hasKey == true) {
                    TextButton(onClick = { clearKey = !clearKey; key = "" }) {
                        Text(if (clearKey) "保留旧密钥" else "清除已存密钥")
                    }
                }
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(enabled = !saving, onClick = {
                saving = true
                scope.launch {
                    try {
                        assistant.save(endpoint, model, key, clearKey)
                        onDismiss()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (problem: IllegalArgumentException) {
                        error = problem.message.orEmpty()
                    } catch (_: Exception) {
                        error = "无法保存受保护的 AI 设置"
                    } finally {
                        saving = false
                    }
                }
            }) { Text("保存") }
        }
    )
}

@Composable
internal fun NotebookScreen(
    database: MyReaderDatabase,
    onOpenSource: (Clipping) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val books by remember(database) { database.libraryDao().observePublicItems().catch { emit(emptyList()) } }
        .collectAsState(initial = emptyList())
    val marks by remember(database) { database.bookmarkDao().observePublicClippings().catch { emit(emptyList()) } }
        .collectAsState(initial = emptyList())
    val all = remember(books, marks) { publicClippings(books, marks) }
    var query by remember { mutableStateOf("") }
    var bookId by remember { mutableStateOf<String?>(null) }
    var tag by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<Clipping?>(null) }
    var asking by remember { mutableStateOf(false) }
    var exportRows by remember { mutableStateOf(emptyList<Clipping>()) }
    var selectedScope by remember { mutableStateOf(notebookScope(null, null, "")) }
    var previousExport by remember { mutableStateOf<NotebookArchiveManifest?>(null) }
    val shown = remember(all, query, bookId, tag) { filterClippings(all, query, bookId, tag) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri: Uri? ->
        val rows = exportRows
        val baseline = previousExport
        val archiveScope = selectedScope
        exportRows = emptyList()
        previousExport = null
        if (uri != null && (rows.isNotEmpty() || baseline != null)) {
            scope.launch {
                status = try {
                    withContext(Dispatchers.IO) {
                        val output = context.contentResolver.openOutputStream(uri)
                            ?: throw IOException("Unable to open document")
                        writeNotebookZip(output, rows, archiveScope, baseline) { clippingFrame(context, it) }
                    }
                    if (baseline == null) "已导出 ${rows.size} 条笔记" else "已导出增量；删除清单仅供参考"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    "导出失败"
                }
            }
        }
    }
    val readBaseline = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            val archiveScope = selectedScope
            scope.launch {
                try {
                    val baseline = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use(::readNotebookManifest)
                    }
                    require(baseline != null && baseline.compatibleWith(archiveScope))
                    previousExport = baseline
                    export.launch("MyReader-Notes-Incremental.zip")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    previousExport = null
                    exportRows = emptyList()
                    status = "请选择同一筛选范围的 Android manifest.json"
                }
            }
        } else exportRows = emptyList()
    }
    Scaffold { inner ->
        Column(
            Modifier.fillMaxSize().padding(inner).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onBack) { Text("返回") }
                Text("笔记中心", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                TextButton(onClick = { asking = true }) {
                    Text(if (bookId != null || tag != null || query.isNotBlank()) "问筛选笔记" else "跨书问答")
                }
            }
            OutlinedTextField(
                query, { query = it }, label = { Text("搜索书名、原文、批注或标签") },
                modifier = Modifier.fillMaxWidth(), singleLine = true
            )
            Row {
                val bookOptions = remember(all, tag) {
                    filterClippings(all, "", null, tag).map { it.book }.distinctBy { it.id }
                        .associate { it.id to it.title }
                }
                val tagOptions = remember(all, bookId) {
                    filterClippings(all, "", bookId, null).flatMap { it.tags }.distinct().associateWith { it }
                }
                NotebookFilter(bookOptions, bookId, "全部书籍", Modifier.weight(1f)) { bookId = it }
                NotebookFilter(tagOptions, tag, "全部标签", Modifier.weight(1f)) { tag = it }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(enabled = shown.isNotEmpty(), onClick = {
                    exportRows = shown
                    selectedScope = notebookScope(bookId, tag, query)
                    previousExport = null
                    export.launch("MyReader-Notes.zip")
                }) { Text("导出 Markdown") }
                TextButton(onClick = {
                    exportRows = shown
                    selectedScope = notebookScope(bookId, tag, query)
                    previousExport = null
                    readBaseline.launch(arrayOf("application/json", "text/plain"))
                }) { Text("增量导出") }
            }
            if (status.isNotBlank()) Text(status)
            if (shown.isEmpty()) Text("没有符合条件的笔记")
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(shown, key = { it.mark.id }) { row ->
                    ElevatedCard(onClick = { editing = row }, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(row.title, style = MaterialTheme.typography.titleMedium)
                            Text("${row.book.title} · ${row.location}", style = MaterialTheme.typography.labelMedium)
                            if (row.excerpt.isNotBlank()) Text(row.excerpt, maxLines = 4)
                            if (row.mark.note.isNotBlank()) Text(row.mark.note, maxLines = 4)
                            if (row.tags.isNotEmpty()) {
                                var choosingTopic by remember(row.mark.id) { mutableStateOf(false) }
                                TextButton(onClick = { choosingTopic = true }) {
                                    Text(row.tags.joinToString("  ") { "#$it" }, maxLines = 1)
                                }
                                DropdownMenu(expanded = choosingTopic, onDismissRequest = { choosingTopic = false }) {
                                    row.tags.forEach { topic ->
                                        DropdownMenuItem(text = { Text("#$topic") }, onClick = {
                                            tag = topic
                                            choosingTopic = false
                                        })
                                    }
                                }
                            }
                            TextButton(onClick = { onOpenSource(row) }) { Text("回到原文") }
                            val frame = remember(row) { clippingFrame(context, row) }
                            if (frame != null) {
                                AsyncImage(frame, "视频截图", modifier = Modifier.fillMaxWidth().heightIn(max = 170.dp))
                            }
                        }
                    }
                }
            }
        }
    }
    editing?.let { row ->
        var draft by remember(row.mark.id) { mutableStateOf(row.mark.note) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(row.title) },
            text = {
                OutlinedTextField(draft, { draft = it.take(8000) }, label = { Text("批注与 #标签（以空格分隔）") })
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    editing = null
                    scope.launch {
                        try {
                            database.bookmarkDao().updatePublicNote(row.mark.id, draft.trim())
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            status = "保存笔记失败"
                        }
                    }
                }) { Text("保存") }
            }
        )
    }
    if (asking) {
        val filtered = bookId != null || tag != null || query.isNotBlank()
        ReadingAssistantDialog(
            "个人笔记问答", listOf(AssistantAction.NOTES), { asking = false },
            onOpenReference = { reference ->
                reference.note?.let {
                    asking = false
                    onOpenSource(it)
                }
            },
            scopeDescription = if (filtered) "仅使用当前筛选的公开笔记。" else "使用本机公开笔记；不会发送截图或私密内容。",
            verifyPrepared = { reviewed ->
                withContext(Dispatchers.IO) {
                    reviewed.references.mapNotNull { it.note?.book?.id }.distinct().all { book ->
                        database.libraryDao().getById(book)?.isPrivate == false
                    }
                }
            }
        ) { _, question, _ ->
            withContext(Dispatchers.Default) { prepareAssistantEvidence(noteReferences(shown, question)) }
        }
    }
}

@Composable
private fun NotebookFilter(
    options: Map<String, String>, selected: String?, allLabel: String, modifier: Modifier, onSelect: (String?) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier) {
        TextButton(onClick = { expanded = true }) { Text(options[selected] ?: selected ?: allLabel, maxLines = 1) }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text(allLabel) }, onClick = { onSelect(null); expanded = false })
            options.forEach { (id, label) ->
                DropdownMenuItem(text = { Text(label) }, onClick = { onSelect(id); expanded = false })
            }
        }
    }
}
