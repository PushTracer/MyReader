package com.myreader.feature.pdf

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.myreader.core.effects.SkinBackgroundScaffold
import com.myreader.core.skin.LocalSkinConfig
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import com.myreader.core.tasks.BackgroundTaskManager
import com.myreader.core.tasks.TaskKind
import java.io.File
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfCompressorScreen(
    database: MyReaderDatabase,
    libraryManager: LocalLibraryManager,
    taskManager: BackgroundTaskManager,
    preselectedItemId: String? = null,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val skin = LocalSkinConfig.current

    val pdfItems by database.libraryDao()
        .observePublicByType(MediaType.PDF.name)
        .collectAsState(initial = emptyList())

    val sortedPdfs = remember(pdfItems) { pdfItems.sortedByDescending { it.fileSizeBytes } }
    var selectedPdfId by remember(preselectedItemId, sortedPdfs) {
        mutableStateOf(preselectedItemId ?: sortedPdfs.firstOrNull()?.id)
    }
    val selectedPdf = sortedPdfs.firstOrNull { it.id == selectedPdfId }

    var preset by remember { mutableStateOf(PdfCompressPreset.HIGH_QUALITY) }
    var maxEdgePx by remember { mutableIntStateOf(preset.maxLongEdgePx) }
    var jpegQuality by remember { mutableIntStateOf(preset.jpegQuality) }
    var grayscale by remember { mutableStateOf(preset.grayscale) }
    var replaceOriginal by remember { mutableStateOf(false) }

    fun applyPreset(p: PdfCompressPreset) {
        preset = p
        maxEdgePx = p.maxLongEdgePx
        jpegQuality = p.jpegQuality
        grayscale = p.grayscale
    }

    fun startBackgroundCompression(target: LibraryItemEntity) {
        val srcFile = File(target.filePath)
        if (!srcFile.exists()) {
            Toast.makeText(context, "源 PDF 文件不存在", Toast.LENGTH_SHORT).show()
            return
        }

        val edge = maxEdgePx
        val quality = jpegQuality
        val gray = grayscale
        val replace = replaceOriginal

        taskManager.enqueue(
            title = "压缩 PDF：${target.title}",
            kind = TaskKind.PDF_COMPRESS,
            initialDetail = "原体积 ${LocalLibraryManager.formatBytes(target.fileSizeBytes)} · 后台逐页流式压缩（切页不中断）"
        ) { reporter ->
            val newId = UUID.randomUUID().toString()
            val outFile = if (replace) srcFile else File(libraryManager.libraryDir, "$newId.pdf")

            val result = PdfCompressorEngine.compressPdf(
                sourceFile = srcFile,
                outputFile = outFile,
                maxLongEdgePx = edge,
                jpegQuality = quality,
                grayscale = gray,
                onProgress = { pageDone, totalPages, outBytes ->
                    val frac = pageDone.toFloat() / totalPages.coerceAtLeast(1)
                    reporter.update(
                        progress = frac,
                        detail = "第 $pageDone/$totalPages 页 · 当前 ${LocalLibraryManager.formatBytes(outBytes)}"
                    )
                }
            ).getOrThrow()

            if (replace) {
                database.libraryDao().update(
                    target.copy(fileSizeBytes = result.compressedBytes, lastOpenedAt = System.currentTimeMillis())
                )
            } else {
                libraryManager.registerLocalFile(
                    file = result.outputFile,
                    title = "${target.title}_高清压缩",
                    mediaType = MediaType.PDF,
                    folderTag = target.folderTag,
                    isPrivate = false,
                    id = newId
                )
            }

            "完成：${LocalLibraryManager.formatBytes(result.originalBytes)} → " +
                "${LocalLibraryManager.formatBytes(result.compressedBytes)}（节省 ${result.reductionPercent}% / ${LocalLibraryManager.formatBytes(result.savedBytes)}）"
        }

        Toast.makeText(context, "已加入后台任务中心，切页继续压缩！", Toast.LENGTH_LONG).show()
    }

    SkinBackgroundScaffold(skin = skin) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                title = {
                    Column {
                        Text("大体积 PDF 高画质压缩")
                        Text(
                            text = "逐页流式压缩防 OOM · 适合 1GB 级扫描/图片 PDF · 后台运行",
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
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent)
            )

            LazyColumn(
                contentPadding = PaddingValues(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.weight(1f)
            ) {
                // Preset Cards
                item {
                    Text("压缩画质策略", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                }

                items(PdfCompressPreset.entries) { p ->
                    val active = preset == p
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                        else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(
                            if (active) 1.4.dp else 0.7.dp,
                            if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { applyPreset(p) }
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(p.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                Spacer(Modifier.height(2.dp))
                                Text(p.subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (active) {
                                Icon(Icons.Rounded.CheckCircle, null, tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }

                // Fine-tuning controls
                item {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text("精细参数微调", style = MaterialTheme.typography.titleMedium)

                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("图片清晰度（JPEG 质量）", style = MaterialTheme.typography.bodyMedium)
                                Text("$jpegQuality%", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                            }
                            Slider(
                                value = jpegQuality.toFloat(),
                                onValueChange = { jpegQuality = it.toInt() },
                                valueRange = 50f..95f
                            )

                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("单页最大长边分辨率", style = MaterialTheme.typography.bodyMedium)
                                Text("${maxEdgePx}px", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                            }
                            Slider(
                                value = maxEdgePx.toFloat(),
                                onValueChange = { maxEdgePx = (it.toInt() / 100) * 100 },
                                valueRange = 1000f..2600f
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("黑白灰度文档模式", style = MaterialTheme.typography.bodyMedium)
                                    Text("纯黑白书籍/论文开启后可额外降低约 30% 体积", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(checked = grayscale, onCheckedChange = { grayscale = it })
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("压缩成功后替换原文件", style = MaterialTheme.typography.bodyMedium)
                                    Text("保留原书名、分类与阅读进度并立即释放手机空间；关闭则生成新副本", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(checked = replaceOriginal, onCheckedChange = { replaceOriginal = it })
                            }
                        }
                    }
                }

                // Select PDF sorted by largest first
                item {
                    Text(
                        text = "选择要压缩的 PDF（按体积从大到小，共 ${sortedPdfs.size} 本）",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                if (sortedPdfs.isEmpty()) {
                    item {
                        Text(
                            text = "书架中暂无 PDF 文档，请先在书架导入或合成 PDF。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    items(sortedPdfs, key = { it.id }) { pdf ->
                        val picked = pdf.id == selectedPdfId
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = if (picked) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                            else MaterialTheme.colorScheme.surface,
                            border = BorderStroke(
                                if (picked) 1.3.dp else 0.6.dp,
                                if (picked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { selectedPdfId = pdf.id }
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.PictureAsPdf, null, tint = Color(0xFFB83B2A), modifier = Modifier.size(24.dp))
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(pdf.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        text = "${LocalLibraryManager.formatBytes(pdf.fileSizeBytes)} · ${pdf.totalUnits} 页 · ${pdf.folderTag}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (picked) {
                                    Icon(Icons.Rounded.CheckCircle, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                                }
                            }
                        }
                    }
                }
            }

            // Bottom Action Bar
            Surface(
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(0.7.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Button(
                    enabled = selectedPdf != null,
                    onClick = { selectedPdf?.let { startBackgroundCompression(it) } },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                        .height(50.dp)
                ) {
                    Icon(Icons.Rounded.Compress, null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = selectedPdf?.let {
                            "开始后台压缩「${it.title.take(14)}」(${LocalLibraryManager.formatBytes(it.fileSizeBytes)})"
                        } ?: "请先选择一本 PDF"
                    )
                }
            }
        }
    }
}
