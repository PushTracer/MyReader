package com.myreader.feature.video

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.myreader.core.privacy.ChunkedAesCrypto
import java.io.File
import javax.crypto.SecretKey

/**
 * Zero-temp-file AndroidX Media3 DataSource that streams & seeks AES-256-GCM chunk-encrypted
 * videos directly from the Privacy Vault straight into hardware MediaCodec decoders.
 */
@OptIn(UnstableApi::class)
class EncryptedVaultDataSource(
    private val encryptedFile: File,
    private val secretKey: SecretKey
) : BaseDataSource(/* isNetwork = */ false) {

    private var decryptor: ChunkedAesCrypto.RandomAccessDecryptor? = null
    private var currentUri: Uri? = null
    private var readPosition: Long = 0L
    private var bytesRemaining: Long = 0L

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        currentUri = dataSpec.uri
        val dec = ChunkedAesCrypto.RandomAccessDecryptor(encryptedFile, secretKey)
        decryptor = dec

        readPosition = dataSpec.position
        val available = (dec.plaintextLength - readPosition).coerceAtLeast(0L)
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            minOf(available, dataSpec.length)
        } else {
            available
        }
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining <= 0L) return C.RESULT_END_OF_INPUT
        val dec = decryptor ?: return C.RESULT_END_OF_INPUT

        val toRead = minOf(length.toLong(), bytesRemaining).toInt()
        val read = dec.readAt(readPosition, buffer, offset, toRead)
        if (read <= 0) return C.RESULT_END_OF_INPUT

        readPosition += read
        bytesRemaining -= read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        val hadOpen = decryptor != null
        decryptor?.close()
        decryptor = null
        currentUri = null
        if (hadOpen) transferEnded()
    }

    class Factory(
        private val encryptedFile: File,
        private val secretKey: SecretKey
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = EncryptedVaultDataSource(encryptedFile, secretKey)
    }
}
