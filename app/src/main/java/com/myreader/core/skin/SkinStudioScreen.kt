package com.myreader.core.skin

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import com.myreader.core.effects.LocalSkinRenderPolicy
import com.myreader.core.effects.SkinBackgroundScaffold
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val CuratedBgSwatches = listOf(
    0xFFF6F1E7L, 0xFFEBF1ECL, 0xFFFDF3F6L, 0xFFF0E4CEL,
    0xFF0C0E14L, 0xFF070B16L, 0xFF17131DL, 0xFF0E1A18L
)

private val CuratedAccentSwatches = listOf(
    0xFFB83B2AL, 0xFF2F6F54L, 0xFFD25B7EL, 0xFF74A0FFL,
    0xFF4BE3D4L, 0xFF9F7AEAL, 0xFFD49A3AL, 0xFFE06C53L
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SkinStudioScreen(
    skinRepository: SkinRepository,
    isPrimaryTab: Boolean = false,
    isExpandedScreen: Boolean = false,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val allSkins by skinRepository.allSkins.collectAsState()
    val activeSkin by skinRepository.activeSkin.collectAsState()

    val recovery by skinRepository.recovery.collectAsState()
    var previewId by remember { mutableStateOf<String?>(null) }
    var editingSkin by remember { mutableStateOf<SkinConfig?>(null) }
    var pendingExportSkin by remember { mutableStateOf<SkinConfig?>(null) }
    var pendingDelete by remember { mutableStateOf<SkinConfig?>(null) }
    var busy by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    val selected = allSkins.firstOrNull { it.id == previewId } ?: activeSkin
    val draft = editingSkin
    val previewSkin = draft ?: selected
    val previewing = selected.id != activeSkin.id

    val draftPath = draft?.backgroundImagePath
    DisposableEffect(draftPath, skinRepository) {
        val temporary = draftPath != null && allSkins.none { it.backgroundImagePath == draftPath }
        onDispose {
            if (temporary) skinRepository.discardDraftImage(draftPath)
        }
    }

    fun leavePreview() {
        when {
            editingSkin != null -> editingSkin = null
            previewing -> previewId = null
            else -> onBack()
        }
    }
    BackHandler(enabled = draft != null || previewing || busy) {
        if (!busy) leavePreview()
    }

    fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Toast.makeText(context, failure.message?.take(100) ?: "皮肤操作失败", Toast.LENGTH_SHORT).show()
            } finally {
                busy = false
            }
        }
    }

    fun customize(skin: SkinConfig, duplicate: Boolean = false) {
        if (busy) return
        editingSkin = if (skin.isBuiltIn || duplicate) {
            skin.copy(id = "", name = "${skin.name} · 定制".take(60), author = "我的创作", isBuiltIn = false)
        } else skin
    }

    val importSkinLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) perform {
            editingSkin = skinRepository.previewSkinPackage(uri).getOrThrow()
        }
    }
    val exportSkinLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val target = pendingExportSkin
        pendingExportSkin = null
        if (uri != null && target != null) perform {
            skinRepository.exportSkinPackage(target, uri).getOrThrow()
            Toast.makeText(context, "已导出 .mrskin 皮肤包", Toast.LENGTH_SHORT).show()
        }
    }
    val pickBgImageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && editingSkin != null) perform {
            val path = skinRepository.importBackgroundImage(uri) ?: error("无法读取壁纸，请选择 32 MB 以内的图片")
            editingSkin = editingSkin?.copy(backgroundImagePath = path)
        }
    }
    fun export(skin: SkinConfig) {
        if (busy) return
        pendingExportSkin = skin
        exportSkinLauncher.launch("${skin.name.replace('/', '_').replace('\\', '_')}.mrskin")
    }
    fun applyPreview() = perform {
        if (draft == null) skinRepository.selectSkin(selected.id) else skinRepository.saveCustomSkin(draft)
        previewId = null
        editingSkin = null
        Toast.makeText(context, "已启用「${skinRepository.activeSkin.value.name}」", Toast.LENGTH_SHORT).show()
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除「${target.name}」？") },
            text = { Text(if (target.id == activeSkin.id) "删除后将恢复宣纸雅韵。" else "此操作无法撤销。") },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    perform {
                        skinRepository.deleteCustomSkin(target.id)
                        if (previewId == target.id) previewId = null
                    }
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } }
        )
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).imePadding()) {
        TopAppBar(
            title = { Text(if (draft == null) "皮肤与氛围特效" else "自制皮肤", style = MaterialTheme.typography.titleLarge) },
            navigationIcon = {
                if (!isPrimaryTab || draft != null || previewing) {
                    IconButton(enabled = !busy, onClick = { leavePreview() }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                }
            },
            actions = {
                if (draft != null || previewing) {
                    TextButton(enabled = !busy, onClick = { applyPreview() }) {
                        Text(if (draft == null) "应用" else "保存并启用")
                    }
                }
                if (draft == null && !previewing) {
                    IconButton(enabled = !busy, onClick = { importSkinLauncher.launch(arrayOf("*/*")) }) {
                        Icon(Icons.Rounded.FileUpload, contentDescription = "导入预览")
                    }
                    IconButton(enabled = !busy, onClick = { customize(selected, duplicate = true) }) {
                        Icon(Icons.Rounded.Add, contentDescription = "新建自制皮肤")
                    }
                }
            }
        )

        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val wide = maxWidth >= 720.dp || (isExpandedScreen && maxWidth >= 640.dp)
            val short = maxHeight < 360.dp
            val previewHeight = (maxHeight * 0.34f).coerceIn(148.dp, 218.dp)
            val preview: @Composable (Modifier) -> Unit = { modifier ->
                LiveSkinPreview(
                    skin = previewSkin,
                    modifier = modifier,
                    reading = reading,
                    onReadingChange = { reading = it },
                    expanded = wide && !short,
                    isPreview = draft != null || previewing
                )
            }
            val controls: @Composable (Modifier) -> Unit = { modifier ->
                key(draft != null) {
                    LazyColumn(
                        modifier = modifier,
                        contentPadding = PaddingValues(bottom = if (isPrimaryTab) 112.dp else 48.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        if (short && !wide) item { preview(Modifier.fillMaxWidth().height(168.dp)) }
                        if (recovery != null) item { Text(recovery.orEmpty(), style = MaterialTheme.typography.bodyMedium) }
                        if (draft != null) {
                            item {
                                SkinEditorPanel(
                                    draft = draft,
                                    onChange = { if (!busy) editingSkin = it },
                                    onPickBackground = { if (!busy) pickBgImageLauncher.launch("image/*") },
                                    onClearBackground = { if (!busy) editingSkin = draft.copy(backgroundImagePath = null) },
                                    onSave = { applyPreview() }
                                )
                            }
                        } else {
                            item {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text("全部皮肤 · ${allSkins.size}", Modifier.weight(1f),
                                        style = MaterialTheme.typography.titleMedium)
                                    TextButton(enabled = !busy && (previewing || activeSkin.id != BuiltInSkins.InkPaper.id),
                                        onClick = {
                                            perform {
                                                skinRepository.selectSkin(BuiltInSkins.InkPaper.id)
                                                previewId = null
                                            }
                                        }) { Text("恢复默认皮肤") }
                                }
                            }
                            items(allSkins, key = { it.id }) { skin ->
                                SkinPresetCard(
                                    skin = skin,
                                    isSelected = skin.id == selected.id,
                                    isActive = skin.id == activeSkin.id,
                                    onSelect = { if (!busy) previewId = skin.id },
                                    onEdit = { customize(skin) },
                                    onExport = { export(skin) },
                                    onDelete = if (skin.isBuiltIn) null else {
                                        { if (!busy) pendingDelete = skin }
                                    }
                                )
                            }
                        }
                    }
                }
            }
            if (wide) {
                Row(
                    Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(20.dp)
                ) {
                    preview(Modifier.weight(0.43f).fillMaxHeight())
                    controls(Modifier.weight(0.57f).fillMaxHeight())
                }
            } else {
                Column(
                    Modifier.fillMaxSize().padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (!short) preview(Modifier.fillMaxWidth().height(previewHeight))
                    controls(Modifier.fillMaxWidth().weight(1f))
                }
            }
        }
    }
}

