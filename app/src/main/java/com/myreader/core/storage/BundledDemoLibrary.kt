package com.myreader.core.storage

import android.content.Context
import com.myreader.BuildConfig
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files

internal object BundledDemoLibrary {
    const val FOLDER = "测试样例"
    val isPreview: Boolean get() = BuildConfig.APPLICATION_ID == "com.myreader.preview"
    private const val ASSETS = "myreader-demo"
    private val lock = Mutex()
    private val formats = mapOf(
        "mp4" to MediaType.VIDEO, "docx" to MediaType.WORD, "txt" to MediaType.TEXT,
        "cbz" to MediaType.COMIC, "pdf" to MediaType.PDF
    )

    data class InstallResult(val added: Int, val available: Int, val unavailable: Int)
    private data class Fixture(
        val id: String, val asset: String, val title: String,
        val type: MediaType, val bytes: Long, val hash: String
    )

    suspend fun install(
        context: Context, library: LocalLibraryManager, database: MyReaderDatabase
    ): InstallResult = withContext(Dispatchers.IO) {
        check(isPreview && context.packageName == "com.myreader.preview") { "此功能仅在预览版提供" }
        lock.withLock {
            val root = library.libraryDir
            // Do not install to a manual storage override or follow a path alias out of this package.
            val privateRoot = File(context.filesDir.canonicalFile, "library")
            check(root.canonicalFile == privateRoot && !Files.isSymbolicLink(root.toPath())) {
                "请将预览版存储位置切回默认后载入测试样例"
            }
            val assets = context.assets
            val manifest = assets.open("$ASSETS/manifest.json").bufferedReader(Charsets.UTF_8).use {
                JSONObject(it.readText())
            }
            check(manifest.getInt("revision") == 1)
            val rows = manifest.getJSONArray("items")
            check(rows.length() == 5)
            val fixtures = List(rows.length()) { i ->
                val entry = rows.getJSONObject(i)
                val asset = entry.getString("name")
                val title = entry.getString("title")
                val id = entry.getString("id")
                val hash = entry.getString("sha256")
                val bytes = entry.getLong("bytes")
                check(asset.matches(Regex("[a-z0-9-]+\\.[a-z0-9]+")) &&
                    id.matches(Regex("[a-z0-9-]+")) && title.isNotBlank() &&
                    hash.matches(Regex("[a-f0-9]{64}")) && bytes in 1L..16_777_216L)
                Fixture("bundled-demo-v1-$id", asset, title,
                    requireNotNull(formats[asset.substringAfterLast('.')]), bytes, hash)
            }
            check(fixtures.map { it.id }.distinct().size == fixtures.size &&
                fixtures.map { it.type }.toSet() == formats.values.toSet())
            val dao = database.libraryDao()
            val job = coroutineContext
            var added = 0
            var available = 0
            var unavailable = 0
            for (fixture in fixtures) {
                job.ensureActive()
                val existing = dao.getByIdIncludingTrash(fixture.id)
                if (existing != null) {
                    // Respect user's changes, position and soft deletion.
                    if (dao.getById(fixture.id) != null && File(existing.filePath).isFile) available++
                    else unavailable++
                    continue
                }
                val ext = fixture.asset.substringAfterLast('.')
                val file = File(root, "${fixture.id}.$ext")
                check(!Files.isSymbolicLink(file.toPath())) { "样例文件位置已被占用，未覆盖" }
                fun valid(candidate: File): Boolean =
                    candidate.isFile && candidate.length() == fixture.bytes &&
                        ContentFingerprint.sha256(candidate) { job.ensureActive() } == fixture.hash

                if (file.exists()) {
                    // Recover a known-good file left behind if indexing was interrupted.
                    check(valid(file)) { "样例文件位置已被占用，未覆盖" }
                } else {
                    val stage = File.createTempFile(".bundled-demo-", ".part", root)
                    try {
                        assets.open("$ASSETS/${fixture.asset}").use { input ->
                            FileOutputStream(stage).use { output ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    job.ensureActive()
                                    val length = input.read(buffer)
                                    if (length == -1) break
                                    output.write(buffer, 0, length)
                                }
                                output.fd.sync()
                            }
                        }
                        check(valid(stage)) { "安装包内样例校验失败" }
                        job.ensureActive()
                        // No replacement: a collision must not overwrite any document.
                        Files.move(stage.toPath(), file.toPath())
                    } finally {
                        stage.delete()
                    }
                }
                job.ensureActive()
                library.registerLocalFile(file, fixture.title, fixture.type, FOLDER, id = fixture.id)
                added++
                available++
            }
            InstallResult(added, available, unavailable)
        }
    }
}

