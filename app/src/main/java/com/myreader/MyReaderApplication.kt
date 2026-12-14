package com.myreader

import android.app.Application
import android.content.ComponentCallbacks2
import android.os.Process
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import coil.Coil
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.myreader.core.cloud.GitHubSyncManager
import com.myreader.core.lan.LanSyncClient
import com.myreader.core.lan.LanSyncServer
import com.myreader.core.lan.LanFingerprints
import com.myreader.core.lan.LanMetadataStore
import com.myreader.core.memory.AppMemoryManager
import com.myreader.core.privacy.PrivacyVaultManager
import com.myreader.core.skin.SkinRepository
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MyReaderDatabase
import com.myreader.core.tasks.BackgroundTaskManager
import com.myreader.core.tasks.TaskForegroundService
import com.myreader.core.tasks.TaskKind
import com.myreader.feature.insights.ReadingStatsManager
import com.myreader.feature.reader.scraper.LegadoJavaScript
import com.myreader.feature.reader.scraper.NovelScraperEngine
import com.myreader.feature.reader.scraper.OnlineChapterCache
import com.myreader.feature.reader.scraper.OnlineReadingStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    val backgroundTaskManager: BackgroundTaskManager = BackgroundTaskManager(
        journalFile = java.io.File(application.noBackupFilesDir, "interrupted-tasks.log")
    ) {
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

class MyReaderApplication : Application(), ImageLoaderFactory {
    lateinit var container: AppContainer
        private set
    private val discoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var trackingJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        if (Process.myUid() != applicationInfo.uid) return
        CrashGuard.install(this)
        LegadoJavaScript.initialize(this)
        container = AppContainer(this)
        container.privacyVaultManager.wipeEphemeralCache()
        container.lanSyncClient.wipePreviewCache()
        runCatching {
            ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) {
                    trackingJob?.cancel()
                    trackingJob = null
                    container.privacyVaultManager.onAppBackgrounded()
                    container.lanSyncClient.stopAutomaticSync()
                }

                override fun onStart(owner: LifecycleOwner) {
                    container.privacyVaultManager.onAppForegrounded()
                    container.lanSyncClient.startAutomaticSync()
                    container.lanSyncClient.startDiscovery()
                    trackingJob = discoveryScope.launch {
                        while (isActive) {
                            try {
                                val prefs = getSharedPreferences("myreader_discovery_prefs", MODE_PRIVATE)
                                val lang = runCatching { prefs.getString("mangadex_lang", "auto") }.getOrNull() ?: "auto"
                                OnlineChapterCache.shared(this@MyReaderApplication).check(
                                    OnlineReadingStore.shared(this@MyReaderApplication).records.value,
                                    container.database.bookSourceDao().getEnabledSources().associateBy { it.id },
                                    NovelScraperEngine.shared(this@MyReaderApplication),
                                    lang
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                // The next pass can retry temporarily unavailable sources.
                            }
                            delay(15 * 60 * 1_000L)
                        }
                    }
                }
            })
        }
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.15)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("coil_cache"))
                    .maxSizeBytes(50L * 1024L * 1024L)
                    .build()
            }
            .build()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        AppMemoryManager.dispatchTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN || level == 10 || level == 15) {
            runCatching { Coil.imageLoader(this).memoryCache?.clear() }
        }
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        AppMemoryManager.dispatchTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        runCatching { Coil.imageLoader(this).memoryCache?.clear() }
    }

    override fun onTerminate() {
        if (!::container.isInitialized) {
            super.onTerminate()
            return
        }
        container.backgroundTaskManager.shutdown()
        container.lanSyncServer.stop()
        container.lanSyncClient.stopDiscovery()
        container.lanSyncClient.stopAutomaticSync()
        container.lanSyncClient.wipePreviewCache()
        container.privacyVaultManager.lockVault()
        super.onTerminate()
    }
}
