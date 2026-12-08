package com.myreader.feature.tablet

import android.view.KeyEvent
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal enum class ReaderCommand { NEXT, PREVIOUS, LEFT, RIGHT, SEARCH, ZOOM_IN, ZOOM_OUT, BOOKMARK, TOOLBAR, ESCAPE }

@Composable
internal fun Modifier.readerKeys(handle: (ReaderCommand) -> Boolean): Modifier {
    val consumedKeys = remember { mutableSetOf<Int>() }
    return onPreviewKeyEvent { event ->
        val key = event.nativeKeyEvent
        if (key.action != KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent consumedKeys.remove(key.keyCode)
        val command = when {
            key.isCtrlPressed && key.keyCode == KeyEvent.KEYCODE_F -> ReaderCommand.SEARCH
            key.isCtrlPressed || key.isAltPressed || key.isMetaPressed -> null
            else -> when (key.keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE,
                KeyEvent.KEYCODE_DPAD_DOWN -> ReaderCommand.NEXT
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_UP -> ReaderCommand.PREVIOUS
                KeyEvent.KEYCODE_DPAD_LEFT -> ReaderCommand.LEFT
                KeyEvent.KEYCODE_DPAD_RIGHT -> ReaderCommand.RIGHT
                KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_NUMPAD_ADD -> ReaderCommand.ZOOM_IN
                KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> ReaderCommand.ZOOM_OUT
                KeyEvent.KEYCODE_B -> ReaderCommand.BOOKMARK
                KeyEvent.KEYCODE_T -> ReaderCommand.TOOLBAR
                KeyEvent.KEYCODE_ESCAPE -> ReaderCommand.ESCAPE
                else -> null
            }
        } ?: return@onPreviewKeyEvent false

        if (key.repeatCount > 0 && (command == ReaderCommand.BOOKMARK || command == ReaderCommand.SEARCH ||
                command == ReaderCommand.TOOLBAR || command == ReaderCommand.ESCAPE)
        ) return@onPreviewKeyEvent key.keyCode in consumedKeys

        val consumed = handle(command)
        if (consumed) consumedKeys.add(key.keyCode) else consumedKeys.remove(key.keyCode)
        consumed
    }
}

@Composable
internal fun Modifier.readerWheelZoom(ctrlRequired: Boolean = false, zoom: (Float) -> Boolean): Modifier {
    val currentZoom by rememberUpdatedState(zoom)
    return pointerInput(ctrlRequired) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type != PointerEventType.Scroll || (ctrlRequired && !event.keyboardModifiers.isCtrlPressed)) continue
                val mouse = event.changes.firstOrNull { it.type == PointerType.Mouse && !it.isConsumed } ?: continue
                val delta = mouse.scrollDelta.y
                if (abs(delta) > 0f && currentZoom(if (delta < 0f) 1.15f else 1f / 1.15f)) mouse.consume()
            }
        }
    }
}

internal fun Modifier.rejectReaderPalm(enabled: Boolean): Modifier = if (!enabled) this else pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            // A palm can reach the glass before the pen tip.
            event.changes.filter { it.type == PointerType.Touch }.forEach { it.consume() }
        }
    }
}

private fun assetBounds(size: Size, aspect: Float?, crop: Boolean): Rect {
    if (aspect == null || !aspect.isFinite() || aspect <= 0f) return Rect(Offset.Zero, size)
    val fitWidth = size.width / aspect
    val height = if (crop) max(fitWidth, size.height) else min(fitWidth, size.height)
    val width = height * aspect
    val x = (size.width - width) / 2
    val y = (size.height - height) / 2
    return Rect(x, y, x + width, y + height)
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun Modifier.readerInk(
    notes: TabletNotes,
    position: Long,
    enabled: Boolean,
    aspect: Float? = null,
    crop: Boolean = false,
    anchor: String = ""
): Modifier {
    val stored = notes.inkAt(position)[anchor].orEmpty()
    if (!enabled && stored.isEmpty()) return this
    val draft = remember(notes, position, enabled, anchor, aspect, crop) { mutableStateListOf<Offset>() }
    val input = if (!enabled) Modifier else Modifier.pointerInput(notes, position, anchor, aspect, crop, draft) {
        awaitEachGesture {
            var pen: PointerInputChange?
            val bounds = assetBounds(Size(size.width.toFloat(), size.height.toFloat()), aspect, crop)
            if (bounds.width <= 0 || bounds.height <= 0) return@awaitEachGesture
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                pen = event.changes.firstOrNull {
                    it.type == PointerType.Stylus && it.pressed && !it.previousPressed &&
                        !it.isConsumed && bounds.contains(it.position)
                }
            } while (pen == null && event.changes.any { it.pressed })
            val down = pen ?: return@awaitEachGesture
            val id = down.id
            fun append(point: Offset) {
                val normalized = Offset(
                    ((point.x - bounds.left) / bounds.width).coerceIn(0f, 1f),
                    ((point.y - bounds.top) / bounds.height).coerceIn(0f, 1f)
                )
                if (draft.lastOrNull() == normalized) return
                if (draft.size == MAX_INK_POINTS) {
                    val reduced = draft.filterIndexed { index, _ -> index % 2 == 0 }
                    draft.clear()
                    draft.addAll(reduced)
                }
                draft.add(normalized)
            }
            try {
                down.consume()
                append(down.position)
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == id } ?: break
                    if (change.isConsumed || bounds != assetBounds(
                            Size(size.width.toFloat(), size.height.toFloat()), aspect, crop
                        )
                    ) break
                    change.historical.forEach { append(it.position) }
                    append(change.position)
                    change.consume()
                    if (!change.pressed) {
                        notes.addInk(position, anchor, draft.toList())
                        break
                    }
                }
            } finally {
                draft.clear()
            }
        }
    }
    return then(input).drawWithCache {
        val bounds = assetBounds(size, aspect, crop)
        fun map(point: Offset) = Offset(bounds.left + point.x * bounds.width, bounds.top + point.y * bounds.height)
        fun path(points: List<Offset>) = Path().apply {
            val start = map(points.first())
            moveTo(start.x, start.y)
            points.drop(1).forEach { point ->
                val mapped = map(point)
                lineTo(mapped.x, mapped.y)
            }
        }
        val committed = stored.map { points -> points.first().let(::map) to path(points) }
        val ink = Color(0xFF1677FF)
        val width = (min(bounds.width, bounds.height) * 0.004f).coerceAtLeast(1f)
        val style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)
        onDrawWithContent {
            drawContent()
            clipRect(
                left = max(0f, bounds.left), top = max(0f, bounds.top),
                right = min(size.width, bounds.right), bottom = min(size.height, bounds.bottom)
            ) {
                committed.forEach { (start, line) ->
                    drawCircle(ink, width / 2, start)
                    drawPath(line, ink, style = style)
                }
                if (draft.isNotEmpty()) {
                    drawCircle(ink, width / 2, map(draft.first()))
                    drawPath(path(draft), ink, style = style)
                }
            }
        }
    }
}
