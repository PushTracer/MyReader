package com.myreader.feature.knowledge

import android.content.Context
import android.graphics.Bitmap
import com.myreader.core.storage.BookmarkDao
import com.myreader.core.storage.BookmarkEntity
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.MediaType
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val FRAME_PREFIX = "myreader:frame:1:"
private const val INK_PREFIX = "myreader:ink:1:"
private val frameToken = Regex("[a-f0-9-]{36}")
private val tagPattern = Regex("(?:^|\\s)#([\\p{L}\\p{N}_-]{1,40})")
private val terms = Regex("[\\p{L}\\p{N}]+")

internal data class Clipping(val book: LibraryItemEntity, val mark: BookmarkEntity) {
    val isInk: Boolean get() = mark.excerpt.startsWith(INK_PREFIX)
    val frame: String? get() = mark.excerpt.removePrefix(FRAME_PREFIX)
        .takeIf { mark.excerpt.startsWith(FRAME_PREFIX) && frameToken.matches(it) }
    val excerpt: String get() = mark.excerpt.takeUnless { isInk || it.startsWith(FRAME_PREFIX) }.orEmpty()
    val title: String get() = if (isInk) "手写批注" else mark.label
    val location: String get() = when (book.resolvedType()) {
        MediaType.VIDEO, MediaType.AUDIO -> {
            val seconds = mark.position.coerceAtLeast(0L) / 1000
            "%02d:%02d:%02d".format(Locale.ROOT, seconds / 3600, seconds / 60 % 60, seconds % 60)
        }
        else -> (mark.position.coerceAtLeast(0L) + 1).toString()
    }
    val tags: List<String> get() = (
        listOf(book.folderTag).filter(String::isNotBlank) +
            tagPattern.findAll(mark.note).map { it.groupValues[1] }.toList()
        ).distinctBy { it.lowercase(Locale.ROOT) }
    val text: String get() = listOf(book.title, title, location, excerpt, mark.note, tags.joinToString(" ")).joinToString(" ")
}

internal fun publicClippings(books: List<LibraryItemEntity>, marks: List<BookmarkEntity>): List<Clipping> {
    val byId = books.filterNot { it.isPrivate }.associateBy { it.id }
    return marks.mapNotNull { mark ->
        if (mark.excerpt.startsWith("${INK_PREFIX}gcm:")) null else byId[mark.itemId]?.let { Clipping(it, mark) }
    }
}

internal fun filterClippings(rows: List<Clipping>, query: String, bookId: String?, tag: String?): List<Clipping> {
    val keywords = query.trim().split(Regex("\\s+")).filter(String::isNotBlank)
    return rows.filter { row ->
        (bookId == null || row.book.id == bookId) &&
            (tag == null || row.tags.any { it.equals(tag, ignoreCase = true) }) &&
            keywords.all { row.text.contains(it, ignoreCase = true) }
    }
}

internal fun noteReferences(rows: List<Clipping>, question: String): List<AssistantReference> {
    val keywords = terms.findAll(question.take(1000)).flatMap { match ->
        val word = match.value
        if (word.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN } && word.length > 2) {
            word.windowed(2).asSequence()
        } else sequenceOf(word)
    }.distinct().toList()
    return rows.asSequence().filter { it.excerpt.isNotBlank() || it.mark.note.isNotBlank() }
        .map { row -> row to keywords.count { row.text.contains(it, ignoreCase = true) } }
        .filter { it.second > 0 }.sortedByDescending { it.second }.take(12)
        .map { (row, _) ->
            AssistantReference("${row.book.title} · ${row.title} · ${row.location}",
                "${row.excerpt.take(650)}\n${row.mark.note.take(650)}", row.mark.position, row)
        }.toList()
}

internal fun noteEvidence(rows: List<Clipping>, question: String): String =
    prepareAssistantEvidence(noteReferences(rows, question)).text

private fun stableId(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).take(16).joinToString("") { "%02x".format(it.toInt() and 0xff) }

private fun frameFile(context: Context, itemId: String, token: String): File =
    File(context.filesDir, "reader_clippings/${stableId(itemId)}/$token.jpg")

internal suspend fun saveVideoClipping(
    context: Context, dao: BookmarkDao, item: LibraryItemEntity, positionMs: Long, frame: Bitmap
) {
    require(!item.isPrivate)
    val token = UUID.randomUUID().toString()
    val file = frameFile(context, item.id, token)
    file.parentFile?.mkdirs()
    try {
        file.outputStream().use { check(frame.compress(Bitmap.CompressFormat.JPEG, 86, it)) }
        dao.insert(
            BookmarkEntity(itemId = item.id, label = "视频截图", position = positionMs, excerpt = "$FRAME_PREFIX$token")
        )
    } catch (error: Exception) {
        file.delete()
        throw error
    }
}

internal fun clippingFrame(context: Context, row: Clipping): File? = row.frame
    ?.let { frameFile(context, row.book.id, it) }?.takeIf(File::isFile)

