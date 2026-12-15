package com.myreader.feature.image

import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.rememberCoroutineScope
import com.myreader.core.ui.zoomPanAndHorizontalSwipe
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.RotateRight
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.Contrast
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.exifinterface.media.ExifInterface
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.ReaderDocument
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.feature.tablet.ReaderCommand
import com.myreader.feature.tablet.ReaderNotesDialog
import com.myreader.feature.tablet.ReaderNotesMenu
import com.myreader.feature.tablet.ReaderSearchDialog
import com.myreader.feature.tablet.readerInk
import com.myreader.feature.tablet.readerKeys
import com.myreader.feature.tablet.readerWheelZoom
import com.myreader.feature.tablet.rejectReaderPalm
import com.myreader.feature.tablet.rememberTabletNotes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private data class ImageExifSummary(
    val width: Int,
    val height: Int,
    val fileSizeText: String,
    val camera: String,
    val dateTaken: String,
    val exposure: String
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImageViewerScreen(
    initialItem: LibraryItemEntity,
    initialResolvedFile: File,
    galleryItems: List<LibraryItemEntity>,
    remoteImageUrl: String? = null,
    remoteImageHeaders: Map<String, String> = emptyMap(),
    document: ReaderDocument? = null,
    onImageRead: (() -> Unit)? = null,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val compactHeight = LocalConfiguration.current.screenHeightDp < 420

    // If private or live LAN preview, show single target cleanly; if local public, allow full album browsing
    val album = remember(initialItem.id, galleryItems, remoteImageUrl) {
        if (initialItem.isPrivate || !remoteImageUrl.isNullOrBlank() || galleryItems.isEmpty()) {
            listOf(initialItem)
        } else {
            galleryItems
        }
    }

    var currentIndex by remember(initialItem.id, album) {
        mutableIntStateOf(album.indexOfFirst { it.id == initialItem.id }.coerceAtLeast(0))
    }

    val activeItem = album.getOrElse(currentIndex) { initialItem }
    val activeFile = remember(activeItem.id, initialResolvedFile) {
        if (activeItem.id == initialItem.id) initialResolvedFile else File(activeItem.filePath)
    }

    var scale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var rotationDeg by remember { mutableFloatStateOf(0f) }
    var fillCrop by remember { mutableStateOf(false) }
    var darkCanvas by remember { mutableStateOf(true) }
    var showHud by remember { mutableStateOf(true) }
    var showExifSheet by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }
    var showNotes by remember { mutableStateOf(false) }
    var inkEnabled by remember { mutableStateOf(false) }
    var attempts by remember(activeItem.id, activeFile, remoteImageUrl) { mutableIntStateOf(0) }
    var loadFailed by remember(activeItem.id, activeFile, remoteImageUrl, attempts) { mutableStateOf(false) }
    var imageAspect by remember(activeItem.id, activeFile, remoteImageUrl) { mutableStateOf<Float?>(null) }
    val notes = rememberTabletNotes(activeItem.id)
    var exifSummary by remember { mutableStateOf<ImageExifSummary?>(null) }

    LaunchedEffect(activeFile.absolutePath, remoteImageUrl, document) {
        scale = 1f
        panOffset = Offset.Zero
        rotationDeg = 0f
        exifSummary = if (remoteImageUrl.isNullOrBlank()) {
            withContext(Dispatchers.IO) {
                runCatching { readExifSummary(activeFile, document, activeItem.fileSizeBytes) }.getOrNull()
            }
        } else {
            ImageExifSummary(
                width = 0,
                height = 0,
                fileSizeText = LocalLibraryManager.formatBytes(activeItem.fileSizeBytes),
                camera = "局域网实时预览（未保存本地）",
                dateTaken = "",
                exposure = ""
            )
        }
    }

    fun nextImage() {
        if (currentIndex + 1 < album.size) {
            currentIndex++
        } else if (album.size > 1) {
            Toast.makeText(context, "已是最后一张图片", Toast.LENGTH_SHORT).show()
        }
    }

    fun prevImage() {
        if (currentIndex > 0) {
            currentIndex--
        } else if (album.size > 1) {
            Toast.makeText(context, "已是第一张图片", Toast.LENGTH_SHORT).show()
        }
    }

    fun zoom(factor: Float): Boolean {
        scale = (scale * factor).coerceIn(1f, 6f)
        if (scale == 1f) panOffset = Offset.Zero
        return true
    }

    fun addBookmark() = notes.addBookmark(0, "图片书签")

    val canvasBg = if (darkCanvas) Color(0xFF07080B) else MaterialTheme.colorScheme.background
    val focusRequester = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val swipeAnimX = remember { Animatable(0f) }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(canvasBg)
            .focusRequester(focusRequester)
            .readerKeys { command ->
                when (command) {
                    ReaderCommand.NEXT, ReaderCommand.RIGHT -> {
                        if (album.size <= 1) return@readerKeys false
                        nextImage()
                    }
                    ReaderCommand.PREVIOUS, ReaderCommand.LEFT -> {
                        if (album.size <= 1) return@readerKeys false
                        prevImage()
                    }
                    ReaderCommand.SEARCH -> {
                        if (album.size <= 1) return@readerKeys false
                        showSearch = true
                    }
                    ReaderCommand.ZOOM_IN -> zoom(1.2f)
                    ReaderCommand.ZOOM_OUT -> zoom(1f / 1.2f)
                    ReaderCommand.BOOKMARK -> addBookmark()
                    ReaderCommand.TOOLBAR -> showHud = !showHud
                    ReaderCommand.ESCAPE -> if (inkEnabled) inkEnabled = false else onBack()
                }
                true
            }
            .focusable()
    ) {
        AnimatedVisibility(
            visible = showHud,
            enter = fadeIn() + slideInVertically { -it },
            exit = fadeOut() + slideOutVertically { -it }
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.90f),
                border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .statusBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回")
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = activeItem.title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val dimText = exifSummary?.let { "${it.width}×${it.height} · ${it.fileSizeText}" }.orEmpty()
                        Text(
                            text = if (album.size > 1) "${currentIndex + 1}/${album.size} · $dimText" else dimText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = { showExifSheet = true }) {
                        Icon(Icons.Rounded.Info, "图片信息")
                    }
                    ReaderNotesMenu(
                        inkEnabled, { inkEnabled = !inkEnabled }, ::addBookmark,
                        { showNotes = true }, sessionOnly = notes.isSessionOnly
                    )
                }
            }
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clipToBounds()
                .readerWheelZoom(zoom = ::zoom)
                .rejectReaderPalm(inkEnabled)
                .pointerInput(inkEnabled, currentIndex, album.size) {
                    if (inkEnabled) return@pointerInput
                    detectTapGestures(
                        onDoubleTap = {
                            if (scale > 1.15f) {
                                scale = 1f
                                panOffset = Offset.Zero
                            } else {
                                scale = 2.5f
                            }
                        },
                        onTap = { tap ->
                            val fx = tap.x / size.width.coerceAtLeast(1)
                            when {
                                album.size > 1 && fx > 0.68f -> nextImage()
                                album.size > 1 && fx < 0.32f -> prevImage()
                                else -> showHud = !showHud
                            }
                        }
                    )
                }
                .then(
                    if (inkEnabled) Modifier else
                    Modifier.zoomPanAndHorizontalSwipe(
                        currentIndex, album.size,
                        swipeEnabled = { album.size > 1 },
                        getScale = { scale },
                        onTransform = { zoomChange, panChange ->
                            val nextScale = (scale * zoomChange).coerceIn(1f, 6f)
                            scale = nextScale
                            panOffset = if (nextScale > 1.02f) panOffset + panChange else Offset.Zero
                        },
                        onSwipeDrag = { dx ->
                            scope.launch { swipeAnimX.snapTo(dx * 0.78f) }
                        },
                        onSwipeCancel = {
                            scope.launch { swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) }
                        },
                        onSwipeAction = { direction ->
                            val canMove = if (direction > 0) currentIndex + 1 < album.size else currentIndex > 0
                            if (canMove) {
                                scope.launch {
                                    swipeAnimX.animateTo(-direction * 260f, tween(90))
                                    if (direction > 0) nextImage() else prevImage()
                                    swipeAnimX.snapTo(direction * 160f)
                                    swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
                                }
                            } else {
                                if (direction > 0) nextImage() else prevImage()
                                scope.launch { swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium)) }
                            }
                        }
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            androidx.compose.runtime.key(activeItem.id, attempts) {
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(remoteImageUrl?.takeIf { it.isNotBlank() } ?: document?.uri ?: activeFile)
                    .apply {
                        if (!remoteImageUrl.isNullOrBlank()) {
                            remoteImageHeaders.forEach { (k, v) -> addHeader(k, v) }
                        }
                        if (activeItem.isPrivate || !remoteImageUrl.isNullOrBlank()) {
                            diskCachePolicy(CachePolicy.DISABLED)
                            memoryCachePolicy(CachePolicy.DISABLED)
                        }
                    }
                    .crossfade(false)
                    .build(),
                contentDescription = activeItem.title,
                onError = { loadFailed = true },
                onSuccess = { state ->
                    loadFailed = false
                    val drawable = state.result.drawable
                    if (drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0) {
                        imageAspect = drawable.intrinsicWidth.toFloat() / drawable.intrinsicHeight
                    }
                    onImageRead?.invoke()
                },
                contentScale = if (fillCrop) ContentScale.Crop else ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = panOffset.x + swipeAnimX.value
                        translationY = panOffset.y
                        rotationZ = rotationDeg
                    }
                    .then(
                        imageAspect?.let { aspect ->
                            Modifier.readerInk(notes, 0, inkEnabled, aspect, crop = fillCrop)
                        } ?: Modifier
                    )
            )
            }
            if (loadFailed) {
                androidx.compose.material3.Surface(shape = MaterialTheme.shapes.large) {
                    Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(if (remoteImageUrl.isNullOrBlank()) "图片无法打开，请检查格式和访问权限" else "图片加载失败，请检查共享和网络连接")
                        androidx.compose.material3.TextButton(onClick = { attempts++ }) { Text("重新加载") }
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = showHud,
            enter = fadeIn() + slideInVertically { it },
            exit = fadeOut() + slideOutVertically { it }
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                border = BorderStroke(0.7.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .navigationBarsPadding()
                        .padding(vertical = if (compactHeight) 4.dp else 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (album.size > 1 && !compactHeight) {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            itemsIndexed(album, key = { _, it -> it.id }) { idx, img ->
                                val selected = idx == currentIndex
                                AsyncImage(
                                    model = File(img.coverPath ?: img.filePath),
                                    contentDescription = img.title,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(width = 48.dp, height = 62.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .border(
                                            width = if (selected) 2.2.dp else 0.6.dp,
                                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                            shape = RoundedCornerShape(8.dp)
                                        )
                                        .clickable { currentIndex = idx }
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
                    ) {
                        ImageToolButton(
                            icon = Icons.AutoMirrored.Rounded.RotateRight,
                            label = "旋转 90°",
                            onClick = { rotationDeg = (rotationDeg + 90f) % 360f }
                        )
                        ImageToolButton(
                            icon = Icons.Rounded.AspectRatio,
                            label = if (fillCrop) "完整适应" else "铺满裁切",
                            onClick = {
                                fillCrop = !fillCrop
                                scale = 1f
                                panOffset = Offset.Zero
                            }
                        )
                        ImageToolButton(
                            icon = Icons.Rounded.Contrast,
                            label = if (darkCanvas) "浅色底布" else "暗黑底布",
                            onClick = { darkCanvas = !darkCanvas }
                        )
                        ImageToolButton(
                            icon = Icons.Rounded.Info,
                            label = "EXIF 参数",
                            onClick = { showExifSheet = true }
                        )
                    }
                }
            }
        }
    }

    if (showNotes) {
        ReaderNotesDialog(notes, { showNotes = false }, { activeItem.title }, {})
    }
    if (showSearch) {
        ReaderSearchDialog(
            remember(album) { album.mapIndexed { index, entry -> index to entry.title } },
            { showSearch = false },
            { currentIndex = it }
        )
    }
    if (showExifSheet && exifSummary != null) {
        val info = exifSummary!!
        ModalBottomSheet(onDismissRequest = { showExifSheet = false }) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 22.dp, vertical = 8.dp)
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("图片详情与 EXIF", style = MaterialTheme.typography.titleLarge)
                ExifRow("名称", activeItem.title)
                ExifRow("分辨率", "${info.width} × ${info.height} px")
                ExifRow("文件大小", info.fileSizeText)
                if (info.dateTaken.isNotBlank()) ExifRow("拍摄时间", info.dateTaken)
                if (info.camera.isNotBlank()) ExifRow("拍摄设备", info.camera)
                if (info.exposure.isNotBlank()) ExifRow("曝光参数", info.exposure)
                Spacer(Modifier.height(14.dp))
            }
        }
    }
}