@Composable
private fun LiveSkinPreview(
    skin: SkinConfig,
    modifier: Modifier,
    reading: Boolean,
    onReadingChange: (Boolean) -> Unit,
    expanded: Boolean,
    isPreview: Boolean
) {
    val frame = RoundedCornerShape(20.dp)
    Box(modifier.clip(frame).border(1.dp, MaterialTheme.colorScheme.outline, frame)) {
        SkinThemeContent(skin, updateSystemBars = false) {
            SkinBackgroundScaffold(skin, isReadingSurface = reading) {
                val policy = LocalSkinRenderPolicy.current
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                (if (isPreview) "预览 · " else "已启用 · ") + skin.name,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onBackground,
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                when {
                                    skin.effectType == EffectType.NONE || skin.effectIntensity == 0f -> "无特效"
                                    skin.effectType == EffectType.PAPER_GRAIN -> "宣纸肌理 · 静态"
                                    reading && skin.pauseEffectInReader -> "阅读时暂停特效"
                                    else -> "${skin.effectType.displayName} · ${policy.label}"
                                },
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        FilterChip(
                            selected = reading, onClick = { onReadingChange(!reading) },
                            label = { Text("阅读") }
                        )
                    }
                    Surface(
                        Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                    ) {
                        Column(Modifier.padding(if (expanded) 20.dp else 10.dp)) {
                            Text(
                                if (reading) "第一章  山中来信" else "继续阅读",
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.labelLarge
                            )
                            if (expanded) Spacer(Modifier.height(12.dp))
                            Text(
                                if (reading) "推开窗，远山还留着薄雾。" else "山中来信   ·   已读 36%",
                                style = if (reading) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.titleMedium
                            )
                            if (expanded) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    if (reading) "昨夜的雨停了。檐下一滴水落在石阶上，惊起两只灰雀。"
                                    else "第一章  ·  雨后的清晨",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SkinPresetCard(
    skin: SkinConfig,
    isSelected: Boolean,
    isActive: Boolean,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    onExport: () -> Unit,
    onDelete: (() -> Unit)?
) {
    val borderColor = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    Card(
        onClick = onSelect,
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(if (isSelected) 1.8.dp else 0.8.dp, borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Color palette badge preview
            Box(
                modifier = Modifier
                    .size(54.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(argb(skin.backgroundColor))
                    .border(1.dp, argb(skin.borderColor), RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(
                        modifier = Modifier
                            .size(14.dp)
                            .clip(CircleShape)
                            .background(argb(skin.primaryColor))
                    )
                    Box(
                        modifier = Modifier
                            .size(14.dp)
                            .clip(CircleShape)
                            .background(argb(skin.secondaryColor))
                    )
                }
            }

            Spacer(modifier = Modifier.width(14.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = skin.name,
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!skin.isBuiltIn) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = "自制",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = skin.description.ifBlank { "特效：${skin.effectType.displayName}" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (isActive) {
                Icon(
                    Icons.Rounded.Check,
                    contentDescription = "已启用",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(end = 4.dp)
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                skin.effectType.displayName,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f).padding(start = 6.dp)
            )
            IconButton(onClick = onEdit) {
                Icon(Icons.Rounded.Palette, contentDescription = "定制", modifier = Modifier.size(20.dp))
            }
            IconButton(onClick = onExport) {
                Icon(Icons.Rounded.FileDownload, contentDescription = "导出", modifier = Modifier.size(20.dp))
            }
            if (onDelete != null) {
                IconButton(onClick = onDelete) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除", modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

@Composable
private fun SkinEditorPanel(
    draft: SkinConfig,
    onChange: (SkinConfig) -> Unit,
    onPickBackground: () -> Unit,
    onClearBackground: () -> Unit,
    onSave: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            OutlinedTextField(
                value = draft.name,
                onValueChange = { onChange(draft.copy(name = it.take(60))) },
                label = { Text("皮肤名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            val contrast = remember(draft) { SkinContrast.score(draft) }
            val improvement = remember(draft) { SkinContrast.improve(draft) }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val ratio = String.format(java.util.Locale.ROOT, "%.2f", contrast)
                Text("正文对比度约 $ratio ∶ 1", style = MaterialTheme.typography.titleSmall)
                Text(
                    if (contrast < 4.5) "低于建议值 4.5，请调整文字与背景颜色。"
                    else "按纯色背景与卡片估算，壁纸会影响实际效果。",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (contrast < 4.5) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (improvement != draft) {
                    TextButton(onClick = { onChange(improvement) }) { Text("提高正文对比度") }
                }
            }

            Text("特效性能", style = MaterialTheme.typography.titleMedium)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(SkinPerformance.entries) { mode ->
                    FilterChip(
                        selected = draft.performance == mode,
                        onClick = { onChange(draft.copy(performance = mode)) },
                        label = { Text(mode.displayName) }
                    )
                }
            }
            Text(
                "轻量模式停用动画与模糊。省电、低内存或设备性能受限时会自动降级。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // Dark/Light Mode switch
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(Modifier.weight(1f)) {
                    Text("暗色基底模式", style = MaterialTheme.typography.titleMedium)
                    Text("自动适配文字对比度与状态栏图标", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(
                    checked = draft.isDark,
                    onCheckedChange = { dark ->
                        onChange(
                            draft.copy(
                                isDark = dark,
                                backgroundColor = if (dark) 0xFF0C0E14L else 0xFFF6F1E7L,
                                surfaceColor = if (dark) 0xFF151923L else 0xFFFCF9F2L,
                                surfaceVariantColor = if (dark) 0xFF1F2534L else 0xFFECE4D5L,
                                textPrimaryColor = if (dark) 0xFFEAEFF7L else 0xFF231F1BL,
                                textSecondaryColor = if (dark) 0xFF8E99ADL else 0xFF6B6257L,
                                borderColor = if (dark) 0x26FFFFFFL else 0x223A2E22L
                            )
                        )
                    }
                )
            }

            // Background color swatches
            Text("画布底色", style = MaterialTheme.typography.titleMedium)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(CuratedBgSwatches) { hex ->
                    val dark = hex < 0xFF555555L
                    ColorSwatchCircle(
                        color = argb(hex),
                        selected = draft.backgroundColor == hex,
                        onClick = {
                            onChange(
                                draft.copy(
                                    isDark = dark,
                                    backgroundColor = hex,
                                    surfaceColor = if (dark) 0xFF151923L else 0xFFFCF9F2L,
                                    surfaceVariantColor = if (dark) 0xFF1F2534L else 0xFFECE4D5L,
                                    textPrimaryColor = if (dark) 0xFFEAEFF7L else 0xFF231F1BL,
                                    textSecondaryColor = if (dark) 0xFF8E99ADL else 0xFF6B6257L
                                )
                            )
                        }
                    )
                }
            }

            // Accent color swatches
            Text("点缀主题色", style = MaterialTheme.typography.titleMedium)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(CuratedAccentSwatches) { hex ->
                    ColorSwatchCircle(
                        color = argb(hex),
                        selected = draft.primaryColor == hex,
                        onClick = { onChange(draft.copy(primaryColor = hex)) }
                    )
                }
            }

            // Custom Background Image
            Text("自定义背景壁纸", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onPickBackground) {
                    Icon(Icons.Rounded.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (draft.backgroundImagePath == null) "选择本地图片" else "更换壁纸")
                }
                if (draft.backgroundImagePath != null) {
                    OutlinedButton(onClick = onClearBackground) {
                        Text("清除壁纸")
                    }
                }
            }

            AnimatedVisibility(visible = draft.backgroundImagePath != null) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LabeledSlider(
                        label = "壁纸柔和遮罩",
                        value = draft.backgroundDimAlpha,
                        range = 0f..0.85f,
                        valueText = "${(draft.backgroundDimAlpha * 100).toInt()}%",
                        onValueChange = { onChange(draft.copy(backgroundDimAlpha = it)) }
                    )
                    LabeledSlider(
                        label = "壁纸高斯模糊",
                        value = draft.backgroundBlurDp,
                        range = 0f..24f,
                        valueText = "${draft.backgroundBlurDp.toInt()}dp",
                        onValueChange = { onChange(draft.copy(backgroundBlurDp = it)) }
                    )
                }
            }

            // Material sliders
            LabeledSlider(
                label = "卡片毛玻璃透明度",
                value = draft.cardAlpha,
                range = 0.50f..1.0f,
                valueText = "${(draft.cardAlpha * 100).toInt()}%",
                onValueChange = { onChange(draft.copy(cardAlpha = it)) }
            )
            LabeledSlider(
                label = "卡片圆角弧度",
                value = draft.cardCornerRadiusDp,
                range = 6f..28f,
                valueText = "${draft.cardCornerRadiusDp.toInt()}dp",
                onValueChange = { onChange(draft.copy(cardCornerRadiusDp = it)) }
            )

            // Font style
            Text("全局字体风格", style = MaterialTheme.typography.titleMedium)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(SkinFontStyle.entries) { style ->
                    FilterChip(
                        selected = draft.fontStyle == style,
                        onClick = { onChange(draft.copy(fontStyle = style)) },
                        label = { Text(style.displayName) }
                    )
                }
            }

            // Visual Effects Engine selector
            Text("动态氛围特效", style = MaterialTheme.typography.titleMedium)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(EffectType.entries) { effect ->
                    FilterChip(
                        selected = draft.effectType == effect,
                        onClick = { onChange(draft.copy(effectType = effect)) },
                        label = { Text(effect.displayName) }
                    )
                }
            }

            AnimatedVisibility(visible = draft.effectType != EffectType.NONE) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LabeledSlider(
                        label = "特效密度与光强",
                        value = draft.effectIntensity,
                        range = 0f..1.0f,
                        valueText = "${(draft.effectIntensity * 100).toInt()}%",
                        onValueChange = { onChange(draft.copy(effectIntensity = it)) }
                    )
                    LabeledSlider(
                        label = "特效流动速度",
                        value = draft.effectSpeed,
                        range = 0.15f..1.4f,
                        valueText = "${"%.1f".format(draft.effectSpeed)}x",
                        onValueChange = { onChange(draft.copy(effectSpeed = it)) }
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("进入阅读正文时静默特效", style = MaterialTheme.typography.bodyMedium)
                            Text("保护阅读专注力并降低电量消耗", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = draft.pauseEffectInReader,
                            onCheckedChange = { onChange(draft.copy(pauseEffectInReader = it)) }
                        )
                    }
                }
            }

            Button(
                onClick = onSave,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text("保存并启用自制皮肤", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun ColorSwatchCircle(
    color: Color,
    selected: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(color)
            .border(
                width = if (selected) 3.dp else 1.dp,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                shape = CircleShape
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (selected) {
            Icon(
                Icons.Rounded.Check,
                contentDescription = null,
                tint = if (color.red * 0.299f + color.green * 0.587f + color.blue * 0.114f > 0.55f) Color.Black else Color.White,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    valueText: String,
    onValueChange: (Float) -> Unit
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(valueText, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        Slider(value = value, onValueChange = onValueChange, valueRange = range)
    }
}
