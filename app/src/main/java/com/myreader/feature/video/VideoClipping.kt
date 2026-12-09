package com.myreader.feature.video

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.math.roundToInt

internal suspend fun captureVideoFrame(surface: SurfaceView): Bitmap = suspendCoroutine { result ->
    val width = surface.width
    val height = surface.height
    if (width <= 0 || height <= 0 || !surface.holder.surface.isValid) {
        result.resumeWithException(IOException("视频画面尚未就绪"))
        return@suspendCoroutine
    }
    val scale = minOf(1f, 1200f / maxOf(width, height))
    val bitmap = Bitmap.createBitmap(
        (width * scale).roundToInt().coerceAtLeast(1),
        (height * scale).roundToInt().coerceAtLeast(1),
        Bitmap.Config.ARGB_8888
    )
    try {
        PixelCopy.request(surface, bitmap, { status ->
            if (status == PixelCopy.SUCCESS) {
                result.resume(bitmap)
            } else {
                bitmap.recycle()
                result.resumeWithException(IOException("无法捕获视频画面"))
            }
        }, Handler(Looper.getMainLooper()))
    } catch (problem: IllegalArgumentException) {
        bitmap.recycle()
        result.resumeWithException(problem)
    }
}
