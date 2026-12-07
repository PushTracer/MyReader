package com.myreader.feature.bookshelf

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.myreader.core.external.ExternalEntry
import com.myreader.core.external.ExternalListing
import com.myreader.core.external.ExternalReading
import com.myreader.core.external.ExternalSource
import com.myreader.core.external.ExternalSourceKind
import com.myreader.core.external.ExternalSourceStore
import com.myreader.core.storage.LocalLibraryManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal class ExternalBrowserState {
    class Location(val url: String, val title: String) {
        var listing by mutableStateOf<ExternalListing?>(null)
        val scroll = LazyListState()
    }

    var sourceId by mutableStateOf<String?>(null)
        private set
    val locations = mutableStateListOf<Location>()

    fun select(source: ExternalSource) {
        sourceId = source.id
        locations.clear()
        locations.add(Location(source.location, source.name))
    }

    fun navigate(url: String, title: String) {
        val index = locations.indexOfFirst { it.url == url }
        if (index >= 0) goTo(index) else locations.add(Location(url, title))
    }

    fun goTo(index: Int) {
        while (locations.lastIndex > index) locations.removeAt(locations.lastIndex)
    }

    fun exitSource() {
        sourceId = null
        locations.clear()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExternalSourcesScreen(
    store: ExternalSourceStore,
    state: ExternalBrowserState,
    onOpen: (ExternalReading) -> Unit,
    onBack: () -> Unit
) {
    val sources by store.sources.collectAsState()
    val progressVersion by store.progressVersion.collectAsState()
    val source = sources.firstOrNull { it.id == state.sourceId }
    val location = state.locations.lastOrNull().takeIf { source != null }
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var loading by remember(location) { mutableStateOf(false) }
    var error by remember(location) { mutableStateOf<String?>(null) }
    var notice by remember(location) { mutableStateOf<String?>(null) }
    var reload by remember(location) { mutableIntStateOf(0) }
    var opening by remember { mutableStateOf<ExternalEntry?>(null) }
    var edit by remember { mutableStateOf(false) }
    var editedSource by remember { mutableStateOf<ExternalSource?>(null) }
    var removal by remember { mutableStateOf<ExternalSource?>(null) }

    fun runAction(action: suspend () -> Unit) {
        scope.launch {
            saving = true
            error = null
            notice = null
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "操作失败"
            } finally {
                saving = false
                opening = null
            }
        }
    }

    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) runAction { state.select(store.mount(uri)) }
    }

    fun back() {
        when {
            state.locations.size > 1 -> state.goTo(state.locations.lastIndex - 1)
            source != null -> state.exitSource()
            else -> onBack()
        }
    }

    BackHandler { if (!saving) back() }
    LaunchedEffect(source, location, reload) {
        if (source == null || location == null || (location.listing != null && reload == 0)) return@LaunchedEffect
        loading = true
        error = null
        try {
            val listing = store.list(source, location.url, refresh = reload > 0)
            location.listing = listing
            if (source.kind == ExternalSourceKind.SAF && listing.cached) {
                location.listing = store.list(source, location.url, refresh = true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "无法读取目录"
        } finally {
            loading = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(source?.name ?: "外部书源", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = ::back, enabled = !saving) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回")
                    }
                },
                actions = {
                    if (source != null) {
                        IconButton(onClick = { reload++ }, enabled = !loading && !saving) {
                            Icon(Icons.Rounded.Refresh, if (source.kind == ExternalSourceKind.SAF) "重新扫描" else "刷新目录")
                        }
                        SourceMenu(
                            source = source,
                            enabled = !saving,
                            onEdit = { editedSource = source; edit = true },
                            onAuthorize = { treePicker.launch(null) },
                            onClear = {
                                runAction {
                                    check(store.clearDownloadCache(source)) { "无法清理下载缓存" }
                                    notice = "下载缓存已清理"
                                }
                            },
                            onRemove = { removal = source }
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).navigationBarsPadding()) {
            if (saving || loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            val status = error ?: notice ?: opening?.let { "正在打开「${it.title}」" }
            if (status != null) {
                Text(
                    status,
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (source == null || location == null) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    TextButton(onClick = { treePicker.launch(null) }, enabled = !saving) { Text("授权文件夹") }
                    TextButton(onClick = { editedSource = null; edit = true }, enabled = !saving) { Text("添加网络书源") }
                }
                LazyColumn(Modifier.fillMaxSize()) {
                    items(sources, key = { it.id }) { entry ->
                        ListItem(
                            headlineContent = { Text(entry.name) },
                            supportingContent = { Text(entry.kind.label) },
                            leadingContent = { Icon(Icons.Rounded.FolderOpen, null) },
                            modifier = Modifier.clickable(enabled = !saving) { state.select(entry) }
                        )
                    }
                }
            } else {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
                    Text("当前位置", Modifier.padding(vertical = 15.dp), style = MaterialTheme.typography.labelMedium)
                    state.locations.forEachIndexed { index, part ->
                        TextButton(onClick = { state.goTo(index) }, enabled = index < state.locations.lastIndex && !saving) {
                            Text(part.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                val listing = location.listing
                if (listing?.cached == true) {
                    Text("正在显示已缓存的目录", Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                }
                if (listing != null && listing.page.entries.isEmpty() && listing.page.next == null) {
                    Text("此目录没有支持的文件", Modifier.padding(16.dp))
                }
                LazyColumn(state = location.scroll, contentPadding = PaddingValues(bottom = 16.dp)) {
                    items(listing?.page?.entries.orEmpty(), key = { it.identity }) { entry ->
                        val progress = remember(progressVersion, source, entry) { store.progress(source, entry) }
                        val detail = listOfNotNull(
                            entry.detail.takeIf(String::isNotBlank),
                            entry.mediaType?.label,
                            entry.size.takeIf { it > 0 }?.let(LocalLibraryManager::formatBytes),
                            progress?.let { "${(it.fraction * 100).toInt()}%" }
                        ).joinToString(" · ")
                        ListItem(
                            headlineContent = { Text(entry.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            supportingContent = if (detail.isBlank()) null else ({ Text(detail) }),
                            leadingContent = {
                                Icon(entry.mediaType?.let(::typeIconFor) ?: Icons.Rounded.FolderOpen, null)
                            },
                            modifier = Modifier.clickable(enabled = !saving) {
                                if (entry.isFolder) state.navigate(entry.location, entry.title)
                                else {
                                    opening = entry
                                    runAction { onOpen(store.open(source, entry)) }
                                }
                            }
                        )
                    }
                    listing?.page?.next?.let { next ->
                        item {
                            TextButton(onClick = { state.navigate(next, "下一页") }, enabled = !saving) { Text("下一页") }
                        }
                    }
                }
            }
        }
    }

    if (edit) {
        ExternalSourceDialog(
            existing = editedSource,
            saving = saving,
            error = error,
            onDismiss = { edit = false; error = null },
            onSave = { kind, name, url, username, password ->
                runAction {
                    state.select(store.configure(editedSource, kind, name, url, username, password))
                    edit = false
                }
            }
        )
    }
    removal?.let { target ->
        AlertDialog(
            onDismissRequest = { removal = null },
            title = { Text("移除「${target.name}」？") },
            text = {
                Text(if (target.kind == ExternalSourceKind.SAF) "将从外部书源中移除该文件夹，保留文件夹内的文件。"
                    else "将清除连接配置与下载缓存。")
            },
            confirmButton = {
                TextButton(onClick = {
                    removal = null
                    runAction {
                        store.remove(target)
                        state.exitSource()
                    }
                }) { Text("移除") }
            },
            dismissButton = { TextButton(onClick = { removal = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun SourceMenu(
    source: ExternalSource,
    enabled: Boolean,
    onEdit: () -> Unit,
    onAuthorize: () -> Unit,
    onClear: () -> Unit,
    onRemove: () -> Unit
) {
    var expanded by remember(source.id) { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }, enabled = enabled) { Icon(Icons.Rounded.MoreVert, "管理书源") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (source.kind == ExternalSourceKind.SAF) {
                DropdownMenuItem(text = { Text("重新授权") }, onClick = { expanded = false; onAuthorize() })
            } else {
                DropdownMenuItem(text = { Text("编辑连接") }, onClick = { expanded = false; onEdit() })
                DropdownMenuItem(text = { Text("清理下载缓存") }, onClick = { expanded = false; onClear() })
            }
            DropdownMenuItem(text = { Text("移除书源") }, onClick = { expanded = false; onRemove() })
        }
    }
}

@Composable
private fun ExternalSourceDialog(
    existing: ExternalSource?,
    saving: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onSave: (ExternalSourceKind, String, String, String, String) -> Unit
) {
    var kind by remember { mutableStateOf(existing?.kind ?: ExternalSourceKind.WEBDAV) }
    var name by remember { mutableStateOf(existing?.name.orEmpty()) }
    var url by remember { mutableStateOf(existing?.location.orEmpty()) }
    var username by remember { mutableStateOf(existing?.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(if (existing == null) "添加网络书源" else "编辑网络书源") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(ExternalSourceKind.WEBDAV, ExternalSourceKind.OPDS).forEach { option ->
                        FilterChip(kind == option, { kind = option }, label = { Text(option.label) }, enabled = !saving)
                    }
                }
                OutlinedTextField(name, { name = it }, label = { Text("名称（可选）") }, singleLine = true, enabled = !saving)
                OutlinedTextField(url, { url = it }, label = { Text("目录地址") }, singleLine = true, enabled = !saving,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                OutlinedTextField(username, { username = it }, label = { Text("用户名（可选）") }, singleLine = true, enabled = !saving)
                if (username.isNotBlank()) {
                    val sameAccount = existing?.let { it.username == username && it.location == url && it.kind == kind } == true
                    OutlinedTextField(password, { password = it }, label = { Text(if (sameAccount) "密码（留空保留原密码）" else "密码") },
                        singleLine = true, enabled = !saving, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                }
                if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(onClick = { onSave(kind, name, url, username, password) }, enabled = !saving && url.isNotBlank()) {
                Text("保存并浏览")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !saving) { Text("取消") } }
    )
}