internal fun writeNotebookZip(
    output: OutputStream,
    rows: List<Clipping>,
    scope: String = notebookScope(null, null, ""),
    previous: NotebookArchiveManifest? = null,
    frameFor: (Clipping) -> File?
) {
    require(previous == null || previous.compatibleWith(scope))
    val old = previous?.files.orEmpty()
    val files = linkedMapOf<String, String>()
    val topics = linkedMapOf<String, MutableList<Pair<String, Clipping>>>()
    ZipOutputStream(output).use { zip ->
        fun writeCurrent(name: String, checksum: String, writer: () -> Unit) {
            files[name] = checksum
            if (old[name] == checksum) return
            zip.putNextEntry(ZipEntry(name))
            writer()
            zip.closeEntry()
        }
        fun write(name: String, content: String) {
            val bytes = content.toByteArray(Charsets.UTF_8)
            writeCurrent(name, notebookDigest(bytes)) { zip.write(bytes) }
        }
        val index = StringBuilder("# 阅读笔记\n\n")
        for ((book, notes) in rows.groupBy { it.book }) {
            val bookName = "book-${stableId(book.id)}"
            index.appendLine("- [[books/$bookName]] — ${heading(book.title)}")
            val links = StringBuilder("# ${heading(book.title)}\n\n[[Index]]\n\n")
            for (row in notes) {
                val mark = row.mark
                val name = "note-${stableId(book.id)}-${mark.id}"
                links.appendLine("- [[notes/$name]] — ${heading(row.title)} · ${row.location}")
                for (topic in row.tags) topics.getOrPut(topic.lowercase(Locale.ROOT)) { mutableListOf() }.add(name to row)
                val frame = frameFor(row)
                val ink = if (row.isInk) publicInkSvg(mark.excerpt) else null
                if (frame != null) {
                    val checksum = frame.inputStream().use { notebookDigest(it) }
                    writeCurrent("assets/$name.jpg", checksum) { frame.inputStream().use { it.copyTo(zip) } }
                }
                if (ink != null) write("assets/$name.svg", ink)
                write("notes/$name.md", buildString {
                    appendLine("---")
                    appendLine("title: ${scalar(row.title)}")
                    appendLine("book: ${scalar(book.title)}")
                    appendLine("location: ${scalar(row.location)}")
                    appendLine("position: ${mark.position}")
                    appendLine("created: ${scalar(Instant.ofEpochMilli(mark.createdAt).toString())}")
                    appendLine("tags: ${row.tags.joinToString(", ", "[", "]", transform = ::scalar)}")
                    appendLine("---")
                    appendLine()
                    appendLine("# ${heading(row.title)}")
                    appendLine()
                    appendLine("[[books/$bookName]]")
                    if (row.tags.isNotEmpty()) appendLine(row.tags.joinToString(" ") {
                        "[[topics/topic-${stableId(it.lowercase(Locale.ROOT))}]]"
                    })
                    if (row.excerpt.isNotBlank()) {
                        appendLine()
                        row.excerpt.lineSequence().forEach { appendLine("> $it") }
                    }
                    if (mark.note.isNotBlank()) appendLine("\n${mark.note}")
                    if (frame != null) appendLine("\n![截图](../assets/$name.jpg)")
                    if (ink != null) appendLine("\n![手写批注](../assets/$name.svg)")
                })
            }
            write("books/$bookName.md", links.toString())
        }
        if (topics.isNotEmpty()) index.appendLine("\n## 主题\n")
        for ((topic, entries) in topics.toSortedMap()) {
            val name = "topic-${stableId(topic)}"
            index.appendLine("- [[topics/$name]] — ${heading(topic)}")
            write("topics/$name.md", buildString {
                appendLine("# ${heading(topic)}\n")
                for ((note, row) in entries) appendLine("- [[notes/$note]] — ${heading(row.book.title)} · ${heading(row.title)}")
            })
        }
        write("Index.md", index.toString())
        val manifest = NotebookArchiveManifest(scope = scope, files = files, removed = (old.keys - files.keys).sorted())
        zip.putNextEntry(ZipEntry(NotebookManifestName))
        zip.write(manifest.encode().toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }
}

private fun scalar(value: String): String = buildString(value.length + 2) {
    append('"')
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) append("\\u%04x".format(Locale.ROOT, ch.code)) else append(ch)
        }
    }
    append('"')
}
private fun heading(value: String): String = value.replace(Regex("[\\r\\n]+"), " ").trim()

private fun publicInkSvg(excerpt: String): String? = runCatching {
    require(excerpt.startsWith(INK_PREFIX) && excerpt.length < 3300)
    val bytes = ByteBuffer.wrap(Base64.getDecoder().decode(excerpt.removePrefix(INK_PREFIX)))
    val anchorSize = bytes.get().toInt()
    require(anchorSize in 0..64 && (bytes.remaining() - anchorSize) in 4..2400)
    bytes.position(bytes.position() + anchorSize)
    require(bytes.remaining() % 4 == 0)
    val points = List(bytes.remaining() / 4) { "${bytes.short.toInt() and 65535},${bytes.short.toInt() and 65535}" }
    val stroke = if (points.size == 1) {
        val (x, y) = points.single().split(',')
        """<circle cx="$x" cy="$y" r="180" fill="#a62929"/>"""
    } else """<polyline points="${points.joinToString(" ")}" fill="none" stroke="#a62929" stroke-width="360" stroke-linecap="round" stroke-linejoin="round"/>"""
    """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 65535 65535">$stroke</svg>"""
}.getOrNull()
