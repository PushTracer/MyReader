package com.myreader.core.external

import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import kotlinx.serialization.Serializable
import java.util.Locale
import java.util.UUID

@Serializable
enum class ExternalSourceKind(val label: String) {
    SAF("授权文件夹"),
    WEBDAV("WebDAV"),
    OPDS("OPDS")
}

@Serializable
data class ExternalSource(
    val id: String,
    val name: String,
    val kind: ExternalSourceKind,
    val location: String,
    val username: String = "",
    val ownsReadGrant: Boolean = false
)

@Serializable
data class ExternalEntry(
    val title: String,
    val location: String,
    val mediaType: MediaType? = null,
    val size: Long = 0,
    val detail: String = "",
    val revision: String = "",
    val identity: String = location
) {
    val isFolder: Boolean get() = mediaType == null
}

@Serializable
data class ExternalPage(val entries: List<ExternalEntry>, val next: String? = null)

@Serializable
data class ExternalProgress(
    val position: Long,
    val total: Long,
    val fraction: Float,
    val openedAt: Long = System.currentTimeMillis()
)

internal fun externalId(vararg parts: String): String =
    UUID.nameUUIDFromBytes(parts.joinToString("\u0000").toByteArray(Charsets.UTF_8)).toString()

internal fun supportedExternalMedia(name: String, contentType: String): MediaType? {
    val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val mime = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
    return when (extension) {
        "pdf", "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif",
        "epub", "docx", "pptx", "cbz", "cbr", "cb7", "zip",
        "mp4", "mkv", "webm", "mov", "avi",
        "mp3", "m4b", "m4a", "ogg", "wav", "flac", "aac" ->
            LocalLibraryManager.detectMediaType(name, "")
        "txt", "md", "markdown", "log" -> MediaType.TEXT
        else -> when {
            mime == "application/pdf" -> MediaType.PDF
            mime == "application/epub+zip" -> MediaType.EPUB
            mime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> MediaType.WORD
            mime == "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> MediaType.PPT
            mime in setOf(
                "application/vnd.comicbook+zip",
                "application/vnd.comicbook-rar",
                "application/x-cbr",
                "application/x-cbz",
                "application/x-7z-compressed",
                "application/zip"
            ) -> MediaType.COMIC
            mime.startsWith("image/") -> MediaType.IMAGE
            mime.startsWith("video/") -> MediaType.VIDEO
            mime.startsWith("audio/") -> MediaType.AUDIO
            mime in setOf("text/plain", "text/markdown") -> MediaType.TEXT
            else -> null
        }
    }
}
