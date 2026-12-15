package com.myreader.feature.reader

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

internal enum class ReaderTapLayout(val label: String) {
    CLASSIC("两侧翻页"), LEFT_HAND("左手触控"), RIGHT_HAND("右手触控"), ONLY_CONTROLS("仅显示工具栏")
}

internal enum class ReaderTapAction { PREVIOUS, NEXT, CONTROLS }

internal fun readerTapAction(
    layout: ReaderTapLayout, x: Float, y: Float, rtl: Boolean = false, edge: Float = 0.35f
): ReaderTapAction {
    return when (layout) {
        ReaderTapLayout.ONLY_CONTROLS -> ReaderTapAction.CONTROLS
        ReaderTapLayout.CLASSIC -> when {
            x < edge -> if (rtl) ReaderTapAction.NEXT else ReaderTapAction.PREVIOUS
            x > 1f - edge -> if (rtl) ReaderTapAction.PREVIOUS else ReaderTapAction.NEXT
            else -> ReaderTapAction.CONTROLS
        }
        ReaderTapLayout.LEFT_HAND, ReaderTapLayout.RIGHT_HAND -> {
            val nearThumb = if (layout == ReaderTapLayout.LEFT_HAND) x <= 0.58f else x >= 0.42f
            when {
                !nearThumb -> ReaderTapAction.CONTROLS
                y < 0.40f -> ReaderTapAction.PREVIOUS
                y > 0.60f -> ReaderTapAction.NEXT
                else -> ReaderTapAction.CONTROLS
            }
        }
    }
}

@Composable
internal fun rememberReaderTapLayout(): Pair<ReaderTapLayout, (ReaderTapLayout) -> Unit> {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("myreader_touch_controls", Context.MODE_PRIVATE) }
    var current by remember(prefs) {
        mutableStateOf(runCatching { ReaderTapLayout.valueOf(prefs.getString("tap", "").orEmpty()) }
            .getOrDefault(ReaderTapLayout.CLASSIC))
    }
    return current to { option ->
        current = option
        prefs.edit().putString("tap", option.name).apply()
    }
}

@Composable
internal fun ReaderTapPicker(layout: ReaderTapLayout, onChange: (ReaderTapLayout) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }) { Text("触控 · ${layout.label}") }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            ReaderTapLayout.entries.forEach { candidate ->
                val help = when (candidate) {
                    ReaderTapLayout.LEFT_HAND, ReaderTapLayout.RIGHT_HAND -> "同侧下半部前进、上半部返回"
                    ReaderTapLayout.CLASSIC -> "两侧翻页，中间打开工具栏"
                    ReaderTapLayout.ONLY_CONTROLS -> "点按只切换工具栏，仍可滑动或用按键"
                }
                DropdownMenuItem(text = { Text("${candidate.label} · $help") },
                    onClick = { expanded = false; onChange(candidate) })
            }
        }
    }
}
