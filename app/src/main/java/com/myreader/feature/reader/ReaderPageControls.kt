package com.myreader.feature.reader

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

// Keep the latest value during fast scrolling, including the last change before leaving.
internal suspend fun <T : Any> trackReaderPosition(read: () -> T?, save: suspend (T) -> Unit) {
    var saved: T? = null
    suspend fun persist(value: T?) {
        if (value != null && value != saved) {
            try {
                save(value)
                saved = value
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // A failed write must not terminate the reader. Retry on the next change or exit.
            }
        }
    }
    try {
        snapshotFlow(read).conflate().collect { value ->
            persist(value)
            delay(450)
        }
    } finally {
        withContext(NonCancellable) { persist(read()) }
    }
}

@Composable
internal fun PageProgressEffect(
    id: String,
    total: Int,
    database: MyReaderDatabase,
    persistLocal: Boolean,
    onRemote: ((Long, Long, Float) -> Unit)?,
    page: () -> Int
) {
    val remote by androidx.compose.runtime.key(id) { rememberUpdatedState(onRemote) }
    LaunchedEffect(id, total, database, persistLocal) {
        if (total <= 0) return@LaunchedEffect
        trackReaderPosition({ page().coerceIn(0, total - 1) }) { index ->
            val progress = (index + 1).toFloat() / total
            if (persistLocal) database.libraryDao().updateProgress(id, index.toLong(), total.toLong(), progress)
            remote?.invoke(index.toLong(), total.toLong(), progress)
        }
    }
}

@Composable
internal fun TrackPageList(state: LazyListState, total: Int, initialPage: Int, onPage: (Int) -> Unit) {
    LaunchedEffect(state, total) {
        if (total <= 0) return@LaunchedEffect
        state.scrollToItem(initialPage.coerceIn(0, total - 1))
        snapshotFlow {
            // A short final page cannot always be scrolled to the top of the viewport.
            if (!state.canScrollForward && state.canScrollBackward) total - 1
            else state.firstVisibleItemIndex.coerceIn(0, total - 1)
        }.collect { onPage(it) }
    }
}

internal class PageRenderState(val index: Int) {
    var bitmap by mutableStateOf<Bitmap?>(null)
    var failed by mutableStateOf(false)
    var attempt by mutableIntStateOf(0)
}

@Composable
internal fun rememberPageRender(
    engine: Any, index: Int, width: Int, crop: Boolean,
    render: suspend (Int, Int, Boolean) -> Bitmap?
): PageRenderState {
    val state = remember(engine, index, width, crop) { PageRenderState(index) }
    LaunchedEffect(state, state.attempt) {
        state.failed = false
        state.bitmap = try {
            render(index, width, crop)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
        state.failed = state.bitmap == null
    }
    return state
}

@Composable
internal fun PagePlaceholder(state: PageRenderState, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        if (state.failed) {
            Surface(shape = MaterialTheme.shapes.medium) {
                Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("第 ${state.index + 1} 页加载失败")
                    TextButton(onClick = { state.attempt++ }) { Text("重试") }
                }
            }
        } else CircularProgressIndicator()
    }
}

@Composable
internal fun PageNavigator(current: Int, total: Int, unit: String = "页", onJump: (Int) -> Unit) {
    if (total < 2) return
    var preview by remember(total) { mutableStateOf<Float?>(null) }
    var input by remember(total) { mutableStateOf<String?>(null) }
    val value = preview ?: current.coerceIn(0, total - 1).toFloat()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { input = "" }) { Text("第 ${value.roundToInt() + 1} $unit") }
        Slider(
            value = value,
            onValueChange = { preview = it },
            onValueChangeFinished = {
                preview?.let { onJump(it.roundToInt().coerceIn(0, total - 1)) }
                preview = null
            },
            valueRange = 0f..(total - 1).toFloat(),
            modifier = Modifier.weight(1f)
        )
        Text("$total", style = MaterialTheme.typography.labelLarge)
    }
    val text = input ?: return
    val target = text.toIntOrNull()?.takeIf { it in 1..total }
    fun confirm() {
        if (target != null) {
            input = null
            onJump(target - 1)
        }
    }
    AlertDialog(
        onDismissRequest = { input = null },
        title = { Text("跳转到指定$unit") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { input = it.filter(Char::isDigit).take(10) },
                label = { Text("1 – $total") },
                isError = text.isNotEmpty() && target == null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { confirm() })
            )
        },
        confirmButton = { Button(enabled = target != null, onClick = ::confirm) { Text("跳转") } },
        dismissButton = { TextButton(onClick = { input = null }) { Text("取消") } }
    )
}
