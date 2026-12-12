package com.myreader.core.lan

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.myreader.core.storage.LocalLibraryManager
import java.io.File
import kotlinx.coroutines.*

internal data class PreviewStatus(val title: String, val done: Long, val total: Long, val error: String? = null)

internal class PreviewController(private val scope: CoroutineScope) {
    private var job: Job? = null
    private var generation = 0
    var status by mutableStateOf<PreviewStatus?>(null)
        private set
    var retry: (() -> Unit)? = null
        private set

    fun cancel() {
        generation++
        job?.cancel()
        job = null
        status = null
        retry = null
    }

    fun start(
        title: String, size: Long,
        load: suspend ((File) -> Unit, (Long, Long) -> Unit) -> Result<File>,
        open: (File) -> Unit
    ) {
        cancel()
        val token = generation
        status = PreviewStatus(title, 0, size)
        job = scope.launch {
            var owned: File? = null
            try {
                val file = load({ owned = it }) { done, total ->
                    launch(Dispatchers.Main.immediate) {
                        if (generation == token && status?.error == null && status != null)
                            status = PreviewStatus(title, done, total)
                    }
                }.getOrThrow()
                ensureActive()
                if (generation != token) return@launch
                status = null
                open(file)
                owned = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == token) {
                    status = PreviewStatus(title, 0, size, lanFailure(e))
                    retry = { start(title, size, load, open) }
                }
            } finally {
                owned?.let { file -> withContext(NonCancellable + Dispatchers.IO) { file.delete() } }
            }
        }
    }
}

internal fun lanFailure(e: Throwable): String = when (e) {
    is java.net.SocketTimeoutException -> "连接超时，请检查共享是否开启、设备是否在同一可互访的网络"
    is java.net.ConnectException -> "无法连接，请检查对端地址、端口和共享开关"
    is java.net.UnknownHostException -> "无法解析设备地址，请检查输入"
    is java.io.FileNotFoundException -> "无法打开缓存文件，请检查剩余空间后重试"
    else -> e.message?.takeIf { !it.startsWith("/") }?.take(120) ?: "传输中断，请检查剩余空间和网络后重试"
}

@Composable
internal fun PreviewBar(controller: PreviewController) {
    val state = controller.status ?: return
    BackHandler { controller.cancel() }
    Surface(tonalElevation = 5.dp) {
        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(state.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                if (state.error != null) {
                    Text(state.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                } else {
                    if (state.total > 0) LinearProgressIndicator(
                        progress = { (state.done.toFloat() / state.total).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    ) else LinearProgressIndicator(Modifier.fillMaxWidth())
                    val total = if (state.total > 0) " / " + LocalLibraryManager.formatBytes(state.total) else ""
                    Text("临时缓存  " + LocalLibraryManager.formatBytes(state.done) + total + "  ·  退出清除",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            controller.retry?.let { TextButton(onClick = it) { Text("重试") } }
            TextButton(onClick = controller::cancel) { Text(if (state.error != null) "关闭" else "取消") }
        }
    }
}
