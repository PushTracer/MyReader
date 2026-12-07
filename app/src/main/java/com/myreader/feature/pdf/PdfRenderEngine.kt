package com.myreader.feature.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File

/**
 * High-performance asynchronous PDF rendering engine backed by Android native PdfRenderer:
 * - Thread-safe native mutex (PdfRenderer allows only one open page at a time)
 * - Memory-bounded LruCache sized by dynamic heap fraction to prevent OOM
 * - Optional smart white-margin auto-crop heuristic for scanned / multi-image PDFs
 * - Background pre-rendering of neighboring pages for instant zero-lag page flips
 */
class PdfRenderEngine(file: File) : Closeable {

    private val pfd: ParcelFileDescriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer: PdfRenderer = PdfRenderer(pfd)
    private val renderMutex = Mutex()

    val pageCount: Int get() = renderer.pageCount

    // Use up to 1/6 of VM max memory (capped at 72MB) for crisp cached page bitmaps
    private val cacheBytes: Int = (Runtime.getRuntime().maxMemory() / 6L)
        .coerceIn(16L * 1024 * 1024, 72L * 1024 * 1024).toInt()

    private val bitmapCache = object : LruCache<String, Bitmap>(cacheBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    suspend fun renderPage(
        pageIndex: Int,
        targetWidthPx: Int,
        autoCropMargins: Boolean = false
    ): Bitmap? = withContext(Dispatchers.IO) {
        if (pageIndex < 0 || pageIndex >= pageCount) return@withContext null
        val quantizedWidth = ((targetWidthPx.coerceIn(200, 2600) + 63) / 64) * 64
        val cacheKey = "${pageIndex}_${quantizedWidth}_${autoCropMargins}"

        bitmapCache.get(cacheKey)?.let { if (!it.isRecycled) return@withContext it }

        val rendered = renderMutex.withLock {
            bitmapCache.get(cacheKey)?.let { if (!it.isRecycled) return@withLock it }
            runCatching {
                renderer.openPage(pageIndex).use { page ->
                    val ratio = page.height.toFloat() / page.width.coerceAtLeast(1)
                    val outW = quantizedWidth
                    val outH = (outW * ratio).toInt().coerceIn(200, 3800)
                    val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                    if (autoCropMargins) {
                        trimWhiteMargins(bmp)
                    } else {
                        bmp
                    }
                }
            }.getOrNull()
        }

        if (rendered != null) {
            bitmapCache.put(cacheKey, rendered)
        }
        rendered
    }

    suspend fun prefetchAround(currentPage: Int, targetWidthPx: Int, autoCropMargins: Boolean) {
        val candidates = listOf(currentPage + 1, currentPage - 1, currentPage + 2)
        for (idx in candidates) {
            if (idx in 0 until pageCount) {
                renderPage(idx, targetWidthPx, autoCropMargins)
            }
        }
    }

    /**
     * Fast sampling-based white-border detector for scanned books and manga PDFs.
     * Samples every 6th pixel to keep execution under ~4ms per page.
     */
    private fun trimWhiteMargins(source: Bitmap): Bitmap {
        val w = source.width
        val h = source.height
        val step = 6
        var minX = w
        var minY = h
        var maxX = 0
        var maxY = 0

        for (y in 0 until h step step) {
            for (x in 0 until w step step) {
                val px = source.getPixel(x, y)
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                if (r < 242 || g < 242 || b < 242) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }

        if (minX >= maxX || minY >= maxY) return source

        val pad = (w * 0.02f).toInt().coerceAtLeast(8)
        val rect = Rect(
            (minX - pad).coerceAtLeast(0),
            (minY - pad).coerceAtLeast(0),
            (maxX + pad).coerceAtMost(w),
            (maxY + pad).coerceAtMost(h)
        )
        // Skip cropping if savings are negligible (< 5%)
        if (rect.width() > w * 0.95f && rect.height() > h * 0.95f) return source

        return runCatching {
            val cropped = Bitmap.createBitmap(source, rect.left, rect.top, rect.width(), rect.height())
            if (cropped !== source) source.recycle()
            cropped
        }.getOrElse { source }
    }

    override fun close() {
        bitmapCache.evictAll()
        runCatching { renderer.close() }
        runCatching { pfd.close() }
    }
}
