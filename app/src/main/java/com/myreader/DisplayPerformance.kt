package com.myreader

import android.content.*
import android.hardware.display.DisplayManager
import android.os.*
import android.view.Display
import android.view.FrameMetrics
import android.view.Window
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

enum class RefreshPreference(val key: String, val label: String) {
    SYSTEM("system", "系统"), HZ_60("hz_60", "60 Hz"), AUTO_HIGH("auto_high", "自动高刷")
}

internal data class ScreenMode(val id: Int, val width: Int, val height: Int, val hz: Float)

internal fun preferredMode(
    preference: RefreshPreference, systemControlled: Boolean, width: Int, height: Int, modes: List<ScreenMode>
): Pair<Int, Float> {
    if (systemControlled || preference == RefreshPreference.SYSTEM) return 0 to 0f
    val compatible = modes.filter { it.width == width && it.height == height && it.hz.isFinite() && it.hz > 0f }
    val target = if (preference == RefreshPreference.HZ_60) {
        compatible.filter { it.hz in 55f..65f }.minByOrNull { abs(it.hz - 60f) } ?: return 0 to 60f
    } else {
        compatible.maxByOrNull { it.hz } ?: return 0 to 0f
    }
    return target.id to target.hz
}

data class FrameMetricsSnapshot(val frames: Int = 0, val jankFrames: Int = 0, val avgMs: Float = 0f, val maxMs: Float = 0f)

data class DisplayPerfState(
    val preference: RefreshPreference = RefreshPreference.AUTO_HIGH, val actualRefreshRate: Float = 60f,
    val systemControlled: Boolean = false, val measuring: Boolean = false, val metrics: FrameMetricsSnapshot = FrameMetricsSnapshot()
)

class DisplayPerformance(private val activity: FragmentActivity) : DefaultLifecycleObserver {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { runCatching { activity.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }.getOrNull() }
    private val displayManager by lazy { runCatching { activity.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager }.getOrNull() }
    private val powerManager by lazy { runCatching { activity.getSystemService(Context.POWER_SERVICE) as? PowerManager }.getOrNull() }

    var state by mutableStateOf(DisplayPerfState())
        private set

    @Volatile private var currentHz = 60f
    @Volatile private var latestSnapshot = FrameMetricsSnapshot()
    @Volatile private var sessionId = 0
    private var prefLoaded = false
    private var registered = false
    private var metricsThread: HandlerThread? = null
    private var metricsListener: Window.OnFrameMetricsAvailableListener? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = applyPreference()
        override fun onDisplayRemoved(displayId: Int) = applyPreference()
        override fun onDisplayChanged(displayId: Int) { if (activeDisplay()?.displayId == displayId) applyPreference() }
    }
    private val powerReceiver = object : BroadcastReceiver() { override fun onReceive(c: Context?, i: Intent?) = applyPreference() }

    override fun onCreate(owner: LifecycleOwner) = ensureLoaded()
    override fun onStart(owner: LifecycleOwner) { ensureLoaded(); setListeners(true); applyPreference() }
    override fun onResume(owner: LifecycleOwner) = applyPreference()
    override fun onPause(owner: LifecycleOwner) { stopFrameMetrics(); mainHandler.post { applyPreference() } }
    override fun onStop(owner: LifecycleOwner) { stopFrameMetrics(); setListeners(false) }
    override fun onDestroy(owner: LifecycleOwner) { stopFrameMetrics(); setListeners(false); mainHandler.removeCallbacksAndMessages(null) }

    fun setPreference(pref: RefreshPreference) {
        if (state.preference == pref) return
        stopFrameMetrics()
        prefLoaded = true
        state = state.copy(preference = pref, metrics = FrameMetricsSnapshot())
        runCatching { prefs?.edit()?.putString(KEY_PREF, pref.key)?.apply() }
        applyPreference()
    }

    @Suppress("DEPRECATION")
    fun applyPreference() {
        if (activity.isDestroyed || activity.isFinishing) return
        ensureLoaded()
        runCatching {
            val display = activeDisplay() ?: return
            val hz = display.refreshRate.takeIf { it > 0f && it.isFinite() } ?: display.mode.refreshRate.takeIf { it > 0f && it.isFinite() } ?: 60f
            if (abs(currentHz - hz) > 0.5f && state.measuring) {
                stopFrameMetrics()
                state = state.copy(metrics = FrameMetricsSnapshot())
            }
            currentHz = hz
            val controlled = activity.isInPictureInPictureMode || powerManager?.isPowerSaveMode == true
            state = state.copy(actualRefreshRate = hz, systemControlled = controlled)
            val cur = display.mode
            val (modeId, rate) = preferredMode(
                state.preference, controlled, cur.physicalWidth, cur.physicalHeight,
                display.supportedModes.map { ScreenMode(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate) }
            )
            val lp = activity.window.attributes
            if (lp.preferredDisplayModeId != modeId || abs(lp.preferredRefreshRate - rate) > 0.01f) {
                lp.preferredDisplayModeId = modeId; lp.preferredRefreshRate = rate; activity.window.attributes = lp
            }
        }
    }

    fun startFrameMetrics() {
        if (state.measuring || activity.isDestroyed || activity.isFinishing) return
        val sid = ++sessionId; latestSnapshot = FrameMetricsSnapshot()
        val thread = runCatching { HandlerThread("myreader-frame-metrics", android.os.Process.THREAD_PRIORITY_BACKGROUND).apply { start() } }.getOrNull() ?: return
        var frames = 0; var janks = 0; var sumMs = 0.0; var maxMs = 0f; var lastPost = 0L
        val listener = Window.OnFrameMetricsAvailableListener { _, fm, _ ->
            if (sessionId != sid) return@OnFrameMetricsAvailableListener
            val totalNs = fm.getMetric(FrameMetrics.TOTAL_DURATION); if (totalNs <= 0L) return@OnFrameMetricsAvailableListener
            val ms = totalNs / 1_000_000f
            frames++; sumMs += ms; if (ms > maxMs) maxMs = ms
            if (ms > 1000f / currentHz.coerceAtLeast(1f)) janks++
            val snap = FrameMetricsSnapshot(frames, janks, (sumMs / frames).toFloat(), maxMs); latestSnapshot = snap
            val now = SystemClock.uptimeMillis()
            if (now - lastPost >= 300L) { lastPost = now; mainHandler.post { if (state.measuring && sessionId == sid) state = state.copy(metrics = snap) } }
        }
        runCatching {
            activity.window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
            metricsThread = thread; metricsListener = listener
            state = state.copy(measuring = true, metrics = latestSnapshot)
        }.onFailure { thread.quitSafely() }
    }

    fun stopFrameMetrics() {
        sessionId++
        metricsListener?.let { runCatching { activity.window.removeOnFrameMetricsAvailableListener(it) } }
        metricsListener = null; metricsThread?.quitSafely(); metricsThread = null
        if (state.measuring) state = state.copy(measuring = false, metrics = latestSnapshot)
    }

    private fun setListeners(enable: Boolean) {
        if (registered == enable) return
        registered = enable
        runCatching { if (enable) displayManager?.registerDisplayListener(displayListener, mainHandler) else displayManager?.unregisterDisplayListener(displayListener) }
        runCatching { if (enable) ContextCompat.registerReceiver(activity, powerReceiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED) else activity.unregisterReceiver(powerReceiver) }
    }

    private fun ensureLoaded() {
        if (prefLoaded) return
        prefLoaded = true
        val saved = runCatching { RefreshPreference.entries.firstOrNull { it.key == prefs?.getString(KEY_PREF, null) } ?: RefreshPreference.AUTO_HIGH }
            .getOrElse { runCatching { prefs?.edit()?.remove(KEY_PREF)?.apply() }; RefreshPreference.AUTO_HIGH }
        state = state.copy(preference = saved)
    }

    @Suppress("DEPRECATION")
    private fun activeDisplay(): Display? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) activity.display else activity.windowManager.defaultDisplay

    private companion object { const val PREFS = "myreader_display_perf"; const val KEY_PREF = "refresh_preference" }
}

