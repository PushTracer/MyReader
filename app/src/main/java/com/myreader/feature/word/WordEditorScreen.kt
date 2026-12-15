package com.myreader.feature.word

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.key
import androidx.compose.ui.focus.onFocusChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import android.widget.Toast
import com.myreader.core.memory.SafeBitmapDecoder
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.FormatAlignLeft
import androidx.compose.material.icons.automirrored.rounded.FormatAlignRight
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FormatAlignCenter
import androidx.compose.material.icons.rounded.FormatBold
import androidx.compose.material.icons.rounded.FormatItalic
import androidx.compose.material.icons.rounded.FormatUnderlined
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.SaveAs
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.myreader.core.effects.SkinBackgroundScaffold
import com.myreader.core.skin.LocalSkinConfig
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.ReaderDocument
import com.myreader.feature.tablet.ReaderCommand
import com.myreader.feature.tablet.ReaderNotesDialog
import com.myreader.feature.tablet.ReaderNotesMenu
import com.myreader.feature.tablet.ReaderSearchDialog
import com.myreader.feature.tablet.readerInk
import com.myreader.feature.tablet.readerKeys
import com.myreader.feature.tablet.readerWheelZoom
import com.myreader.feature.tablet.rejectReaderPalm
import com.myreader.feature.tablet.rememberTabletNotes
import com.myreader.feature.tablet.tabletNoteIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WordEditorScreen(
    item: LibraryItemEntity,
    resolvedFile: File,
    isExpandedScreen: Boolean = false,
    libraryManager: LocalLibraryManager,
    document: ReaderDocument? = null,
    readOnly: Boolean = false,
    onProgress: ((Long, Long, Float) -> Unit)? = null,
    onBack: () -> Unit
) {
    key(item.id, resolvedFile, document, readOnly, item.isPrivate) {
        WordEditorContent(item, resolvedFile, isExpandedScreen, libraryManager, document, readOnly, onProgress, onBack)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WordEditorContent(
    item: LibraryItemEntity,
    resolvedFile: File,
    isExpandedScreen: Boolean,
    libraryManager: LocalLibraryManager,
    document: ReaderDocument?,
    readOnly: Boolean,
    onProgress: ((Long, Long, Float) -> Unit)?,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val skin = LocalSkinConfig.current

    var loading by remember { mutableStateOf(true) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var blocks by remember { mutableStateOf<List<DocxBlock>>(emptyList()) }
    var isEditing by remember { mutableStateOf(false) }
    var selectedBlockIndex by remember { mutableIntStateOf(0) }
    var showHud by remember { mutableStateOf(true) }
    var showNotes by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }
    var inkEnabled by remember { mutableStateOf(false) }
    var readingScale by remember { mutableFloatStateOf(1f) }
    val notes = rememberTabletNotes(item.id)
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(isEditing, showNotes, showSearch) {
        if (!isEditing && !showNotes && !showSearch) focusRequester.requestFocus()
    }

    val undoStack = remember { mutableStateListOf<List<DocxBlock>>() }
    val redoStack = remember { mutableStateListOf<List<DocxBlock>>() }
    val listState = rememberLazyListState()

    val canEdit = !readOnly && !item.isPrivate && document == null
    val draft = remember(item.id, resolvedFile, canEdit) {
        if (canEdit) WordDraft(File(context.noBackupFilesDir, "word-drafts"), item.id, resolvedFile.absolutePath) else null
    }
    var revision by remember { mutableStateOf<String?>(null) }
    var savedBlocks by remember { mutableStateOf<List<DocxBlock>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var confirmExit by remember { mutableStateOf(false) }
    val hasUnsavedChanges by remember { derivedStateOf { blocks != savedBlocks } }
    val latestProgress by rememberUpdatedState(onProgress)
    val latestBack by rememberUpdatedState(onBack)
    var draftJob by remember { mutableStateOf<Job?>(null) }
    var draftWarning by remember { mutableStateOf(false) }

    fun notice(message: String) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()

    fun flushDraft(immediate: Boolean) {
        val version = revision ?: return
        val store = draft ?: return
        if (busy) return
        val snapshot = blocks.takeIf { hasUnsavedChanges }
        draftJob?.cancel()
        draftJob = scope.launch {
            if (!immediate) delay(500)
            try {
                if (immediate) {
                    // Finish the onStop flush even when rotation disposes the composition.
                    withContext(NonCancellable) { store.store(version, snapshot) }
                } else store.store(version, snapshot)
                draftWarning = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!draftWarning) notice("草稿写入失败，请手动保存文档")
                draftWarning = true
            }
        }
    }

    fun changeBlocks(next: List<DocxBlock>) {
        blocks = next
        selectedBlockIndex = selectedBlockIndex.coerceIn(0, next.lastIndex)
        flushDraft(false)
    }

    fun pushBlocks(newBlocks: List<DocxBlock>) {
        if (busy || !canEdit || !isEditing || newBlocks == blocks || newBlocks.isEmpty()) return
        undoStack.add(blocks)
        if (undoStack.size > 40) undoStack.removeAt(0)
        redoStack.clear()
        changeBlocks(newBlocks)
    }

    var loadAttempt by remember(item.id) { mutableStateOf(0) }
    LaunchedEffect(item.id, resolvedFile, document, loadAttempt) {
        loading = true
        errorMsg = null
        try {
            val version = if (canEdit) withContext(Dispatchers.IO) { resolvedFile.wordRevision() } else null
            val parsed = DocxEngine.parseDocx(resolvedFile, document).getOrThrow()
            if (version != null) {
                check(withContext(Dispatchers.IO) { resolvedFile.wordRevision() } == version) { "读取期间原件已更改，请重新打开" }
            }
            val restored = try {
                version?.let { draft?.load(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                notice("无法读取草稿，已打开原件")
                null
            }
            revision = version
            savedBlocks = parsed
            blocks = restored ?: parsed
            if (restored != null) {
                isEditing = true
                notice("已恢复未保存的草稿，原件未更改")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            errorMsg = failure.message ?: "文档读取失败"
        } finally {
            loading = false
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && (hasUnsavedChanges || draftJob?.isActive == true)) flushDraft(true)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(item.id, loading) {
        if (loading || blocks.isEmpty()) return@LaunchedEffect
        val initial = item.lastPosition.coerceIn(0, blocks.lastIndex.toLong()).toInt()
        selectedBlockIndex = initial
        listState.scrollToItem(initial)
        snapshotFlow { listState.firstVisibleItemIndex to blocks.size }.collect { (visible, count) ->
            if (count == 0) return@collect
            val index = visible.coerceIn(0, count - 1)
            val fraction = (index + 1f) / count
            try {
                val callback = latestProgress
                if (callback != null) callback(index.toLong(), count.toLong(), fraction)
                else if (canEdit || item.isPrivate) withContext(Dispatchers.IO) {
                    MyReaderDatabase.getInstance(context.applicationContext).libraryDao()
                        .updateProgress(item.id, index.toLong(), count.toLong(), fraction)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Reading and editing remain available when the progress store is unavailable.
            }
        }
    }

    fun requestBack() {
        if (busy) return
        if (hasUnsavedChanges) confirmExit = true
        else if (draftJob?.isActive == true) {
            busy = true
            scope.launch {
                draftJob?.join()
                busy = false
                latestBack()
            }
        } else latestBack()
    }

    fun save(copy: Boolean = false, exit: Boolean = false) {
        val version = revision ?: return
        if (busy || !canEdit || blocks.isEmpty()) return
        busy = true
        confirmExit = false
        val snapshot = blocks
        draftJob?.cancel()
        scope.launch {
            try {
                draftJob?.join()
                if (hasUnsavedChanges) {
                    runCatching { draft?.store(version, snapshot) }.onFailure {
                        if (it is CancellationException) throw it
                        notice("草稿写入失败，正在尝试保存文档")
                    }
                }
                val id = UUID.randomUUID().toString()
                val target = if (copy) withContext(Dispatchers.IO) {
                    File(libraryManager.libraryDir, "$id.docx")
                } else resolvedFile
                val saved = DocxEngine.saveVerified(snapshot, resolvedFile, target, version).getOrThrow()
                if (copy) {
                    try {
                        libraryManager.registerLocalFile(
                            file = target, title = "${item.title}_副本", mediaType = MediaType.WORD,
                            folderTag = "Word 文档", id = id
                        )
                    } catch (failure: Exception) {
                        if (failure is CancellationException) throw failure
                        notice("副本已写入，但加入书架失败：${target.absolutePath}")
                        return@launch
                    }
                    notice(if (hasUnsavedChanges) "已另存副本，原件仍有未保存修改" else "已另存副本并加入书架")
                } else {
                    revision = saved.revision
                    blocks = saved.blocks
                    savedBlocks = saved.blocks
                    undoStack.clear()
                    redoStack.clear()
                    runCatching { draft?.store(version, null) }.onFailure {
                        if (it is CancellationException) throw it
                        notice("文档已保存，但未能清除旧草稿")
                    }
                    if (exit) latestBack() else notice("已保存 Word 文档")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                notice("保存失败，修改仍保留在编辑器中：${failure.message ?: "无法写入文件"}")
            } finally {
                busy = false
            }
        }
    }

    BackHandler { requestBack() }
    if (confirmExit) {
        AlertDialog(
            onDismissRequest = { confirmExit = false },
            title = { Text("文档有未保存的修改") },
            text = { Text("是否将修改保存到原件？") },
            confirmButton = { TextButton(onClick = { save(exit = true) }) { Text("保存并退出") } },
            dismissButton = {
                TextButton(onClick = { confirmExit = false; isEditing = true; inkEnabled = false }) { Text("继续编辑") }
                TextButton(onClick = {
                    if (busy) return@TextButton
                    busy = true
                    confirmExit = false
                    draftJob?.cancel()
                    scope.launch {
                        try {
                            draftJob?.join()
                            revision?.let { draft?.store(it, null) }
                            blocks = savedBlocks
                            latestBack()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            notice("清除草稿失败，已保留修改")
                        } finally {
                            busy = false
                        }
                    }
                }) { Text("放弃修改") }
            }
        )
    }
    val activeParagraph = blocks.getOrNull(selectedBlockIndex) as? DocxBlock.Paragraph

    fun addBookmark() {
        val position = listState.firstVisibleItemIndex
        if (position in blocks.indices) notes.addBookmark(position.toLong(), "第 ${position + 1} 个内容块")
    }

    fun zoom(factor: Float): Boolean {
        if (isEditing || blocks.isEmpty()) return false
        readingScale = (readingScale * factor).coerceIn(0.8f, 2.2f)
        return true
    }

    fun turnPage(direction: Int) {
        val layout = listState.layoutInfo
        val distance = (layout.viewportEndOffset - layout.viewportStartOffset) * 0.9f
        scope.launch { listState.scrollBy(distance * direction) }
    }

    SkinBackgroundScaffold(skin = skin, isReadingSurface = true) {
        Column(
            modifier = Modifier.fillMaxSize().focusRequester(focusRequester)
                .readerKeys { command ->
                    if (isEditing) {
                        if (command != ReaderCommand.ESCAPE) return@readerKeys false
                        if (hasUnsavedChanges || busy) requestBack() else isEditing = false
                        return@readerKeys true
                    }
                    when (command) {
                        ReaderCommand.NEXT, ReaderCommand.RIGHT -> turnPage(1)
                        ReaderCommand.PREVIOUS, ReaderCommand.LEFT -> turnPage(-1)
                        ReaderCommand.SEARCH -> if (blocks.isNotEmpty()) showSearch = true else return@readerKeys false
                        ReaderCommand.ZOOM_IN -> return@readerKeys zoom(1.2f)
                        ReaderCommand.ZOOM_OUT -> return@readerKeys zoom(1f / 1.2f)
                        ReaderCommand.BOOKMARK -> addBookmark()
                        ReaderCommand.TOOLBAR -> showHud = !showHud
                        ReaderCommand.ESCAPE -> if (inkEnabled) inkEnabled = false else requestBack()
                    }
                    true
                }
                .focusable()
        ) {
            if (showHud || isEditing || loading || errorMsg != null) TopAppBar(
                title = {
                    Column {
                        Text(
                            text = item.title + if (hasUnsavedChanges) " *" else "",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = when {
                                busy -> "正在处理，请稍候…"
                                !canEdit -> "只读"
                                isEditing -> "轻量编辑模式 · 支持标题/样式/表格与保真写回"
                                else -> "重排阅读模式 · 点击右上角进入编辑"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(enabled = !busy, onClick = ::requestBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回")
                    }
                },
                actions = {
                    if (isEditing) {
                        IconButton(
                            enabled = !busy && undoStack.isNotEmpty(),
                            onClick = {
                                if (!busy && undoStack.isNotEmpty()) {
                                    redoStack.add(blocks)
                                    changeBlocks(undoStack.removeAt(undoStack.lastIndex))
                                }
                            }
                        ) { Icon(Icons.AutoMirrored.Rounded.Undo, "撤销") }
                        IconButton(
                            enabled = !busy && redoStack.isNotEmpty(),
                            onClick = {
                                if (!busy && redoStack.isNotEmpty()) {
                                    undoStack.add(blocks)
                                    changeBlocks(redoStack.removeAt(redoStack.lastIndex))
                                }
                            }
                        ) { Icon(Icons.AutoMirrored.Rounded.Redo, "重做") }
                        IconButton(enabled = !busy && hasUnsavedChanges, onClick = { save() }) {
                            Icon(Icons.Rounded.Save, "保存")
                        }
                        IconButton(enabled = !busy, onClick = { save(copy = true) }) {
                            Icon(Icons.Rounded.SaveAs, "另存为")
                        }
                    }
                    if (!isEditing && !loading && errorMsg == null) {
                        ReaderNotesMenu(
                            inkEnabled, { inkEnabled = !inkEnabled }, ::addBookmark,
                            { showNotes = true }, sessionOnly = notes.isSessionOnly
                        )
                    }
                    if (canEdit && !loading && errorMsg == null) IconButton(enabled = !busy, onClick = {
                        isEditing = !isEditing
                        if (isEditing) inkEnabled = false
                    }) {
                        Icon(
                            if (isEditing) Icons.Rounded.Visibility else Icons.Rounded.Edit,
                            if (isEditing) "切换阅读模式" else "进入编辑模式"
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent)
            )

            if (loading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                return@Column
            }

            if (errorMsg != null) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("无法打开 Word 文档，请检查文件格式和访问权限", color = MaterialTheme.colorScheme.error)
                        androidx.compose.material3.TextButton(onClick = { loadAttempt++ }) { Text("重新加载") }
                    }
                }
                return@Column
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.TopCenter
            ) {
                Surface(
                    shape = if (isExpandedScreen) RoundedCornerShape(16.dp) else RoundedCornerShape(0.dp),
                    color = if (isExpandedScreen) MaterialTheme.colorScheme.surface.copy(alpha = 0.94f) else Color.Transparent,
                    border = if (isExpandedScreen) BorderStroke(0.7.dp, MaterialTheme.colorScheme.outline) else null,
                    shadowElevation = if (isExpandedScreen) 4.dp else 0.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 820.dp)
                        .padding(horizontal = if (isExpandedScreen) 24.dp else 0.dp, vertical = if (isExpandedScreen) 8.dp else 0.dp)
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.readerWheelZoom(ctrlRequired = true, zoom = ::zoom)
                            .rejectReaderPalm(inkEnabled && !isEditing),
                        contentPadding = PaddingValues(
                            horizontal = if (isExpandedScreen) 36.dp else 20.dp,
                            vertical = if (isExpandedScreen) 24.dp else 14.dp
                        ),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                itemsIndexed(blocks, key = { _, b -> b.id }) { idx, block ->
                    val isSelected = isEditing && idx == selectedBlockIndex
                    val anchor = remember(block) {
                        when (block) {
                            is DocxBlock.Paragraph -> tabletNoteIdentity("paragraph", block.text)
                            is DocxBlock.Image -> tabletNoteIdentity("image", block.mediaName, block.description)
                            is DocxBlock.Table -> tabletNoteIdentity("table", *block.rows.map { it.joinToString("\u001f") }.toTypedArray())
                        }
                    }
                    val blockInk = if (isEditing) Modifier else Modifier.readerInk(notes, idx.toLong(), inkEnabled, anchor = anchor)
                    when (block) {
                        is DocxBlock.Paragraph -> {
                            val baseFontSize = when (block.headingLevel) {
                                1 -> 24.sp
                                2 -> 20.sp
                                3 -> 17.5.sp
                                else -> 16.sp
                            }
                            val fontSize = if (isEditing) baseFontSize else (baseFontSize.value * readingScale).sp
                            val textAlign = when (block.alignment) {
                                DocxAlignment.CENTER -> TextAlign.Center
                                DocxAlignment.RIGHT -> TextAlign.End
                                DocxAlignment.LEFT -> TextAlign.Start
                            }
                            val style = TextStyle(
                                fontSize = fontSize,
                                lineHeight = (fontSize.value * 1.58f).sp,
                                fontWeight = if (block.isBold || block.headingLevel in 1..3) FontWeight.Bold else FontWeight.Normal,
                                fontStyle = if (block.isItalic) FontStyle.Italic else FontStyle.Normal,
                                textDecoration = if (block.isUnderline) TextDecoration.Underline else TextDecoration.None,
                                textAlign = textAlign,
                                color = MaterialTheme.colorScheme.onBackground
                            )

                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) MaterialTheme.colorScheme.surface.copy(alpha = 0.85f) else Color.Transparent,
                                border = if (isSelected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)) else null,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(blockInk)
                                    .clickable(enabled = isEditing) { selectedBlockIndex = idx }
                            ) {
                                Row(
                                    modifier = Modifier.padding(if (isEditing) 10.dp else 2.dp),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    if (block.isBullet) {
                                        Text(
                                            text = "• ",
                                            style = style,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    if (isEditing) {
                                        BasicTextField(
                                            readOnly = busy,
                                            value = block.text,
                                            onValueChange = { updated ->
                                                selectedBlockIndex = idx
                                                pushBlocks(blocks.mapIndexed { i, b ->
                                                    if (i == idx && b is DocxBlock.Paragraph) b.copy(text = updated) else b
                                                })
                                            },
                                            textStyle = style,
                                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                            modifier = Modifier.weight(1f).onFocusChanged { if (it.isFocused) selectedBlockIndex = idx }
                                        )
                                        if (!busy && isSelected && blocks.size > 1) {
                                            IconButton(
                                                onClick = {
                                                    pushBlocks(blocks.filterIndexed { i, _ -> i != idx })
                                                    selectedBlockIndex = (idx - 1).coerceAtLeast(0)
                                                },
                                                modifier = Modifier.size(28.dp)
                                            ) {
                                                Icon(Icons.Rounded.DeleteOutline, "删除段落", Modifier.size(16.dp))
                                            }
                                        }
                                    } else {
                                        Text(
                                            text = block.text.ifEmpty { " " },
                                            style = style,
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                    }
                                }
                            }
                        }

                        is DocxBlock.Image -> {
                            var imgBmp by remember(block.id, block.mediaName) { mutableStateOf<Bitmap?>(null) }
                            LaunchedEffect(block.mediaName) {
                                imgBmp = withContext(Dispatchers.IO) {
                                    DocxEngine.loadEmbeddedImageBytes(resolvedFile, block.mediaName, document)?.let { bytes ->
                                        SafeBitmapDecoder.decodeByteArray(
                                            bytes = bytes,
                                            maxWidth = 1600,
                                            maxHeight = 1600,
                                            maxPixels = 2_500_000
                                        )
                                    }
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f),
                                modifier = Modifier.fillMaxWidth().then(blockInk).clickable(enabled = isEditing && !busy) { selectedBlockIndex = idx }
                            ) {
                                val bmp = imgBmp
                                if (bmp != null) {
                                    Image(
                                        bitmap = bmp.asImageBitmap(),
                                        contentDescription = block.description.ifBlank { block.mediaName },
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(max = 380.dp)
                                            .padding(8.dp)
                                    )
                                } else {
                                    Text(
                                        text = "嵌入图片：${block.mediaName}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(12.dp)
                                    )
                                }
                            }
                        }

                        is DocxBlock.Table -> {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outline),
                                modifier = Modifier.fillMaxWidth().then(blockInk)
                            ) {
                                Column {
                                    block.rows.forEachIndexed { rIdx, row ->
                                        Row(modifier = Modifier.fillMaxWidth()) {
                                            row.forEachIndexed { cIdx, cellText ->
                                                Box(
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .border(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
                                                        .background(
                                                            if (rIdx == 0) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                                                            else Color.Transparent
                                                        )
                                                        .padding(8.dp)
                                                ) {
                                                    if (isEditing) {
                                                        BasicTextField(
                                                            readOnly = busy,
                                                            value = cellText,
                                                            onValueChange = { newVal ->
                                                                val updatedRows = block.rows.mapIndexed { ri, r ->
                                                                    if (ri != rIdx) r else r.mapIndexed { ci, c ->
                                                                        if (ci == cIdx) newVal else c
                                                                    }
                                                                }
                                                                pushBlocks(blocks.mapIndexed { i, b ->
                                                                    if (i == idx) block.copy(rows = updatedRows) else b
                                                                })
                                                            },
                                                            textStyle = TextStyle(
                                                                fontSize = 13.5.sp,
                                                                fontWeight = if (rIdx == 0) FontWeight.SemiBold else FontWeight.Normal,
                                                                color = MaterialTheme.colorScheme.onSurface
                                                            ),
                                                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                                            modifier = Modifier.fillMaxWidth().onFocusChanged { if (it.isFocused) selectedBlockIndex = idx }
                                                        )
                                                    } else {
                                                        Text(
                                                            text = cellText,
                                                            style = MaterialTheme.typography.bodyMedium,
                                                            fontSize = (14f * readingScale).sp,
                                                            fontWeight = if (rIdx == 0) FontWeight.SemiBold else FontWeight.Normal
                                                        )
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
                item { Spacer(Modifier.height(48.dp)) }
                    }
                }
            }

            // Rich Formatting Toolbar when in Edit Mode
            if (isEditing && !busy) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outline),
                    shadowElevation = 8.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .navigationBarsPadding()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            listOf(0 to "正文", 1 to "H1", 2 to "H2", 3 to "H3").forEach { (lvl, lbl) ->
                                FilterChip(
                                    selected = activeParagraph?.headingLevel == lvl,
                                    onClick = {
                                        activeParagraph?.let { p ->
                                            pushBlocks(blocks.mapIndexed { i, b ->
                                                if (i == selectedBlockIndex) p.copy(headingLevel = lvl) else b
                                            })
                                        }
                                    },
                                    label = { Text(lbl) }
                                )
                            }
                            IconButton(onClick = {
                                val insertAt = (selectedBlockIndex + 1).coerceIn(0, blocks.size)
                                val next = blocks.toMutableList().apply {
                                    add(insertAt, DocxBlock.Paragraph(text = ""))
                                }
                                pushBlocks(next)
                                selectedBlockIndex = insertAt
                            }) { Icon(Icons.Rounded.Add, "新增段落") }
                            IconButton(onClick = {
                                val insertAt = (selectedBlockIndex + 1).coerceIn(0, blocks.size)
                                val next = blocks.toMutableList().apply {
                                    add(
                                        insertAt,
                                        DocxBlock.Table(rows = listOf(listOf("列 1", "列 2"), listOf("", "")))
                                    )
                                }
                                pushBlocks(next)
                                selectedBlockIndex = insertAt
                            }) { Icon(Icons.Rounded.GridOn, "插入表格") }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            FormatIconToggle(
                                icon = Icons.Rounded.FormatBold,
                                active = activeParagraph?.isBold == true
                            ) {
                                activeParagraph?.let { p ->
                                    pushBlocks(blocks.mapIndexed { i, b ->
                                        if (i == selectedBlockIndex) p.copy(isBold = !p.isBold) else b
                                    })
                                }
                            }
                            FormatIconToggle(
                                icon = Icons.Rounded.FormatItalic,
                                active = activeParagraph?.isItalic == true
                            ) {
                                activeParagraph?.let { p ->
                                    pushBlocks(blocks.mapIndexed { i, b ->
                                        if (i == selectedBlockIndex) p.copy(isItalic = !p.isItalic) else b
                                    })
                                }
                            }
                            FormatIconToggle(
                                icon = Icons.Rounded.FormatUnderlined,
                                active = activeParagraph?.isUnderline == true
                            ) {
                                activeParagraph?.let { p ->
                                    pushBlocks(blocks.mapIndexed { i, b ->
                                        if (i == selectedBlockIndex) p.copy(isUnderline = !p.isUnderline) else b
                                    })
                                }
                            }
                            FormatIconToggle(
                                icon = Icons.AutoMirrored.Rounded.FormatListBulleted,
                                active = activeParagraph?.isBullet == true
                            ) {
                                activeParagraph?.let { p ->
                                    pushBlocks(blocks.mapIndexed { i, b ->
                                        if (i == selectedBlockIndex) p.copy(isBullet = !p.isBullet) else b
                                    })
                                }
                            }
                            FormatIconToggle(
                                icon = Icons.AutoMirrored.Rounded.FormatAlignLeft,
                                active = activeParagraph?.alignment == DocxAlignment.LEFT
                            ) {
                                activeParagraph?.let { p ->
                                    pushBlocks(blocks.mapIndexed { i, b ->
                                        if (i == selectedBlockIndex) p.copy(alignment = DocxAlignment.LEFT) else b
                                    })
                                }
                            }
                            FormatIconToggle(
                                icon = Icons.Rounded.FormatAlignCenter,
                                active = activeParagraph?.alignment == DocxAlignment.CENTER
                            ) {
                                activeParagraph?.let { p ->
                                    pushBlocks(blocks.mapIndexed { i, b ->
                                        if (i == selectedBlockIndex) p.copy(alignment = DocxAlignment.CENTER) else b
                                    })
                                }
                            }
                            FormatIconToggle(
                                icon = Icons.AutoMirrored.Rounded.FormatAlignRight,
                                active = activeParagraph?.alignment == DocxAlignment.RIGHT
                            ) {
                                activeParagraph?.let { p ->
                                    pushBlocks(blocks.mapIndexed { i, b ->
                                        if (i == selectedBlockIndex) p.copy(alignment = DocxAlignment.RIGHT) else b
                                    })
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showNotes) {
        ReaderNotesDialog(notes, { showNotes = false }, { "第 ${it + 1} 个内容块" }) { position ->
            if (position in 0L until blocks.size.toLong()) scope.launch { listState.scrollToItem(position.toInt()) }
        }
    }
    if (showSearch) {
        val searchableBlocks = remember(blocks) {
            blocks.mapIndexed { index, block ->
                val text = when (block) {
                    is DocxBlock.Paragraph -> block.text
                    is DocxBlock.Image -> block.description
                    is DocxBlock.Table -> block.rows.joinToString("\n") { it.joinToString(" ") }
                }
                index to text
            }
        }
        ReaderSearchDialog(searchableBlocks, { showSearch = false }, { index ->
            scope.launch { listState.scrollToItem(index) }
        })
    }
}

@Composable
private fun FormatIconToggle(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    active: Boolean,
    onClick: () -> Unit
) {
    IconButton(onClick = onClick) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
    }
}
