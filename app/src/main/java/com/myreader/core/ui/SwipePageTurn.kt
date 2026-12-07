package com.myreader.core.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure-Kotlin helper shared across PDF, Novel, Image, and PPTX readers for
 * high-refresh-rate horizontal swipe page-turning.
 */
object SwipePageTurnLogic {

    /**
     * Resolves whether a completed horizontal drag should advance (+1), rewind (-1), or snap back (0).
     *
     * @param totalDragPx Signed horizontal drag distance in pixels (negative = finger moved left).
     * @param velocityPxPerSec Signed horizontal release velocity in px/sec.
     * @param containerWidthPx Width of the viewport in pixels.
     * @param rtl True for right-to-left manga mode (reverses swipe direction).
     */
    fun resolveSwipeAction(
        totalDragPx: Float,
        velocityPxPerSec: Float,
        containerWidthPx: Float,
        rtl: Boolean = false
    ): Int {
        val width = containerWidthPx.coerceAtLeast(320f)
        val distanceThreshold = (width * 0.13f).coerceIn(64f, 140f)
        val velocityThreshold = 580f
        val minFlingDistance = 36f

        val rawDirection = when {
            totalDragPx <= -distanceThreshold -> 1
            totalDragPx >= distanceThreshold -> -1
            velocityPxPerSec <= -velocityThreshold && totalDragPx <= -minFlingDistance -> 1
            velocityPxPerSec >= velocityThreshold && totalDragPx >= minFlingDistance -> -1
            else -> 0
        }
        return if (rtl) -rawDirection else rawDirection
    }

    /**
     * Splits a chapter body into cleanly readable pages for horizontal swipe novel reading,
     * breaking on paragraph/newline or sentence boundaries whenever possible.
     */
    fun paginateChapterText(
        title: String,
        body: String,
        charsPerPage: Int
    ): List<String> {
        val safeBudget = charsPerPage.coerceIn(140, 2600)
        val cleanBody = body.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (cleanBody.isEmpty()) {
            return listOf(if (title.isNotBlank()) "$title\n\n（本章暂无内容）" else "（本章暂无内容）")
        }

        val fullText = if (title.isNotBlank()) "$title\n\n$cleanBody" else cleanBody
        if (fullText.length <= safeBudget) return listOf(fullText)

        val pages = ArrayList<String>()
        var cursor = 0
        val total = fullText.length

        while (cursor < total) {
            // Skip leading blank lines on subsequent pages
            while (cursor < total && fullText[cursor] == '\n') cursor++
            if (cursor >= total) break

            // Account for newline vertical cost (~18 chars equivalent per line break)
            var idx = cursor
            var visualUnits = 0
            var lastNewlineBreak = -1
            var lastSentenceBreak = -1
            var lastSpaceBreak = -1

            while (idx < total && visualUnits < safeBudget) {
                val ch = fullText[idx]
                visualUnits += when {
                    ch == '\n' -> 22
                    ch.code < 128 -> 1
                    else -> 2
                }
                if (ch == '\n') lastNewlineBreak = idx + 1
                else if (ch == '。' || ch == '！' || ch == '？' || ch == '”' || ch == '.' || ch == '!' || ch == '?') {
                    lastSentenceBreak = idx + 1
                } else if (ch == ' ' || ch == '\t') {
                    lastSpaceBreak = idx + 1
                }
                idx++
            }

            if (idx >= total) {
                val tail = fullText.substring(cursor).trimEnd()
                if (tail.isNotEmpty()) pages.add(tail)
                break
            }

            val minCut = cursor + max(1, (idx - cursor) * 55 / 100)
            val cut = when {
                lastNewlineBreak >= minCut -> lastNewlineBreak
                lastSentenceBreak >= minCut -> lastSentenceBreak
                lastSpaceBreak >= minCut -> lastSpaceBreak
                else -> idx
            }.coerceAtLeast(cursor + 1)

            val slice = fullText.substring(cursor, cut).trimEnd()
            if (slice.isNotEmpty()) pages.add(slice)
            cursor = cut
        }

        return pages.ifEmpty { listOf(fullText) }
    }

    /**
     * Estimates visual character-unit capacity (ASCII = 1 unit, CJK = 2 units) for one viewport page.
     */
    fun estimateVisualUnitsPerPage(
        viewportWidthDp: Float,
        viewportHeightDp: Float,
        horizontalPaddingDp: Float,
        fontSizeSp: Float,
        lineHeightMultiplier: Float
    ): Int {
        val usableWidth = (viewportWidthDp - horizontalPaddingDp * 2f).coerceIn(220f, 740f)
        val usableHeight = (viewportHeightDp - 138f).coerceAtLeast(240f)
        val lineHeightDp = (fontSizeSp * lineHeightMultiplier).coerceAtLeast(18f)
        val linesPerPage = (usableHeight / lineHeightDp).toInt().coerceIn(8, 42)
        val cjkCharsPerLine = (usableWidth / (fontSizeSp * 1.04f)).toInt().coerceIn(10, 46)
        // Each CJK char consumes 2 visual units in paginateChapterText
        return (linesPerPage * cjkCharsPerLine * 2 * 0.88f).roundToInt().coerceIn(240, 2400)
    }
}

