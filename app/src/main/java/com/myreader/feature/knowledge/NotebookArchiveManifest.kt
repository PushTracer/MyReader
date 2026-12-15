package com.myreader.feature.knowledge

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val ManifestLimit = 2 * 1024 * 1024
internal const val NotebookManifestName = "manifest.json"
private val safeArchivePath = Regex(
    "(?:Index\\.md|books/book-[0-9a-f]{32}\\.md|topics/topic-[0-9a-f]{32}\\.md|" +
        "(?:notes|assets)/note-[0-9a-f]{32}-[0-9]{1,20}\\.(?:md|jpg|svg))"
)
private val sha256Format = Regex("[0-9a-f]{64}")
private val notebookManifestJson = Json { encodeDefaults = true }

@Serializable
internal data class NotebookArchiveManifest(
    val schema: Int = 1,
    val platform: String = "android",
    val scope: String,
    val files: Map<String, String>,
    val removed: List<String> = emptyList()
) {
    fun encode(): String = notebookManifestJson.encodeToString(this) + "\n"

    fun compatibleWith(scope: String): Boolean = schema == 1 && platform == "android" &&
        this.scope == scope && files.size <= 10_000 &&
        files.all { (name, checksum) -> safeArchivePath.matches(name) && sha256Format.matches(checksum) }
}

internal fun notebookScope(bookId: String?, tag: String?, query: String): String {
    val filters = listOf(bookId.orEmpty(), tag.orEmpty().trim().lowercase(Locale.ROOT), query.trim().lowercase(Locale.ROOT))
    return notebookDigest(notebookManifestJson.encodeToString(filters).toByteArray(Charsets.UTF_8))
}

internal fun readNotebookManifest(source: InputStream): NotebookArchiveManifest {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = source.read(buffer)
        if (count == -1) break
        require(output.size() + count <= ManifestLimit)
        if (count > 0) output.write(buffer, 0, count)
    }
    return notebookManifestJson.decodeFromString(output.toString(Charsets.UTF_8.name()))
}

private fun ByteArray.hexHash(): String = joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }

internal fun notebookDigest(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).hexHash()

internal fun notebookDigest(input: InputStream): String {
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count == -1) break
        if (count > 0) hash.update(buffer, 0, count)
    }
    return hash.digest().hexHash()
}
