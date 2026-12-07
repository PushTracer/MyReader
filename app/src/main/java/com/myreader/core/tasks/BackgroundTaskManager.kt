package com.myreader.core.tasks

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

enum class TaskKind(val label: String) {
    IMPORT_LIBRARY("批量导入书架"),
    IMPORT_VAULT("加密导入隐私空间"),
    PDF_STITCH("多图合成 PDF"),
    PDF_COMPRESS("大体积 PDF 压缩"),
    PC_UPLOAD_OFFLOAD("转存至电脑存储"),
    LAN_DOWNLOAD("局域网下载保存"),
    STORAGE_MIGRATE("迁移书库仓库位置"),
    CLOUD_SYNC("云端加密传输")
}

enum class TaskStatus {
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class BackgroundTaskState(
    val id: String,
    val title: String,
    val detail: String = "",
    val kind: TaskKind,
    val progress: Float = 0f, // 0f..1f, negative for indeterminate
    val status: TaskStatus = TaskStatus.RUNNING,
    val createdAt: Long = System.currentTimeMillis(),
    val finishedAt: Long? = null
)

class TaskProgressReporter(
    private val taskId: String,
    private val onUpdate: (String, (BackgroundTaskState) -> BackgroundTaskState) -> Unit
) {
    fun update(progress: Float, detail: String) {
        onUpdate(taskId) {
            it.copy(
                progress = if (progress.isFinite()) progress.coerceIn(0f, 1f) else -1f,
                detail = detail
            )
        }
    }

    fun updateIndeterminate(detail: String) {
        onUpdate(taskId) { it.copy(progress = -1f, detail = detail) }
    }
}

/**
 * Owns work and progress for the lifetime of the application process.
 */
class BackgroundTaskManager(
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onTasksStarted: () -> Unit = {}
) {
    private val supervisor = SupervisorJob()
    private val scope = CoroutineScope(supervisor + dispatcher)
    private val lock = Any()
    private val jobs = mutableMapOf<String, Job>()

    private val _tasks = MutableStateFlow<List<BackgroundTaskState>>(emptyList())
    val tasks: StateFlow<List<BackgroundTaskState>> = _tasks.asStateFlow()

    fun enqueue(
        title: String,
        kind: TaskKind,
        initialDetail: String = "准备中…",
        block: suspend (TaskProgressReporter) -> String
    ): String {
        val id = UUID.randomUUID().toString()
        val initial = BackgroundTaskState(id = id, title = title, detail = initialDetail, kind = kind)
        val reporter = TaskProgressReporter(id, ::updateRunningTask)
        val job = synchronized(lock) {
            supervisor.ensureActive()
            val firstRunningTask = jobs.isEmpty()
            val newJob = scope.launch(start = CoroutineStart.LAZY) {
                val (status, detail) = try {
                    val summary = block(reporter)
                    coroutineContext.ensureActive()
                    TaskStatus.COMPLETED to summary
                } catch (_: CancellationException) {
                    TaskStatus.CANCELLED to "已取消"
                } catch (error: Throwable) {
                    TaskStatus.FAILED to (error.message ?: "执行失败")
                }
                finishTask(id, status, detail)
            }
            jobs[id] = newJob
            publish(listOf(initial) + _tasks.value)
            newJob.invokeOnCompletion { cause ->
                // Cancellation before dispatch skips the coroutine body.
                if (cause is CancellationException) finishTask(id, TaskStatus.CANCELLED, "已取消")
            }
            if (firstRunningTask) onTasksStarted()
            newJob
        }
        job.start()
        return id
    }

    fun cancelTask(taskId: String) {
        val job = synchronized(lock) { jobs[taskId] }
        job?.cancel()
    }

    fun dismissTask(taskId: String) {
        synchronized(lock) {
            if (taskId !in jobs) publish(_tasks.value.filterNot { it.id == taskId })
        }
    }

    fun clearFinished() {
        synchronized(lock) {
            publish(_tasks.value.filter { it.status == TaskStatus.RUNNING })
        }
    }

    fun shutdown() {
        supervisor.cancel()
    }

    private fun finishTask(id: String, status: TaskStatus, detail: String) {
        synchronized(lock) {
            if (jobs.remove(id) == null) return
            updateRunningTask(id) {
                it.copy(
                    progress = if (status == TaskStatus.COMPLETED) 1f else it.progress,
                    detail = detail,
                    status = status,
                    finishedAt = System.currentTimeMillis()
                )
            }
        }
    }

    private fun updateRunningTask(id: String, transform: (BackgroundTaskState) -> BackgroundTaskState) {
        synchronized(lock) {
            publish(_tasks.value.map { if (it.id == id && it.status == TaskStatus.RUNNING) transform(it) else it })
        }
    }

    private fun publish(tasks: List<BackgroundTaskState>) {
        var finishedSlots = 25
        _tasks.value = tasks.filter { it.status == TaskStatus.RUNNING || finishedSlots-- > 0 }
    }
}
