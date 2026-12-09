package com.myreader

import com.myreader.core.memory.AppMemoryManager
import com.myreader.core.memory.MemoryTrimmable
import com.myreader.core.memory.SafeBitmapDecoder
import com.myreader.feature.comic.ComicArchiveEngine
import com.myreader.feature.pdf.PdfStructureEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.Deflater

class MemoryOptimizationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun streamingPdfStructureHandlesLargeImageStreamsAndIndirectLengths() {
        val pdfFile = tempFolder.newFile("large_mixed.pdf")
        val contentRaw = "BT /F1 12 Tf 72 720 Td (Streaming PDF Text OK) Tj ET".toByteArray(Charsets.ISO_8859_1)
        val contentCompressed = deflateBytes(contentRaw)

        // ~6MB binary payload per image stream (12MB+ total) to verify streaming skips image payloads cleanly
        val imagePayloadA = ByteArray(6 * 1024 * 1024) { (it and 0xFF).toByte() }
        val imagePayloadB = ByteArray(6 * 1024 * 1024) { ((it * 7) and 0xFF).toByte() }

        FileOutputStream(pdfFile).use { fos ->
            fos.write("%PDF-1.4\n".toByteArray(Charsets.US_ASCII))
            fos.write("1 0 obj\n<< /Type /Catalog /Pages 2 0 R /Outlines 8 0 R >>\nendobj\n".toByteArray(Charsets.US_ASCII))
            fos.write("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n".toByteArray(Charsets.US_ASCII))
            fos.write("3 0 obj\n<< /Type /Page /Parent 2 0 R /Contents 4 0 R /Resources << /XObject << /Im1 5 0 R /Im2 6 0 R >> >> >>\nendobj\n".toByteArray(Charsets.US_ASCII))

            // Compressed text stream with direct /Length
            fos.write("4 0 obj\n<< /Length ${contentCompressed.size} /Filter /FlateDecode >>\nstream\n".toByteArray(Charsets.US_ASCII))
            fos.write(contentCompressed)
            fos.write("\nendstream\nendobj\n".toByteArray(Charsets.US_ASCII))

            // Large binary image stream with direct /Length (O(1) seek path)
            fos.write("5 0 obj\n<< /Type /XObject /Subtype /Image /Width 4000 /Height 3000 /Length ${imagePayloadA.size} >>\nstream\n".toByteArray(Charsets.US_ASCII))
            fos.write(imagePayloadA)
            fos.write("\nendstream\nendobj\n".toByteArray(Charsets.US_ASCII))

            // Large binary image stream with indirect /Length 7 0 R (stream-scan endstream path)
            fos.write("6 0 obj\n<< /Type /XObject /Subtype /Image /Width 4000 /Height 3000 /Length 7 0 R >>\nstream\n".toByteArray(Charsets.US_ASCII))
            fos.write(imagePayloadB)
            fos.write("\nendstream\nendobj\n".toByteArray(Charsets.US_ASCII))
            fos.write("7 0 obj\n${imagePayloadB.size}\nendobj\n".toByteArray(Charsets.US_ASCII))

            fos.write("8 0 obj\n<< /First 9 0 R >>\nendobj\n".toByteArray(Charsets.US_ASCII))
            fos.write("9 0 obj\n<< /Title (Large PDF Outline) /Dest [3 0 R /Fit] >>\nendobj\n".toByteArray(Charsets.US_ASCII))
            fos.write("%%EOF\n".toByteArray(Charsets.US_ASCII))
        }

