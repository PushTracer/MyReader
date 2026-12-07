package com.myreader.feature.video

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.myreader.core.privacy.RemoteEncryptedChunkReader
import javax.crypto.SecretKey

/**
 * AndroidX Media3 DataSource for zero-plaintext cloud & LAN viewing of AES-256-GCM `.mrv` videos.
 * Streams 64KB encrypted chunks over HTTP/HTTPS `Range`, decrypts directly in RAM, and feeds hardware MediaCodec!
 */
@OptIn(UnstableApi::class)
class RemoteEncryptedHttpDataSource(
    private val remoteUrl: String,
    private val secretKey: SecretKey,
    private val headers: Map<String, String> = emptyMap(),
    private val dynamicHeadersProvider: (() -> Map<String, String>)? = null
) : BaseDataSource(/* isNetwork = */ true) {

    private var reader: RemoteEncryptedChunkReader? = null
    private var currentUri: Uri? = null
    private var readPosition: Long = 0L
    private var bytesRemaining: Long = 0L

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        currentUri = dataSpec.uri
        val r = RemoteEncryptedChunkReader(
            url = remoteUrl,
            secretKey = secretKey,
            headers = headers,
            dynamicHeadersProvider = dynamicHeadersProvider
        )
        val totalPlain = r.open()
        reader = r

        readPosition = dataSpec.position
        val available = (totalPlain - readPosition).coerceAtLeast(0L)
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
        val r = reader ?: return C.RESULT_END_OF_INPUT

        val toRead = minOf(length.toLong(), bytesRemaining).toInt()
        val n = r.readAt(readPosition, buffer, offset, toRead)
        if (n <= 0) return C.RESULT_END_OF_INPUT

        readPosition += n
        bytesRemaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        val hadOpen = reader != null
        reader?.close()
        reader = null
        currentUri = null
        if (hadOpen) transferEnded()
    }

    class Factory(
        private val remoteUrl: String,
        private val secretKey: SecretKey,
        private val headers: Map<String, String> = emptyMap(),
        private val dynamicHeadersProvider: (() -> Map<String, String>)? = null
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = RemoteEncryptedHttpDataSource(
            remoteUrl = remoteUrl,
            secretKey = secretKey,
            headers = headers,
            dynamicHeadersProvider = dynamicHeadersProvider
        )
    }
}