@Composable
fun DisplayPerformanceCard(modifier: Modifier = Modifier) {
    val perf = LocalContext.current.findMainActivity()?.displayPerformance ?: return
    DisposableEffect(perf) { onDispose { perf.stopFrameMetrics() } }
    val s = perf.state; val cs = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(20.dp), color = cs.surface, border = BorderStroke(0.75.dp, cs.outline), shadowElevation = 2.dp, modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("显示与刷新", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Surface(shape = RoundedCornerShape(10.dp), color = cs.primary.copy(alpha = 0.14f)) {
                    val suffix = if (s.systemControlled) " · 系统接管" else ""
                    Text("${s.actualRefreshRate.roundToInt()} Hz$suffix", style = MaterialTheme.typography.labelMedium, color = cs.primary, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                RefreshPreference.entries.forEach { option ->
                    val selected = s.preference == option
                    Surface(onClick = { perf.setPreference(option) }, shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f), color = if (selected) cs.primary.copy(alpha = 0.16f) else cs.surfaceVariant.copy(alpha = 0.55f), border = BorderStroke(0.75.dp, if (selected) cs.primary else cs.outline.copy(alpha = 0.45f))) {
                        Text(option.label, style = MaterialTheme.typography.labelMedium, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, color = if (selected) cs.primary else cs.onSurfaceVariant, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth().padding(vertical = 7.dp, horizontal = 4.dp))
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val m = s.metrics
                val detail = if (m.frames > 0) String.format(Locale.US, "已测 %d 帧 · 平均 %.1f ms · 峰值 %.1f ms · 超出预算 %d 帧", m.frames, m.avgMs, m.maxMs, m.jankFrames) else if (s.measuring) "滑动本页即可统计 UI 绘制耗时" else "滑动工坊页面，测量界面绘制耗时"
                Column(Modifier.weight(1f)) {
                    Text(detail, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text("仅统计 UI 帧耗时，不含独立视频帧", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Surface(onClick = { if (s.measuring) perf.stopFrameMetrics() else perf.startFrameMetrics() }, shape = RoundedCornerShape(12.dp), color = if (s.measuring) cs.errorContainer else cs.secondaryContainer) {
                    Text(if (s.measuring) "停止测量" else "开始测量", style = MaterialTheme.typography.labelMedium, color = if (s.measuring) cs.onErrorContainer else cs.onSecondaryContainer, fontWeight = FontWeight.Medium, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                }
            }
        }
    }
}

private tailrec fun Context.findMainActivity(): MainActivity? = when (this) { is MainActivity -> this; is ContextWrapper -> baseContext.findMainActivity(); else -> null }
