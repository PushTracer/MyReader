package com.myreader.core.tasks

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.myreader.MainActivity
import com.myreader.MyReaderApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class TaskForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val taskManager get() = (application as MyReaderApplication).container.backgroundTaskManager
    private val notifications get() = requireNotNull(getSystemService(NotificationManager::class.java))

    private var updates: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "MyReader 后台任务", NotificationManager.IMPORTANCE_LOW)
        )
    }

    // The service holds the partial wake lock only until its task collector becomes idle.
    @SuppressLint("WakelockTimeout")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val progress = summarize(taskManager.tasks.value)
        val promoted = runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(progress),
                if (android.os.Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            )
        }.onFailure { Log.w(TAG, "Could not promote the task service", it) }

        if (promoted.isFailure || progress.count == 0) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        if (wakeLock == null) {
            wakeLock = requireNotNull(getSystemService(PowerManager::class.java))
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyReader:BackgroundTasks")
                .apply { acquire() }
        }

        updates?.cancel()
        updates = scope.launch {
            taskManager.tasks.map(::summarize).distinctUntilChanged().collect { current ->
                if (current.count == 0) {
                    stopSelfResult(startId)
                } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    ContextCompat.checkSelfPermission(this@TaskForegroundService, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
                ) {
                    notifications.notify(NOTIFICATION_ID, buildNotification(current))
                    // Streaming tasks can report many progress changes per second.
                    delay(500)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.release()
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(progress: TaskProgress): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("MyReader 后台任务")
            .setContentText("运行中的任务：${progress.count}")
            .setProgress(100, progress.percent ?: 0, progress.percent == null)
            .setContentIntent(openApp)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun summarize(tasks: List<BackgroundTaskState>): TaskProgress {
        val running = tasks.filter { it.status == TaskStatus.RUNNING }
        val percent = if (running.isEmpty() || running.any { it.progress < 0f }) {
            null
        } else {
            (running.map { it.progress }.average() * 100).roundToInt()
        }
        return TaskProgress(running.size, percent)
    }

    private data class TaskProgress(val count: Int, val percent: Int?)

    companion object {
        private const val TAG = "TaskForegroundService"
        private const val CHANNEL_ID = "myreader_bg_tasks"
        private const val NOTIFICATION_ID = 101

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, TaskForegroundService::class.java))
            }.onFailure { Log.w(TAG, "Could not start the task service", it) }
        }
    }
}
