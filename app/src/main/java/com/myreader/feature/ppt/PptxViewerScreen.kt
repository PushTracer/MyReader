package com.myreader.feature.ppt

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.myreader.core.effects.SkinBackgroundScaffold
import com.myreader.core.skin.LocalSkinConfig
import com.myreader.core.skin.argb
import com.myreader.core.storage.LibraryItemEntity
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
import com.myreader.core.storage.MyReaderDatabase
import java.io.File
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PptxViewerScreen(
    item: LibraryItemEntity,
    resolvedFile: File,
    isExpandedScreen: Boolean = false,
    database: MyReaderDatabase,
    onRemoteProgressUpdate: ((position: Long, total: Long, progress: Float) -> Unit)? = null,
    document: ReaderDocument? = null,
    persistLocalProgress: Boolean = true,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val speakerNotesHeight = (LocalConfiguration.current.screenHeightDp * 0.22f).coerceIn(42f, 120f).dp
    val activity = context as? Activity
    val skin = LocalSkinConfig.current

    val engine = remember(item.id, resolvedFile.absolutePath) { PptxEngine(resolvedFile, document) }
    var presentation by remember { mutableStateOf<PptxPresentation?>(null) }
    var loading by remember { mutableStateOf(true) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    var currentSlideIndex by remember(item.id) { mutableIntStateOf(item.lastPosition.toInt().coerceAtLeast(0)) }
    var showHud by remember { mutableStateOf(true) }
    var showOverviewSheet by remember { mutableStateOf(false) }
    var showTabletOutline by remember { mutableStateOf(true) }
    var showNotes by remember { mutableStateOf(false) }
    var showReadingNotes by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }
    var inkEnabled by remember { mutableStateOf(false) }
    val notes = rememberTabletNotes(item.id)
    var isLandscape by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    var scale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    val scope = rememberCoroutineScope()
    val swipeAnimX = remember { Animatable(0f) }

    DisposableEffect(engine) {
        onDispose {
            engine.close()
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    LaunchedEffect(engine) {
        loading = true
        engine.parsePresentation()
            .onSuccess { pres ->
                presentation = pres
                currentSlideIndex = currentSlideIndex.coerceIn(0, (pres.slides.size - 1).coerceAtLeast(0))
                errorMsg = null
            }
            .onFailure { errorMsg = it.message }
        loading = false
    }

    val slides = presentation?.slides.orEmpty()
    val currentSlide = slides.getOrNull(currentSlideIndex)

    LaunchedEffect(currentSlideIndex, slides.size) {
        scale = 1f
        panOffset = Offset.Zero
        if (slides.isNotEmpty()) {
            val progress = ((currentSlideIndex + 1).toFloat() / slides.size.toFloat()).coerceIn(0f, 1f)
            if (persistLocalProgress) database.libraryDao().updateProgress(
                id = item.id,
                position = currentSlideIndex.toLong(),
                total = slides.size.toLong(),
                progress = progress
            )
            onRemoteProgressUpdate?.invoke(currentSlideIndex.toLong(), slides.size.toLong(), progress)
        }
    }

    fun nextSlide() {
        if (currentSlideIndex + 1 < slides.size) {
            currentSlideIndex++
        } else {
            Toast.makeText(context, "已是最后一页幻灯片", Toast.LENGTH_SHORT).show()
        }
    }

    fun prevSlide() {
        if (currentSlideIndex > 0) {
            currentSlideIndex--
        } else {
            Toast.makeText(context, "已是第一页幻灯片", Toast.LENGTH_SHORT).show()
        }
    }

    fun zoom(factor: Float): Boolean {
        if (currentSlide == null) return false
        scale = (scale * factor).coerceIn(1f, 3.5f)
        if (scale == 1f) panOffset = Offset.Zero
        return true
    }

    fun addBookmark() {
        if (currentSlide != null) notes.addBookmark(currentSlideIndex.toLong(), "第 ${currentSlideIndex + 1} 页")
    }

    SkinBackgroundScaffold(skin = skin, isReadingSurface = true) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(focusRequester)
                .readerKeys { command ->
                    when (command) {
                        ReaderCommand.NEXT, ReaderCommand.RIGHT -> {
                            if (slides.size < 2) return@readerKeys false
                            nextSlide()
                        }
                        ReaderCommand.PREVIOUS, ReaderCommand.LEFT -> {
                            if (slides.size < 2) return@readerKeys false
                            prevSlide()
                        }
                        ReaderCommand.SEARCH -> if (slides.isNotEmpty()) showSearch = true else return@readerKeys false
                        ReaderCommand.ZOOM_IN -> return@readerKeys zoom(1.2f)
                        ReaderCommand.ZOOM_OUT -> return@readerKeys zoom(1f / 1.2f)
                        ReaderCommand.BOOKMARK -> addBookmark()
                        ReaderCommand.TOOLBAR -> showHud = !showHud
                        ReaderCommand.ESCAPE -> when {
                            inkEnabled -> inkEnabled = false
                            showNotes -> showNotes = false
                            isExpandedScreen && showTabletOutline -> showTabletOutline = false
                            else -> onBack()
                        }
                    }
                    true
                }
                .focusable()
        ) {
            if (isExpandedScreen && showTabletOutline && slides.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                    border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier
                        .width(232.dp)
                        .fillMaxHeight()
                ) {
                    LazyColumn(
                        modifier = Modifier.statusBarsPadding(),
                        contentPadding = PaddingValues(top = 12.dp, bottom = 24.dp, start = 12.dp, end = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(slides, key = { it.index }) { sl ->
                            val active = sl.index == currentSlideIndex
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                                border = BorderStroke(0.8.dp, if (active) MaterialTheme.colorScheme.primary else Color.Transparent),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { currentSlideIndex = sl.index }
                            ) {
                                Row(
                                    modifier = Modifier.padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "${sl.index + 1}",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.width(26.dp)
                                    )
                                    Text(
                                        text = sl.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                androidx.compose.animation.AnimatedVisibility(
                    visible = showHud,
                    enter = fadeIn() + slideInVertically { -it },
                    exit = fadeOut() + slideOutVertically { -it }
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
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
                                Text(item.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    text = "幻灯片 ${currentSlideIndex + 1} / ${slides.size.coerceAtLeast(1)} · 左右滑动或点按翻页",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(onClick = {
                                if (isExpandedScreen) showTabletOutline = !showTabletOutline
                                else showOverviewSheet = true
                            }) {
                                Icon(
                                    Icons.Rounded.GridView,
                                    "幻灯片大纲",
                                    tint = if (isExpandedScreen && showTabletOutline) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                            }
                            IconButton(onClick = { showNotes = !showNotes }) {
                                Icon(
                                    Icons.AutoMirrored.Rounded.Notes,
                                    "演讲者备注",
                                    tint = if (showNotes) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                            }
                            if (currentSlide != null) {
                                ReaderNotesMenu(
                                    inkEnabled, { inkEnabled = !inkEnabled }, ::addBookmark,
                                    { showReadingNotes = true }, sessionOnly = notes.isSessionOnly
                                )
                            }
                            IconButton(onClick = {
                                isLandscape = !isLandscape
                                activity?.requestedOrientation = if (isLandscape) {
                                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                                } else {
                                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                                }
                            }) {
                                Icon(Icons.Rounded.ScreenRotation, "横屏演示")
                            }
                        }
                    }
                }
                Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                    when {
                        loading -> {
                            Column(
                                modifier = Modifier.align(Alignment.Center),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                CircularProgressIndicator()
                                Spacer(Modifier.height(10.dp))
                                Text("正在解析 PPTX 幻灯片…")
                            }
                        }

                        errorMsg != null || currentSlide == null -> {
                            Column(
                                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text("无法打开演示文稿：${errorMsg ?: "空幻灯片"}", color = MaterialTheme.colorScheme.error)
                            }
                        }

                        else -> {
                            val aspect = presentation?.aspectRatio ?: (16f / 9f)
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .readerWheelZoom(zoom = ::zoom)
                                    .rejectReaderPalm(inkEnabled)
                                    .pointerInput(inkEnabled, currentSlideIndex, slides.size) {
                                        if (inkEnabled) return@pointerInput
                                        detectTapGestures(
                                            onDoubleTap = {
                                                if (scale > 1.1f) {
                                                    scale = 1f
                                                    panOffset = Offset.Zero
                                                } else {
                                                    scale = 2.0f
                                                }
                                            },
                                            onTap = { tap ->
                                                val fx = tap.x / size.width.coerceAtLeast(1)
                                                when {
                                                    fx > 0.68f -> nextSlide()
                                                    fx < 0.32f -> prevSlide()
                                                    else -> showHud = !showHud
                                                }
                                            }
                                        )
                                    }
                                    .then(
                                        if (inkEnabled) Modifier else
                                        Modifier.zoomPanAndHorizontalSwipe(
                                            currentSlideIndex, slides.size,
                                            swipeEnabled = { slides.size > 1 },
                                            getScale = { scale },
                                            onTransform = { zoomChange, panChange ->
                                                val nextScale = (scale * zoomChange).coerceIn(1f, 3.5f)
                                                scale = nextScale
                                                panOffset = if (nextScale > 1.02f) panOffset + panChange else Offset.Zero
                                            },
                                            onSwipeDrag = { dx ->
                                                scope.launch { swipeAnimX.snapTo(dx * 0.72f) }
                                            },
                                            onSwipeCancel = {
                                                scope.launch { swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) }
                                            },
                                            onSwipeAction = { direction ->
                                                val canMove = if (direction > 0) currentSlideIndex + 1 < slides.size else currentSlideIndex > 0
                                                if (canMove) {
                                                    scope.launch {
                                                        swipeAnimX.animateTo(-direction * 220f, tween(95))
                                                        if (direction > 0) nextSlide() else prevSlide()
                                                        swipeAnimX.snapTo(direction * 140f)
                                                        swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
                                                    }
                                                } else {
                                                    if (direction > 0) nextSlide() else prevSlide()
                                                    scope.launch { swipeAnimX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium)) }
                                                }
                                            }
                                        )
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(horizontal = if (isLandscape) 20.dp else 12.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Box(
                                        Modifier.weight(1f).fillMaxWidth().clipToBounds(),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        SlideCanvasCard(
                                            slide = currentSlide,
                                            aspectRatio = aspect,
                                            engine = engine,
                                            modifier = Modifier
                                                .aspectRatio(aspect)
                                                .graphicsLayer {
                                                    scaleX = scale
                                                    scaleY = scale
                                                    translationX = panOffset.x + swipeAnimX.value
                                                    translationY = panOffset.y
                                                }
                                                .readerInk(notes, currentSlideIndex.toLong(), inkEnabled)
                                        )
                                    }

                                    if (showNotes && currentSlide.speakerNotes.isNotBlank()) {
                                        Surface(
                                            shape = RoundedCornerShape(14.dp),
                                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                                            border = BorderStroke(0.7.dp, MaterialTheme.colorScheme.outline),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(speakerNotesHeight)
                                        ) {
                                            Column(
                                                modifier = Modifier
                                                    .verticalScroll(rememberScrollState())
                                                    .padding(12.dp)
                                            ) {
                                                Text("演讲者备注", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                                                Spacer(Modifier.height(4.dp))
                                                Text(currentSlide.speakerNotes, style = MaterialTheme.typography.bodyMedium)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                androidx.compose.animation.AnimatedVisibility(
                    visible = showHud && slides.size > 1,
                    enter = fadeIn() + slideInVertically { it },
                    exit = fadeOut() + slideOutVertically { it }
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                        shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
                        border = BorderStroke(0.7.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .navigationBarsPadding()
                                .padding(horizontal = 10.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text("${currentSlideIndex + 1}", style = MaterialTheme.typography.labelLarge)
                            Slider(
                                value = currentSlideIndex.toFloat(),
                                onValueChange = { currentSlideIndex = it.toInt().coerceIn(0, slides.lastIndex) },
                                valueRange = 0f..slides.lastIndex.toFloat(),
                                modifier = Modifier.weight(1f)
                            )
                            Text("${slides.size}", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }

    if (showReadingNotes) {
        ReaderNotesDialog(notes, { showReadingNotes = false }, { "第 ${it + 1} 页" }) { position ->
            if (position in 0L until slides.size.toLong()) currentSlideIndex = position.toInt()
        }
    }
    if (showSearch) {
        val searchableSlides = remember(slides) {
            slides.mapIndexed { index, slide ->
                index to buildString {
                    append("第 ${index + 1} 页 · ").append(slide.title)
                    for (element in slide.elements) {
                        when (element) {
                            is SlideElement.TextBox -> element.paragraphs.forEach { append('\n').append(it.text) }
                            is SlideElement.Table -> element.rows.forEach { append('\n').append(it.joinToString(" ")) }
                            is SlideElement.Picture -> Unit
                        }
                    }
                    append('\n').append(slide.speakerNotes)
                }
            }
        }
        ReaderSearchDialog(searchableSlides, { showSearch = false }, { currentSlideIndex = it })
    }
    if (showOverviewSheet) {
        ModalBottomSheet(onDismissRequest = { showOverviewSheet = false }) {
            Column(modifier = Modifier.padding(horizontal = 18.dp)) {
                Text("全部幻灯片 (${slides.size} 页)", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(10.dp))
                LazyColumn(
                    modifier = Modifier.height(380.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(slides, key = { it.index }) { sl ->
                        val active = sl.index == currentSlideIndex
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                            border = BorderStroke(0.7.dp, if (active) MaterialTheme.colorScheme.primary else Color.Transparent),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    currentSlideIndex = sl.index
                                    showOverviewSheet = false
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${sl.index + 1}",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.width(34.dp)
                                )
                                Text(
                                    text = sl.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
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
private fun SlideCanvasCard(
    slide: PptxSlide,
    aspectRatio: Float,
    engine: PptxEngine,
    modifier: Modifier = Modifier
) {
    val bgColor = slide.backgroundColorRgb?.let { argb(it) } ?: Color(0xFFFFFFFF)
    val isDarkSlide = (bgColor.red * 0.299f + bgColor.green * 0.587f + bgColor.blue * 0.114f) < 0.45f
    val defaultTextColor = if (isDarkSlide) Color(0xFFF3F5F8) else Color(0xFF1D2129)

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = bgColor,
        shadowElevation = 8.dp,
        border = BorderStroke(0.6.dp, Color.Black.copy(alpha = 0.12f)),
        modifier = modifier
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val canvasW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
            val canvasH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
            // Scale factor relative to standard 960dp slide reference width so fonts scale naturally on phone vs tablet
            val fontScale = (maxWidth.value / 720f).coerceIn(0.42f, 1.35f)

            val positioned = slide.elements.filter { it.rect?.isValid == true }
            val unpositioned = slide.elements.filter { it.rect?.isValid != true }

            // 1. Render spatially positioned elements (pictures first, then text/tables on top)
            val orderedPositioned = positioned.sortedBy { if (it is SlideElement.Picture) 0 else 1 }
            orderedPositioned.forEach { el ->
                val r = el.rect!!
                val xPx = (r.left * canvasW).roundToInt()
                val yPx = (r.top * canvasH).roundToInt()
                val wDp = maxWidth * r.width
                val hDp = maxHeight * r.height

                Box(
                    modifier = Modifier
                        .offset { IntOffset(xPx, yPx) }
                        .width(wDp)
                        .height(hDp)
                        .padding(2.dp)
                ) {
                    RenderSlideElement(el, engine, defaultTextColor, fontScale)
                }
            }

            // 2. Fallback flow layout for elements lacking explicit coordinates
            if (unpositioned.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    unpositioned.forEach { el ->
                        RenderSlideElement(el, engine, defaultTextColor, fontScale)
                    }
                }
            }
        }
    }
}

@Composable
private fun RenderSlideElement(
    element: SlideElement,
    engine: PptxEngine,
    defaultTextColor: Color,
    fontScale: Float
) {
    when (element) {
        is SlideElement.Picture -> {
            var bmp by remember(element.mediaEntryName) { mutableStateOf<Bitmap?>(null) }
            LaunchedEffect(element.mediaEntryName) {
                bmp = engine.loadSlideImage(element.mediaEntryName)
            }
            bmp?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(4.dp))
                )
            }
        }

        is SlideElement.TextBox -> {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                element.paragraphs.forEach { p ->
                    val scaledSp = (p.fontSizeSp * fontScale).coerceIn(8.5f, 34f).sp
                    Text(
                        text = p.text,
                        color = p.colorRgb?.let { argb(it) } ?: defaultTextColor,
                        fontSize = scaledSp,
                        lineHeight = (scaledSp.value * 1.32f).sp,
                        fontWeight = if (p.isBold || element.isTitle) FontWeight.Bold else FontWeight.Normal,
                        textAlign = if (p.centered) TextAlign.Center else TextAlign.Start,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        is SlideElement.Table -> {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(0.6.dp, defaultTextColor.copy(alpha = 0.25f))
            ) {
                element.rows.forEachIndexed { rIdx, row ->
                    Row(modifier = Modifier.fillMaxWidth()) {
                        row.forEach { cell ->
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .border(0.4.dp, defaultTextColor.copy(alpha = 0.2f))
                                    .background(
                                        if (rIdx == 0) defaultTextColor.copy(alpha = 0.08f) else Color.Transparent
                                    )
                                    .padding(3.dp)
                            ) {
                                Text(
                                    text = cell,
                                    color = defaultTextColor,
                                    fontSize = (11f * fontScale).coerceIn(7.5f, 15f).sp,
                                    fontWeight = if (rIdx == 0) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
