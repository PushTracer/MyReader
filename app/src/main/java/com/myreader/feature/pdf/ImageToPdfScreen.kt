package com.myreader.feature.pdf

import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.RotateRight
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import androidx.exifinterface.media.ExifInterface
import coil.compose.AsyncImage
import com.myreader.core.effects.SkinBackgroundScaffold
import com.myreader.core.skin.LocalSkinConfig
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.tasks.BackgroundTaskManager
import com.myreader.core.tasks.TaskKind
import com.myreader.core.tasks.TaskStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class ImageSortOption(val label: String) {
    MODIFIED_ASC("修改时间 ↑"),
    MODIFIED_DESC("修改时间 ↓"),
    EXIF_ASC("拍摄时间 ↑"),
    NAME_NATURAL("自然文件名"),
    SIZE_DESC("文件大小 ↓")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImageToPdfScreen(
    libraryManager: LocalLibraryManager,
    taskManager: BackgroundTaskManager,
    onPdfCreated: suspend (String) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    val skin = LocalSkinConfig.current

    var images by remember { mutableStateOf<List<StitchImageSpec>>(emptyList()) }
    var sortOption by remember { mutableStateOf(ImageSortOption.MODIFIED_ASC) }
    var pageLayout by remember { mutableStateOf(PdfPageLayout.ORIGINAL_FIT) }
    var jpegQuality by remember { mutableIntStateOf(90) }
    var outputName by remember {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
        mutableStateOf("图集_$stamp")
    }
    var buildTaskId by rememberSaveable { mutableStateOf<String?>(null) }
    var outputItemId by rememberSaveable { mutableStateOf<String?>(null) }
    val tasks by taskManager.tasks.collectAsState()
    val buildTask = tasks.firstOrNull { it.id == buildTaskId }
    val building = buildTask?.status == TaskStatus.RUNNING

    LaunchedEffect(buildTask?.id, buildTask?.status) {
        val finished = buildTask ?: return@LaunchedEffect
        when (finished.status) {
            TaskStatus.COMPLETED -> {
                Toast.makeText(context, "合成成功，已加入书架！", Toast.LENGTH_SHORT).show()
                outputItemId?.let { onPdfCreated(it) }
                buildTaskId = null
                outputItemId = null
            }
            TaskStatus.FAILED -> {
                Toast.makeText(context, "合成失败：${finished.detail}", Toast.LENGTH_LONG).show()
                buildTaskId = null
                outputItemId = null
            }
            TaskStatus.CANCELLED -> {
                buildTaskId = null
                outputItemId = null
            }
            TaskStatus.RUNNING -> Unit
        }
    }

    fun applySort(list: List<StitchImageSpec>, option: ImageSortOption): List<StitchImageSpec> = when (option) {
        ImageSortOption.MODIFIED_ASC -> list.sortedBy { it.modifiedTime }
        ImageSortOption.MODIFIED_DESC -> list.sortedByDescending { it.modifiedTime }
        ImageSortOption.EXIF_ASC -> list.sortedBy { if (it.exifTakenTime > 0L) it.exifTakenTime else it.modifiedTime }
        ImageSortOption.NAME_NATURAL -> list.sortedWith { a, b ->
            LocalLibraryManager.NaturalNameComparator.compare(a.displayName, b.displayName)
        }
        ImageSortOption.SIZE_DESC -> list.sortedByDescending { it.sizeBytes }
    }

    suspend fun inspectUris(uris: List<Uri>): List<StitchImageSpec> = withContext(Dispatchers.IO) {
        uris.map { uri ->
            var name = uri.lastPathSegment?.substringAfterLast('/') ?: "image.jpg"
            var size = 0L
            var modified = System.currentTimeMillis()
            runCatching {
                context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                        val modIdx = c.getColumnIndex("last_modified")
                        if (nameIdx >= 0) name = c.getString(nameIdx) ?: name
                        if (sizeIdx >= 0) size = c.getLong(sizeIdx)
                        if (modIdx >= 0) modified = c.getLong(modIdx)
                    }
                }
            }
            val exifTime = runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val exif = ExifInterface(stream)
                    val dt = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                        ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
                    if (dt != null) {
                        SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).parse(dt)?.time ?: 0L
                    } else 0L
                } ?: 0L
            }.getOrDefault(0L)

            StitchImageSpec(
                uri = uri,
                displayName = name,
                modifiedTime = modified,
                exifTakenTime = exifTime,
                sizeBytes = size
            )
        }
    }

    val pickImagesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val loaded = inspectUris(uris)
                images = applySort(images + loaded, sortOption)
            }
        }
    }

    val pickFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            scope.launch {
                val folderImages = withContext(Dispatchers.IO) {
                    val docTree = DocumentFile.fromTreeUri(context, treeUri)
                    docTree?.listFiles()
                        ?.filter { f -> f.isFile && (f.type?.startsWith("image/") == true) }
                        ?.map { f ->
                            StitchImageSpec(
                                uri = f.uri,
                                displayName = f.name ?: "img",
                                modifiedTime = f.lastModified(),
                                exifTakenTime = 0L,
                                sizeBytes = f.length()
                            )
                        }.orEmpty()
                }
                if (folderImages.isEmpty()) {
                    Toast.makeText(context, "该文件夹未找到图片文件", Toast.LENGTH_SHORT).show()
                } else {
                    images = applySort(images + folderImages, sortOption)
                }
            }
        }
    }

    SkinBackgroundScaffold(skin = skin) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                title = {
                    Column {
                        Text("多图拼接合成 PDF")
                        Text(
                            text = "流式无损封装 · 支持文件时间与自然序号排序",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent)
            )

            LazyColumn(
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.weight(1f)
            ) {
                // Import Actions
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = { pickImagesLauncher.launch("image/*") },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.AddPhotoAlternate, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("相册多选图片")
                        }
                        OutlinedButton(
                            onClick = { pickFolderLauncher.launch(null) },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.FolderOpen, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("导入整个文件夹")
                        }
                    }
                }

                // Config Card
                item {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            OutlinedTextField(
                                value = outputName,
                                onValueChange = { outputName = it },
                                label = { Text("输出 PDF 文件名") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )

                            Text("排序方式", style = MaterialTheme.typography.titleMedium)
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(ImageSortOption.entries) { opt ->
                                    FilterChip(
                                        selected = sortOption == opt,
                                        onClick = {
                                            sortOption = opt
                                            images = applySort(images, opt)
                                        },
                                        label = { Text(opt.label) }
                                    )
                                }
                            }

                            Text("页面版式", style = MaterialTheme.typography.titleMedium)
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(PdfPageLayout.entries) { layout ->
                                    FilterChip(
                                        selected = pageLayout == layout,
                                        onClick = { pageLayout = layout },
                                        label = { Text(layout.label) }
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("图像质量（≥95 原图直嵌无损）", style = MaterialTheme.typography.bodyMedium)
                                Text("$jpegQuality%", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                            }
                            Slider(
                                value = jpegQuality.toFloat(),
                                onValueChange = { jpegQuality = it.toInt() },
                                valueRange = 65f..100f
                            )
                        }
                    }
                }

                // Selected Image Queue
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("已选图片队列 (${images.size} 张)", style = MaterialTheme.typography.titleMedium)
                        if (images.isNotEmpty()) {
                            OutlinedButton(onClick = { images = emptyList() }) {
                                Text("清空")
                            }
                        }
                    }
                }

                itemsIndexed(images, key = { idx, item -> "${item.uri}_$idx" }) { index, spec ->
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AsyncImage(
                                model = spec.uri,
                                contentDescription = spec.displayName,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(54.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .rotate(spec.rotationDegrees.toFloat())
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${index + 1}. ${spec.displayName}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = LocalLibraryManager.formatBytes(spec.sizeBytes),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(
                                enabled = index > 0,
                                onClick = {
                                    val mutable = images.toMutableList()
                                    val moved = mutable.removeAt(index)
                                    mutable.add(index - 1, moved)
                                    images = mutable
                                }
                            ) {
                                Icon(Icons.Rounded.ArrowUpward, "上移", Modifier.size(18.dp))
                            }
                            IconButton(
                                enabled = index < images.lastIndex,
                                onClick = {
                                    val mutable = images.toMutableList()
                                    val moved = mutable.removeAt(index)
                                    mutable.add(index + 1, moved)
                                    images = mutable
                                }
                            ) {
                                Icon(Icons.Rounded.ArrowDownward, "下移", Modifier.size(18.dp))
                            }
                            IconButton(onClick = {
                                images = images.mapIndexed { i, it ->
                                    if (i == index) it.copy(rotationDegrees = (it.rotationDegrees + 90) % 360) else it
                                }
                            }) {
                                Icon(Icons.AutoMirrored.Rounded.RotateRight, "旋转", Modifier.size(18.dp))
                            }
                            IconButton(onClick = {
                                images = images.toMutableList().apply { removeAt(index) }
                            }) {
                                Icon(Icons.Rounded.Close, "移除", Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }

            // Bottom Synthesize Action Bar
            Surface(
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(0.7.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    if (buildTask != null && building) {
                        LinearProgressIndicator(
                            progress = { buildTask.progress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(buildTask.detail, style = MaterialTheme.typography.labelSmall)
                        Spacer(Modifier.height(8.dp))
                    }
                    Button(
                        enabled = images.isNotEmpty() && !building,
                        onClick = {
                            val selectedImages = images.toList()
                            val layout = pageLayout
                            val quality = jpegQuality
                            val title = outputName.trim().ifBlank { "多图合成PDF" }
                            val id = UUID.randomUUID().toString()
                            outputItemId = id
                            buildTaskId = taskManager.enqueue(
                                title = "多图合成 PDF：$title",
                                kind = TaskKind.PDF_STITCH
                            ) { reporter ->
                                val outputFile = File(libraryManager.libraryDir, "$id.pdf")
                                val stagingDir = File(libraryManager.libraryDir, ".stitch").apply { mkdirs() }
                                val stagingFile = File(stagingDir, "$id.pdf")
                                try {
                                    StreamingPdfBuilder.stitchToPdf(
                                        context = appContext,
                                        images = selectedImages,
                                        outputFile = stagingFile,
                                        layout = layout,
                                        jpegQuality = quality,
                                        onProgress = { page, total ->
                                            reporter.update(page.toFloat() / total, "正在流式合成：$page / $total 页")
                                        }
                                    ).getOrThrow()
                                    check(stagingFile.renameTo(outputFile)) { "无法保存合成 PDF" }
                                } finally {
                                    stagingFile.delete()
                                }
                                libraryManager.registerLocalFile(
                                    file = outputFile,
                                    title = title,
                                    mediaType = MediaType.PDF,
                                    folderTag = "多图合成",
                                    id = id
                                )
                                "已将「$title」加入书架"
                            }
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                    ) {
                        Icon(Icons.Rounded.PictureAsPdf, null)
                        Spacer(Modifier.width(8.dp))
                        Text(if (building) "正在流式合成 PDF..." else "开始拼接合成整体 PDF (${images.size} 页)")
                    }
                }
            }
        }
    }
}
