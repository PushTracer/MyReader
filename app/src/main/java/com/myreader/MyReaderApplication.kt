package com.myreader

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.myreader.core.cloud.GitHubSyncManager
import com.myreader.core.lan.LanSyncClient
import com.myreader.core.lan.LanSyncServer
import com.myreader.core.lan.LanFingerprints
import com.myreader.core.lan.LanMetadataStore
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
    val readingStatsManager: ReadingStatsManager = ReadingStatsManager(application)
    private val lanFingerprints = LanFingerprints()
    private val lanMetadataStore = LanMetadataStore(application, database, lanFingerprints)
    val lanSyncServer: LanSyncServer = LanSyncServer(database, privacyVaultManager, application,
        lanFingerprints, lanMetadataStore)
    val lanSyncClient: LanSyncClient = LanSyncClient(application, database, libraryManager, readingStatsManager)
    val backgroundTaskManager: BackgroundTaskManager = BackgroundTaskManager {
        TaskForegroundService.start(application)
    }
    val storageAnalyzer: StorageAnalyzer = StorageAnalyzer(application, database)

    init {
        lanSyncClient.metadataSyncStore = lanMetadataStore
        lanSyncServer.setDeviceId(lanSyncClient.localDeviceId)
        lanSyncServer.loadPairedTokens(lanSyncClient.loadInboundTokens())
        lanSyncServer.setPeerTokenIssuedListener { deviceId, issuedToken ->
            lanSyncClient.saveInboundToken(deviceId, issuedToken)
        }
        lanSyncServer.setPeerOutboundTokenListener { deviceId, outboundToken ->
            lanSyncClient.saveOutboundTokenForPeer(deviceId, outboundToken)
        }
        lanSyncClient.inboundTokenForPeerProvider = { peerDeviceId ->
            lanSyncServer.getOrIssueTokenForDevice(peerDeviceId)
        }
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
        container.privacyVaultManager.wipeEphemeralCache()
        container.lanSyncClient.wipePreviewCache()
        runCatching {
            ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) {
                    container.privacyVaultManager.onAppBackgrounded()
                    container.lanSyncClient.stopAutomaticSync()
                }

                override fun onStart(owner: LifecycleOwner) {
                    container.privacyVaultManager.onAppForegrounded()
                    container.lanSyncClient.startAutomaticSync()
                    container.lanSyncClient.startDiscovery()
                }
            })
        }
    }

    override fun onTerminate() {
        container.backgroundTaskManager.shutdown()
        container.lanSyncServer.stop()
        container.lanSyncClient.stopDiscovery()
        container.lanSyncClient.stopAutomaticSync()
        container.lanSyncClient.wipePreviewCache()
        container.privacyVaultManager.lockVault()
        super.onTerminate()
    }
}
