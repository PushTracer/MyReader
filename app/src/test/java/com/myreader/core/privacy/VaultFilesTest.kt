package com.myreader.core.privacy

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CancellationException
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VaultFilesTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private val content = ByteArray(135_000) { it.toByte() }
    private val encrypted by lazy { ChunkedAesCrypto.encryptBytes(content, key) }
    private fun file(suffix: String = ".mrv") = File(temp.root, "${UUID.randomUUID()}$suffix")
    private fun scan(vararg references: File) = VaultFiles.scan(temp.root, references.map { it.name }.toSet())

    @Test fun interruptedBackupOnlyOffersConfirmedStagingFiles() {
        val pending = file(".mrv.part").apply { writeBytes(encrypted.copyOf(12)) }
        val unknown = file().apply { writeBytes(encrypted.copyOf(12)) }
        val active = file(".mrv.part").apply { writeBytes(encrypted.copyOf(12)) }
        val selected = scan(active).fragments
        assertEquals(pending, selected.single().file)
        assertEquals(0, VaultFiles.clean(temp.root, setOf(pending.name, active.name), selected) {}.deleted)
        assertEquals(1, VaultFiles.clean(temp.root, setOf(active.name), selected) {}.deleted)
        assertTrue(active.exists() && unknown.exists())
    }

    @Test fun killedImportLeavesOnlyUnreferencedTruncatedDataEligibleForCleanup() {
        val partial = file().apply { writeBytes(encrypted.copyOf(80_000)) }
        val cover = file(".thumb.mrv").apply { writeBytes(encrypted) }
        val full = file().apply { writeBytes(encrypted) }
        val cloud = File(temp.root, "book-A_${UUID.randomUUID()}-${UUID.randomUUID()}.mrv").apply { writeBytes(encrypted) }
        val activeCover = file(".thumb.mrv").apply { writeBytes(encrypted) }
        val metadata = File(temp.root, ".nomedia").apply { createNewFile() }
        val refs = setOf(cloud.name, activeCover.name)
        val report = VaultFiles.scan(temp.root, refs)
        assertEquals(setOf(partial, cover), report.fragments.map { it.file }.toSet())
        assertEquals(full, report.unindexed.single().file)
        assertEquals(cloud.length() + activeCover.length(), report.indexedBytes)
        val size = partial.length() + cover.length()
        assertEquals(report.indexedBytes + full.length() + size, report.totalBytes)
        assertEquals(VaultCleanup(2, size, 0), VaultFiles.clean(temp.root, refs, report.fragments) {})
        assertTrue(listOf(cloud, activeCover, full, metadata).all { it.exists() })
    }

    @Test fun neverDeleteNewChangedReferencedOrLockedFiles() {
        val changed = file().apply { writeBytes(encrypted.take(200).toByteArray()) }
        val protected = file().apply { createNewFile() }
        val stale = scan().fragments
        changed.appendBytes(byteArrayOf(1))
        val new = file().apply { createNewFile() }
        assertEquals(VaultCleanup(0, 0, 2), VaultFiles.clean(temp.root, setOf(protected.name), stale) {})
        assertThrows(IllegalStateException::class.java) {
            VaultFiles.clean(temp.root, emptySet(), scan().fragments) { error("locked") }
        }
        assertTrue(listOf(changed, protected, new).all { it.exists() })
    }

    @Test fun malformedAndUnrecognizedFilesAreExcluded() {
        file().writeBytes(ByteArray(64))
        file().writeBytes(encrypted + 0.toByte())
        file().writeBytes(encrypted.copyOf().also { ByteBuffer.wrap(it).putLong(8, Long.MAX_VALUE) })
        file().writeBytes(encrypted.copyOf().also { ByteBuffer.wrap(it).putInt(28, 2) })
        val unknown = File(temp.root, "user.mrv").apply { writeBytes(encrypted) }
        Files.createSymbolicLink(file().toPath(), unknown.toPath())
        file().mkdir()
        assertTrue(scan().candidates.isEmpty())
        assertTrue(scan().otherBytes > 0)
    }

    @Test fun partialAndCompleteStagingFilesAreDistinctEvenAboveFourGiB() {
        val local = file(".mrv.part").apply { writeBytes(encrypted) }
        val cloud = File(temp.root, ".myreader-123456789.part")
        val size = 5L shl 30
        RandomAccessFile(cloud, "rw").use {
            it.write(encrypted.copyOf(32).also { header -> ByteBuffer.wrap(header).putLong(8, size * 2) })
            it.setLength(size)
        }
        val report = scan()
        assertEquals(local, report.unindexed.single().file)
        assertEquals(size, report.fragments.single().bytes)
        assertEquals(VaultCleanup(1, size, 0), VaultFiles.clean(temp.root, emptySet(), report.fragments) {})
        assertTrue(local.exists())
    }

    @Test fun interruptedEncryptionAndShortOrLongSourcesDoNotPublish() {
        val target = file()
        var checks = 0
        assertThrows(CancellationException::class.java) {
            VaultFiles.encrypt(content.inputStream(), target, content.size.toLong(), key) {
                if (++checks == 2) throw CancellationException()
            }
        }
        for (delta in listOf(1L, -1L)) {
            assertThrows(IllegalStateException::class.java) {
                VaultFiles.encrypt(content.inputStream(), target, content.size + delta, key) {}
            }
        }
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun recoveryAuthenticatesEveryChunkIncludingTheLastOne() {
        val target = file()
        VaultFiles.encrypt(content.inputStream(), target, content.size.toLong(), key) {}
        val candidate = scan().unindexed.single()
        assertEquals(content.size.toLong(), VaultFiles.verify(candidate, key) {})
        val damaged = target.readBytes()
        damaged[damaged.lastIndex] = (damaged.last().toInt() xor 1).toByte()
        target.writeBytes(damaged)
        assertThrows(java.security.GeneralSecurityException::class.java) {
            VaultFiles.verify(scan().unindexed.single(), key) {}
        }
        assertTrue(target.exists())
        assertTrue(scan().fragments.isEmpty())
    }
}
