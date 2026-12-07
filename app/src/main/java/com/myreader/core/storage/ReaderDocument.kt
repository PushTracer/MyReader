package com.myreader.core.storage

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.IOException
import java.io.InputStream

/** A read-only document granted by Android's Storage Access Framework. */
class ReaderDocument(private val resolver: ContentResolver, val uri: Uri) {
    fun openStream(): InputStream =
        resolver.openInputStream(uri) ?: throw IOException("无法读取所选文件")

    fun openDescriptor(): ParcelFileDescriptor =
        resolver.openFileDescriptor(uri, "r") ?: throw IOException("无法打开所选文件")
}
