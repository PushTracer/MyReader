package com.myreader

import android.app.Application
import com.myreader.core.cloud.GitHubSyncManager
import com.myreader.core.lan.LanSyncClient
import com.myreader.core.lan.LanSyncServer
import com.myreader.core.privacy.PrivacyVaultManager
import com.myreader.core.skin.SkinRepository
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MyReaderDatabase
import com.myreader.core.tasks.BackgroundTaskManager
import com.myreader.core.tasks.TaskForegroundService
import com.myreader.core.tasks.TaskKind
import com.myreader.feature.insights.ReadingStatsManager
import com.myreader.feature.storage.StorageAnalyzer

class AppContainer(application: Application) {
    val database: MyReaderDatabase = MyReaderDatabase.getInstance(application)
    val skinRepository: SkinRepository = SkinRepository(application)
    val libraryManager: LocalLibraryManager = LocalLibraryManager(application, database)
    val gitHubSyncManager: GitHubSyncManager = GitHubSyncManager(application, database)
    val privacyVaultManager: PrivacyVaultManager = PrivacyVaultManager(application, database)
    val lanSyncServer: LanSyncServer = LanSyncServer(database, privacyVaultManager)
    val lanSyncClient: LanSyncClient = LanSyncClient(application, database, libraryManager)
    val backgroundTaskManager: BackgroundTaskManager = BackgroundTaskManager {
        TaskForegroundService.start(application)
    }
    val storageAnalyzer: StorageAnalyzer = StorageAnalyzer(application, database)
    val readingStatsManager: ReadingStatsManager = ReadingStatsManager(application)

    init {
        lanSyncServer.setDeviceId(lanSyncClient.localDeviceId)
        lanSyncServer.setInterconnectListener { baseUrl, info, mode ->
            lanSyncClient.saveConnectedRepository(baseUrl, info, mode)
        }
        lanSyncServer.setIncomingPushListener { sourceBaseUrl, req ->
            val fromName = req.pcDeviceName.ifBlank { "电脑端" }
            backgroundTaskManager.enqueue(
                title = "接收来自 $fromName：《${req.item.title}》",
                kind = TaskKind.LAN_DOWNLOAD,
                initialDetail = "正在从电脑拉取文件与进度…"
            ) { reporter ->
                lanSyncClient.saveItemToLocalWithProgress(
                    baseUrl = sourceBaseUrl,
                    remote = req.item,
                    preloadedBookmarks = req.bookmarks
                ) { done, total ->
                    val frac = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                    reporter.update(
                        frac,
                        "${LocalLibraryManager.formatBytes(done)} / ${LocalLibraryManager.formatBytes(total)}"
                    )
                }.getOrThrow()
                "已接收《${req.item.title}》并同步进度到书库"
            }
        }
    }
}

class MyReaderApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        CrashGuard.install(this)
        container = AppContainer(this)
    }

    override fun onTerminate() {
        container.backgroundTaskManager.shutdown()
        container.lanSyncServer.stop()
        container.lanSyncClient.stopDiscovery()
        container.lanSyncClient.wipePreviewCache()
        container.privacyVaultManager.lockVault()
        super.onTerminate()
    }
}