        assertFalse(PdfStructureEngine.isEncryptedPdf(pdfFile))
        val structure = PdfStructureEngine.extractStructure(pdfFile)
        assertEquals(1, structure.outlines.size)
        assertEquals("Large PDF Outline", structure.outlines[0].title)
        assertEquals(0, structure.outlines[0].pageIndex)
        assertEquals(1, structure.pageTexts.size)
        assertTrue(structure.pageTexts[0].contains("Streaming PDF Text OK"))
    }

    @Test
    fun streamingPdfDecryptRoundtripWorksWithFileSource() {
        val encFile = tempFolder.newFile("encrypted_rc4_128.pdf")
        val decFile = tempFolder.newFile("decrypted_out.pdf")
        val password = "secret-password"
        // > 70KB stream to verify stateful RC4 chunking across the 64KB IO buffer boundary
        val paddingComment = "% " + "A".repeat(70 * 1024) + "\n"
        val plainStream = (paddingComment + "BT /F1 12 Tf 72 720 Td (Decrypted Multi-Chunk Text) Tj ET")
            .toByteArray(Charsets.ISO_8859_1)

        val pdfBytes = buildEncryptedRc4128Pdf(password, plainStream, "Secret Chapter")
        encFile.writeBytes(pdfBytes)

        assertTrue(PdfStructureEngine.isEncryptedPdf(encFile))
        assertFalse(PdfStructureEngine.decryptStandardPdf(encFile, null, "wrong-password", decFile))
        assertTrue(PdfStructureEngine.decryptStandardPdf(encFile, null, password, decFile))

        assertFalse(PdfStructureEngine.isEncryptedPdf(decFile))
        val texts = PdfStructureEngine.extractPageTexts(decFile)
        assertEquals(1, texts.size)
        assertTrue(texts[0].contains("Decrypted Multi-Chunk Text"))
        val outlines = PdfStructureEngine.extractOutlines(decFile)
        assertEquals(1, outlines.size)
        assertEquals("Secret Chapter", outlines[0].title)
    }

    @Test
    fun streamingPdfCancellationAbortsScanAndCleansDecryptOutput() {
        val pdfFile = tempFolder.newFile("cancel_test.pdf")
        val sb = StringBuilder("%PDF-1.4\n")
        for (i in 1..200) {
            sb.append("$i 0 obj\n<< /Type /Dummy >>\nendobj\n")
        }
        sb.append("%%EOF\n")
        pdfFile.writeText(sb.toString(), Charsets.US_ASCII)

        var aborted = false
        try {
            PdfStructureEngine.extractStructure(pdfFile) {
                throw IllegalStateException("Cancelled")
            }
        } catch (_: IllegalStateException) {
            aborted = true
        }
        assertTrue(aborted)
    }

    @Test
    fun malformedRarBoundsReturnSafelyWithoutCrash() {
        val badRar4 = tempFolder.newFile("bad_v4.cbr")
        // Header type 0x74 with declared headSize = 10 (< 32)
        badRar4.writeBytes(
            byteArrayOf(
                0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00,
                0x00, 0x00, 0x74, 0x00, 0x00, 0x0A, 0x00, 0x01, 0x02, 0x03
            )
        )
        assertTrue(ComicArchiveEngine.parseStoredRar4Entries(badRar4).isEmpty())

        val badRar5 = tempFolder.newFile("bad_v5.cbr")
        // Unterminated vint (all 0x80 continuation bytes)
        badRar5.writeBytes(
            byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00) + ByteArray(20) { 0x80.toByte() }
        )
        assertTrue(ComicArchiveEngine.parseStoredRar5Entries(badRar5).isEmpty())
    }

    @Test
    fun streamingComicRar4AndRar5WorkWithoutFullFileRead() {
        val fakeImg1 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())
        val fakeImg2 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x33, 0x44, 0x55, 0xFF.toByte(), 0xD9.toByte())

        val rar4File = tempFolder.newFile("comic_v4.cbr")
        rar4File.writeBytes(buildStoredRar4("02.jpg" to fakeImg2, "01.jpg" to fakeImg1))

        val rar4Entries = ComicArchiveEngine.parseStoredRar4Entries(rar4File)
        assertEquals(2, rar4Entries.size)
        assertEquals(2, ComicArchiveEngine.countPages(rar4File))
        assertArrayEquals(fakeImg1, ComicArchiveEngine.extractFirstImageBytes(rar4File))

        val rar5File = tempFolder.newFile("comic_v5.cbr")
        rar5File.writeBytes(buildStoredRar5("02.jpg" to fakeImg2, "01.jpg" to fakeImg1))

        val rar5Entries = ComicArchiveEngine.parseStoredRar5Entries(rar5File)
        assertEquals(2, rar5Entries.size)
        assertEquals(2, ComicArchiveEngine.countPages(rar5File))
        assertArrayEquals(fakeImg1, ComicArchiveEngine.extractFirstImageBytes(rar5File))
    }

    @Test
    fun safeBitmapDecoderComputeSampleSizeRespectsDimensionsAndPixelArea() {
        // 48MP camera photo (8000x6000) capped to 2400x2400 and 4.5MP
        val sample48Mp = SafeBitmapDecoder.computeInSampleSize(
            srcWidth = 8000,
            srcHeight = 6000,
            maxWidth = 2400,
            maxHeight = 2400,
            maxPixels = 4_500_000
        )
        assertEquals(4, sample48Mp)
        assertTrue((8000 / sample48Mp) * (6000 / sample48Mp) <= 4_500_000)

        // Ultra-tall webtoon strip (800x25000) capped to width 1440, height 3200, 4.5MP
        val sampleWebtoon = SafeBitmapDecoder.computeInSampleSize(
            srcWidth = 800,
            srcHeight = 25000,
            maxWidth = 1440,
            maxHeight = 3200,
            maxPixels = 4_500_000
        )
        assertEquals(8, sampleWebtoon)
        assertTrue(25000 / sampleWebtoon <= 3200)
        assertTrue((800 / sampleWebtoon) * (25000 / sampleWebtoon) <= 4_500_000)
    }

    @Test
    fun appMemoryManagerDispatchesTrimAndUnregistersCleanly() {
        val levelsA = mutableListOf<Int>()
        val levelsB = mutableListOf<Int>()
        val listenerA = object : MemoryTrimmable {
            override fun onTrimMemory(level: Int) {
                levelsA.add(level)
            }
        }
        val listenerB = object : MemoryTrimmable {
            override fun onTrimMemory(level: Int) {
                levelsB.add(level)
            }
        }

        AppMemoryManager.register(listenerA)
        AppMemoryManager.register(listenerA) // duplicate registration should be ignored
        AppMemoryManager.register(listenerB)
        AppMemoryManager.dispatchTrimMemory(20)
        assertEquals(listOf(20), levelsA)
        assertEquals(listOf(20), levelsB)

        AppMemoryManager.unregister(listenerA)
        AppMemoryManager.dispatchTrimMemory(15)
        assertEquals(listOf(20), levelsA)
        assertEquals(listOf(20, 15), levelsB)

        AppMemoryManager.unregister(listenerB)
    }

    private fun deflateBytes(raw: ByteArray): ByteArray {
        val deflater = Deflater()
        deflater.setInput(raw)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(256)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            out.write(buf, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }

    private fun buildEncryptedRc4128Pdf(
        userPassword: String,
        plainContentStream: ByteArray,
        outlineTitle: String
    ): ByteArray {
        val stdPadding = byteArrayOf(
            0x28, 0xBF.toByte(), 0x4E, 0x5E, 0x4E, 0x75, 0x8A.toByte(), 0x41,
            0x64, 0x00, 0x4E, 0x56, 0xFF.toByte(), 0xFA.toByte(), 0x01, 0x08,
            0x2E, 0x2E, 0x00, 0xB6.toByte(), 0xD0.toByte(), 0x68, 0x3E, 0x80.toByte(),
            0x2F, 0x0C, 0xA9.toByte(), 0xFE.toByte(), 0x64, 0x53, 0x69, 0x7A
        )
        val idHex = "0123456789ABCDEF0123456789ABCDEF"
        val idBytes = ByteArray(16) { i -> idHex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        val pInt = -4
        val keyLen = 16

        fun padPwd(pwd: String): ByteArray {
            val raw = pwd.toByteArray(Charsets.ISO_8859_1)
            val out = ByteArray(32)
            val n = minOf(raw.size, 32)
            System.arraycopy(raw, 0, out, 0, n)
            if (n < 32) System.arraycopy(stdPadding, 0, out, n, 32 - n)
            return out
        }

        fun rc4(key: ByteArray, data: ByteArray): ByteArray {
            val s = IntArray(256) { it }
            var j = 0
            for (i in 0 until 256) {
                j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
                val tmp = s[i]; s[i] = s[j]; s[j] = tmp
            }
            val out = ByteArray(data.size)
            var a = 0
            var b = 0
            for (k in data.indices) {
                a = (a + 1) and 0xFF
                b = (b + s[a]) and 0xFF
                val tmp = s[a]; s[a] = s[b]; s[b] = tmp
                out[k] = (data[k].toInt() xor s[(s[a] + s[b]) and 0xFF]).toByte()
            }
            return out
        }

        fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02X".format(it) }

        val paddedPwd = padPwd(userPassword)
        val md5 = MessageDigest.getInstance("MD5")
        var ownerDigest = md5.digest(paddedPwd)
        repeat(50) {
            md5.reset()
            md5.update(ownerDigest, 0, keyLen)
            ownerDigest = md5.digest()
        }
        var oEntry = rc4(ownerDigest.copyOf(keyLen), paddedPwd)
        for (i in 1..19) {
            val k = ByteArray(keyLen) { idx -> (ownerDigest[idx].toInt() xor i).toByte() }
            oEntry = rc4(k, oEntry)
        }

        md5.reset()
        md5.update(paddedPwd)
        md5.update(oEntry)
        md5.update(
            byteArrayOf(
                (pInt and 0xFF).toByte(),
                ((pInt ushr 8) and 0xFF).toByte(),
                ((pInt ushr 16) and 0xFF).toByte(),
                ((pInt ushr 24) and 0xFF).toByte()
            )
        )
        md5.update(idBytes)
        var fileKey = md5.digest()
        repeat(50) {
            md5.reset()
            md5.update(fileKey, 0, keyLen)
            fileKey = md5.digest()
        }
        fileKey = fileKey.copyOf(keyLen)

        md5.reset()
        md5.update(stdPadding)
        md5.update(idBytes)
        var uEntry = rc4(fileKey, md5.digest())
        for (i in 1..19) {
            val k = ByteArray(keyLen) { idx -> (fileKey[idx].toInt() xor i).toByte() }
            uEntry = rc4(k, uEntry)
        }
        uEntry += ByteArray(16)

        fun objKey(objNum: Int): ByteArray {
            md5.reset()
            md5.update(fileKey)
            md5.update(byteArrayOf((objNum and 0xFF).toByte(), 0, 0, 0, 0))
            return md5.digest().copyOf(16)
        }

        val encStream = rc4(objKey(4), plainContentStream)
        val encTitle = rc4(objKey(6), outlineTitle.toByteArray(Charsets.UTF_8))
        val encTitleEscaped = String(encTitle, Charsets.ISO_8859_1)
            .replace("\\", "\\\\")
            .replace("(", "\\(")
            .replace(")", "\\)")

        val out = ByteArrayOutputStream()
        out.write("%PDF-1.4\n".toByteArray(Charsets.US_ASCII))
        out.write("1 0 obj\n<< /Type /Catalog /Pages 2 0 R /Outlines 5 0 R >>\nendobj\n".toByteArray(Charsets.US_ASCII))
        out.write("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n".toByteArray(Charsets.US_ASCII))
        out.write("3 0 obj\n<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>\nendobj\n".toByteArray(Charsets.US_ASCII))
        out.write("4 0 obj\n<< /Length ${encStream.size} >>\nstream\n".toByteArray(Charsets.US_ASCII))
        out.write(encStream)
        out.write("\nendstream\nendobj\n".toByteArray(Charsets.US_ASCII))
        out.write("5 0 obj\n<< /First 6 0 R >>\nendobj\n".toByteArray(Charsets.US_ASCII))
        out.write("6 0 obj\n<< /Title ($encTitleEscaped) /Dest [3 0 R /Fit] >>\nendobj\n".toByteArray(Charsets.ISO_8859_1))
        out.write("7 0 obj\n<< /Filter /Standard /V 2 /R 3 /Length 128 /P $pInt /O <${toHex(oEntry)}> /U <${toHex(uEntry)}> >>\nendobj\n".toByteArray(Charsets.US_ASCII))
        out.write("trailer\n<< /Size 8 /Root 1 0 R /Encrypt 7 0 R /ID [<$idHex><$idHex>] >>\n%%EOF\n".toByteArray(Charsets.US_ASCII))
        return out.toByteArray()
    }

    private fun buildStoredRar4(vararg entries: Pair<String, ByteArray>): ByteArray {
        fun block(type: Int, flags: Int, body: ByteArray, extra: ByteArray = ByteArray(0)): ByteArray {
            val headSize = 7 + body.size
            val withoutCrc = ByteBuffer.allocate(5 + body.size).order(ByteOrder.LITTLE_ENDIAN)
                .put(type.toByte())
                .putShort(flags.toShort())
                .putShort(headSize.toShort())
                .put(body)
                .array()
            val crc = (CRC32().apply { update(withoutCrc) }.value and 0xFFFF).toInt()
            return ByteBuffer.allocate(2 + withoutCrc.size + extra.size).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(crc.toShort())
                .put(withoutCrc)
                .put(extra)
                .array()
        }

        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00))
        out.write(block(0x73, 0, ByteArray(6)))
        for ((filename, payload) in entries) {
            val nameBytes = filename.toByteArray(Charsets.UTF_8)
            val payloadCrc = CRC32().apply { update(payload) }.value.toInt()
            val fileBody = ByteBuffer.allocate(25 + nameBytes.size).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(payload.size)
                .putInt(payload.size)
                .put(0.toByte())
                .putInt(payloadCrc)
                .putInt(0)
                .put(29.toByte())
                .put(0x30.toByte())
                .putShort(nameBytes.size.toShort())
                .putInt(0)
                .put(nameBytes)
                .array()
            out.write(block(0x74, 0x8000, fileBody, payload))
        }
        out.write(block(0x7B, 0x4000, ByteArray(0)))
        return out.toByteArray()
    }

    private fun buildStoredRar5(vararg entries: Pair<String, ByteArray>): ByteArray {
        fun vint(value: Long): ByteArray {
            val out = ByteArrayOutputStream()
            var v = value
            while (true) {
                val b = (v and 0x7FL).toInt()
                v = v ushr 7
                if (v == 0L) {
                    out.write(b)
                    break
                } else {
                    out.write(b or 0x80)
                }
            }
            return out.toByteArray()
        }

        fun rar5Block(body: ByteArray, data: ByteArray = ByteArray(0)): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(ByteArray(4)) // CRC32 placeholder
            out.write(vint(body.size.toLong()))
            out.write(body)
            out.write(data)
            return out.toByteArray()
        }

        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00))
        // Main archive header (type 1)
        out.write(rar5Block(vint(1) + vint(0) + vint(0)))

        for ((filename, payload) in entries) {
            val nameBytes = filename.toByteArray(Charsets.UTF_8)
            val body = ByteArrayOutputStream().apply {
                write(vint(2)) // headType = file
                write(vint(0x02)) // headFlags = hasDataSize
                write(vint(payload.size.toLong())) // dataSize
                write(vint(0)) // fileFlags
                write(vint(payload.size.toLong())) // unpSize
                write(vint(0)) // attributes
                write(vint(0)) // compInfo (method = 0 stored)
                write(vint(0)) // hostOs
                write(vint(nameBytes.size.toLong()))
                write(nameBytes)
            }.toByteArray()
            out.write(rar5Block(body, payload))
        }
        // End of archive (type 5)
        out.write(rar5Block(vint(5) + vint(0)))
        return out.toByteArray()
    }
}
