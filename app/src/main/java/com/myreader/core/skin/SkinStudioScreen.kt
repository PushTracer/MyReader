package com.myreader.core.skin

import android.net.Uri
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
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
import com.myreader.core.effects.SkinBackgroundScaffold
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

    var editingSkin by remember { mutableStateOf<SkinConfig?>(null) }
    var pendingExportSkin by remember { mutableStateOf<SkinConfig?>(null) }

    BackHandler(enabled = editingSkin != null) {
        editingSkin = null
    }

    val importSkinLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                skinRepository.importSkinPackage(uri)
                    .onSuccess { Toast.makeText(context, "已导入并应用皮肤：${it.name}", Toast.LENGTH_SHORT).show() }
                    .onFailure { Toast.makeText(context, "导入失败：${it.message}", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    val exportSkinLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        val target = pendingExportSkin
        if (uri != null && target != null) {
            scope.launch {
                skinRepository.exportSkinPackage(target, uri)
                    .onSuccess { Toast.makeText(context, "已导出 .mrskin 皮肤包", Toast.LENGTH_SHORT).show() }
                    .onFailure { Toast.makeText(context, "导出失败：${it.message}", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    val pickBgImageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null && editingSkin != null) {
            scope.launch {
                val path = skinRepository.importBackgroundImage(uri)
                if (path != null) {
                    editingSkin = editingSkin?.copy(backgroundImagePath = path)
                }
            }
        }
    }

    val previewSkin = editingSkin ?: activeSkin

    SkinBackgroundScaffold(skin = previewSkin) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = if (editingSkin != null) "自制皮肤工坊" else "皮肤与氛围特效",
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = if (editingSkin != null) "实时预览 · 支持导出 .mrskin 皮肤包"
                            else "精选主题 · 支持自制背景、配色与动态特效",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    if (!isPrimaryTab || editingSkin != null) {
                        IconButton(onClick = {
                            if (editingSkin != null) editingSkin = null else onBack()
                        }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                        }
                    }
                },
                actions = {
                    if (editingSkin == null) {
                        IconButton(onClick = {
                            importSkinLauncher.launch(arrayOf("*/*"))
                        }) {
                            Icon(Icons.Rounded.FileUpload, contentDescription = "导入皮肤包")
                        }
                        IconButton(onClick = {
                            editingSkin = activeSkin.copy(
                                id = "",
                                name = "${activeSkin.name} · 定制",
                                author = "我的创作",
                                isBuiltIn = false
                            )
                        }) {
                            Icon(Icons.Rounded.Add, contentDescription = "新建自制皮肤")
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = Color.Transparent
                )
            )

            if (isExpandedScreen) {
                // Tablet Split Studio: pinned live preview on the left + scrollable gallery/editor on the right
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(22.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .width(340.dp)
                            .padding(top = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        LiveSkinPreviewCard(
                            skin = previewSkin,
                            onExport = {
                                pendingExportSkin = previewSkin
                                exportSkinLauncher.launch("${previewSkin.name}.mrskin")
                            },
                            onCustomize = {
                                editingSkin = previewSkin.copy(
                                    id = if (previewSkin.isBuiltIn) "" else previewSkin.id,
                                    name = if (previewSkin.isBuiltIn) "${previewSkin.name} · 自制" else previewSkin.name,
                                    isBuiltIn = false
                                )
                            },
                            isEditing = editingSkin != null
                        )
                    }

                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(top = 6.dp, bottom = 48.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        if (editingSkin == null) {
                            item {
                                Text(
                                    text = "全部皮肤 (${allSkins.size})",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            items(allSkins, key = { it.id }) { skin ->
                                SkinPresetCard(
                                    skin = skin,
                                    isSelected = skin.id == activeSkin.id,
                                    onSelect = { scope.launch { skinRepository.selectSkin(skin.id) } },
                                    onEdit = {
                                        editingSkin = if (skin.isBuiltIn) {
                                            skin.copy(id = "", name = "${skin.name} · 自制", isBuiltIn = false)
                                        } else skin
                                    },
                                    onExport = {
                                        pendingExportSkin = skin
                                        exportSkinLauncher.launch("${skin.name}.mrskin")
                                    },
                                    onDelete = if (!skin.isBuiltIn) {
                                        { scope.launch { skinRepository.deleteCustomSkin(skin.id) } }
                                    } else null
                                )
                            }
                        } else {
                            item {
                                val draft = editingSkin!!
                                SkinEditorPanel(
                                    draft = draft,
                                    onChange = { editingSkin = it },
                                    onPickBackground = { pickBgImageLauncher.launch("image/*") },
                                    onClearBackground = { editingSkin = draft.copy(backgroundImagePath = null) },
                                    onSave = {
                                        scope.launch {
                                            val saved = skinRepository.saveCustomSkin(draft)
                                            editingSkin = null
                                            Toast.makeText(context, "已保存并启用「${saved.name}」", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                // Live Aesthetic Preview Banner
                item {
                    LiveSkinPreviewCard(
                        skin = previewSkin,
                        onExport = {
                            pendingExportSkin = previewSkin
                            exportSkinLauncher.launch("${previewSkin.name}.mrskin")
                        },
                        onCustomize = {
                            editingSkin = previewSkin.copy(
                                id = if (previewSkin.isBuiltIn) "" else previewSkin.id,
                                name = if (previewSkin.isBuiltIn) "${previewSkin.name} · 自制" else previewSkin.name,
                                isBuiltIn = false
                            )
                        },
                        isEditing = editingSkin != null
                    )
                }

                if (editingSkin == null) {
                    // Built-in & Custom Skins Gallery
                    item {
                        Text(
                            text = "全部皮肤 (${allSkins.size})",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    items(allSkins, key = { it.id }) { skin ->
                        SkinPresetCard(
                            skin = skin,
                            isSelected = skin.id == activeSkin.id,
                            onSelect = { scope.launch { skinRepository.selectSkin(skin.id) } },
                            onEdit = {
                                editingSkin = if (skin.isBuiltIn) {
                                    skin.copy(id = "", name = "${skin.name} · 自制", isBuiltIn = false)
                                } else skin
                            },
                            onExport = {
                                pendingExportSkin = skin
                                exportSkinLauncher.launch("${skin.name}.mrskin")
                            },
                            onDelete = if (!skin.isBuiltIn) {
                                { scope.launch { skinRepository.deleteCustomSkin(skin.id) } }
                            } else null
                        )
                    }
                } else {
                    // Interactive Skin Studio Editor
                    item {
                        val draft = editingSkin!!
                        SkinEditorPanel(
                            draft = draft,
                            onChange = { editingSkin = it },
                            onPickBackground = { pickBgImageLauncher.launch("image/*") },
                            onClearBackground = { editingSkin = draft.copy(backgroundImagePath = null) },
                            onSave = {
                                scope.launch {
                                    val saved = skinRepository.saveCustomSkin(draft)
                                    editingSkin = null
                                    Toast.makeText(context, "已保存并启用「${saved.name}」", Toast.LENGTH_SHORT).show()
                                }
                            }
                        )
                    }
                }

                item { Spacer(modifier = Modifier.height(if (isPrimaryTab) 112.dp else 36.dp)) }
                }
            }
        }
    }
}

@Composable
private fun LiveSkinPreviewCard(
    skin: SkinConfig,
    isEditing: Boolean,
    onExport: () -> Unit,
    onCustomize: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(skin.cardCornerRadiusDp.dp),
        color = argb(skin.surfaceColor).copy(alpha = skin.cardAlpha),
        border = BorderStroke(1.dp, argb(skin.borderColor)),
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = skin.name,
                        style = MaterialTheme.typography.headlineMedium,
                        color = argb(skin.textPrimaryColor)
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "特效：${skin.effectType.displayName} · 圆角 ${skin.cardCornerRadiusDp.toInt()}dp · 质感 ${(skin.cardAlpha * 100).toInt()}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = argb(skin.textSecondaryColor)
                    )
                }
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(argb(skin.primaryColor)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        tint = if (skin.isDark) Color(0xFF0A0D12) else Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = "“好书如挚友，光影随墨香。”—— 实时预览当前皮肤的字色、材质层次与动态氛围特效。",
                style = MaterialTheme.typography.bodyMedium,
                color = argb(skin.textPrimaryColor).copy(alpha = 0.88f)
            )

            if (!isEditing) {
                Spacer(modifier = Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onCustomize,
                        colors = ButtonDefaults.buttonColors(containerColor = argb(skin.primaryColor)),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("基于此自制皮肤")
                    }
                    OutlinedButton(
                        onClick = onExport,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, argb(skin.borderColor))
                    ) {
                        Icon(Icons.Rounded.FileDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("导出 .mrskin")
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
                .padding(16.dp),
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

            if (isSelected) {
                Icon(
                    Icons.Rounded.Check,
                    contentDescription = "已启用",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(end = 4.dp)
                )
            }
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
                onValueChange = { onChange(draft.copy(name = it)) },
                label = { Text("皮肤名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            // Dark/Light Mode switch
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SkinFontStyle.entries.forEach { style ->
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
                        range = 0.1f..1.0f,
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
                        Column {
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