@Composable
private fun ImageToolButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(20.dp))
        Spacer(Modifier.height(3.dp))
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun ExifRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    }
}

private fun readExifSummary(file: File, document: ReaderDocument?, documentSize: Long): ImageExifSummary {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    if (document == null) BitmapFactory.decodeFile(file.absolutePath, bounds)
    else document.openStream().use { BitmapFactory.decodeStream(it, null, bounds) }
    var camera = ""
    var date = ""
    var exposure = ""
    fun readExif(exif: ExifInterface) {
        val make = exif.getAttribute(ExifInterface.TAG_MAKE).orEmpty().trim()
        val model = exif.getAttribute(ExifInterface.TAG_MODEL).orEmpty().trim()
        camera = listOf(make, model).filter { it.isNotBlank() }.distinct().joinToString(" ")
        date = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            ?: exif.getAttribute(ExifInterface.TAG_DATETIME).orEmpty()
        val fStop = exif.getAttribute(ExifInterface.TAG_F_NUMBER)?.let { "f/$it" }.orEmpty()
        val iso = exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)?.let { "ISO $it" }.orEmpty()
        val exp = exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)?.let { "${it}s" }.orEmpty()
        exposure = listOf(fStop, exp, iso).filter { it.isNotBlank() }.joinToString(" · ")
    }
    runCatching {
        if (document == null) readExif(ExifInterface(file))
        else document.openStream().use { readExif(ExifInterface(it)) }
    }
    return ImageExifSummary(
        width = bounds.outWidth.coerceAtLeast(0),
        height = bounds.outHeight.coerceAtLeast(0),
        fileSizeText = LocalLibraryManager.formatBytes(if (document == null) file.length() else documentSize),
        camera = camera,
        dateTaken = date,
        exposure = exposure
    )
}