/**
 * Unified gesture modifier for zoomable readers (PDF, Image, PPTX):
 * - Multi-touch pinch zoom or single-finger pan when zoomed in (`getScale() > 1.05f`)
 * - Finger-following horizontal swipe page-turn when unzoomed (`getScale() <= 1.05f`)
 * - Leaves taps unconsumed so `detectTapGestures` (tap-zone flip, double-tap zoom, HUD toggle) keeps working.
 */
fun Modifier.zoomPanAndHorizontalSwipe(
    vararg keys: Any?,
    swipeEnabled: () -> Boolean = { true },
    rtl: () -> Boolean = { false },
    getScale: () -> Float,
    onTransform: (zoomChange: Float, panChange: Offset) -> Unit,
    onSwipeDrag: (offsetX: Float) -> Unit,
    onSwipeCancel: () -> Unit,
    onSwipeAction: (direction: Int) -> Unit
): Modifier = this.pointerInput(*keys) {
    val touchSlop = viewConfiguration.touchSlop
    awaitEachGesture {
        val firstDown = awaitFirstDown(requireUnconsumed = false)
        val velocityTracker = VelocityTracker()
        velocityTracker.addPosition(firstDown.uptimeMillis, firstDown.position)

        var totalDx = 0f
        var totalDy = 0f
        var mode = 0 // 0 = undecided, 1 = horizontal swipe, 2 = zoom/pan

        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.filter { it.pressed }
            if (pressed.isEmpty()) break

            if (pressed.size >= 2 || getScale() > 1.05f) {
                if (mode == 1) {
                    onSwipeCancel()
                }
                mode = 2
                val zoomChange = event.calculateZoom()
                val panChange = event.calculatePan()
                if (zoomChange != 1f || panChange != Offset.Zero) {
                    onTransform(zoomChange, panChange)
                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                }
            } else {
                val change = pressed.first()
                val delta = change.position - change.previousPosition
                totalDx += delta.x
                totalDy += delta.y
                velocityTracker.addPosition(change.uptimeMillis, change.position)

                if (mode == 0 && swipeEnabled()) {
                    if (abs(totalDx) > touchSlop && abs(totalDx) > abs(totalDy) * 1.15f) {
                        mode = 1
                    } else if (abs(totalDy) > touchSlop * 1.5f && abs(totalDy) > abs(totalDx) * 1.4f) {
                        // Vertical gesture — don't hijack swipe
                        mode = -1
                    }
                }

                if (mode == 1) {
                    onSwipeDrag(totalDx)
                    if (change.positionChanged()) change.consume()
                }
            }
        }

        if (mode == 1) {
            val vx = runCatching { velocityTracker.calculateVelocity().x }.getOrDefault(0f)
            val action = SwipePageTurnLogic.resolveSwipeAction(
                totalDragPx = totalDx,
                velocityPxPerSec = vx,
                containerWidthPx = size.width.toFloat(),
                rtl = rtl()
            )
            if (action != 0) {
                onSwipeAction(action)
            } else {
                onSwipeCancel()
            }
        }
    }
}

/**
 * Horizontal swipe modifier for scrollable text surfaces that never blocks vertical scrolling
 * or tap gestures.
 */
fun Modifier.horizontalSwipeWithoutBlockingVerticalScroll(
    vararg keys: Any?,
    enabled: () -> Boolean = { true },
    onSwipeDrag: (offsetX: Float) -> Unit,
    onSwipeCancel: () -> Unit,
    onSwipeAction: (direction: Int) -> Unit
): Modifier = this.pointerInput(*keys) {
    val touchSlop = viewConfiguration.touchSlop
    awaitEachGesture {
        val firstDown = awaitFirstDown(requireUnconsumed = false)
        val velocityTracker = VelocityTracker()
        velocityTracker.addPosition(firstDown.uptimeMillis, firstDown.position)

        var totalDx = 0f
        var totalDy = 0f
        var mode = 0 // 0 = undecided, 1 = horizontal swipe, -1 = vertical scroll

        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.filter { it.pressed }
            if (pressed.isEmpty()) break
            if (pressed.size >= 2) {
                if (mode == 1) onSwipeCancel()
                mode = -1
                continue
            }

            val change = pressed.first()
            val delta = change.position - change.previousPosition
            totalDx += delta.x
            totalDy += delta.y
            velocityTracker.addPosition(change.uptimeMillis, change.position)

            if (mode == 0 && enabled()) {
                if (abs(totalDx) > touchSlop && abs(totalDx) > abs(totalDy) * 1.25f) {
                    mode = 1
                } else if (abs(totalDy) > touchSlop && abs(totalDy) > abs(totalDx) * 1.15f) {
                    mode = -1
                }
            }

            if (mode == 1) {
                onSwipeDrag(totalDx)
                if (change.positionChanged()) change.consume()
            }
        }

        if (mode == 1) {
            val vx = runCatching { velocityTracker.calculateVelocity().x }.getOrDefault(0f)
            val action = SwipePageTurnLogic.resolveSwipeAction(
                totalDragPx = totalDx,
                velocityPxPerSec = vx,
                containerWidthPx = size.width.toFloat(),
                rtl = false
            )
            if (action != 0) {
                onSwipeAction(action)
            } else {
                onSwipeCancel()
            }
        }
    }
}
