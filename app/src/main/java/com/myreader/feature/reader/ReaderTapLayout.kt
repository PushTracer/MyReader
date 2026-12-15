package com.myreader.feature.reader

import android.app.ActivityManager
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

internal data class ReaderChromeOptions(val compact: Boolean = false, val lowMemory: Boolean = false)

internal fun readerMayPrefetch(options: ReaderChromeOptions, lowRamDevice: Boolean): Boolean =
    !options.lowMemory && !lowRamDevice

@Composable
internal fun rememberReaderChrome(): Pair<ReaderChromeOptions, (ReaderChromeOptions) -> Unit> {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("myreader_touch_controls", Context.MODE_PRIVATE) }
    var chrome by remember(prefs) { mutableStateOf(ReaderChromeOptions(
        compact = prefs.getBoolean("compact_tools", false), lowMemory = prefs.getBoolean("low_ram", false))) }
    return chrome to { changed ->
        chrome = changed
        prefs.edit().putBoolean("compact_tools", changed.compact).putBoolean("low_ram", changed.lowMemory).apply()
    }
}

@Composable
internal fun rememberReaderLookAhead(options: ReaderChromeOptions): Boolean {
    val context = LocalContext.current
    val lowRam = remember(context) {
        runCatching { context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true }.getOrDefault(false)
    }
    return readerMayPrefetch(options, lowRam)
}

@Composable
internal fun ReaderTapPicker(
    layout: ReaderTapLayout,
    onChange: (ReaderTapLayout) -> Unit,
    chrome: ReaderChromeOptions,
    onChangeChrome: (ReaderChromeOptions) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }) { Text("触控 · ${layout.label}") }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text(if (chrome.compact) "显示完整工具栏" else "使用精简工具栏") },
                onClick = { expanded = false; onChangeChrome(chrome.copy(compact = !chrome.compact)) })
            DropdownMenuItem(text = { Text(if (chrome.lowMemory) "恢复正常预读" else "省内存：不预读图片或 PDF 页") },
                onClick = { expanded = false; onChangeChrome(chrome.copy(lowMemory = !chrome.lowMemory)) })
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
