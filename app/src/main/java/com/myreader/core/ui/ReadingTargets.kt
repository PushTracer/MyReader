package com.myreader.core.ui

/** Preload only the unseen neighbours, respecting solo covers and the final unpaired page. */
internal fun adjacentPages(index: Int, paired: Boolean, count: Int): List<Int> =
    listOf(index + if (paired) 2 else 1, index - 1).filter { it in 0 until count }

/** Pagination trims line breaks, so counting the lengths of visible pages loses the original offsets. */
internal fun pageForMatch(pages: List<String>, title: String, body: String, offset: Int): Int {
    if (pages.size < 2) return 0
    val prefix = if (title.isBlank()) "" else "$title\n\n"
    val text = body.replace("\r\n", "\n").replace('\r', '\n')
    val full = prefix + text.trim()
    val leading = text.length - text.trimStart().length
    val before = body.take(offset.coerceAtLeast(0)).replace("\r\n", "\n").length
    val target = prefix.length + (before - leading).coerceAtLeast(0)
    var from = 0
    for ((index, page) in pages.withIndex()) {
        val start = full.indexOf(page, from).takeIf { it >= 0 } ?: from
        from = start + page.length
        if (target < from) return index
    }
    return pages.lastIndex
}
