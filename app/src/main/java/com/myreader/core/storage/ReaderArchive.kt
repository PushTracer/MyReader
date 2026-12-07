package com.myreader.core.storage

import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.Enumeration
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** Uses ZipFile for ordinary files and reads SAF archives directly from the provider. */
internal interface ReaderArchive : Closeable {
    fun entries(): Enumeration<out ZipEntry>
    fun getEntry(name: String): ZipEntry?
    fun getInputStream(entry: ZipEntry): InputStream

    companion object {
        fun open(file: File, document: ReaderDocument?): ReaderArchive =
            if (document == null) FileArchive(ZipFile(file)) else StreamArchive(document::openStream)
    }
}

private class FileArchive(private val zip: ZipFile) : ReaderArchive {
    override fun entries(): Enumeration<out ZipEntry> = zip.entries()
    override fun getEntry(name: String): ZipEntry? = zip.getEntry(name)
    override fun getInputStream(entry: ZipEntry): InputStream = zip.getInputStream(entry)
    override fun close() = zip.close()
}

private class StreamArchive(private val openStream: () -> InputStream) : ReaderArchive {
    // Avoid walking every member when the reader already knows the name (e.g. Word).
    private val index: Map<String, ZipEntry> by lazy {
        openZip().use { zip ->
            buildMap {
                while (true) {
                    val entry = zip.nextEntry ?: break
                    zip.closeEntry()
                    putIfAbsent(entry.name, entry)
                }
            }
        }
    }

    override fun entries(): Enumeration<ZipEntry> = java.util.Collections.enumeration(index.values)

    override fun getEntry(name: String): ZipEntry? =
        findEntry(name)?.let { (entry, stream) -> stream.use { entry } }

    override fun getInputStream(entry: ZipEntry): InputStream =
        findEntry(entry.name)?.second ?: throw FileNotFoundException(entry.name)

    override fun close() = Unit

    private fun openZip() = ZipInputStream(openStream().buffered())

    private fun findEntry(name: String): Pair<ZipEntry, ZipInputStream>? {
        val zip = openZip()
        try {
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == name) return entry to zip
            }
        } catch (e: Exception) {
            zip.close()
            throw e
        }
        zip.close()
        return null
    }
}
