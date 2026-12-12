package com.myreader.feature.audio

import android.net.Uri
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.myreader.core.effects.SkinBackgroundScaffold
import com.myreader.core.skin.LocalSkinConfig
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.MyReaderDatabase
import com.myreader.feature.reader.AudioNotificationState
import com.myreader.feature.reader.AudioPlaybackBridge
import com.myreader.feature.reader.AudioPlaybackCallbacks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.abs

private val AudioSpeeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)

@OptIn(UnstableApi::class)
@Composable
fun AudiobookPlayerScreen(
    item: LibraryItemEntity,
    resolvedFile: File,
    database: MyReaderDatabase,
    remoteStreamUrl: String? = null,
    remoteStreamHeaders: Map<String, String> = emptyMap(),
    onRemoteProgressUpdate: ((position: Long, total: Long, progress: Float) -> Unit)? = null,
    documentUri: Uri? = null,
    persistLocalProgress: Boolean = true,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val skin = LocalSkinConfig.current

    var metadata by remember(item.id) {
        mutableStateOf(
            AudiobookMetadata(
                title = item.title,
                artist = "有声书",
                durationMs = item.totalUnits.coerceAtLeast(1L),
                coverBitmap = null,
                chapters = emptyList()
            )
        )
    }

    LaunchedEffect(item.id, resolvedFile.absolutePath, documentUri) {
        if (remoteStreamUrl.isNullOrBlank()) {
            metadata = AudiobookEngine.inspect(
                context = context,
                file = resolvedFile.takeIf { it.isFile },
                uri = documentUri,
                fallbackTitle = item.title
            )
        }
    }

    var isPlaying by remember { mutableStateOf(true) }
    var currentPosMs by remember { mutableLongStateOf(item.lastPosition) }
    var durationMs by remember { mutableLongStateOf(item.totalUnits.coerceAtLeast(1L)) }
    var speedIdx by remember { mutableIntStateOf(2) } // 1.0x
    var sleepMinutesLeft by remember { mutableIntStateOf(0) }
    var showSleepDialog by remember { mutableStateOf(false) }

    fun flushProgressAsync(pos: Long, dur: Long) {
        if (dur <= 500L) return
        val prog = (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
        if (persistLocalProgress) CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                database.libraryDao().updateProgress(item.id, pos, dur, prog)
            }
        }
        onRemoteProgressUpdate?.invoke(pos, dur, prog)
    }

    val exoPlayer = remember(item.id, resolvedFile.absolutePath, remoteStreamUrl, documentUri) {
        ExoPlayer.Builder(context).build().apply {
            val uri = when {
                !remoteStreamUrl.isNullOrBlank() -> Uri.parse(remoteStreamUrl)
                documentUri != null -> documentUri
                else -> Uri.fromFile(resolvedFile)
            }
            if (!remoteStreamUrl.isNullOrBlank() && remoteStreamHeaders.isNotEmpty()) {
                val factory = DefaultHttpDataSource.Factory().setDefaultRequestProperties(remoteStreamHeaders)
                setMediaSource(ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(uri)))
            } else {
                setMediaItem(MediaItem.fromUri(uri))
            }
            prepare()
            setPlaybackSpeed(AudioSpeeds[speedIdx])
            if (item.lastPosition > 1000L) seekTo(item.lastPosition)
            playWhenReady = true
        }
    }

    fun syncNotification(playing: Boolean) {
        AudioPlaybackBridge.startOrUpdate(
            context,
            AudioNotificationState(
                title = metadata.title.ifBlank { item.title },
                subtitle = metadata.artist,
                isPlaying = playing,
                positionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                durationMs = durationMs,
                cover = metadata.coverBitmap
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

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                syncNotification(playing)
                if (!playing) {
                    val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
                    val dur = exoPlayer.duration.takeIf { it > 500L } ?: durationMs
                    flushProgressAsync(pos, dur)
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
            val dur = exoPlayer.duration.takeIf { it > 500L } ?: durationMs.coerceAtLeast(1L)
            flushProgressAsync(pos, dur)
            AudioPlaybackBridge.stop(context)
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    LaunchedEffect(metadata) {
        if (metadata.durationMs > durationMs) durationMs = metadata.durationMs
        syncNotification(exoPlayer.isPlaying)
    }

    LaunchedEffect(exoPlayer) {
        var lastSavedPos = -1L
        var lastSavedAt = 0L
        while (true) {
            currentPosMs = exoPlayer.currentPosition.coerceAtLeast(0L)
            val dur = exoPlayer.duration
            if (dur > 0L) durationMs = dur
            val now = System.currentTimeMillis()
            if (durationMs > 500L && now - lastSavedAt >= 6000L && (lastSavedPos < 0L || abs(currentPosMs - lastSavedPos) >= 1000L)) {
                lastSavedAt = now
                lastSavedPos = currentPosMs
                flushProgressAsync(currentPosMs, durationMs)
            }
            delay(500L)
        }
    }

    LaunchedEffect(sleepMinutesLeft) {
        if (sleepMinutesLeft > 0) {
            delay(60_000L)
            val next = sleepMinutesLeft - 1
            sleepMinutesLeft = next
            if (next == 0) {
                exoPlayer.pause()
                Toast.makeText(context, "睡眠定时结束，已自动暂停", Toast.LENGTH_SHORT).show()
            }
        }
    }

    SkinBackgroundScaffold(skin = skin, isReadingSurface = true) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回")
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(metadata.title.ifBlank { item.title }, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(metadata.artist, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { showSleepDialog = true }) {
                    Icon(
                        Icons.Rounded.Bedtime,
                        "定时关闭",
                        tint = if (sleepMinutesLeft > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.size(196.dp)
            ) {
                val art = metadata.coverBitmap
                if (art != null) {
                    Image(
                        bitmap = art.asImageBitmap(),
                        contentDescription = metadata.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Headphones, null, modifier = Modifier.size(72.dp), tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }

            Spacer(Modifier.height(18.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(formatAudioTime(currentPosMs), style = MaterialTheme.typography.labelSmall)
                Slider(
                    value = currentPosMs.toFloat().coerceIn(0f, durationMs.toFloat()),
                    onValueChange = { exoPlayer.seekTo(it.toLong()) },
                    valueRange = 0f..durationMs.toFloat().coerceAtLeast(1f),
                    modifier = Modifier.weight(1f)
                )
                Text(formatAudioTime(durationMs), style = MaterialTheme.typography.labelSmall)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    onClick = {
                        speedIdx = (speedIdx + 1) % AudioSpeeds.size
                        exoPlayer.setPlaybackSpeed(AudioSpeeds[speedIdx])
                    },
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                ) {
                    Row(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Speed, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("${AudioSpeeds[speedIdx]}x", style = MaterialTheme.typography.labelLarge)
                    }
                }

                IconButton(onClick = { exoPlayer.seekTo((exoPlayer.currentPosition - 15_000L).coerceAtLeast(0L)) }) {
                    Icon(Icons.Rounded.Replay10, "后退15秒", modifier = Modifier.size(30.dp))
                }

                Surface(
                    onClick = { if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play() },
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(62.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = "播放或暂停",
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                }

                IconButton(onClick = { exoPlayer.seekTo((exoPlayer.currentPosition + 15_000L).coerceAtMost(durationMs)) }) {
                    Icon(Icons.Rounded.Forward10, "快进15秒", modifier = Modifier.size(30.dp))
                }

                Text(
                    text = if (sleepMinutesLeft > 0) "${sleepMinutesLeft}m" else "定时",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { showSleepDialog = true }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }

            Spacer(Modifier.height(14.dp))

            if (metadata.chapters.isNotEmpty()) {
                Text(
                    "章节目录 (${metadata.chapters.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.align(Alignment.Start)
                )
                Spacer(Modifier.height(6.dp))
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(metadata.chapters, key = { it.index }) { ch ->
                        val active = currentPosMs >= ch.startMs &&
                            (metadata.chapters.getOrNull(ch.index + 1)?.startMs?.let { currentPosMs < it } ?: true)
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    exoPlayer.seekTo(ch.startMs)
                                    if (!exoPlayer.isPlaying) exoPlayer.play()
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = ch.title,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(formatAudioTime(ch.startMs), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            } else {
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Text(
                        "支持后台熄屏播放与锁屏控制栏操作",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        if (showSleepDialog) {
            AlertDialog(
                onDismissRequest = { showSleepDialog = false },
                title = { Text("睡眠定时关闭") },
                text = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(0 to "关闭", 15 to "15分", 30 to "30分", 60 to "60分").forEach { (min, lbl) ->
                            FilterChip(
                                selected = sleepMinutesLeft == min,
                                onClick = { sleepMinutesLeft = min; showSleepDialog = false },
                                label = { Text(lbl) }
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showSleepDialog = false }) { Text("完成") }
                }
            )
        }
    }
}

private fun formatAudioTime(ms: Long): String {
    val sec = (ms / 1000L).coerceAtLeast(0L)
    val h = sec / 3600L
    val m = (sec % 3600L) / 60L
    val s = sec % 60L
    return if (h > 0L) String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s) else String.format(java.util.Locale.ROOT, "%02d:%02d", m, s)
}
