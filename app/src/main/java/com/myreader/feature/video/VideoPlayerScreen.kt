package com.myreader.feature.video

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Rational
import android.util.TypedValue
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Subtitles
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import android.view.SurfaceView
import androidx.compose.material.icons.rounded.PhotoCamera
import com.myreader.feature.knowledge.saveVideoClipping
import com.myreader.LocalIsInPiPMode
import com.myreader.MainActivity
import com.myreader.core.cloud.RemoteEncryptedStreamSpec
import com.myreader.core.privacy.PrivacyVaultManager
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.MyReaderDatabase
import com.myreader.feature.reader.AudioNotificationState
import com.myreader.feature.reader.AudioPlaybackBridge
import com.myreader.feature.reader.AudioPlaybackCallbacks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

private val SpeedOptions = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)

@OptIn(UnstableApi::class)
private fun classifyPlaybackError(
    error: androidx.media3.common.PlaybackException,
    isRemoteStream: Boolean
): Pair<String, String> {
    var cause: Throwable? = error.cause
    var hasNetworkCause = false
    var hasFileAccessCause = false
    var depth = 0
    while (cause != null && depth < 8) {
        when (cause) {
            is java.io.FileNotFoundException,
            is java.lang.SecurityException -> hasFileAccessCause = true
            is java.net.SocketException,
            is java.net.SocketTimeoutException,
            is java.net.UnknownHostException,
            is javax.net.ssl.SSLException -> hasNetworkCause = true
        }
        cause = cause.cause
        depth++
    }
    return when (error.errorCode) {
        androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        androidx.media3.common.PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
        androidx.media3.common.PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED ->
            "网络连接异常" to "视频加载失败，请检查网络连接后重试"

        androidx.media3.common.PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
        androidx.media3.common.PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
        androidx.media3.common.PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ->
            "文件无法访问" to "视频文件不存在或无读取权限，请确认文件状态后重试"

        androidx.media3.common.PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        androidx.media3.common.PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FAILED,
        androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
        androidx.media3.common.PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        androidx.media3.common.PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED ->
            "视频解码失败" to "当前视频编码或格式不受支持，可尝试重新加载"

        androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> when {
            hasFileAccessCause -> "文件无法访问" to "视频文件不存在或无读取权限，请确认文件状态后重试"
            hasNetworkCause || isRemoteStream -> "网络连接异常" to "视频加载失败，请检查网络连接后重试"
            else -> "文件无法访问" to "视频文件不存在或无读取权限，请确认文件状态后重试"
        }

        androidx.media3.common.PlaybackException.ERROR_CODE_TIMEOUT ->
            if (isRemoteStream || hasNetworkCause) {
                "网络连接异常" to "视频加载超时，请检查网络连接后重试"
            } else {
                "视频播放失败" to "播放响应超时，请稍后重试"
            }

        else -> when {
            error.errorCode in 3000..5999 ->
                "视频解码失败" to "当前视频编码或格式不受支持，可尝试重新加载"
            hasFileAccessCause ->
                "文件无法访问" to "视频文件不存在或无读取权限，请确认文件状态后重试"
            hasNetworkCause || (isRemoteStream && error.errorCode in 2000..2999) ->
                "网络连接异常" to "视频加载失败，请检查网络连接后重试"
            !isRemoteStream && error.errorCode in 2000..2999 ->
                "文件无法访问" to "视频文件不存在或无读取权限，请确认文件状态后重试"
            else ->
                "视频播放失败" to "播放过程中发生异常，请尝试重试"
        }
    }
}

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
    documentUri: Uri? = null,
    persistLocalProgress: Boolean = true,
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
    var rawSubtitleVtt by remember { mutableStateOf<String?>(null) }
    var subtitleStyle by remember { mutableStateOf(SubtitleStyleConfig()) }
    var isLandscape by remember { mutableStateOf(false) }
    var videoZoom by remember { mutableFloatStateOf(1f) }
    var videoPan by remember { mutableStateOf(Offset.Zero) }
    var abLoop by remember { mutableStateOf(AbLoopState()) }
    var backgroundAudioEnabled by remember { mutableStateOf(false) }
    var showTracksSheet by remember { mutableStateOf(false) }
    var currentTracks by remember { mutableStateOf(Tracks.EMPTY) }
    var previewThumbBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var scrubPreviewPosMs by remember { mutableLongStateOf(-1L) }
    val scope = rememberCoroutineScope()
    var videoSurface by remember { mutableStateOf<SurfaceView?>(null) }
    var clipping by remember { mutableStateOf(false) }

    LaunchedEffect(isMiniWindow) {
        if (isMiniWindow) {
            showTracksSheet = false
            scrubPreviewPosMs = -1L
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

    // Top-level MyReaderApp enforces FLAG_SECURE for all private/encrypted readers; only restore orientation here
    DisposableEffect(Unit) {
        onDispose {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    fun applyMediaSource(player: ExoPlayer, subUri: Uri?) {
        val subtitleConfig = subUri?.let { sub ->
            val mime = if (sub.toString().endsWith(".vtt", true)) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP
            MediaItem.SubtitleConfiguration.Builder(sub)
                .setMimeType(mime)
                .setSelectionFlags(androidx.media3.common.C.SELECTION_FLAG_DEFAULT)
                .build()
        }
        when {
            remoteEncryptedStreamSpec != null -> {
                // Zero-plaintext HTTPS Range streaming of AES-256-GCM encrypted cloud/LAN videos!
                val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse("cloudmrv://${item.id}"))
                if (subtitleConfig != null) {
                    mediaItemBuilder.setSubtitleConfigurations(listOf(subtitleConfig))
                }
                val factory = RemoteEncryptedHttpDataSource.Factory(
                    remoteUrl = remoteEncryptedStreamSpec.url,
                    secretKey = remoteEncryptedStreamSpec.secretKey,
                    headers = remoteEncryptedStreamSpec.headers,
                    dynamicHeadersProvider = remoteEncryptedStreamSpec.dynamicHeadersProvider
                )
                val source = ProgressiveMediaSource.Factory(factory).createMediaSource(mediaItemBuilder.build())
                player.setMediaSource(source)
            }
            !remoteStreamUrl.isNullOrBlank() -> {
                // Direct LAN HTTP Range streaming (with auth headers) — ZERO local file written!
                val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(remoteStreamUrl))
                if (subtitleConfig != null) {
                    mediaItemBuilder.setSubtitleConfigurations(listOf(subtitleConfig))
                }
                if (remoteStreamHeaders.isNotEmpty()) {
                    val factory = DefaultHttpDataSource.Factory().setDefaultRequestProperties(remoteStreamHeaders)
                    val source = ProgressiveMediaSource.Factory(factory).createMediaSource(mediaItemBuilder.build())
                    player.setMediaSource(source)
                } else {
                    player.setMediaItem(mediaItemBuilder.build())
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
                player.setMediaSource(source)
            }
            else -> {
                val mediaItemBuilder = MediaItem.Builder().setUri(documentUri ?: Uri.fromFile(File(item.filePath)))
                if (subtitleConfig != null) {
                    mediaItemBuilder.setSubtitleConfigurations(listOf(subtitleConfig))
                }
                player.setMediaItem(mediaItemBuilder.build())
            }
        }
    }

    fun flushProgressAsync(pos: Long, dur: Long) {
        if (dur <= 1000L) return
        val prog = (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
        if (persistLocalProgress) CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                database.libraryDao().updateProgress(
                    id = item.id,
                    position = pos,
                    total = dur,
                    progress = prog
                )
            }
        }
        onRemoteProgressUpdate?.invoke(pos, dur, prog)
    }

    val isRemoteStream = !remoteStreamUrl.isNullOrBlank() || remoteEncryptedStreamSpec != null
    val exoPlayer = remember(item.id, remoteStreamUrl, remoteEncryptedStreamSpec, documentUri) {
        ExoPlayer.Builder(context).build().apply {
            setPlaybackSpeed(SpeedOptions[speedIndex])
        }
    }

    var playbackError by remember(exoPlayer) { mutableStateOf<Pair<String, String>?>(null) }
    var retryPositionMs by remember(exoPlayer) { mutableLongStateOf(item.lastPosition.coerceAtLeast(0L)) }
    var isBuffering by remember(exoPlayer) { mutableStateOf(false) }
    var showBufferingIndicator by remember(exoPlayer) { mutableStateOf(false) }

    LaunchedEffect(exoPlayer, subtitleUri) {
        val initial = exoPlayer.mediaItemCount == 0
        val savedPos = if (initial) {
            item.lastPosition.takeIf { !persistLocalProgress || it > 2000L } ?: 0L
        } else exoPlayer.currentPosition.coerceAtLeast(currentPosMs)
        val wasPlaying = initial || exoPlayer.playWhenReady
        try {
            applyMediaSource(exoPlayer, subtitleUri)
            if (savedPos > 0L) exoPlayer.seekTo(savedPos)
            exoPlayer.prepare()
            exoPlayer.playWhenReady = wasPlaying
        } catch (_: Exception) {
            retryPositionMs = savedPos
            playbackError = "无法加载视频" to "请检查文件权限、解锁状态或远程连接"
        }
    }

    LaunchedEffect(isBuffering, playbackError) {
        if (isBuffering && playbackError == null) {
            delay(600L)
            showBufferingIndicator = true
        } else {
            showBufferingIndicator = false
        }
    }

    fun retryPlayback() {
        val resumePos = retryPositionMs.takeIf { it > 0L }
            ?: exoPlayer.currentPosition.takeIf { it > 0L }
            ?: currentPosMs.coerceAtLeast(0L)
        retryPositionMs = resumePos
        currentPosMs = resumePos
        playbackError = null
        showBufferingIndicator = false
        runCatching {
            applyMediaSource(exoPlayer, subtitleUri)
            if (resumePos > 0L) {
                exoPlayer.seekTo(resumePos)
            }
            exoPlayer.prepare()
            exoPlayer.setPlaybackSpeed(SpeedOptions[speedIndex])
            exoPlayer.playWhenReady = true
        }.onFailure {
            isBuffering = false
            playbackError = if (isRemoteStream) {
                "网络连接异常" to "视频加载失败，请检查网络连接后重试"
            } else {
                "文件无法访问" to "视频文件不存在或无读取权限，请确认文件状态后重试"
            }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    val keyguardManager = remember(context) {
        runCatching { context.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager }.getOrNull()
    }
    val windowInfo = androidx.compose.ui.platform.LocalWindowInfo.current
    var isActivityResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
    }
    var isKeyguardLocked by remember {
        mutableStateOf(runCatching { keyguardManager?.isKeyguardLocked == true }.getOrDefault(false))
    }
    LaunchedEffect(isActivityResumed, windowInfo.isWindowFocused) {
        isKeyguardLocked = runCatching { keyguardManager?.isKeyguardLocked == true }.getOrDefault(false)
    }
    var pipBounds by remember { mutableStateOf<android.graphics.Rect?>(null) }
    val allowAutoPip = !item.isPrivate && remoteEncryptedStreamSpec == null
    // Android 12+ handles automatic PiP as part of the home gesture.
    if (android.os.Build.VERSION.SDK_INT >= 31 && activity != null) {
        DisposableEffect(activity, isPlaying, showTracksSheet, allowAutoPip, pipBounds) {
            runCatching {
                activity.setPictureInPictureParams(PictureInPictureParams.Builder()
                    .apply { pipBounds?.let { setSourceRectHint(it) } }
                    .setAutoEnterEnabled(isPlaying && !showTracksSheet && allowAutoPip)
                    .setSeamlessResizeEnabled(true).build())
            }
            onDispose {
                runCatching {
                    activity.setPictureInPictureParams(PictureInPictureParams.Builder()
                        .setAutoEnterEnabled(false).build())
                }
            }
        }
    }
    DisposableEffect(lifecycleOwner, exoPlayer, activity) {
        (activity as? MainActivity)?.autoPipParamsProvider = {
            if (!exoPlayer.isPlaying || showTracksSheet || !allowAutoPip) null
            else {
                val vs = exoPlayer.videoSize
                val ratio = if (vs.width > 0 && vs.height > 0) {
                    val r = vs.width.toFloat() / vs.height.toFloat()
                    when {
                        r < 0.45f -> Rational(9, 19)
                        r > 2.35f -> Rational(21, 9)
                        else -> Rational(vs.width, vs.height)
                    }
                } else Rational(16, 9)
                PictureInPictureParams.Builder().setAspectRatio(ratio)
                    .apply { pipBounds?.let { setSourceRectHint(it) } }.build()
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> {
                    isActivityResumed = true
                    isKeyguardLocked = runCatching { keyguardManager?.isKeyguardLocked == true }.getOrDefault(false)
                }
                Lifecycle.Event.ON_PAUSE -> {
                    isActivityResumed = false
                    val pos = if (playbackError != null) {
                        retryPositionMs.takeIf { it > 0L } ?: currentPosMs.coerceAtLeast(0L)
                    } else {
                        exoPlayer.currentPosition.coerceAtLeast(0L)
                    }
                    val dur = exoPlayer.duration.takeIf { it > 1000L } ?: durationMs
                    flushProgressAsync(pos, dur)
                }
                Lifecycle.Event.ON_STOP -> {
                    isActivityResumed = false
                    val inPip = (activity as? MainActivity)?.isInPictureInPictureMode == true
                    if (!inPip && !backgroundAudioEnabled && exoPlayer.isPlaying) {
                        exoPlayer.pause()
                    } else if (!inPip && backgroundAudioEnabled) {
                        AudioPlaybackBridge.startOrUpdate(
                            context,
                            AudioNotificationState(
                                title = if (!allowAutoPip) "私密视频" else item.title,
                                subtitle = "视频后台听音中",
                                isPlaying = exoPlayer.isPlaying,
                                positionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                                durationMs = durationMs
                            ),
                            object : AudioPlaybackCallbacks {
                                override fun onPlay() { exoPlayer.play() }
                                override fun onPause() { exoPlayer.pause() }
                                override fun onSkipPrevious() { exoPlayer.seekTo((exoPlayer.currentPosition - 15_000L).coerceAtLeast(0L)) }
                                override fun onSkipNext() { exoPlayer.seekTo((exoPlayer.currentPosition + 15_000L).coerceAtMost(durationMs)) }
                                override fun onStop() { exoPlayer.pause(); AudioPlaybackBridge.stop(context) }
                            }
                        )
                    }
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            (activity as? MainActivity)?.autoPipParamsProvider = null
            AudioPlaybackBridge.stop(context)
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                currentTracks = tracks
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == androidx.media3.common.Player.STATE_BUFFERING
                if (playbackState == androidx.media3.common.Player.STATE_READY) {
                    playbackError = null
                    retryPositionMs = 0L
                    val dur = exoPlayer.duration
                    if (dur > 1000L) {
                        durationMs = dur
                    }
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                val preservedPos = exoPlayer.currentPosition.takeIf { it > 0L } ?: currentPosMs.coerceAtLeast(0L)
                retryPositionMs = preservedPos
                currentPosMs = preservedPos
                isBuffering = false
                showBufferingIndicator = false
                gestureBanner = null
                longPressBoost = false
                playbackError = classifyPlaybackError(error, isRemoteStream)
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (!playing) {
                    val pos = if (playbackError != null) {
                        retryPositionMs.takeIf { it > 0L } ?: currentPosMs.coerceAtLeast(0L)
                    } else {
                        exoPlayer.currentPosition.coerceAtLeast(0L)
                    }
                    val dur = exoPlayer.duration.takeIf { it > 1000L } ?: durationMs
                    flushProgressAsync(pos, dur)
                }
            }
        }
        exoPlayer.addListener(listener)
        isBuffering = exoPlayer.playbackState == androidx.media3.common.Player.STATE_BUFFERING
        if (exoPlayer.playbackState == androidx.media3.common.Player.STATE_READY) {
            playbackError = null
            retryPositionMs = 0L
        }
        exoPlayer.playerError?.let { err ->
            val preservedPos = exoPlayer.currentPosition.takeIf { it > 0L } ?: currentPosMs.coerceAtLeast(0L)
            retryPositionMs = preservedPos
            currentPosMs = preservedPos
            isBuffering = false
            showBufferingIndicator = false
            playbackError = classifyPlaybackError(err, isRemoteStream)
        }
        onDispose {
            val pos = if (playbackError != null) {
                retryPositionMs.takeIf { it > 0L } ?: currentPosMs.coerceAtLeast(0L)
            } else {
                exoPlayer.currentPosition.coerceAtLeast(0L)
            }
            val dur = exoPlayer.duration.takeIf { it > 1000L } ?: durationMs.coerceAtLeast(1L)
            flushProgressAsync(pos, dur)
            exoPlayer.removeListener(listener)
            exoPlayer.release()
            currentPosMs = pos
            durationMs = dur
        }
    }

    // Periodic UI scrubber sync + AB loop check + throttled DB checkpoint
    LaunchedEffect(exoPlayer, abLoop) {
        var lastDbSavedAt = 0L
        var lastDbSavedPos = -1L
        var lastRemotePushAt = 0L
        var lastRemotePos = -1L
        while (true) {
            if (playbackError != null) {
                delay(400)
                continue
            }
            currentPosMs = exoPlayer.currentPosition.coerceAtLeast(0L)
            val loopTarget = abLoop.shouldLoopBack(currentPosMs)
            if (loopTarget != null) {
                exoPlayer.seekTo(loopTarget)
            }
            val dur = exoPlayer.duration
            if (dur > 0L) durationMs = dur
            if (durationMs > 1000L) {
                val progress = (currentPosMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                val now = System.currentTimeMillis()
                if (persistLocalProgress && (now - lastDbSavedAt >= 8000L) &&
                    (lastDbSavedPos < 0L || abs(currentPosMs - lastDbSavedPos) >= 1000L)
                ) {
                    lastDbSavedAt = now
                    lastDbSavedPos = currentPosMs
                    database.libraryDao().updateProgress(
                        id = item.id,
                        position = currentPosMs,
                        total = durationMs,
                        progress = progress
                    )
                }
                if (onRemoteProgressUpdate != null &&
                    (now - lastRemotePushAt >= 5000L) &&
                    (lastRemotePos < 0L || abs(currentPosMs - lastRemotePos) >= 1000L)
                ) {
                    lastRemotePushAt = now
                    lastRemotePos = currentPosMs
                    onRemoteProgressUpdate(currentPosMs, durationMs, progress)
                }
            }
            delay(250L)
        }
    }

    // Auto-clear gesture HUD pill
    LaunchedEffect(gestureBanner) {
        if (gestureBanner != null) {
            delay(950L)
            gestureBanner = null
        }
    }

    // Throttled keyframe thumbnail extractor during horizontal scrub preview (local unencrypted videos only)
    LaunchedEffect(scrubPreviewPosMs, item.filePath, documentUri, item.isPrivate, remoteStreamUrl) {
        if (scrubPreviewPosMs < 0L || !allowAutoPip || !remoteStreamUrl.isNullOrBlank()) {
            previewThumbBitmap = null
            return@LaunchedEffect
        }
        delay(120L)
        val bmp = withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                when {
                    documentUri != null -> retriever.setDataSource(context, documentUri)
                    item.filePath.isNotBlank() && File(item.filePath).isFile -> retriever.setDataSource(item.filePath)
                    else -> return@withContext null
                }
                retriever.getFrameAtTime(scrubPreviewPosMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } catch (_: Exception) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }
        previewThumbBitmap = bmp
    }

    fun applyDelayAndReloadSubtitle(vtt: String, delayMs: Long) {
        val shifted = VideoPlayerHelpers.shiftVttTimestamps(vtt, delayMs)
        val tempVtt = File(context.cacheDir, "ext_sub_${item.id}.vtt")
        tempVtt.writeText(shifted, Charsets.UTF_8)
        subtitleUri = Uri.fromFile(tempVtt)
    }

    val pickSubtitleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val convertedVtt = withContext(Dispatchers.IO) {
                    runCatching {
                        val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                        val name = uri.lastPathSegment.orEmpty().lowercase()
                        when {
                            name.endsWith(".ass") || name.endsWith(".ssa") || raw.contains("[Script Info]") ->
                                VideoPlayerHelpers.assToVtt(raw)
                            raw.trimStart().startsWith("WEBVTT") -> raw
                            else -> VideoPlayerHelpers.srtToVtt(raw)
                        }
                    }.getOrNull()
                }
                if (convertedVtt != null) {
                    rawSubtitleVtt = convertedVtt
                    applyDelayAndReloadSubtitle(convertedVtt, subtitleStyle.delayMs)
                    Toast.makeText(context, "已加载外挂字幕（支持 SRT/VTT/ASS）", Toast.LENGTH_SHORT).show()
                } else {
                    subtitleUri = uri
                }
            }
        }
    }

    val settingsOpen = showTracksSheet && !isMiniWindow
    val sidePanel = cfg.screenWidthDp >= 700 || cfg.screenWidthDp > cfg.screenHeightDp
    val panelWidth = minOf(356, cfg.screenWidthDp / 2).dp
    val panelHeight = minOf(380, cfg.screenHeightDp / 2).dp
    BackHandler(enabled = settingsOpen) { showTracksSheet = false }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(
                end = if (settingsOpen && sidePanel) panelWidth else 0.dp,
                bottom = if (settingsOpen && !sidePanel) panelHeight else 0.dp
            )
            .clipToBounds()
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
                videoSurface = pv.videoSurfaceView as? SurfaceView
                pv.resizeMode = resizeMode
                pv.subtitleView?.apply {
                    setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, subtitleStyle.fontSizeSp)
                    val fg = when (subtitleStyle.colorIndex) {
                        1 -> AndroidColor.YELLOW
                        2 -> AndroidColor.CYAN
                        else -> AndroidColor.WHITE
                    }
                    setStyle(
                        CaptionStyleCompat(
                            fg,
                            AndroidColor.argb(110, 0, 0, 0),
                            AndroidColor.TRANSPARENT,
                            CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                            AndroidColor.BLACK,
                            null
                        )
                    )
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { layout ->
                    if (!systemInPiP) {
                        val box = layout.boundsInWindow()
                        val rect = android.graphics.Rect(box.left.toInt(), box.top.toInt(), box.right.toInt(), box.bottom.toInt())
                        if (!rect.isEmpty && rect != pipBounds) pipBounds = rect
                    }
                }
                .graphicsLayer {
                    scaleX = videoZoom
                    scaleY = videoZoom
                    translationX = videoPan.x
                    translationY = videoPan.y
                }
        )

        // Gesture Interceptor Layer: two-finger pinch zoom, tap, double-tap, long-press 2x speed, drag brightness/volume/seek
        var dragMode by remember { mutableIntStateOf(0) } // 1=brightness, 2=volume, 3=seek
        var dragAccumX by remember { mutableFloatStateOf(0f) }
        var dragAccumY by remember { mutableFloatStateOf(0f) }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    awaitEachGesture {
                        while (true) {
                            val event = awaitPointerEvent()
                            val active = event.changes.count { it.pressed }
                            if (active >= 2) {
                                val z = event.calculateZoom()
                                val p = event.calculatePan()
                                val nextZoom = (videoZoom * z).coerceIn(1f, 3.5f)
                                videoZoom = nextZoom
                                videoPan = if (nextZoom > 1.02f) videoPan + p else Offset.Zero
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            } else if (active == 0) {
                                break
                            }
                        }
                    }
                }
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
                            dragAccumY = 0f
                            val isLeft = start.x < size.width / 2f
                            dragMode = if (isLeft) -1 else -2 // pending vertical vs horizontal
                        },
                        onDragEnd = {
                            if (dragMode == 3 && abs(dragAccumX) > 20f) {
                                val deltaMs = (dragAccumX * 140f).toLong()
                                val target = (exoPlayer.currentPosition + deltaMs).coerceIn(0L, durationMs)
                                exoPlayer.seekTo(target)
                            }
                            scrubPreviewPosMs = -1L
                            previewThumbBitmap = null
                            dragMode = 0
                            dragAccumX = 0f
                            dragAccumY = 0f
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
                                2 -> { // Volume (right vertical, accumulated across 120Hz frames)
                                    dragAccumY += dragAmount.y
                                    val stepThreshold = 42f
                                    if (abs(dragAccumY) >= stepThreshold) {
                                        val steps = (dragAccumY / stepThreshold).toInt()
                                        dragAccumY -= steps * stepThreshold
                                        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                                        val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                                        val nextVol = (curVol - steps).coerceIn(0, maxVol)
                                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, nextVol, 0)
                                        gestureBanner = "音量 ${(nextVol * 100 / maxVol)}%"
                                    }
                                }
                                3 -> { // Horizontal seek preview + keyframe thumbnail
                                    dragAccumX += dragAmount.x
                                    val deltaMs = (dragAccumX * 140f).toLong()
                                    val targetMs = (exoPlayer.currentPosition + deltaMs).coerceIn(0L, durationMs)
                                    scrubPreviewPosMs = targetMs
                                    val deltaSec = (deltaMs / 1000L).toInt()
                                    val sign = if (deltaSec >= 0) "+" else ""
                                    gestureBanner = "快进/退 ${sign}${deltaSec}s (${formatTime(targetMs)})"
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

        // Translucent Gesture HUD Pill + Seek Keyframe Thumbnail
        if (gestureBanner != null && !isMiniWindow) {
            Surface(
                color = Color.Black.copy(alpha = 0.78f),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    previewThumbBitmap?.let { thumb ->
                        Image(
                            bitmap = thumb.asImageBitmap(),
                            contentDescription = "关键帧预览",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(width = 160.dp, height = 90.dp)
                                .clip(RoundedCornerShape(8.dp))
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                    Text(
                        text = gestureBanner.orEmpty(),
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        val suppressStatusOverlay = isMiniWindow ||
            (activity?.isInPictureInPictureMode == true) ||
            settingsOpen ||
            !isActivityResumed ||
            isKeyguardLocked

        if (showBufferingIndicator && playbackError == null && gestureBanner == null && !suppressStatusOverlay) {
            Surface(
                color = Color.Black.copy(alpha = 0.76f),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    androidx.compose.material3.CircularProgressIndicator(
                        color = Color(0xFF4BE3D4),
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "正在缓冲…",
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        }

        val activePlaybackError = playbackError
        if (activePlaybackError != null && !suppressStatusOverlay) {
            Surface(
                color = Color.Black.copy(alpha = 0.84f),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp)
                ) {
                    Text(
                        text = activePlaybackError.first,
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = activePlaybackError.second,
                        color = Color.White.copy(alpha = 0.85f),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                    Spacer(Modifier.height(14.dp))
                    androidx.compose.material3.Button(
                        onClick = { retryPlayback() },
                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF4BE3D4),
                            contentColor = Color.Black
                        )
                    ) {
                        Text(
                            text = "重试",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        // Sleek Translucent Top & Bottom Video Controls (strictly hidden in PiP / mini-window mode)
        AnimatedVisibility(
            visible = showControls && !isMiniWindow && !settingsOpen,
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
                                remoteEncryptedStreamSpec != null -> "加密流媒体 · 防截屏保护"
                                !remoteStreamUrl.isNullOrBlank() && remoteStreamHeaders.isNotEmpty() -> "局域网直连 · 进度同步"
                                !remoteStreamUrl.isNullOrBlank() -> "局域网实时流式预览（不保存本地）· 支持进度拖拽"
                                item.isPrivate -> "AES-256-GCM 零落盘流式硬解"
                                else -> "Media3 硬件加速播放 · 长按 2x 倍速"
                            },
                            color = Color.White.copy(alpha = 0.72f),
                            style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(Modifier.widthIn(max = (cfg.screenWidthDp * 0.55f).dp)
                        .horizontalScroll(rememberScrollState())) {
                    IconButton(onClick = { showTracksSheet = true }) {
                        Icon(Icons.Rounded.Audiotrack, "音轨与字幕", tint = Color.White)
                    }
                    if (!item.isPrivate && persistLocalProgress && remoteStreamUrl.isNullOrBlank() &&
                        remoteEncryptedStreamSpec == null
                    ) {
                        IconButton(enabled = !clipping, onClick = {
                            val surface = videoSurface ?: return@IconButton
                            val timestamp = exoPlayer.currentPosition.coerceAtLeast(0L)
                            clipping = true
                            scope.launch {
                                try {
                                    val frame = captureVideoFrame(surface)
                                    try {
                                        withContext(Dispatchers.IO) {
                                            val current = database.libraryDao().getById(item.id)
                                            check(current != null && !current.isPrivate)
                                            saveVideoClipping(context, database.bookmarkDao(), current, timestamp, frame)
                                        }
                                    } finally {
                                        frame.recycle()
                                    }
                                    Toast.makeText(context, "截图已保存到笔记中心", Toast.LENGTH_SHORT).show()
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    Toast.makeText(context, "无法保存视频截图", Toast.LENGTH_SHORT).show()
                                } finally {
                                    clipping = false
                                }
                            }
                        }) { Icon(Icons.Rounded.PhotoCamera, "保存当前画面到笔记中心", tint = Color.White) }
                    }
                    IconButton(onClick = {
                        abLoop = when {
                            abLoop.pointA == null -> AbLoopState(pointA = currentPosMs)
                            abLoop.pointB == null -> {
                                val a = abLoop.pointA ?: 0L
                                if (currentPosMs > a + 500L) AbLoopState(a, currentPosMs) else AbLoopState()
                            }
                            else -> AbLoopState()
                        }
                        val msg = when {
                            abLoop.pointA != null && abLoop.pointB == null -> "AB循环：已设起点 A (${formatTime(abLoop.pointA!!)})"
                            abLoop.isActive -> "AB循环：开启 (${formatTime(abLoop.pointA!!)} ~ ${formatTime(abLoop.pointB!!)})"
                            else -> "已关闭 AB 循环"
                        }
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }) {
                        Icon(
                            Icons.Rounded.Repeat,
                            "AB 循环复读",
                            tint = if (abLoop.pointA != null) Color(0xFF4BE3D4) else Color.White
                        )
                    }
                    IconButton(onClick = { backgroundAudioEnabled = !backgroundAudioEnabled }) {
                        Icon(
                            Icons.Rounded.Headphones,
                            "后台听音",
                            tint = if (backgroundAudioEnabled) Color(0xFF4BE3D4) else Color.White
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
                                    .apply { pipBounds?.let { setSourceRectHint(it) } }
                                    .setAspectRatio(ratio)
                                    .build()
                                act.enterPictureInPictureMode(params)
                            }.getOrDefault(false)
                        }.let { entered ->
                            if (entered != true) showControls = true
                        }
                    }) {
                        Icon(Icons.Rounded.PictureInPictureAlt, "画中画", tint = Color.White)
                    }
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
        if (settingsOpen) {
            var trackTab by remember { mutableIntStateOf(0) }
            val audioTracks = remember(currentTracks) { VideoPlayerHelpers.extractTracks(currentTracks, C.TRACK_TYPE_AUDIO) }
            val subTracks = remember(currentTracks) { VideoPlayerHelpers.extractTracks(currentTracks, C.TRACK_TYPE_TEXT) }
            Surface(
                modifier = if (sidePanel) Modifier.align(Alignment.CenterEnd).width(panelWidth).fillMaxSize()
                    else Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(panelHeight),
                tonalElevation = 4.dp
            ) {
                Column(Modifier.navigationBarsPadding()
                    .then(if (sidePanel) Modifier.statusBarsPadding() else Modifier)
                    .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("音轨与字幕", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = { showTracksSheet = false }) { Text("完成") }
                    }
                        TabRow(selectedTabIndex = trackTab) {
                            Tab(selected = trackTab == 0, onClick = { trackTab = 0 }, text = { Text("音轨(${audioTracks.size})") })
                            Tab(selected = trackTab == 1, onClick = { trackTab = 1 }, text = { Text("内嵌字幕(${subTracks.size})") })
                            Tab(selected = trackTab == 2, onClick = { trackTab = 2 }, text = { Text("字幕样式") })
                        }
                        when (trackTab) {
                            0 -> LazyColumn(modifier = Modifier.height(200.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (audioTracks.isEmpty()) item { Text("当前视频未检测到多音轨") }
                                items(audioTracks) { tr ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = if (tr.isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else Color.Transparent,
                                        border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                val group = currentTracks.groups.getOrNull(tr.groupIndex)?.mediaTrackGroup ?: return@clickable
                                                exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                                    .buildUpon()
                                                    .setOverrideForType(TrackSelectionOverride(group, tr.trackIndex))
                                                    .build()
                                                showTracksSheet = false
                                            }
                                    ) {
                                        Text(tr.label, modifier = Modifier.padding(10.dp))
                                    }
                                }
                            }
                            1 -> LazyColumn(modifier = Modifier.height(200.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                item {
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier.fillMaxWidth().clickable {
                                            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                                .buildUpon()
                                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                                .build()
                                            showTracksSheet = false
                                        }
                                    ) { Text("关闭字幕", modifier = Modifier.padding(10.dp)) }
                                }
                                items(subTracks) { tr ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = if (tr.isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else Color.Transparent,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                val group = currentTracks.groups.getOrNull(tr.groupIndex)?.mediaTrackGroup ?: return@clickable
                                                exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                                    .buildUpon()
                                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                                    .setOverrideForType(TrackSelectionOverride(group, tr.trackIndex))
                                                    .build()
                                                showTracksSheet = false
                                            }
                                    ) {
                                        Text(tr.label, modifier = Modifier.padding(10.dp))
                                    }
                                }
                            }
                            else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("字号：${subtitleStyle.fontSizeSp.toInt()}sp")
                                Slider(
                                    value = subtitleStyle.fontSizeSp,
                                    onValueChange = { subtitleStyle = subtitleStyle.copy(fontSizeSp = it) },
                                    valueRange = 12f..32f
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf("白色", "亮黄", "青色").forEachIndexed { idx, lbl ->
                                        FilterChip(
                                            selected = subtitleStyle.colorIndex == idx,
                                            onClick = { subtitleStyle = subtitleStyle.copy(colorIndex = idx) },
                                            label = { Text(lbl) }
                                        )
                                    }
                                }
                                if (rawSubtitleVtt != null) {
                                    Text("外挂字幕延迟：${subtitleStyle.delayMs} ms")
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(onClick = {
                                            val next = subtitleStyle.delayMs - 500L
                                            subtitleStyle = subtitleStyle.copy(delayMs = next)
                                            applyDelayAndReloadSubtitle(rawSubtitleVtt!!, next)
                                        }) { Text("-0.5s") }
                                        TextButton(onClick = {
                                            subtitleStyle = subtitleStyle.copy(delayMs = 0L)
                                            applyDelayAndReloadSubtitle(rawSubtitleVtt!!, 0L)
                                        }) { Text("归零") }
                                        TextButton(onClick = {
                                            val next = subtitleStyle.delayMs + 500L
                                            subtitleStyle = subtitleStyle.copy(delayMs = next)
                                            applyDelayAndReloadSubtitle(rawSubtitleVtt!!, next)
                                        }) { Text("+0.5s") }
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("切后台继续听音频")
                                    Switch(checked = backgroundAudioEnabled, onCheckedChange = { backgroundAudioEnabled = it })
                                }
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
    return if (h > 0) String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s) else String.format(java.util.Locale.ROOT, "%02d:%02d", m, s)
}
