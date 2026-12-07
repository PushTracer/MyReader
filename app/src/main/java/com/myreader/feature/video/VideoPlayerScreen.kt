package com.myreader.feature.video

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.net.Uri
import android.util.Rational
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.myreader.LocalIsInPiPMode
import com.myreader.core.cloud.RemoteEncryptedStreamSpec
import com.myreader.core.privacy.PrivacyVaultManager
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.abs

private val SpeedOptions = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)

@OptIn(UnstableApi::class)
@Composable
fun VideoPlayerScreen(
    item: LibraryItemEntity,
    vaultManager: PrivacyVaultManager,
    database: MyReaderDatabase,
    remoteStreamUrl: String? = null,
    remoteStreamHeaders: Map<String, String> = emptyMap(),
    remoteEncryptedStreamSpec: RemoteEncryptedStreamSpec? = null,
    onRemoteProgressUpdate: ((position: Long, total: Long, progress: Float) -> Unit)? = null,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val audioManager = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val videoPrefs = remember(context) { context.applicationContext.getSharedPreferences("myreader_video_prefs", Context.MODE_PRIVATE) }
    val systemInPiP = LocalIsInPiPMode.current
    val cfg = LocalConfiguration.current
    // Treat both OS PiP mode and very small floating windows as PiP so controls never obscure the picture
    val isMiniWindow = systemInPiP || cfg.screenHeightDp < 280 || cfg.screenWidthDp < 280
    val focusRequester = remember { FocusRequester() }

    var showControls by remember { mutableStateOf(true) }
    var isPlaying by remember { mutableStateOf(true) }
    var currentPosMs by remember { mutableLongStateOf(item.lastPosition) }
    var durationMs by remember { mutableLongStateOf(item.totalUnits.coerceAtLeast(1L)) }
    var speedIndex by remember {
        val savedSpeed = runCatching { videoPrefs.getFloat("playback_speed", 1.0f) }.getOrDefault(1.0f)
        val bestIdx = SpeedOptions.indices.minByOrNull { abs(SpeedOptions[it] - savedSpeed) } ?: 2
        mutableIntStateOf(bestIdx)
    }
    var resizeMode by remember { mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var gestureBanner by remember { mutableStateOf<String?>(null) }
    var longPressBoost by remember { mutableStateOf(false) }
    var subtitleUri by remember { mutableStateOf<Uri?>(null) }
    var isLandscape by remember { mutableStateOf(false) }

    LaunchedEffect(isMiniWindow) {
        if (isMiniWindow) {
            showControls = false
            gestureBanner = null
            longPressBoost = false
        }
    }

    // Auto-hide controls after 3.5 seconds of normal playback
    LaunchedEffect(showControls, isPlaying, isMiniWindow) {
        if (showControls && isPlaying && !isMiniWindow) {
            delay(3500L)
            showControls = false
        }
    }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    // Protect private / cloud-encrypted videos from screenshots / screen recording
    val protectScreen = item.isPrivate || remoteEncryptedStreamSpec != null || remoteStreamHeaders.isNotEmpty()
    DisposableEffect(protectScreen) {
        if (protectScreen) {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        onDispose {
            if (protectScreen) {
                activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    val exoPlayer = remember(item.id, subtitleUri, remoteStreamUrl, remoteEncryptedStreamSpec) {
        ExoPlayer.Builder(context).build().apply {
            val subtitleConfig = subtitleUri?.let { sub ->
                val mime = if (sub.toString().endsWith(".vtt", true)) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP
                MediaItem.SubtitleConfiguration.Builder(sub)
                    .setMimeType(mime)
                    .setSelectionFlags(androidx.media3.common.C.SELECTION_FLAG_DEFAULT)
                    .build()
            }

            when {
                remoteEncryptedStreamSpec != null -> {
                    // Zero-plaintext HTTPS Range streaming of AES-256-GCM encrypted cloud videos!
                    val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse("cloudmrv://${item.id}"))
                    if (subtitleConfig != null) {
                        mediaItemBuilder.setSubtitleConfigurations(listOf(subtitleConfig))
                    }
                    val factory = RemoteEncryptedHttpDataSource.Factory(
                        remoteUrl = remoteEncryptedStreamSpec.url,
                        secretKey = remoteEncryptedStreamSpec.secretKey,
                        headers = remoteEncryptedStreamSpec.headers
                    )
                    val source = ProgressiveMediaSource.Factory(factory).createMediaSource(mediaItemBuilder.build())
                    setMediaSource(source)
                }
                !remoteStreamUrl.isNullOrBlank() -> {
                    // Direct LAN HTTP Range streaming (with optional passphrase auth header) — ZERO local file written!
                    val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(remoteStreamUrl))
                    if (subtitleConfig != null) {
                        mediaItemBuilder.setSubtitleConfigurations(listOf(subtitleConfig))
                    }
                    if (remoteStreamHeaders.isNotEmpty()) {
                        val factory = DefaultHttpDataSource.Factory().setDefaultRequestProperties(remoteStreamHeaders)
                        val source = ProgressiveMediaSource.Factory(factory).createMediaSource(mediaItemBuilder.build())
                        setMediaSource(source)
                    } else {
                        setMediaItem(mediaItemBuilder.build())
                    }
                }
                item.isPrivate -> {
                    // Zero-temp-file AES-256-GCM streaming decryption straight to MediaCodec!
                    val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse("mrv://${item.id}"))
                    if (subtitleConfig != null) {
                        mediaItemBuilder.setSubtitleConfigurations(listOf(subtitleConfig))
                    }
                    val factory = EncryptedVaultDataSource.Factory(
                        encryptedFile = File(item.filePath),
                        secretKey = vaultManager.getOrCreateMasterKey()
                    )
                    val source = ProgressiveMediaSource.Factory(factory).createMediaSource(mediaItemBuilder.build())
                    setMediaSource(source)
                }
                else -> {
                    val mediaItemBuilder = MediaItem.Builder().setUri(Uri.fromFile(File(item.filePath)))
                    if (subtitleConfig != null) {
                        mediaItemBuilder.setSubtitleConfigurations(listOf(subtitleConfig))
                    }
                    setMediaItem(mediaItemBuilder.build())
                }
            }

            prepare()
            setPlaybackSpeed(SpeedOptions[speedIndex])
            if (item.lastPosition > 2000L) {
                seekTo(item.lastPosition)
            }
            playWhenReady = true
        }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (!playing) {
                    val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
                    val dur = exoPlayer.duration.takeIf { it > 1000L } ?: durationMs
                    if (dur > 1000L) {
                        val prog = (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
                        onRemoteProgressUpdate?.invoke(pos, dur, prog)
                    }
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
            val dur = exoPlayer.duration.takeIf { it > 1000L } ?: durationMs.coerceAtLeast(1L)
            if (dur > 1000L) {
                val prog = (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
                onRemoteProgressUpdate?.invoke(pos, dur, prog)
            }
            exoPlayer.removeListener(listener)
            exoPlayer.release()
            currentPosMs = pos
            durationMs = dur
        }
    }

    // Periodic UI scrubber sync + DB progress checkpoint + 5s throttled remote progress push
    LaunchedEffect(exoPlayer) {
        var lastRemotePushAt = 0L
        var lastRemotePos = -1L
        while (true) {
            currentPosMs = exoPlayer.currentPosition.coerceAtLeast(0L)
            val dur = exoPlayer.duration
            if (dur > 0L) durationMs = dur
            if (durationMs > 1000L) {
                val progress = (currentPosMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                database.libraryDao().updateProgress(
                    id = item.id,
                    position = currentPosMs,
                    total = durationMs,
                    progress = progress
                )
                val now = System.currentTimeMillis()
                if (onRemoteProgressUpdate != null &&
                    (now - lastRemotePushAt >= 5000L) &&
                    (lastRemotePos < 0L || abs(currentPosMs - lastRemotePos) >= 1000L)
                ) {
                    lastRemotePushAt = now
                    lastRemotePos = currentPosMs
                    onRemoteProgressUpdate(currentPosMs, durationMs, progress)
                }
            }
            delay(500L)
        }
    }

    // Auto-clear gesture HUD pill
    LaunchedEffect(gestureBanner) {
        if (gestureBanner != null) {
            delay(950L)
            gestureBanner = null
        }
    }

    val pickSubtitleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            subtitleUri = uri
            Toast.makeText(context, "已加载外挂字幕", Toast.LENGTH_SHORT).show()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { evt ->
                if (evt.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (evt.key) {
                    Key.Spacebar -> {
                        if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                        true
                    }
                    Key.DirectionRight -> {
                        exoPlayer.seekTo((exoPlayer.currentPosition + 10_000L).coerceAtMost(durationMs))
                        gestureBanner = "+10s"
                        true
                    }
                    Key.DirectionLeft -> {
                        exoPlayer.seekTo((exoPlayer.currentPosition - 10_000L).coerceAtLeast(0L))
                        gestureBanner = "-10s"
                        true
                    }
                    else -> false
                }
            }
    ) {
        // Hardware-accelerated SurfaceView PlayerView
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    keepScreenOn = true
                    player = exoPlayer
                    this.resizeMode = resizeMode
                }
            },
            update = { pv ->
                pv.player = exoPlayer
                pv.resizeMode = resizeMode
            },
            modifier = Modifier.fillMaxSize()
        )

        // Gesture Interceptor Layer: tap, double-tap, long-press 2x speed, drag brightness/volume/seek
        var dragMode by remember { mutableIntStateOf(0) } // 1=brightness, 2=volume, 3=seek
        var dragAccumX by remember { mutableFloatStateOf(0f) }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(exoPlayer, speedIndex) {
                    detectTapGestures(
                        onTap = { showControls = !showControls },
                        onDoubleTap = {
                            if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                        },
                        onPress = {
                            tryAwaitRelease()
                            if (longPressBoost) {
                                longPressBoost = false
                                exoPlayer.setPlaybackSpeed(SpeedOptions[speedIndex])
                            }
                        },
                        onLongPress = {
                            longPressBoost = true
                            exoPlayer.setPlaybackSpeed(2.0f)
                        }
                    )
                }
                .pointerInput(exoPlayer, durationMs) {
                    detectDragGestures(
                        onDragStart = { start ->
                            dragMode = 0
                            dragAccumX = 0f
                            val isLeft = start.x < size.width / 2f
                            dragMode = if (isLeft) -1 else -2 // pending vertical vs horizontal
                        },
                        onDragEnd = {
                            if (dragMode == 3 && abs(dragAccumX) > 20f) {
                                val deltaMs = (dragAccumX * 140f).toLong()
                                val target = (exoPlayer.currentPosition + deltaMs).coerceIn(0L, durationMs)
                                exoPlayer.seekTo(target)
                            }
                            dragMode = 0
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            if (dragMode < 0) {
                                dragMode = if (abs(dragAmount.x) > abs(dragAmount.y)) {
                                    3
                                } else {
                                    if (dragMode == -1) 1 else 2
                                }
                            }
                            when (dragMode) {
                                1 -> { // Brightness (left vertical)
                                    val lp = activity?.window?.attributes
                                    if (lp != null) {
                                        val cur = if (lp.screenBrightness < 0f) 0.5f else lp.screenBrightness
                                        val next = (cur - dragAmount.y / 650f).coerceIn(0.05f, 1.0f)
                                        lp.screenBrightness = next
                                        activity.window.attributes = lp
                                        gestureBanner = "亮度 ${(next * 100).toInt()}%"
                                    }
                                }
                                2 -> { // Volume (right vertical)
                                    val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                                    val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                                    if (abs(dragAmount.y) > 16f) {
                                        val step = if (dragAmount.y < 0) 1 else -1
                                        val nextVol = (curVol + step).coerceIn(0, maxVol)
                                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, nextVol, 0)
                                        gestureBanner = "音量 ${(nextVol * 100 / maxVol)}%"
                                    }
                                }
                                3 -> { // Horizontal seek preview
                                    dragAccumX += dragAmount.x
                                    val deltaSec = (dragAccumX * 0.14f).toInt()
                                    val sign = if (deltaSec >= 0) "+" else ""
                                    gestureBanner = "快进/退 ${sign}${deltaSec}s"
                                }
                            }
                        }
                    )
                }
        )

        // Long-press 2.0x Boost Badge
        if (longPressBoost && !isMiniWindow) {
            Surface(
                color = Color.Black.copy(alpha = 0.72f),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 56.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Icon(Icons.Rounded.FastForward, null, tint = Color(0xFF4BE3D4), modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("2.0x 极速播放中", color = Color.White, style = MaterialTheme.typography.labelLarge)
                }
            }
        }

        // Translucent Gesture HUD Pill
        if (gestureBanner != null && !isMiniWindow) {
            Surface(
                color = Color.Black.copy(alpha = 0.72f),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Text(
                    text = gestureBanner.orEmpty(),
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp)
                )
            }
        }

        // Sleek Translucent Top & Bottom Video Controls (strictly hidden in PiP / mini-window mode)
        AnimatedVisibility(
            visible = showControls && !isMiniWindow,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                // Top Gradient Bar
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.75f), Color.Transparent)))
                        .statusBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回", tint = Color.White)
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (item.isPrivate) {
                                Icon(Icons.Rounded.Lock, null, tint = Color(0xFF4BE3D4), modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                            }
                            Text(
                                text = item.title,
                                color = Color.White,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = when {
                                remoteEncryptedStreamSpec != null -> "云端 AES-256-GCM 零落盘实时硬解 · 防截屏保护"
                                !remoteStreamUrl.isNullOrBlank() && remoteStreamHeaders.isNotEmpty() -> "局域网加密内容实时流式预览（不保存本地）"
                                !remoteStreamUrl.isNullOrBlank() -> "局域网实时流式预览（不保存本地）· 支持进度拖拽"
                                item.isPrivate -> "AES-256-GCM 零落盘流式硬解"
                                else -> "Media3 硬件加速播放 · 长按 2x 倍速"
                            },
                            color = Color.White.copy(alpha = 0.72f),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                    IconButton(onClick = { pickSubtitleLauncher.launch(arrayOf("*/*")) }) {
                        Icon(Icons.Rounded.Subtitles, "加载外挂字幕", tint = Color.White)
                    }
                    IconButton(onClick = {
                        // Hide overlay controls immediately BEFORE entering PiP so picture is 100% unobstructed
                        showControls = false
                        gestureBanner = null
                        activity?.let { act ->
                            runCatching {
                                val vs = exoPlayer.videoSize
                                val ratio = if (vs.width > 0 && vs.height > 0) {
                                    val r = vs.width.toFloat() / vs.height.toFloat()
                                    when {
                                        r < 0.45f -> Rational(9, 19)
                                        r > 2.35f -> Rational(21, 9)
                                        else -> Rational(vs.width, vs.height)
                                    }
                                } else Rational(16, 9)
                                val params = PictureInPictureParams.Builder()
                                    .setAspectRatio(ratio)
                                    .build()
                                act.enterPictureInPictureMode(params)
                            }
                        }
                    }) {
                        Icon(Icons.Rounded.PictureInPictureAlt, "画中画", tint = Color.White)
                    }
                }

                // Center Play/Pause Glass Button
                Surface(
                    onClick = { if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play() },
                    shape = CircleShape,
                    color = Color.Black.copy(alpha = 0.55f),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(64.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = "播放/暂停",
                            tint = Color.White,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                }

                // Bottom Gradient Control Deck
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.82f))))
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(formatTime(currentPosMs), color = Color.White, style = MaterialTheme.typography.labelSmall)
                        Slider(
                            value = currentPosMs.toFloat().coerceIn(0f, durationMs.toFloat()),
                            onValueChange = { exoPlayer.seekTo(it.toLong()) },
                            valueRange = 0f..durationMs.toFloat().coerceAtLeast(1f),
                            colors = SliderDefaults.colors(
                                thumbColor = Color.White,
                                activeTrackColor = Color(0xFF4BE3D4),
                                inactiveTrackColor = Color.White.copy(alpha = 0.3f)
                            ),
                            modifier = Modifier.weight(1f)
                        )
                        Text(formatTime(durationMs), color = Color.White, style = MaterialTheme.typography.labelSmall)
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            onClick = {
                                speedIndex = (speedIndex + 1) % SpeedOptions.size
                                val chosenSpeed = SpeedOptions[speedIndex]
                                exoPlayer.setPlaybackSpeed(chosenSpeed)
                                runCatching { videoPrefs.edit().putFloat("playback_speed", chosenSpeed).apply() }
                            },
                            color = Color.White.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Icon(Icons.Rounded.Speed, null, tint = Color.White, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("${SpeedOptions[speedIndex]}x", color = Color.White, style = MaterialTheme.typography.labelLarge)
                            }
                        }

                        Surface(
                            onClick = {
                                resizeMode = when (resizeMode) {
                                    AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                                    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                                }
                            },
                            color = Color.White.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Icon(Icons.Rounded.AspectRatio, null, tint = Color.White, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                val modeName = when (resizeMode) {
                                    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "满屏裁切"
                                    AspectRatioFrameLayout.RESIZE_MODE_FILL -> "拉伸铺满"
                                    else -> "原始比例"
                                }
                                Text(modeName, color = Color.White, style = MaterialTheme.typography.labelLarge)
                            }
                        }

                        IconButton(onClick = {
                            isLandscape = !isLandscape
                            activity?.requestedOrientation = if (isLandscape) {
                                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            } else {
                                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                            }
                        }) {
                            Icon(Icons.Rounded.ScreenRotation, "切换横竖屏", tint = Color.White)
                        }
                    }
                }
            }
        }
    }
}

private fun formatTime(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
}
