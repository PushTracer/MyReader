package com.myreader.feature.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.myreader.core.memory.SafeBitmapDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import kotlin.math.min

enum class PdfPageLayout(val label: String, val subtitle: String) {
    ORIGINAL_FIT("原图比例无白边", "每页尺寸贴合原图，最适合图集与漫画"),
    UNIFORM_WIDTH("统一宽度自适应", "所有图片统一为 595pt 宽，高度自适应"),
    STANDARD_A4("标准 A4 居中", "固定 A4 纸张尺寸并保留优雅留白")
}

data class StitchImageSpec(
    val uri: Uri,
    val displayName: String,
    val modifiedTime: Long,
    val exifTakenTime: Long,
    val sizeBytes: Long,
    val rotationDegrees: Int = 0
)

/**
 * High-performance streaming JPEG-to-PDF 1.4 generator.
 * - Streams ONE image at a time directly to disk so stitching 200+ photos never causes OOM.
 * - Embeds unaltered JPEG bytes directly as `/Filter /DCTDecode` XObject (zero quality loss, blazing fast).
 * - Converts PNG/WebP/rotated images on-the-fly with immediate Bitmap recycling.
 */
object StreamingPdfBuilder {

    private const val A4_W = 595.28f
    private const val A4_H = 841.89f

    /**
     * Thread-safe streaming PDF build entry point.
     */
    suspend fun stitchToPdf(
        context: Context,
        images: List<StitchImageSpec>,
        outputFile: File,
        layout: PdfPageLayout = PdfPageLayout.ORIGINAL_FIT,
        jpegQuality: Int = 88,
        directEmbedJpegWhenPossible: Boolean = true,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            require(images.isNotEmpty()) { "请至少选择一张图片" }
            outputFile.parentFile?.mkdirs()

            data class StagedPage(
                val imgObjId: Int,
                val contentObjId: Int,
                val pageW: Float,
                val pageH: Float
            )

            BufferedOutputStream(FileOutputStream(outputFile), 64 * 1024).use { rawOut ->
                val out = CountingOutputStream(rawOut)
                val offsets = mutableListOf<Long>()
                val stagedPages = mutableListOf<StagedPage>()

                fun startObject(): Int {
                    val objId = offsets.size + 1
                    offsets.add(out.bytesWritten)
                    out.writeAscii("$objId 0 obj\n")
                    return objId
                }

                fun endObject() {
                    out.writeAscii("\nendobj\n")
                }

                out.writeAscii("%PDF-1.4\n")
                out.write(byteArrayOf('%'.code.toByte(), 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), '\n'.code.toByte()))

                images.forEachIndexed { index, spec ->
                    coroutineContext.ensureActive()
                    onProgress(index, images.size)
                    val prepared = prepareJpegPayload(
                        context = context,
                        spec = spec,
                        jpegQuality = jpegQuality,
                        allowDirectEmbed = directEmbedJpegWhenPossible
                    ) ?: return@forEachIndexed

                    val (pageW, pageH, drawX, drawY, drawW, drawH) = computePlacement(
                        prepared.width,
                        prepared.height,
                        layout
                    )

                    val imgObjId = startObject()
                    out.writeAscii(
                        "<< /Type /XObject /Subtype /Image /Width ${prepared.width} /Height ${prepared.height} " +
                            "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode " +
                            "/Length ${prepared.jpegBytes.size} >>\nstream\n"
                    )
                    out.write(prepared.jpegBytes)
                    out.writeAscii("\nendstream")
                    endObject()

                    val contentCmd = "q\n${fmt(drawW)} 0 0 ${fmt(drawH)} ${fmt(drawX)} ${fmt(drawY)} cm\n/Im0 Do\nQ\n"
                    val contentBytes = contentCmd.toByteArray(Charsets.US_ASCII)
                    val contentObjId = startObject()
                    out.writeAscii("<< /Length ${contentBytes.size} >>\nstream\n")
                    out.write(contentBytes)
                    out.writeAscii("endstream")
                    endObject()

                    stagedPages.add(StagedPage(imgObjId, contentObjId, pageW, pageH))
                }

                require(stagedPages.isNotEmpty()) { "所选图片均无法解码" }

                // Predict exact object ID of the Pages tree (right after all Page objects)
                val pagesTreeObjId = offsets.size + stagedPages.size + 1
                val pageIds = mutableListOf<Int>()

                for (p in stagedPages) {
                    val pageId = startObject()
                    out.writeAscii(
                        "<< /Type /Page /Parent $pagesTreeObjId 0 R " +
                            "/MediaBox [0 0 ${fmt(p.pageW)} ${fmt(p.pageH)}] " +
                            "/Resources << /XObject << /Im0 ${p.imgObjId} 0 R >> >> " +
                            "/Contents ${p.contentObjId} 0 R >>"
                    )
                    endObject()
                    pageIds.add(pageId)
                }

                // Pages Tree Object
                val actualPagesObjId = startObject()
                check(actualPagesObjId == pagesTreeObjId)
                val kidsRef = pageIds.joinToString(" ") { "$it 0 R" }
                out.writeAscii("<< /Type /Pages /Kids [ $kidsRef ] /Count ${pageIds.size} >>")
                endObject()

                // Root Catalog Object
                val catalogObjId = startObject()
                out.writeAscii("<< /Type /Catalog /Pages $actualPagesObjId 0 R >>")
                endObject()

                // Cross-reference table (xref)
                val xrefPos = out.bytesWritten
                out.writeAscii("xref\n0 ${offsets.size + 1}\n")
                out.writeAscii("0000000000 65535 f \n")
                for (offset in offsets) {
                    out.writeAscii(String.format(java.util.Locale.US, "%010d 00000 n \n", offset))
                }

                out.writeAscii(
                    "trailer\n<< /Size ${offsets.size + 1} /Root $catalogObjId 0 R >>\n" +
                        "startxref\n$xrefPos\n%%EOF\n"
                )
                out.flush()
            }

