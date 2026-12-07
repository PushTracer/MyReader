package com.myreader.core.lan

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Serializable
internal data class LanPairingCode(
    val type: String,
    val candidateUrls: List<String>,
    val port: Int,
    val deviceId: String,
    val pairingToken: String
) {
    fun lanUrls(): List<String> = candidateUrls.mapNotNull { candidate ->
        candidate.toHttpUrlOrNull()?.takeIf {
            LanSyncServer.isPrivateLanIp(it.host) && it.port == port &&
                it.username.isEmpty() && it.password.isEmpty() && it.encodedPath == "/" &&
                it.query == null && it.fragment == null
        }?.toString()?.trimEnd('/')
    }.distinct()

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(raw: String): LanPairingCode {
            require(raw.length <= 8192) { "配对码过长" }
            val code = json.decodeFromString<LanPairingCode>(raw)
            require(code.type == "myreader-pair-v1" && code.port in 1..65535 &&
                code.deviceId.isNotBlank() && code.pairingToken.isNotBlank() &&
                code.candidateUrls.size in 1..16 && code.lanUrls().isNotEmpty()
            ) { "配对码无效或没有可用的局域网地址" }
            return code
        }
    }
}

internal fun decodePairingQr(context: Context, uri: Uri): String {
    val resolver = context.contentResolver
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    require(options.outWidth > 0 && options.outHeight > 0) { "无法读取二维码图像" }
    options.inSampleSize = 1
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 2048) {
        options.inSampleSize *= 2
    }
    options.inJustDecodeBounds = false
    val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        ?: error("无法读取二维码图像")
    try {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
    } finally {
        bitmap.recycle()
    }
}
