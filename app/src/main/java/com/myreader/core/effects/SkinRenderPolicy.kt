package com.myreader.core.effects

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.myreader.core.memory.AppMemoryManager
import com.myreader.core.memory.MemoryTrimmable
import com.myreader.core.skin.SkinPerformance

internal enum class SkinRenderPolicy(
    val label: String, val imageSide: Int, val blurLimit: Float, val particles: Int, val fps: Int
) {
    STATIC("轻量 · 静态", 960, 0f, 0, 0),
    BALANCED("均衡 · 30 帧", 1280, 8f, 28, 30),
    HIGH("高画质 · 60 帧", 1600, 24f, 64, 60)
}

@Composable
internal fun rememberSkinRenderPolicy(request: SkinPerformance): SkinRenderPolicy {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val view = LocalView.current
    val device = remember(context, view, request) {
        runCatching {
            val manager = context.getSystemService(ActivityManager::class.java)
            when {
                manager == null || manager.isLowRamDevice || manager.memoryClass <= 128 ||
                    !view.isHardwareAccelerated -> SkinRenderPolicy.STATIC
                manager.memoryClass < 256 || Build.VERSION.SDK_INT < 31 ||
                    (request == SkinPerformance.AUTO && manager.memoryClass < 384) ||
                    Runtime.getRuntime().availableProcessors() < 6 -> SkinRenderPolicy.BALANCED
                else -> SkinRenderPolicy.HIGH
            }
        }.getOrDefault(SkinRenderPolicy.STATIC)
    }
    if (request == SkinPerformance.LITE || device == SkinRenderPolicy.STATIC) return SkinRenderPolicy.STATIC

    fun shouldReduce() = runCatching {
        !android.animation.ValueAnimator.areAnimatorsEnabled() ||
            context.getSystemService(PowerManager::class.java)?.isPowerSaveMode != false ||
            AppMemoryManager.isHeapTight()
    }.getOrDefault(true)

    var reduced by remember(context) { mutableStateOf(shouldReduce()) }
    DisposableEffect(context, lifecycle) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                reduced = shouldReduce()
            }
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(
                context, receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.isSuccess
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) reduced = shouldReduce()
        }
        val listener = object : MemoryTrimmable {
            override fun onTrimMemory(level: Int) {
                if (level >= 10 && level != 20) reduced = true // UI hidden alone is not memory pressure.
            }
        }
        AppMemoryManager.register(listener)
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            AppMemoryManager.unregister(listener)
            if (registered) runCatching { context.unregisterReceiver(receiver) }
        }
    }
    return when {
        reduced -> SkinRenderPolicy.STATIC
        request == SkinPerformance.BALANCED -> SkinRenderPolicy.BALANCED
        else -> device
    }
}