            coroutineContext.ensureActive()
            onProgress(images.size, images.size)
            outputFile
        }
    }

    private data class PreparedJpeg(val jpegBytes: ByteArray, val width: Int, val height: Int)

    private fun prepareJpegPayload(
        context: Context,
        spec: StitchImageSpec,
        jpegQuality: Int,
        allowDirectEmbed: Boolean
    ): PreparedJpeg? {
        val header = ByteArray(2)
        val headerRead = context.contentResolver.openInputStream(spec.uri)?.use { inp ->
            inp.read(header)
        } ?: return null
        if (headerRead < 2) return null

        val exifRotation = readExifRotation(context, spec.uri)
        val totalRotation = (exifRotation + spec.rotationDegrees) % 360

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val openedBounds = context.contentResolver.openInputStream(spec.uri)?.use { inp ->
            BitmapFactory.decodeStream(inp, null, bounds)
            true
        } ?: false
        if (!openedBounds || bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val maxDirectEmbedBytes = 16L * 1024L * 1024L
        val isRawJpeg = (header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte())
        if (allowDirectEmbed && isRawJpeg && totalRotation == 0 && jpegQuality >= 95 &&
            (spec.sizeBytes <= 0L || spec.sizeBytes <= maxDirectEmbedBytes)
        ) {
            val rawBytes = context.contentResolver.openInputStream(spec.uri)?.use { inp ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    if (out.size() + n > maxDirectEmbedBytes) return@use null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            if (rawBytes != null && rawBytes.size >= 4) {
                return PreparedJpeg(rawBytes, bounds.outWidth, bounds.outHeight)
            }
        }

        // Decode with safe downsampling cap (max ~2400px long edge & 4.5MP) to prevent OOM on 48MP photos
        val sample = SafeBitmapDecoder.computeInSampleSize(
            srcWidth = bounds.outWidth,
            srcHeight = bounds.outHeight,
            maxWidth = 2400,
            maxHeight = 2400,
            maxPixels = 4_500_000
        )

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val decoded = try {
            context.contentResolver.openInputStream(spec.uri)?.use { inp ->
                BitmapFactory.decodeStream(inp, null, decodeOpts)
            }
        } catch (_: OutOfMemoryError) {
            decodeOpts.inSampleSize = (decodeOpts.inSampleSize * 2).coerceAtLeast(2)
            runCatching {
                context.contentResolver.openInputStream(spec.uri)?.use { inp ->
                    BitmapFactory.decodeStream(inp, null, decodeOpts)
                }
            }.getOrNull()
        } ?: return null

        val oriented = if (totalRotation != 0) {
            val matrix = Matrix().apply { postRotate(totalRotation.toFloat()) }
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else decoded

        val baos = ByteArrayOutputStream()
        oriented.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(55, 98), baos)
        val outW = oriented.width
        val outH = oriented.height
        oriented.recycle()
        return PreparedJpeg(baos.toByteArray(), outW, outH)
    }

    private fun readExifRotation(context: Context, uri: Uri): Int = runCatching {
        context.contentResolver.openInputStream(uri)?.use { inp ->
            val exif = ExifInterface(inp)
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } ?: 0
    }.getOrDefault(0)

    private data class Placement(
        val pageW: Float,
        val pageH: Float,
        val drawX: Float,
        val drawY: Float,
        val drawW: Float,
        val drawH: Float
    )

    private fun computePlacement(imgW: Int, imgH: Int, layout: PdfPageLayout): Placement {
        val fw = imgW.toFloat()
        val fh = imgH.toFloat()
        return when (layout) {
            PdfPageLayout.ORIGINAL_FIT -> {
                // Keep exact aspect ratio normalized to comfortable 595pt base width or height
                val scale = min(595.28f / fw, 1.0f)
                val pw = fw * scale
                val ph = fh * scale
                Placement(pw, ph, 0f, 0f, pw, ph)
            }
            PdfPageLayout.UNIFORM_WIDTH -> {
                val pw = A4_W
                val ph = fh * (pw / fw)
                Placement(pw, ph, 0f, 0f, pw, ph)
            }
            PdfPageLayout.STANDARD_A4 -> {
                val margin = 28f
                val availW = A4_W - margin * 2
                val availH = A4_H - margin * 2
                val scale = min(availW / fw, availH / fh)
                val dw = fw * scale
                val dh = fh * scale
                Placement(A4_W, A4_H, (A4_W - dw) / 2f, (A4_H - dh) / 2f, dw, dh)
            }
        }
    }

    private fun fmt(v: Float): String = String.format(java.util.Locale.US, "%.2f", v)

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            bytesWritten += len
        }

        fun writeAscii(text: String) {
            val bytes = text.toByteArray(Charsets.US_ASCII)
            write(bytes, 0, bytes.size)
        }

        override fun flush() = delegate.flush()
    }
}
