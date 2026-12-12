package com.myreader.feature.word

import com.myreader.core.storage.ReaderArchive
import com.myreader.core.storage.ReaderDocument
import com.myreader.core.storage.readBoundedBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@Serializable
enum class DocxAlignment(val ooxmlVal: String, val label: String) {
    LEFT("left", "左对齐"),
    CENTER("center", "居中"),
    RIGHT("right", "右对齐")
}

@Serializable
sealed class DocxBlock {
    abstract val id: String

    @Serializable
    data class Paragraph(
        override val id: String = UUID.randomUUID().toString(),
        val text: String,
        val headingLevel: Int = 0, // 0 = body, 1 = H1, 2 = H2, 3 = H3
        val isBold: Boolean = false,
        val isItalic: Boolean = false,
        val isUnderline: Boolean = false,
        val isBullet: Boolean = false,
        val alignment: DocxAlignment = DocxAlignment.LEFT,
        val originalParagraphIndex: Int? = null
    ) : DocxBlock()

    @Serializable
    data class Image(
        override val id: String = UUID.randomUUID().toString(),
        val mediaName: String,
        val description: String = ""
    ) : DocxBlock()

    @Serializable
    data class Table(
        override val id: String = UUID.randomUUID().toString(),
        val rows: List<List<String>>
    ) : DocxBlock()
}

internal const val TYPES = "[Content_Types].xml"
internal const val DEFAULT_TYPES = """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
    <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
    <Default Extension="xml" ContentType="application/xml"/>
    <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
</Types>"""
private const val PACKAGE_RELS = """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
    <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>"""

internal fun List<DocxBlock>.sameContent(other: List<DocxBlock>) = size == other.size &&
    indices.all { i ->
        val a = this[i]
        val b = other[i]
        when (a) {
            is DocxBlock.Paragraph -> b is DocxBlock.Paragraph &&
                a.copy(id = b.id, originalParagraphIndex = b.originalParagraphIndex) == b
            is DocxBlock.Table -> b is DocxBlock.Table && a.rows == b.rows
            is DocxBlock.Image -> b is DocxBlock.Image && a.mediaName == b.mediaName
        }
    }

internal fun File.wordRevision(): String {
    val hash = MessageDigest.getInstance("SHA-256")
    inputStream().buffered().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
    }
    return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(hash.digest())
}

internal fun <T> atomicWordWrite(
    target: File,
    beforeReplace: () -> Unit = {},
    writeAndVerify: (File) -> T
): T {
    val dir = requireNotNull(target.absoluteFile.parentFile)
    check(dir.isDirectory || dir.mkdirs()) { "无法创建保存目录" }
    val temp = File.createTempFile(".word-", ".tmp", dir)
    try {
        val result = writeAndVerify(temp)
        FileOutputStream(temp, true).use { it.fd.sync() }
        beforeReplace()
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return result
    } finally {
        temp.delete()
    }
}

internal data class WordSave(val blocks: List<DocxBlock>, val revision: String)

internal object WordSaveGuard {
    private val saving = ConcurrentHashMap.newKeySet<String>()

    fun <T> run(target: File, write: () -> T): T {
        val path = target.canonicalPath
        check(saving.add(path)) { "文档正在保存中" }
        return try {
            write()
        } finally {
            saving.remove(path)
        }
    }
}

object DocxEngine {

    private suspend fun <T> io(action: () -> T): Result<T> = withContext(Dispatchers.IO) {
        try {
            Result.success(action())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }

    suspend fun parseDocx(file: File, document: ReaderDocument? = null): Result<List<DocxBlock>> =
        io { ReaderArchive.open(file, document).use { DocxXml(it).blocks } }

    suspend fun loadEmbeddedImageBytes(
        file: File, mediaName: String, document: ReaderDocument? = null
    ): ByteArray? = io {
        val clean = mediaName.removePrefix("word/media/").replace('\\', '/')
        require(clean.isNotBlank() && ".." !in clean)
        ReaderArchive.open(file, document).use { zip ->
            val entry = zip.getEntry("word/media/$clean") ?: return@use null
            val limit = 24 * 1024 * 1024
            if (entry.isDirectory || entry.size > limit) return@use null
            zip.getInputStream(entry).use { it.readBoundedBytes(limit) }
        }
    }.getOrNull()

    suspend fun saveDocx(blocks: List<DocxBlock>, sourceFile: File?, targetFile: File): Result<File> =
        saveVerified(blocks, sourceFile, targetFile, null).map { targetFile }

    internal suspend fun saveVerified(
        blocks: List<DocxBlock>, source: File?, target: File, expectedRevision: String?
    ): Result<WordSave> = io {
        WordSaveGuard.run(target) {
            val snapshot = blocks.ifEmpty { listOf(DocxBlock.Paragraph(text = "")) }
            val revision = source?.wordRevision()
            check(expectedRevision == null || revision == expectedRevision) { "原件已更改，请重新打开文档" }
            atomicWordWrite(target, beforeReplace = {
                check(source == null || source.wordRevision() == revision) { "保存期间原件已更改" }
            }) { temp ->
                source?.let { ReaderArchive.open(it, null) }.use { zip ->
                    val parts = DocxXml(zip).patch(snapshot)
                    writePackage(zip, parts, temp)
                }
                val parsed = ReaderArchive.open(temp, null).use { DocxXml(it).blocks }
                check(snapshot.sameContent(parsed)) { "保存后回读内容不一致，已保留原件" }
                WordSave(parsed, temp.wordRevision())
            }
        }
    }

    private fun writePackage(source: ReaderArchive?, parts: Map<String, ByteArray>, temp: File) {
        ZipOutputStream(temp.outputStream().buffered()).use { out ->
            fun put(name: String, bytes: ByteArray) {
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
            if (source == null) {
                if (TYPES !in parts) put(TYPES, DEFAULT_TYPES.toByteArray())
                put("_rels/.rels", PACKAGE_RELS.toByteArray())
            } else {
                val buffer = ByteArray(65536)
                var remaining = 512L * 1024 * 1024
                val entries = source.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.name in parts) continue
                    out.putNextEntry(ZipEntry(entry.name))
                    val crc = CRC32()
                    source.getInputStream(entry).use { input ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            remaining -= n
                            check(remaining >= 0) { "Word 附件解压总量超过 512 MB" }
                            crc.update(buffer, 0, n)
                            out.write(buffer, 0, n)
                        }
                    }
                    check(entry.crc == crc.value) { "Word 附件损坏，已停止保存" }
                    out.closeEntry()
                }
            }
            parts.forEach { (name, data) -> put(name, data) }
        }
    }
}
