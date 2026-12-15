package com.myreader.core.privacy

import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal object PortableVault {

    data class Metadata(
        val title: String,
        val mediaType: String,
        val length: Long,
        val progress: Float,
        val lastPosition: Long,
        val totalUnits: Long
    )

    private val MRB_MAGIC = byteArrayOf(
        'M'.code.toByte(),
        'R'.code.toByte(),
        'B'.code.toByte(),
        '1'.code.toByte()
    )
    private val MRV_MAGIC = byteArrayOf(
        'M'.code.toByte(),
        'R'.code.toByte(),
        'V'.code.toByte(),
        '1'.code.toByte()
    )

    private const val SALT_BYTES = 16
    private const val META_LEN_BYTES = 4
    private const val PREAMBLE_BYTES = 4 + SALT_BYTES + META_LEN_BYTES
    private const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val PBKDF2_ITERATIONS = 600_000
    private const val KEY_BITS = 256
    private const val KEY_BYTES = 32
    private const val MAX_CHUNK_SIZE = 4 * 1024 * 1024
    private const val MIN_METADATA_PLAIN_BYTES = 32L
    private const val MAX_METADATA_PLAIN_BYTES = 131_102L
    private const val MIN_METADATA_CIPHER_BYTES =
        ChunkedAesCrypto.HEADER_SIZE + 32 + ChunkedAesCrypto.GCM_TAG_BYTES
    private const val MAX_METADATA_CIPHER_BYTES = 256 * 1024
    private const val IO_BUFFER_SIZE = 64 * 1024

    private val secureRandom = SecureRandom()

    fun export(
        source: File,
        deviceKey: SecretKey,
        output: OutputStream,
        password: CharArray,
        metadata: Metadata,
        checkActive: () -> Unit = {}
    ) {
        checkActive()
        require(password.isNotEmpty()) { "Backup password must not be empty" }
        validateMetadata(metadata)
        require(source.isFile) { "Source vault file must exist and be a regular file" }

        val metaPlain = encodeMetadata(metadata)
        try {
            require(metaPlain.size.toLong() in MIN_METADATA_PLAIN_BYTES..MAX_METADATA_PLAIN_BYTES) {
                "Metadata size out of bounds"
            }

            FileInputStream(source).use { srcIn ->
                val srcHeaderBytes = ByteArray(ChunkedAesCrypto.HEADER_SIZE)
                readExact(srcIn, srcHeaderBytes, srcHeaderBytes.size)
                val srcHeader = ChunkedAesCrypto.parseHeaderInfo(srcHeaderBytes)
                require(srcHeader.plaintextLength == metadata.length && metadata.length > 0L) { "Source vault content must not be empty" }
                require(srcHeader.chunkSize in 1..MAX_CHUNK_SIZE) {
                    "Unsupported source chunk size: ${srcHeader.chunkSize}"
                }
                require(srcHeader.flags == 0 || srcHeader.flags == ChunkedAesCrypto.FLAG_HEADER_AAD) {
                    "Unsupported MRV1 flags: ${srcHeader.flags}"
                }
                val expectedSourceLength = expectedMrvLength(srcHeader.plaintextLength, srcHeader.chunkSize)
                require(source.length() == expectedSourceLength) {
                    "Source vault file length does not match MRV1 header"
                }

                checkActive()
                val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
                val backupKey = deriveBackupKey(password, salt)
                checkActive()

                val metaCipher = ChunkedAesCrypto.encryptBytes(metaPlain, backupKey)
                require(metaCipher.size in MIN_METADATA_CIPHER_BYTES..MAX_METADATA_CIPHER_BYTES) {
                    "Encrypted metadata size out of bounds"
                }
                val metaNonce = ChunkedAesCrypto.parseHeaderInfo(metaCipher).baseNonce
                val payloadBaseNonce = ByteArray(ChunkedAesCrypto.NONCE_BYTES)
                do {
                    secureRandom.nextBytes(payloadBaseNonce)
                } while (payloadBaseNonce.contentEquals(metaNonce))

                val preamble = ByteBuffer.allocate(PREAMBLE_BYTES)
                    .order(ByteOrder.BIG_ENDIAN)
                    .put(MRB_MAGIC)
                    .put(salt)
                    .putInt(metaCipher.size)
                    .array()
                output.write(preamble)
                output.write(metaCipher)

                reEncryptMrvStream(
                    input = srcIn,
                    sourceHeader = srcHeader,
                    sourceKey = deviceKey,
                    output = output,
                    targetKey = backupKey,
                    targetBaseNonce = payloadBaseNonce,
                    checkActive = checkActive
                )
                output.flush()
            }
        } finally {
            metaPlain.fill(0)
        }
    }

    fun restore(
        input: InputStream,
        deviceKey: SecretKey,
        destination: File,
        password: CharArray,
        checkActive: () -> Unit = {}
    ): Metadata {
        checkActive()
        require(password.isNotEmpty()) { "Backup password must not be empty" }

        val destPath = destination.toPath()
        if (Files.exists(destPath, LinkOption.NOFOLLOW_LINKS)) {
            throw FileAlreadyExistsException(destination.absolutePath)
        }
        val parentDir = destination.absoluteFile.parentFile
            ?: throw IllegalArgumentException("Destination must have a parent directory")
        require(parentDir.isDirectory) { "Destination parent directory does not exist" }

        val preambleBytes = ByteArray(PREAMBLE_BYTES)
        readExact(input, preambleBytes, preambleBytes.size)
        val preamble = ByteBuffer.wrap(preambleBytes).order(ByteOrder.BIG_ENDIAN)
        val magic = ByteArray(4).also { preamble.get(it) }
        require(magic.contentEquals(MRB_MAGIC)) { "Invalid portable backup header" }

        val salt = ByteArray(SALT_BYTES).also { preamble.get(it) }
        val metaCipherLen = preamble.int
        require(metaCipherLen in MIN_METADATA_CIPHER_BYTES..MAX_METADATA_CIPHER_BYTES) {
            "Invalid encrypted metadata length: $metaCipherLen"
        }

        val metaCipher = ByteArray(metaCipherLen)
        readExact(input, metaCipher, metaCipherLen)
        val metaHeader = ChunkedAesCrypto.parseHeaderInfo(metaCipher)
        require(metaHeader.flags == ChunkedAesCrypto.FLAG_HEADER_AAD) {
            "Invalid metadata MRV1 flags"
        }
        require(metaHeader.chunkSize in 1..MAX_CHUNK_SIZE) {
            "Invalid metadata chunk size: ${metaHeader.chunkSize}"
        }
        require(metaHeader.plaintextLength in MIN_METADATA_PLAIN_BYTES..MAX_METADATA_PLAIN_BYTES) {
            "Invalid metadata plaintext length: ${metaHeader.plaintextLength}"
        }
        val expectedMetaCipherLen = expectedMrvLength(metaHeader.plaintextLength, metaHeader.chunkSize)
        require(metaCipher.size.toLong() == expectedMetaCipherLen) {
            "Encrypted metadata length mismatch"
        }

        checkActive()
        val backupKey = deriveBackupKey(password, salt)
        checkActive()

        val metaPlain = ChunkedAesCrypto.decryptBytes(metaCipher, backupKey)
        val metadata = try {
            require(metaPlain.size.toLong() == metaHeader.plaintextLength) {
                "Decrypted metadata length mismatch"
            }
            decodeMetadata(metaPlain)
        } finally {
            metaPlain.fill(0)
        }

        val payloadHeaderBytes = ByteArray(ChunkedAesCrypto.HEADER_SIZE)
        readExact(input, payloadHeaderBytes, payloadHeaderBytes.size)
        val payloadHeader = ChunkedAesCrypto.parseHeaderInfo(payloadHeaderBytes)
        require(payloadHeader.flags == ChunkedAesCrypto.FLAG_HEADER_AAD) {
            "Invalid payload MRV1 flags"
        }
        require(payloadHeader.chunkSize in 1..MAX_CHUNK_SIZE) {
            "Invalid payload chunk size: ${payloadHeader.chunkSize}"
        }
        require(payloadHeader.plaintextLength == metadata.length && metadata.length > 0L) { "Backup payload must not be empty" }
        require(!payloadHeader.baseNonce.contentEquals(metaHeader.baseNonce)) {
            "Invalid backup payload nonce"
        }
        expectedMrvLength(payloadHeader.plaintextLength, payloadHeader.chunkSize)

        val deviceBaseNonce = ByteArray(ChunkedAesCrypto.NONCE_BYTES).also { secureRandom.nextBytes(it) }
        val tempPath = parentDir.toPath().resolve(destination.name + ".part")
        var tempCreated = false
        var committed = false

        try {
            FileChannel.open(
                tempPath,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE
            ).use { channel ->
                tempCreated = true
                val bufferedOut = BufferedOutputStream(Channels.newOutputStream(channel), IO_BUFFER_SIZE)
                reEncryptMrvStream(
                    input = input,
                    sourceHeader = payloadHeader,
                    sourceKey = backupKey,
                    output = bufferedOut,
                    targetKey = deviceKey,
                    targetBaseNonce = deviceBaseNonce,
                    checkActive = checkActive
                )
                bufferedOut.flush()
                channel.force(true)
            }

            checkActive()
            moveWithoutOverwrite(tempPath, destPath)
            committed = true
            return metadata
        } finally {
            if (tempCreated && (!committed || Files.exists(tempPath, LinkOption.NOFOLLOW_LINKS))) {
                runCatching { Files.deleteIfExists(tempPath) }
            }
        }
    }

    private fun deriveBackupKey(password: CharArray, salt: ByteArray): SecretKey {
        val passwordCopy = password.copyOf()
        val spec = PBEKeySpec(passwordCopy, salt, PBKDF2_ITERATIONS, KEY_BITS)
        var rawKey: ByteArray? = null
        try {
            val factory = SecretKeyFactory.getInstance(PBKDF2_ALGORITHM)
            rawKey = factory.generateSecret(spec).encoded
            require(rawKey != null && rawKey.size == KEY_BYTES) { "Failed to derive AES-256 key" }
            return SecretKeySpec(rawKey, "AES")
        } finally {
            spec.clearPassword()
            passwordCopy.fill('\u0000')
            rawKey?.fill(0)
        }
    }

    private fun reEncryptMrvStream(
        input: InputStream,
        sourceHeader: ChunkedAesCrypto.MrvHeader,
        sourceKey: SecretKey,
        output: OutputStream,
        targetKey: SecretKey,
        targetBaseNonce: ByteArray,
        checkActive: () -> Unit
    ) {
        val dstHeader = ByteBuffer.allocate(ChunkedAesCrypto.HEADER_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
            .put(MRV_MAGIC)
            .putInt(sourceHeader.chunkSize)
            .putLong(sourceHeader.plaintextLength)
            .put(targetBaseNonce)
            .putInt(ChunkedAesCrypto.FLAG_HEADER_AAD)
            .array()
        output.write(dstHeader)

        val decCipher = Cipher.getInstance("AES/GCM/NoPadding")
        val encCipher = Cipher.getInstance("AES/GCM/NoPadding")
        val cipherBuf = ByteArray(sourceHeader.chunkSize + ChunkedAesCrypto.GCM_TAG_BYTES)

        var remaining = sourceHeader.plaintextLength
        var chunkIndex = 0L

        while (remaining > 0L) {
            checkActive()
            val expectedPlainLen = minOf(sourceHeader.chunkSize.toLong(), remaining).toInt()
            val expectedCipherLen = expectedPlainLen + ChunkedAesCrypto.GCM_TAG_BYTES
            readExact(input, cipherBuf, expectedCipherLen)

            val srcNonce = ChunkedAesCrypto.deriveChunkNonce(sourceHeader.baseNonce, chunkIndex)
            decCipher.init(
                Cipher.DECRYPT_MODE,
                sourceKey,
                GCMParameterSpec(ChunkedAesCrypto.GCM_TAG_BITS, srcNonce)
            )
            if (sourceHeader.usesHeaderAad) {
                decCipher.updateAAD(sourceHeader.rawHeader)
            }
            val plainChunk = decCipher.doFinal(cipherBuf, 0, expectedCipherLen)
            try {
                if (plainChunk.size != expectedPlainLen) {
                    throw IOException("Decrypted chunk length mismatch")
                }
                val dstNonce = ChunkedAesCrypto.deriveChunkNonce(targetBaseNonce, chunkIndex)
                encCipher.init(
                    Cipher.ENCRYPT_MODE,
                    targetKey,
                    GCMParameterSpec(ChunkedAesCrypto.GCM_TAG_BITS, dstNonce)
                )
                encCipher.updateAAD(dstHeader)
                val encryptedChunk = encCipher.doFinal(plainChunk)
                output.write(encryptedChunk)
            } finally {
                plainChunk.fill(0)
            }

            remaining -= expectedPlainLen
            chunkIndex++
        }

        checkActive()
        if (input.read() != -1) {
            throw IllegalArgumentException("Unexpected trailing bytes after encrypted stream")
        }
    }

    private fun encodeMetadata(metadata: Metadata): ByteArray {
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { dos ->
            for (value in listOf(metadata.title, metadata.mediaType)) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                require(bytes.size in 1..1024)
                dos.writeShort(bytes.size)
                dos.write(bytes)
            }
            dos.writeLong(metadata.length)
            dos.writeFloat(metadata.progress)
            dos.writeLong(metadata.lastPosition)
            dos.writeLong(metadata.totalUnits)
        }
        return baos.toByteArray()
    }

    private fun decodeMetadata(plain: ByteArray): Metadata {
        val bais = ByteArrayInputStream(plain)
        DataInputStream(bais).use { dis ->
            fun readString(): String {
                val size = dis.readUnsignedShort()
                require(size in 1..1024)
                return ByteArray(size).also { dis.readFully(it) }.decodeToString(throwOnInvalidSequence = true)
            }
            val title = readString()
            val mediaType = readString()
            val length = dis.readLong()
            val progress = dis.readFloat()
            val lastPosition = dis.readLong()
            val totalUnits = dis.readLong()
            if (dis.read() != -1) {
                throw IllegalArgumentException("Unexpected trailing bytes in backup metadata")
            }
            val metadata = Metadata(
                title = title,
                mediaType = mediaType,
                length = length,
                progress = progress,
                lastPosition = lastPosition,
                totalUnits = totalUnits
            )
            validateMetadata(metadata)
            return metadata
        }
    }

    private fun validateMetadata(metadata: Metadata) {
        require(metadata.length >= 0L) { "Metadata length must be non-negative" }
        require(metadata.title.isNotBlank() && metadata.title.none { it.isISOControl() })
        require(metadata.mediaType in setOf("TEXT", "EPUB", "COMIC", "PDF", "WORD", "PPT", "IMAGE", "VIDEO", "AUDIO"))
        require(metadata.progress in 0f..1f) { "Metadata progress must be finite" }
        require(metadata.lastPosition >= 0L) { "Metadata lastPosition must be non-negative" }
        require(metadata.totalUnits >= 0L) { "Metadata totalUnits must be non-negative" }
    }

    private fun expectedMrvLength(plaintextLength: Long, chunkSize: Int): Long {
        require(plaintextLength > 0L) { "Encrypted content must not be empty" }
        require(chunkSize in 1..MAX_CHUNK_SIZE) { "Invalid chunk size: $chunkSize" }
        val chunkCount = (plaintextLength / chunkSize) + if (plaintextLength % chunkSize != 0L) 1L else 0L
        return try {
            val tagBytes = Math.multiplyExact(chunkCount, ChunkedAesCrypto.GCM_TAG_BYTES.toLong())
            Math.addExact(
                ChunkedAesCrypto.HEADER_SIZE.toLong(),
                Math.addExact(plaintextLength, tagBytes)
            )
        } catch (e: ArithmeticException) {
            throw IllegalArgumentException("Encrypted length overflow", e)
        }
    }

    private fun readExact(input: InputStream, buffer: ByteArray, length: Int) {
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read <= 0) {
                throw EOFException("Unexpected end of stream: expected $length bytes, got $offset")
            }
            offset += read
        }
    }

    private fun moveWithoutOverwrite(tempPath: Path, destPath: Path) {
        try {
            Files.createLink(destPath, tempPath)
            return
        } catch (e: FileAlreadyExistsException) {
            throw e
        } catch (ignored: UnsupportedOperationException) {
            // Fall back to non-overwriting move when hard links are unsupported.
        } catch (ignored: SecurityException) {
            // Fall back to non-overwriting move when hard links are disallowed.
        } catch (ignored: IOException) {
            // Fall back to non-overwriting move on restricted filesystems/SELinux.
        }

        if (Files.exists(destPath, LinkOption.NOFOLLOW_LINKS)) {
            throw FileAlreadyExistsException(destPath.toString())
        }
        Files.move(tempPath, destPath)
    }
}
