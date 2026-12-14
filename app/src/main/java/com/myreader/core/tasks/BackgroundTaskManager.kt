package com.myreader.core.tasks

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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

data class RunningTaskJournalEntry(
    val id: String,
    val kind: TaskKind,
    val startedAt: Long
)

internal data class TaskJournalReadResult(
    val entries: List<RunningTaskJournalEntry>,
    val shouldRewrite: Boolean
)

/**
 * Persists only non-sensitive metadata (id, kind, startedAt) for running tasks
 * using atomic file replacement so interrupted tasks can be surfaced after cold start.
 */
class BackgroundTaskJournal(
    private val file: File
) {
    private val ioLock = Any()

    fun readEntries(): List<RunningTaskJournalEntry> = readSnapshot().entries

    internal fun readSnapshot(): TaskJournalReadResult {
        return try {
            synchronized(ioLock) {
                cleanupStaleTempFilesLocked()
                if (!file.exists() || !file.isFile) {
                    return TaskJournalReadResult(emptyList(), shouldRewrite = false)
                }
                val length = file.length()
                if (length <= 0L) {
                    return TaskJournalReadResult(emptyList(), shouldRewrite = false)
                }
                if (length > MAX_JOURNAL_BYTES) {
                    return TaskJournalReadResult(emptyList(), shouldRewrite = true)
                }
                val text = file.readBytes().toString(Charsets.UTF_8)
                val entries = mutableListOf<RunningTaskJournalEntry>()
                val seenIds = HashSet<String>()
                var hadMalformed = false
                for (rawLine in text.lineSequence()) {
                    val line = rawLine.trim()
                    if (line.isEmpty() || line == HEADER) continue
                    if (entries.size >= MAX_ENTRIES) {
                        hadMalformed = true
                        break
                    }
                    val parsed = parseLine(line)
                    if (parsed != null && seenIds.add(parsed.id)) {
                        entries.add(parsed)
                    } else {
                        hadMalformed = true
                    }
                }
                TaskJournalReadResult(
                    entries = entries,
                    shouldRewrite = entries.isNotEmpty() || hadMalformed
                )
            }
        } catch (_: Exception) {
            TaskJournalReadResult(emptyList(), shouldRewrite = false)
        }
    }

    fun writeEntries(entries: List<RunningTaskJournalEntry>): Boolean {
        return try {
            synchronized(ioLock) {
                if (file.exists() && file.isDirectory) return false
                val validEntries = entries.take(MAX_ENTRIES).filter { entry ->
                    entry.id.matches(ID_FORMAT) &&
                        entry.id.length <= MAX_ID_LENGTH &&
                        entry.id.none { it == '\t' || it == '\n' || it == '\r' } &&
                        entry.startedAt >= 0L
                }
                if (validEntries.isEmpty()) {
                    return clearLocked()
                }
                val payload = buildString {
                    append(HEADER)
                    append('\n')
                    for (entry in validEntries) {
                        append(entry.id)
                        append('\t')
                        append(entry.kind.name)
                        append('\t')
                        append(entry.startedAt)
                        append('\n')
                    }
                }.toByteArray(Charsets.UTF_8)
                atomicWriteBytesLocked(payload)
            }
        } catch (_: Exception) {
            false
        }
    }

    fun clear(): Boolean {
        return try {
            synchronized(ioLock) {
                if (file.exists() && file.isDirectory) return false
                clearLocked()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun clearLocked(): Boolean {
        if (!file.exists()) return true
        val deleted = runCatching { Files.deleteIfExists(file.toPath()) }.getOrDefault(false)
        if (deleted || !file.exists()) return true
        return atomicWriteBytesLocked(ByteArray(0))
    }

    private fun atomicWriteBytesLocked(payload: ByteArray): Boolean {
        val parent = file.absoluteFile.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            return false
        }
        val tempFile = File(parent, ".${file.name}.${UUID.randomUUID()}.tmp")
        var moved = false
        return try {
            FileOutputStream(tempFile).use { output ->
                output.write(payload)
                output.flush()
                output.fd.sync()
            }
            moveAtomically(tempFile, file)
            moved = true
            true
        } catch (_: Exception) {
            false
        } finally {
            if (!moved && tempFile.exists()) {
                runCatching { tempFile.delete() }
            }
        }
    }

    private fun moveAtomically(source: File, target: File) {
        val sourcePath = source.toPath()
        val targetPath = target.toPath()
        try {
            Files.move(
                sourcePath,
                targetPath,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                sourcePath,
                targetPath,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: UnsupportedOperationException) {
            Files.move(
                sourcePath,
                targetPath,
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }

    private fun cleanupStaleTempFilesLocked() {
        val parent = file.absoluteFile.parentFile ?: return
        if (!parent.isDirectory) return
        val prefix = ".${file.name}."
        runCatching {
            parent.listFiles()?.forEach { candidate ->
                if (candidate.isFile &&
                    candidate.name.startsWith(prefix) &&
                    candidate.name.endsWith(".tmp")
                ) {
                    runCatching { candidate.delete() }
                }
            }
        }
    }

    private fun parseLine(line: String): RunningTaskJournalEntry? {
        val parts = line.split('\t')
        if (parts.size != 3) return null
        val id = parts[0]
        if (!id.matches(ID_FORMAT)) return null
        val kind = runCatching { TaskKind.valueOf(parts[1]) }.getOrNull() ?: return null
        val startedAt = parts[2].toLongOrNull() ?: return null
        if (startedAt < 0L) return null
        return RunningTaskJournalEntry(id = id, kind = kind, startedAt = startedAt)
    }

    companion object {
        private const val HEADER = "MYREADER_TASK_JOURNAL_V1"
        private const val MAX_JOURNAL_BYTES = 256L * 1024L
        private const val MAX_ENTRIES = 200
        private const val MAX_ID_LENGTH = 36
        private val ID_FORMAT = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
    }
}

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
    journalFile: File? = null,
    private val onTasksStarted: () -> Unit = {}
) {
    private val supervisor = SupervisorJob()
    private val scope = CoroutineScope(supervisor + dispatcher)
    private val lock = Any()
    private val jobs = mutableMapOf<String, Job>()
    private val journal: BackgroundTaskJournal? = journalFile?.let(::BackgroundTaskJournal)
    private val activeJournalEntries = LinkedHashMap<String, RunningTaskJournalEntry>()
    private var journalRestored: Boolean = journal == null
    private var journalDirty: Boolean = false
    private var journalSyncJob: Job? = null

    private val _tasks = MutableStateFlow<List<BackgroundTaskState>>(emptyList())
    val tasks: StateFlow<List<BackgroundTaskState>> = _tasks.asStateFlow()

    init {
        if (journal != null) {
            val syncJob = synchronized(lock) { scheduleJournalSyncLocked() }
            syncJob?.start()
        }
    }

    fun enqueue(
        title: String,
        kind: TaskKind,
        initialDetail: String = "准备中…",
        block: suspend (TaskProgressReporter) -> String
    ): String {
        val id = UUID.randomUUID().toString()
        val startedAt = System.currentTimeMillis()
        val initial = BackgroundTaskState(
            id = id,
            title = title,
            detail = initialDetail,
            kind = kind,
            createdAt = startedAt
        )
        val reporter = TaskProgressReporter(id, ::updateRunningTask)
        var firstRunningTask = false
        var syncJob: Job? = null
        val job = synchronized(lock) {
            supervisor.ensureActive()
            firstRunningTask = jobs.isEmpty()
            val newJob = scope.launch(start = CoroutineStart.LAZY) {
                syncJob?.join()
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
            if (journal != null) {
                activeJournalEntries[id] = RunningTaskJournalEntry(
                    id = id,
                    kind = kind,
                    startedAt = startedAt
                )
                journalDirty = true
                syncJob = scheduleJournalSyncLocked()
            }
            publish(listOf(initial) + _tasks.value)
            newJob.invokeOnCompletion { cause ->
                // Cancellation before dispatch skips the coroutine body.
                if (cause is CancellationException) finishTask(id, TaskStatus.CANCELLED, "已取消")
            }
            newJob
        }
        syncJob?.start()
        if (firstRunningTask) onTasksStarted()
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
        val syncJob = synchronized(lock) {
            if (jobs.remove(id) == null) return
            if (journal != null) {
                activeJournalEntries.remove(id)
                journalDirty = true
            }
            updateRunningTaskLocked(id) {
                it.copy(
                    progress = if (status == TaskStatus.COMPLETED) 1f else it.progress,
                    detail = detail,
                    status = status,
                    finishedAt = System.currentTimeMillis()
                )
            }
            scheduleJournalSyncLocked()
        }
        syncJob?.start()
    }

    private fun updateRunningTask(id: String, transform: (BackgroundTaskState) -> BackgroundTaskState) {
        synchronized(lock) {
            updateRunningTaskLocked(id, transform)
        }
    }

    private fun updateRunningTaskLocked(id: String, transform: (BackgroundTaskState) -> BackgroundTaskState) {
        publish(_tasks.value.map { if (it.id == id && it.status == TaskStatus.RUNNING) transform(it) else it })
    }

    private fun publish(tasks: List<BackgroundTaskState>) {
        var finishedSlots = 25
        _tasks.value = tasks.filter { it.status == TaskStatus.RUNNING || finishedSlots-- > 0 }
    }

    private fun scheduleJournalSyncLocked(): Job? {
        if (journal == null) return null
        if (journalSyncJob != null) return journalSyncJob
        if (journalRestored && !journalDirty) return null
        if (!supervisor.isActive) return null
        lateinit var launched: Job
        launched = scope.launch(start = CoroutineStart.LAZY) {
            try {
                drainJournalSync()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                synchronized(lock) {
                    journalRestored = true
                    journalDirty = false
                }
            } finally {
                val nextSyncJob = synchronized(lock) {
                    if (journalSyncJob === launched) {
                        journalSyncJob = null
                        if ((!journalRestored || journalDirty) && supervisor.isActive) {
                            scheduleJournalSyncLocked()
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                }
                nextSyncJob?.start()
            }
        }
        journalSyncJob = launched
        return launched
    }

    private suspend fun drainJournalSync() {
        val activeJournal = journal ?: return
        while (true) {
            currentCoroutineContext().ensureActive()
            val shouldRestore = synchronized(lock) { !journalRestored }
            if (shouldRestore) {
                val snapshot = activeJournal.readSnapshot()
                val restoredAt = System.currentTimeMillis()
                val entriesToWrite = synchronized(lock) {
                    journalRestored = true
                    if (snapshot.entries.isNotEmpty()) {
                        mergeRestoredInterruptedTasksLocked(snapshot.entries, restoredAt)
                    }
                    if (snapshot.shouldRewrite) {
                        journalDirty = true
                    }
                    if (journalDirty) {
                        journalDirty = false
                        activeJournalEntries.values.toList()
                    } else {
                        null
                    }
                }
                if (entriesToWrite != null) {
                    currentCoroutineContext().ensureActive()
                    activeJournal.writeEntries(entriesToWrite)
                }
                continue
            }

            val entriesToWrite = synchronized(lock) {
                if (!journalDirty) return
                journalDirty = false
                activeJournalEntries.values.toList()
            }
            currentCoroutineContext().ensureActive()
            activeJournal.writeEntries(entriesToWrite)
        }
    }

    private fun mergeRestoredInterruptedTasksLocked(
        restoredEntries: List<RunningTaskJournalEntry>,
        restoredAt: Long
    ) {
        val existingIds = _tasks.value.mapTo(HashSet()) { it.id }
        val restoredStates = restoredEntries
            .asSequence()
            .filter { it.id !in existingIds }
            .sortedByDescending { it.startedAt }
            .map { entry -> entry.toInterruptedTaskState(restoredAt) }
            .toList()
        if (restoredStates.isNotEmpty()) {
            publish(_tasks.value + restoredStates)
        }
    }

    private fun RunningTaskJournalEntry.toInterruptedTaskState(restoredAt: Long): BackgroundTaskState {
        return BackgroundTaskState(
            id = id,
            title = "${kind.label}（已中断）",
            detail = buildInterruptedDetail(kind),
            kind = kind,
            progress = 0f,
            status = TaskStatus.FAILED,
            createdAt = startedAt,
            finishedAt = maxOf(restoredAt, startedAt)
        )
    }

    private fun buildInterruptedDetail(kind: TaskKind): String {
        val retryAdvice = when (kind) {
            TaskKind.IMPORT_LIBRARY -> "请核对书架已导入文件后，重新选择未完成项目导入。"
            TaskKind.IMPORT_VAULT -> "请解锁隐私空间核对已导入项，再重新发起加密导入。"
            TaskKind.PDF_STITCH -> "请重新选择图片后再次合成 PDF。"
            TaskKind.PDF_COMPRESS -> "请核对原文件状态后重新发起 PDF 压缩。"
            TaskKind.PC_UPLOAD_OFFLOAD -> "请确认电脑端连接正常后重新发起转存。"
            TaskKind.LAN_DOWNLOAD -> "请确认局域网连接正常后重新下载保存。"
            TaskKind.STORAGE_MIGRATE -> "请检查书库目录状态后，再决定是否重新迁移。"
            TaskKind.CLOUD_SYNC -> "请检查网络与云端配置后重新发起同步。"
        }
        return "上次运行因应用退出或系统中断未能完成，未自动重试。$retryAdvice"
    }
}
