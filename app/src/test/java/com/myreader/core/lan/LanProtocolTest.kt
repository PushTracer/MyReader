package com.myreader.core.lan

import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanProtocolTest {
    @Test
    fun fingerprintUsesTheSameBytesAfterRename() {
        val data = ByteArray(180_000) { (it % 197).toByte() }
        val file = File.createTempFile("myreader-lan", ".bin")
        val renamed = File(file.parentFile, "${file.name}.renamed")
        try {
            file.writeBytes(data)
            val size = ByteBuffer.allocate(8).putLong(data.size.toLong()).array()
            val expected = MessageDigest.getInstance("SHA-256")
                .digest(data.take(65536).toByteArray() + data.takeLast(65536).toByteArray() + size)
                .joinToString("") { "%02x".format(it) }
            val fingerprints = LanFingerprints()
            assertEquals(expected, fingerprints.of(file))
            assertTrue(file.renameTo(renamed))
            assertEquals(expected, fingerprints.of(renamed))
        } finally {
            file.delete()
            renamed.delete()
        }
    }

    @Test
    fun latestAndFurthestResolveTheSameConflictDifferently() {
        assertTrue(compareLanProgress(0.4f, 20, 0.8f, 10, false) > 0)
        assertTrue(compareLanProgress(0.4f, 20, 0.8f, 10, true) < 0)
        assertTrue(compareLanProgress(0.4f, 20, 0.8f, 20, false) < 0)
    }

    @Test
    fun resumeRequiresExactRangeAndUnchangedSize() {
        assertEquals(120L, parseDownloadRange("bytes 40-119/120", 40, 120))
        assertNull(parseDownloadRange("bytes 39-119/120", 40, 120))
        assertNull(parseDownloadRange("bytes 40-119/120", 40, 121))
        assertNull(parseDownloadRange("bytes 40-118/120", 40, 120))
    }

    @Test
    fun pairingCodeUsesMatchingLanPortAndRejectsSpecialNetworks() {
        val code = LanPairingCode.parse("""
            {"type":"myreader-pair-v1","deviceId":"pc-123","port":18923,"pairingToken":"one-time",
             "candidateUrls":["http://127.0.0.9:18923","http://198.18.1.1:18923",
                              "http://169.254.1.2:18923","http://192.168.1.20:18888",
                              "http://192.168.1.20:18923"]}
        """.trimIndent())
        assertEquals(listOf("http://192.168.1.20:18923"), code.lanUrls())
    }
}
