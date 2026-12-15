package com.myreader.core.privacy

import java.io.ByteArrayOutputStream
import java.io.File
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PortableVaultTest {
    @get:Rule val dir = TemporaryFolder()
    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private val target = SecretKeySpec(ByteArray(32) { (it + 2).toByte() }, "AES")
    private val password = "test-only-口令".toCharArray()
    private val data = ByteArray(131073) { (it % 211).toByte() }
    private val meta = PortableVault.Metadata("测试 📖", "TEXT", data.size.toLong(), 0.5f, 3, 6)
    private fun sample(): ByteArray {
        val src = dir.newFile()
        src.writeBytes(ChunkedAesCrypto.encryptBytes(data, key))
        val out = ByteArrayOutputStream()
        PortableVault.export(src, key, out, password, meta)
        return out.toByteArray()
    }

    @Test fun readsDesktopExportWithUnicodePassword() {
        // Synthetic WebCrypto output from pc-companion/test_portable_vault.mjs.
        val fixture = java.util.Base64.getDecoder().decode("TVJCMStuY1SCu/cNQP60EWKSfRYAAABfTVJWMQABAAAAAAAAAAAALzODCcRU0hmsHiOQAwAAAAHUBGxaR0+vVqPzkuGDugoa+irftC8+X9at+YWXf84ZPyNkPW9DjBOZyuCYndJMehCddw4uje5iz4u5to8LelVNUlYxAAEAAAAAAAAAAAAOMbEVoTsts5OSv64+AAAAAZQyz4GBszb+7JwGyoCod5jWv/E5SCRP1TP2qCP8Rg==")
        val out = File(dir.root, "from-windows.mrv")
        val result = PortableVault.restore(fixture.inputStream(), target, out, password)
        assertEquals(meta.copy(length = 14), result)
        assertEquals("desktop sample", ChunkedAesCrypto.decryptBytes(out.readBytes(), target).decodeToString())
    }

    @Test fun transfersToAnotherDeviceKeyWithoutOverwrite() {
        val sample = sample()
        val out = File(dir.root, "target.mrv")
        assertEquals(meta, PortableVault.restore(sample.inputStream(), target, out, password))
        assertArrayEquals(data, ChunkedAesCrypto.decryptBytes(out.readBytes(), target))
        assertTrue(runCatching { PortableVault.restore(sample.inputStream(), key, out, password) }.isFailure)
        assertArrayEquals(data, ChunkedAesCrypto.decryptBytes(out.readBytes(), target))
        File("build/portable-test").apply { mkdirs() }.resolve("android.mrb").writeBytes(sample)
    }

    @Test fun rejectsWrongPasswordDamageTruncationAndTrailingBytes() {
        val sample = sample()
        val out = File(dir.root, "target.mrv")
        for (variant in listOf(sample, sample.copyOf(sample.size - 1), sample + 1.toByte(),
            sample.clone().apply { this[lastIndex] = (last().toInt() xor 2).toByte() })) {
            val secret = if (variant === sample) "incorrect!".toCharArray() else password
            assertTrue(runCatching { PortableVault.restore(variant.inputStream(), key, out, secret) }.isFailure)
            assertFalse(out.exists())
            assertFalse(File(out.path + ".part").exists())
        }
    }

    @Test fun interruptionRemovesOnlyThePendingCopy() {
        val sample = sample()
        val out = File(dir.root, "target.mrv")
        var interrupted = false
        assertTrue(runCatching {
            PortableVault.restore(sample.inputStream(), key, out, password) {
                if (File(out.path + ".part").exists()) {
                    interrupted = true
                    error("locked")
                }
            }
        }.isFailure)
        assertTrue(interrupted)
        assertFalse(out.exists())
        assertFalse(File(out.path + ".part").exists())
    }
}
