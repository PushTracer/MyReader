package com.myreader.feature.pdf

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import com.myreader.core.memory.AppMemoryManager
import com.myreader.core.memory.MemoryTrimmable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import kotlin.math.sqrt

/**
 * High-performance asynchronous PDF rendering engine backed by Android native PdfRenderer:
 * - Thread-safe native mutex (PdfRenderer allows only one open page at a time)
 * - Memory-bounded LruCache sized by dynamic heap fraction to prevent OOM
 * - Optional smart white-margin auto-crop heuristic for scanned / multi-image PDFs
 * - Background pre-rendering of neighboring pages for instant zero-lag page flips
 */
class PdfRenderEngine(
    private val pfd: ParcelFileDescriptor,
    private val tempFileToDelete: File? = null
) : Closeable, MemoryTrimmable {

    constructor(file: File, tempFileToDelete: File? = null) : this(
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY),
        tempFileToDelete
    )

    private val renderer: PdfRenderer = try {
        PdfRenderer(pfd)
    } catch (e: Exception) {
        pfd.close()
        tempFileToDelete?.delete()
        throw e
    }
    private val renderMutex = Mutex()
    @Volatile
    private var isClosed = false
    @Volatile
    private var nativeClosed = false

    val pageCount: Int get() = renderer.pageCount

    // Use up to 1/8 of VM max memory (capped at 56MB) for cached page bitmaps
    private val cacheBytes: Int = (Runtime.getRuntime().maxMemory() / 8L)
        .coerceIn(16L * 1024 * 1024, 56L * 1024 * 1024).toInt()

    private val bitmapCache = object : LruCache<String, Bitmap>(cacheBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    init {
        AppMemoryManager.register(this)
    }

    override fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN || level == 15) {
            bitmapCache.evictAll()
        } else {
            bitmapCache.trimToSize(cacheBytes / 2)
        }
    }

    suspend fun renderPage(
        pageIndex: Int,
        targetWidthPx: Int,
        autoCropMargins: Boolean = false
    ): Bitmap? = withContext(Dispatchers.IO) {
        if (isClosed || pageIndex < 0 || pageIndex >= pageCount) return@withContext null
        val quantizedWidth = ((targetWidthPx.coerceIn(200, 2048) + 63) / 64) * 64
        val cacheKey = "${pageIndex}_${quantizedWidth}_${autoCropMargins}"

        bitmapCache.get(cacheKey)?.let { if (!it.isRecycled) return@withContext it }

        renderMutex.withLock {
            if (isClosed) {
                closeNativeResourcesLocked()
                return@withLock null
            }
            bitmapCache.get(cacheKey)?.let { if (!it.isRecycled) return@withLock it }
            val rendered = try {
                runCatching {
                    renderer.openPage(pageIndex).use { page ->
                        val ratio = page.height.toFloat() / page.width.coerceAtLeast(1)
                        var outW = quantizedWidth
                        var outH = (outW * ratio).toInt().coerceIn(200, 2800)
                        val pixelCount = outW.toLong() * outH.toLong()
                        if (pixelCount > MAX_PAGE_PIXELS) {
                            val downscale = sqrt(MAX_PAGE_PIXELS.toDouble() / pixelCount.toDouble())
                            outW = (outW * downscale).toInt().coerceAtLeast(200)
                            outH = (outH * downscale).toInt().coerceAtLeast(200)
                        }
                        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                        if (autoCropMargins) {
                            trimWhiteMargins(bmp)
                        } else {
                            bmp
                        }
                    }
                }.onFailure { err ->
                    if (err is OutOfMemoryError) bitmapCache.evictAll()
                }.getOrNull()
            } finally {
                if (isClosed) closeNativeResourcesLocked()
            }

            if (rendered != null && !isClosed) {
                bitmapCache.put(cacheKey, rendered)
            }
            rendered
        }
    }

    suspend fun prefetchAround(currentPage: Int, targetWidthPx: Int, autoCropMargins: Boolean) {
        if (AppMemoryManager.isHeapTight()) return
        val candidates = listOf(currentPage + 1, currentPage - 1)
        for (idx in candidates) {
            if (idx in 0 until pageCount) {
                renderPage(idx, targetWidthPx, autoCropMargins)
            }
        }
    }

    /**
     * Fast sampling-based white-border detector for scanned books and manga PDFs.
     * Reads sampled rows in bulk via `getPixels` (1 JNI call per sampled row) instead of per-pixel `getPixel`.
     */
    private fun trimWhiteMargins(source: Bitmap): Bitmap {
        val w = source.width
        val h = source.height
        val bounds = findContentBounds(w, h, step = 6) { y, outRow ->
            source.getPixels(outRow, 0, w, 0, y, w, 1)
            outRow
        } ?: return source

        return runCatching {
            val cropped = Bitmap.createBitmap(
                source,
                bounds.left,
                bounds.top,
                bounds.right - bounds.left,
                bounds.bottom - bounds.top
            )
            if (cropped !== source) source.recycle()
            cropped
        }.getOrElse { source }
    }

    /**
     * Render a crisp screen-resolution tile matching the zoomed/panned PDF viewport via Matrix,
     * fixing blurry rasterization when zoom exceeds 2600px full-page limits.
     */
    suspend fun renderViewportTile(
        pageIndex: Int,
        zoom: Float,
        panX: Float,
        panY: Float,
        viewportWidthPx: Int,
        viewportHeightPx: Int
    ): Bitmap? = withContext(Dispatchers.IO) {
        if (isClosed || pageIndex !in 0 until pageCount || zoom <= 1.05f) return@withContext null
        var outW = viewportWidthPx.coerceIn(240, 2048)
        var outH = viewportHeightPx.coerceIn(240, 2400)
        val pixelCount = outW.toLong() * outH.toLong()
        if (pixelCount > MAX_TILE_PIXELS) {
            val downscale = sqrt(MAX_TILE_PIXELS.toDouble() / pixelCount.toDouble())
            outW = (outW * downscale).toInt().coerceAtLeast(240)
            outH = (outH * downscale).toInt().coerceAtLeast(240)
        }
        renderMutex.withLock {
            if (isClosed) {
                closeNativeResourcesLocked()
                return@withLock null
            }
            try {
                runCatching {
                    renderer.openPage(pageIndex).use { page ->
                        val (scale, tx, ty) = computeTileMatrixValues(
                            pageWidth = page.width,
                            pageHeight = page.height,
                            viewportWidth = outW,
                            viewportHeight = outH,
                            zoom = zoom,
                            panX = panX,
                            panY = panY
                        )
                        val matrix = Matrix().apply {
                            setScale(scale, scale)
                            postTranslate(tx, ty)
                        }
                        Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888).also { bmp ->
                            bmp.eraseColor(Color.WHITE)
                            page.render(bmp, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        }
                    }
                }.onFailure { err ->
                    if (err is OutOfMemoryError) bitmapCache.evictAll()
                }.getOrNull()
            } finally {
                if (isClosed) closeNativeResourcesLocked()
            }
        }
    }

    private fun closeNativeResourcesLocked() {
        if (!nativeClosed) {
            nativeClosed = true
            runCatching { renderer.close() }
            runCatching { pfd.close() }
            runCatching { tempFileToDelete?.delete() }
        }
    }

    override fun close() {
        isClosed = true
        AppMemoryManager.unregister(this)
        bitmapCache.evictAll()
        if (renderMutex.tryLock()) {
            try {
                closeNativeResourcesLocked()
            } finally {
                renderMutex.unlock()
            }
        }
    }

    internal data class CropBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    internal companion object {
        private const val MAX_PAGE_PIXELS = 4_500_000L
        private const val MAX_TILE_PIXELS = 3_500_000L

        internal data class TileTransform(val scale: Float, val translateX: Float, val translateY: Float)

        internal fun computeTileMatrixValues(
            pageWidth: Int,
            pageHeight: Int,
            viewportWidth: Int,
            viewportHeight: Int,
            zoom: Float,
            panX: Float,
            panY: Float
        ): TileTransform {
            val pw = pageWidth.coerceAtLeast(1).toFloat()
            val ph = pageHeight.coerceAtLeast(1).toFloat()
            val vw = viewportWidth.coerceAtLeast(1).toFloat()
            val vh = viewportHeight.coerceAtLeast(1).toFloat()
            val baseFit = minOf(vw / pw, vh / ph)
            val effectiveScale = baseFit * zoom
            val drawnW = pw * effectiveScale
            val drawnH = ph * effectiveScale
            val tx = (vw - drawnW) * 0.5f + panX
            val ty = (vh - drawnH) * 0.5f + panY
            return TileTransform(effectiveScale, tx, ty)
        }

        inline fun findContentBounds(
            width: Int,
            height: Int,
            step: Int = 6,
            readRow: (y: Int, buffer: IntArray) -> IntArray
        ): CropBounds? {
            if (width <= 0 || height <= 0) return null
            val rowBuf = IntArray(width)
            var minX = width
            var minY = height
            var maxX = -1
            var maxY = -1

            var y = 0
            while (y < height) {
                val row = readRow(y, rowBuf)
                var x = 0
                while (x < width) {
                    val px = row[x]
                    val r = (px shr 16) and 0xFF
                    val g = (px shr 8) and 0xFF
                    val b = px and 0xFF
                    if (r < 242 || g < 242 || b < 242) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                    x += step
                }
                y += step
            }

            if (minX >= maxX || minY >= maxY) return null

            val pad = (width * 0.02f).toInt().coerceAtLeast(8)
            val left = (minX - pad).coerceAtLeast(0)
            val top = (minY - pad).coerceAtLeast(0)
            val right = (maxX + pad).coerceAtMost(width)
            val bottom = (maxY + pad).coerceAtMost(height)
            if (right - left > width * 0.95f && bottom - top > height * 0.95f) return null
            return CropBounds(left, top, right, bottom)
        }
    }
}
