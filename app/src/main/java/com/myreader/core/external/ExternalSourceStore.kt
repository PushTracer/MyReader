package com.myreader.core.external

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.util.AtomicFile
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.ReaderDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.util.UUID

data class ExternalListing(val page: ExternalPage, val cached: Boolean = false)

data class ExternalReading(
    val item: LibraryItemEntity,
    val file: File? = null,
    val document: ReaderDocument? = null
)

class ExternalSourceStore(context: Context) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    private val scanner = SafTreeScanner(resolver)
    private val settings = app.getSharedPreferences("myreader_external_sources", Context.MODE_PRIVATE)
    private val positions = app.getSharedPreferences("myreader_external_progress", Context.MODE_PRIVATE)
    private val catalogs = File(app.filesDir, "external_catalogs")
    private val cache = File(app.cacheDir, "external_books")
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val http = ExternalCatalogClient()

    private val savedSources = MutableStateFlow(
        runCatching { json.decodeFromString<List<ExternalSource>>(settings.getString("sources", "[]") ?: "[]") }
            .getOrDefault(emptyList())
    )
    val sources = savedSources.asStateFlow()
    private val progressChanges = MutableStateFlow(0L)
    val progressVersion = progressChanges.asStateFlow()

    suspend fun mount(tree: Uri): ExternalSource = withContext(Dispatchers.IO) {
        mutex.withLock {
            val location = tree.toString()
            val existing = savedSources.value.firstOrNull { it.kind == ExternalSourceKind.SAF && it.location == location }
            val needsGrant = !scanner.hasReadGrant(tree)
            if (needsGrant) resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                val source = existing ?: ExternalSource(
                    externalId(location), scanner.rootName(tree), ExternalSourceKind.SAF, location
                )
                source.copy(ownsReadGrant = source.ownsReadGrant || needsGrant).also(::saveSource)
            } catch (e: Exception) {
                if (needsGrant) runCatching { resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                throw e
            }
        }
    }

    suspend fun configure(
        existing: ExternalSource?,
        kind: ExternalSourceKind,
        name: String,
        location: String,
        username: String,
        password: String
    ): ExternalSource = withContext(Dispatchers.IO) {
        mutex.withLock {
            require(kind != ExternalSourceKind.SAF)
            val url = location.trim().toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
                ?: error("请输入 HTTP 或 HTTPS 地址，并在独立的字段填写账号")
            val normalized = url.newBuilder().fragment(null).apply {
                if (kind == ExternalSourceKind.WEBDAV && !url.encodedPath.endsWith('/')) addPathSegment("")
            }.build()
            val login = username.trim()
            require(':' !in login) { "用户名不能包含冒号" }
            val source = ExternalSource(
                existing?.id ?: UUID.randomUUID().toString(),
                name.trim().ifBlank { normalized.host }, kind, normalized.toString(), login
            )
            val oldScope = existing?.let(::sourceScope)
            val newScope = sourceScope(source)
            if (login.isNotBlank() && (password.isNotEmpty() || oldScope != newScope)) {
                check(credentials().edit().putString(newScope, password).commit()) { "无法保存加密凭证" }
            }
            saveSource(source)
            if (existing != null && oldScope != newScope) {
                deleteCatalogsAndBooks(existing)
                removeCredentials(existing)
            }
            source
        }
    }

    suspend fun remove(source: ExternalSource) = withContext(Dispatchers.IO) {
        mutex.withLock {
            persistSources(savedSources.value.filterNot { it.id == source.id })
            deleteCatalogsAndBooks(source)
            if (source.ownsReadGrant) {
                runCatching { resolver.releasePersistableUriPermission(Uri.parse(source.location), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
            removeCredentials(source)
        }
    }

    suspend fun list(source: ExternalSource, location: String, refresh: Boolean = false): ExternalListing =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val snapshot = catalogFile(source, location)
                val stored = runCatching {
                    snapshot.openRead().bufferedReader().use { json.decodeFromString<ExternalPage>(it.readText()) }
                }.getOrNull()
                if (source.kind == ExternalSourceKind.SAF) {
                    check(scanner.hasReadGrant(Uri.parse(source.location))) { "文件夹授权已失效，请重新选择该文件夹" }
                    if (!refresh && stored != null) return@withLock ExternalListing(stored, cached = true)
                }
                try {
                    val page = when (source.kind) {
                        ExternalSourceKind.SAF -> scanner.scan(Uri.parse(source.location))
                        else -> http.list(source, location, passwordFor(source))
                    }
                    currentCoroutineContext().ensureActive()
                    writeCatalog(snapshot, page)
                    ExternalListing(page)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (source.kind != ExternalSourceKind.SAF && stored != null) ExternalListing(stored, cached = true)
                    else throw e
                }
            }
        }

    suspend fun open(source: ExternalSource, entry: ExternalEntry): ExternalReading = withContext(Dispatchers.IO) {
        mutex.withLock {
            val type = requireNotNull(entry.mediaType)
            val document = if (source.kind == ExternalSourceKind.SAF) {
                check(scanner.hasReadGrant(Uri.parse(source.location))) { "文件夹授权已失效，请重新选择该文件夹" }
                ReaderDocument(resolver, Uri.parse(entry.location)).also { it.openStream().close() }
            } else null
            val file = if (document == null) {
                val directory = File(cache, sourceScope(source))
                check(directory.isDirectory || directory.mkdirs()) { "无法创建下载缓存" }
                val key = externalId(entry.location, entry.revision)
                val cached = File(directory, "$key.${LocalLibraryManager.defaultExtension(type)}")
                if (!cached.isFile) {
                    http.download(source, entry, cached, passwordFor(source))
                    pruneBooks(MAX_CACHE_BYTES, keep = cached)
                }
                cached.setLastModified(System.currentTimeMillis())
                cached
            } else null
            val progress = progress(source, entry)
            ExternalReading(
                item = LibraryItemEntity(
                    id = itemId(source, entry),
                    title = entry.title,
                    filePath = file?.absolutePath ?: entry.location,
                    mediaType = type.name,
                    fileSizeBytes = file?.length() ?: entry.size,
                    lastPosition = progress?.position ?: 0,
                    totalUnits = progress?.total ?: 0,
                    progress = progress?.fraction ?: 0f,
                    lastOpenedAt = progress?.openedAt ?: 0
                ),
                file = file,
                document = document
            )
        }
    }

    suspend fun clearDownloadCache(source: ExternalSource) = withContext(Dispatchers.IO) {
        mutex.withLock { File(cache, sourceScope(source)).deleteRecursively() }
    }

    fun progress(source: ExternalSource, entry: ExternalEntry): ExternalProgress? = runCatching {
        positions.getString(itemId(source, entry), null)?.let { json.decodeFromString<ExternalProgress>(it) }
    }.getOrNull()

    fun saveProgress(itemId: String, position: Long, total: Long, fraction: Float) {
        if (total <= 0 || !fraction.isFinite()) return
        val progress = ExternalProgress(position.coerceIn(0, total), total, fraction.coerceIn(0f, 1f))
        positions.edit().putString(itemId, json.encodeToString(progress)).apply()
        progressChanges.update { it + 1 }
    }

    private fun sourceScope(source: ExternalSource): String =
        externalId(source.id, source.kind.name, source.location, source.username)

    private fun itemId(source: ExternalSource, entry: ExternalEntry): String =
        "external_${externalId(sourceScope(source), entry.identity)}"

    private fun saveSource(source: ExternalSource) {
        val list = savedSources.value
        persistSources(if (list.any { it.id == source.id }) list.map { if (it.id == source.id) source else it } else list + source)
    }

    private fun persistSources(list: List<ExternalSource>) {
        check(settings.edit().putString("sources", json.encodeToString(list)).commit()) { "无法保存书源配置" }
        savedSources.value = list
    }

    private fun catalogFile(source: ExternalSource, location: String) =
        AtomicFile(File(File(catalogs, sourceScope(source)), "${externalId(location)}.json"))

    private fun writeCatalog(file: AtomicFile, page: ExternalPage) {
        val output = file.startWrite()
        try {
            output.write(json.encodeToString(page).toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }

    private fun deleteCatalogsAndBooks(source: ExternalSource) {
        File(catalogs, sourceScope(source)).deleteRecursively()
        File(cache, sourceScope(source)).deleteRecursively()
    }

    private fun pruneBooks(budget: Long, keep: File? = null) {
        val files = cache.walkTopDown().filter { it.isFile }.sortedBy(File::lastModified).toList()
        var bytes = files.sumOf(File::length)
        for (file in files) {
            if (bytes <= budget) break
            if (file == keep) continue
            val length = file.length()
            if (file.delete()) bytes -= length
        }
    }

    private fun passwordFor(source: ExternalSource): String =
        if (source.username.isBlank()) "" else credentials().getString(sourceScope(source), "").orEmpty()

    private fun removeCredentials(source: ExternalSource) {
        if (source.username.isNotBlank()) runCatching { credentials().edit().remove(sourceScope(source)).apply() }
    }

    private fun credentials(): SharedPreferences = try {
        EncryptedSharedPreferences.create(
            app,
            "myreader_external_credentials",
            MasterKey.Builder(app, "myreader_external_sources_key").setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (e: Exception) {
        throw IllegalStateException("无法访问安全凭证存储", e)
    }
}

internal const val MAX_CACHE_BYTES = 1024L * 1024L * 1024L
