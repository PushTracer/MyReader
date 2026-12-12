package com.myreader.feature.video

import androidx.media3.common.C
import androidx.media3.common.Tracks

data class AbLoopState(
    val pointA: Long? = null,
    val pointB: Long? = null
) {
    val isActive: Boolean get() = pointA != null && pointB != null && pointB > pointA

    fun shouldLoopBack(currentPosMs: Long): Long? {
        val a = pointA ?: return null
        val b = pointB ?: return null
        return if (b > a && currentPosMs >= b) a else null
    }
}

data class SubtitleStyleConfig(
    val fontSizeSp: Float = 18f,
    val delayMs: Long = 0L,
    val colorIndex: Int = 0
)

data class MediaTrackOption(
    val groupIndex: Int,
    val trackIndex: Int,
    val label: String,
    val language: String,
    val isSelected: Boolean
)

object VideoPlayerHelpers {

    fun extractTracks(tracks: Tracks, trackType: @C.TrackType Int): List<MediaTrackOption> {
        val out = mutableListOf<MediaTrackOption>()
        tracks.groups.forEachIndexed { gIdx, group ->
            if (group.type == trackType) {
                for (tIdx in 0 until group.length) {
                    val fmt = group.getTrackFormat(tIdx)
                    val lang = fmt.language.orEmpty()
                    val label = listOfNotNull(
                        fmt.label?.takeIf { it.isNotBlank() },
                        lang.takeIf { it.isNotBlank() },
                        fmt.codecs?.takeIf { it.isNotBlank() }
                    ).joinToString(" · ").ifBlank { "轨道 ${out.size + 1}" }
                    out.add(
                        MediaTrackOption(
                            groupIndex = gIdx,
                            trackIndex = tIdx,
                            label = label,
                            language = lang,
                            isSelected = group.isTrackSelected(tIdx)
                        )
                    )
                }
            }
        }
        return out
    }

    /**
     * Convert Advanced SubStation Alpha (.ass / .ssa) subtitle text into WebVTT.
     */
    fun assToVtt(assText: String): String {
        val lines = assText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        var formatCols: List<String>? = null
        val cues = mutableListOf<String>()

        for (raw in lines) {
            val line = raw.trimStart()
            if (line.startsWith("Format:", ignoreCase = true) && formatCols == null) {
                formatCols = line.substringAfter(':').split(',').map { it.trim().lowercase() }
            } else if (line.startsWith("Dialogue:", ignoreCase = true)) {
                val cols = formatCols ?: listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
                val parts = line.substringAfter(':').trimStart().split(',')
                val sIdx = cols.indexOf("start").coerceAtLeast(1)
                val eIdx = cols.indexOf("end").coerceAtLeast(2)
                val tIdx = cols.indexOf("text").let { if (it >= 0) it else (cols.size - 1) }
                val startTs = normalizeAssTime(parts.getOrNull(sIdx))
                val endTs = normalizeAssTime(parts.getOrNull(eIdx))
                if (startTs != null && endTs != null && parts.size > tIdx) {
                    val rawText = parts.subList(tIdx, parts.size).joinToString(",")
                    val cleanText = rawText
                        .replace(Regex("""\{\\[^}]*\}"""), "")
                        .replace("\\N", "\n")
                        .replace("\\n", "\n")
                        .replace("\\h", " ")
                        .trim()
                    if (cleanText.isNotEmpty()) {
                        cues.add("$startTs --> $endTs\n$cleanText")
                    }
                }
            }
        }
        return buildString {
            append("WEBVTT\n\n")
            if (cues.isNotEmpty()) {
                append(cues.joinToString("\n\n"))
                append('\n')
            }
        }
    }

    fun srtToVtt(srtText: String): String {
        val body = srtText.replace("\r\n", "\n").replace('\r', '\n')
            .replace(Regex("""(\d{2}:\d{2}:\d{2}),(\d{3})"""), "$1.$2")
        return if (body.trimStart().startsWith("WEBVTT")) body else "WEBVTT\n\n$body"
    }

    fun shiftVttTimestamps(vttText: String, delayMs: Long): String {
        if (delayMs == 0L) return vttText
        val tsRegex = Regex("""(\d{2}:\d{2}:\d{2}\.\d{3})\s*-->\s*(\d{2}:\d{2}:\d{2}\.\d{3})""")
        return tsRegex.replace(vttText) { m ->
            val a = (parseVttTimeMs(m.groupValues[1]) + delayMs).coerceAtLeast(0L)
            val b = (parseVttTimeMs(m.groupValues[2]) + delayMs).coerceAtLeast(a + 100L)
            "${formatVttTimeMs(a)} --> ${formatVttTimeMs(b)}"
        }
    }

    private fun normalizeAssTime(raw: String?): String? {
        val m = Regex("""^(\d+):(\d{1,2}):(\d{1,2})[.,](\d{1,3})$""").matchEntire(raw?.trim().orEmpty()) ?: return null
        val hh = m.groupValues[1].padStart(2, '0')
        val mm = m.groupValues[2].padStart(2, '0')
        val ss = m.groupValues[3].padStart(2, '0')
        val csRaw = m.groupValues[4]
        val ms = if (csRaw.length <= 2) csRaw.padEnd(3, '0') else csRaw.take(3)
        return "$hh:$mm:$ss.$ms"
    }

    private fun parseVttTimeMs(ts: String): Long {
        val m = Regex("""(\d{2}):(\d{2}):(\d{2})\.(\d{3})""").matchEntire(ts) ?: return 0L
        val h = m.groupValues[1].toLong()
        val min = m.groupValues[2].toLong()
        val s = m.groupValues[3].toLong()
        val ms = m.groupValues[4].toLong()
        return ((h * 3600L) + (min * 60L) + s) * 1000L + ms
    }

    private fun formatVttTimeMs(totalMs: Long): String {
        val h = totalMs / 3_600_000L
        val m = (totalMs % 3_600_000L) / 60_000L
        val s = (totalMs % 60_000L) / 1000L
        val ms = totalMs % 1000L
        return String.format(java.util.Locale.ROOT, "%02d:%02d:%02d.%03d", h, m, s, ms)
    }
}
