package com.myreader.core.memory

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.lang.ref.WeakReference

/**
 * Contract for memory-holding caches/engines that can release or shrink buffers on system trim signals.
 */
interface MemoryTrimmable {
    fun onTrimMemory(level: Int)
}

/**
 * Process-wide memory trim coordinator and heap pressure helper.
 */
object AppMemoryManager {
    private val lock = Any()
    private val listeners = mutableListOf<WeakReference<MemoryTrimmable>>()

    fun register(target: MemoryTrimmable) {
        synchronized(lock) {
            pruneClearedLocked()
            if (listeners.none { it.get() === target }) {
                listeners.add(WeakReference(target))
            }
        }
    }

    fun unregister(target: MemoryTrimmable) {
        synchronized(lock) {
            val it = listeners.iterator()
            while (it.hasNext()) {
                val ref = it.next().get()
                if (ref == null || ref === target) {
                    it.remove()
                }
            }
        }
    }

    fun dispatchTrimMemory(level: Int) {
        val snapshot = synchronized(lock) {
            pruneClearedLocked()
            listeners.mapNotNull { it.get() }
        }
        for (listener in snapshot) {
            runCatching { listener.onTrimMemory(level) }
        }
    }

    fun isHeapTight(thresholdFraction: Float = 0.75f): Boolean {
        val rt = Runtime.getRuntime()
        val maxMem = rt.maxMemory().coerceAtLeast(1L)
        val used = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
        return used.toFloat() / maxMem.toFloat() >= thresholdFraction
    }

    private fun pruneClearedLocked() {
        val it = listeners.iterator()
        while (it.hasNext()) {
            if (it.next().get() == null) {
                it.remove()
            }
        }
    }
}

/**
 * Bounds-checked bitmap decoder that enforces dimension + pixel-area ceilings and retries once on OOM.
 */
object SafeBitmapDecoder {

    /**
     * Computes a power-of-two `inSampleSize` so the decoded bitmap fits within [maxWidth],
     * [maxHeight], and [maxPixels].
     */
    fun computeInSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        maxWidth: Int,
        maxHeight: Int,
        maxPixels: Int
    ): Int {
        if (srcWidth <= 0 || srcHeight <= 0) return 1
        val safeMaxW = maxWidth.coerceAtLeast(1)
        val safeMaxH = maxHeight.coerceAtLeast(1)
        val safeMaxPixels = maxPixels.coerceAtLeast(1).toLong()

        var sample = 1
        while (true) {
            val sampledW = (srcWidth / sample).coerceAtLeast(1)
            val sampledH = (srcHeight / sample).coerceAtLeast(1)
            val pixels = sampledW.toLong() * sampledH.toLong()
            if (sampledW <= safeMaxW && sampledH <= safeMaxH && pixels <= safeMaxPixels) {
                break
            }
            if (sample >= 1024) break
            sample *= 2
        }
        return sample
    }

    fun decodeByteArray(
        bytes: ByteArray,
        maxWidth: Int,
        maxHeight: Int = maxWidth,
        maxPixels: Int = maxWidth * maxHeight,
        config: Bitmap.Config = Bitmap.Config.ARGB_8888
    ): Bitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val initialSample = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxWidth, maxHeight, maxPixels)
        return decodeWithOomRetry(initialSample, config) { opts ->
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }
    }

    fun decodeFile(
        path: String,
        maxWidth: Int,
        maxHeight: Int = maxWidth,
        maxPixels: Int = maxWidth * maxHeight,
        config: Bitmap.Config = Bitmap.Config.ARGB_8888
    ): Bitmap? {
        if (path.isBlank()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val initialSample = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxWidth, maxHeight, maxPixels)
        return decodeWithOomRetry(initialSample, config) { opts ->
            BitmapFactory.decodeFile(path, opts)
        }
    }

    fun decodeUri(
        context: Context,
        uri: Uri,
        maxWidth: Int,
        maxHeight: Int = maxWidth,
        maxPixels: Int = maxWidth * maxHeight,
        config: Bitmap.Config = Bitmap.Config.ARGB_8888
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val openedBounds = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
            true
        } ?: false
        if (!openedBounds || bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val initialSample = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxWidth, maxHeight, maxPixels)
        return decodeWithOomRetry(initialSample, config) { opts ->
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }
        }
    }

    private inline fun decodeWithOomRetry(
        initialSample: Int,
        config: Bitmap.Config,
        decoder: (BitmapFactory.Options) -> Bitmap?
    ): Bitmap? {
        val opts = BitmapFactory.Options().apply {
            inSampleSize = initialSample.coerceAtLeast(1)
            inPreferredConfig = config
        }
        return try {
            decoder(opts)
        } catch (_: OutOfMemoryError) {
            opts.inSampleSize = (opts.inSampleSize * 2).coerceAtLeast(2)
            runCatching { decoder(opts) }.getOrNull()
        }
    }
}
