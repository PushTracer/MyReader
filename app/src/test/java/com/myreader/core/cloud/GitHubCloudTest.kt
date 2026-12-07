package com.myreader.core.cloud

import com.myreader.core.privacy.ChunkedAesCrypto
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.spec.SecretKeySpec

class GitHubCloudTest {
    @get:Rule
    val files = TemporaryFolder()

    @Test
    fun contentsRevalidatesEtagsAndUsesTheReadShaForWrites() {
        val content = "first".encodeToByteArray()
        val requests = mutableListOf<Request>()
        val client = cloud { request ->
            requests.add(request)
            when (requests.size) {
                1 -> request.reply(200, contents("old", content), "ETag" to "W/\"old\"")
                2 -> request.reply(304)
                3 -> {
                    val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                    assertEquals("old", parseObject(body.encodeToByteArray()).requiredString("sha"))
                    assertEquals("work/topic", parseObject(body.encodeToByteArray()).requiredString("branch"))
                    request.reply(200)
                }
                4 -> request.reply(200, contents("new", byteArrayOf(10)))
                else -> error("Unexpected request")
            }
        }

        assertArrayEquals(content, client.readContents("myreader-sync.json")!!.bytes)
        assertArrayEquals(content, client.readContents("myreader-sync.json")!!.bytes)
        assertEquals("W/\"old\"", requests[1].header("If-None-Match"))
        assertEquals("work/topic", requests.first().url.queryParameter("ref"))
        assertTrue(client.putContents("myreader-sync.json", byteArrayOf(10), "sync", "old"))
        assertEquals("new", client.readContents("myreader-sync.json")!!.sha)
        assertNull(requests.last().header("If-None-Match"))
    }

    @Test
    fun missingShaValidationIsRetriableOnlyWhenAnotherWriterChangedTheFile() {
        var changed = true
        val client = cloud { request ->
            if (request.method == "PUT") request.reply(422)
            else if (changed) request.reply(200, contents("new", byteArrayOf(1)))
            else request.reply(404)
        }
        assertFalse(client.putContents("myreader-sync.json", byteArrayOf(1), "sync", null))
        changed = false
        assertThrows(IOException::class.java) {
            client.putContents("myreader-sync.json", byteArrayOf(1), "sync", null)
        }
    }

    @Test
    fun largeMetadataReadsTheExactBlobRevision() {
        val content = "versioned".encodeToByteArray()
        val client = cloud { request ->
            if (request.url.encodedPath.endsWith("/git/blobs/revision")) {
                assertEquals(RAW_ACCEPT, request.header("Accept"))
                request.reply(200, content.decodeToString())
            } else {
                request.reply(200, """{"sha":"revision","size":9,"encoding":"none","content":""}""")
            }
        }
        assertArrayEquals(content, client.readContents("vault/manifest.mrv")!!.bytes)
    }

    @Test
    fun assetUploadUsesFixedLengthBinaryOnGitHubUploads() {
        val bytes = ByteArray((CONTENTS_FILE_LIMIT + 13).toInt()) { it.toByte() }
        var streamed = false
        val client = cloud { request ->
            when {
                request.url.encodedPath.contains("/releases/tags/myreader-storage-") -> request.reply(404)
                request.url.host == "uploads.github.com" -> {
                    assertEquals("/repos/owner/repo/releases/91/assets", request.url.encodedPath)
                    assertTrue(request.url.queryParameter("name")!!.endsWith(".mrv"))
                    assertEquals("Bearer secret-token", request.header("Authorization"))
                    assertEquals(ASSET_ACCEPT, request.body!!.contentType().toString())
                    assertEquals(bytes.size.toLong(), request.body!!.contentLength())
                    assertTrue(request.body!!.isOneShot())
                    val buffer = Buffer()
                    request.body!!.writeTo(buffer)
                    assertArrayEquals(bytes, buffer.readByteArray())
                    request.reply(201, """{"id":76,"size":${bytes.size}}""")
                }
                else -> {
                    assertEquals("POST", request.method)
                    assertEquals("/repos/owner/repo/releases", request.url.encodedPath)
                    assertFalse(streamed)
                    request.reply(201, """{"id":91}""")
                }
            }
        }
        val body = streamingAssetBody(bytes.size.toLong()) { output ->
            streamed = true
            output.write(bytes)
        }
        assertEquals(76L, client.uploadAsset(body, ".mrv"))
        assertTrue(streamed)
    }

    @Test
    fun assetRedirectStripsCredentialsAndRetainsRange() {
        val client = cloud { request ->
            assertEquals("bytes=0-0", request.header("Range"))
            if (request.url.host == "api.github.com") {
                assertEquals("Bearer secret-token", request.header("Authorization"))
                request.reply(302, "", "Location" to "https://release-assets.githubusercontent.com/item?sig=example")
            } else {
                assertEquals("release-assets.githubusercontent.com", request.url.host)
                assertNull(request.header("Authorization"))
                assertNull(request.header("X-GitHub-Api-Version"))
                request.reply(206, "M", "Content-Range" to "bytes 0-0/1000")
            }
        }
        client.requireAssetRange(11)
    }

    @Test
    fun redirectsRejectForeignHostsAndDowngrades() {
        for (target in listOf(
            "https://api.github.com.example.com/asset",
            "http://release-assets.githubusercontent.com/asset",
            "https://release-assets.githubusercontent.com:444/asset",
            "https://release-assets.githubusercontent.com@proxy.example.com/asset"
        )) {
            var requests = 0
            val client = cloud { request ->
                requests++
                request.reply(302, "", "Location" to target)
            }
            assertThrows(IOException::class.java) {
                client.download(client.assetUrl(1), ASSET_ACCEPT) { it.string() }
            }
            assertEquals(1, requests)
        }
    }

    @Test
    fun assetResumeChecksContentRangeAndRestartsWhenRangeIsIgnored() {
        var code = 206
        var range = "bytes 4-7/8"
        val client = cloud { request ->
            assertEquals("bytes=4-", request.header("Range"))
            request.reply(code, if (code == 200) "12345678" else "5678", "Content-Range" to range)
        }
        val consume: (okhttp3.ResponseBody, Long) -> Pair<Long, String> = { body, offset -> offset to body.string() }
        assertEquals(4L to "5678", client.downloadAsset(11, 4, 8, consume))
        range = "bytes 3-7/8"
        assertThrows(IllegalArgumentException::class.java) { client.downloadAsset(11, 4, 8, consume) }
        code = 200
        assertEquals(0L to "12345678", client.downloadAsset(11, 4, 8, consume))
    }

    @Test
    fun videoClientRejectsFullAssetResponsesBeforeBuffering() {
        val client = GitHubCloudClient(config, OkHttpClient())
        val player = client.videoClient(asset = true).newBuilder()
            .addInterceptor { it.request().reply(200, "whole file") }.build()
        val request = Request.Builder().url(client.assetUrl(11)).header("Range", "bytes=0-31").build()
        assertThrows(IOException::class.java) { player.newCall(request).execute() }
    }

    @Test
    fun proxyAcceptsOnlyHostAndPort() {
        assertNull(parseGitHubProxy(""))
        val proxy = parseGitHubProxy("[::1]:7890")!!
        assertEquals(Proxy.Type.HTTP, proxy.type())
        assertEquals("::1", (proxy.address() as InetSocketAddress).hostString)
        assertEquals(7890, (proxy.address() as InetSocketAddress).port)
        listOf("https://mirror.example.com", "user:secret@localhost:7890", "localhost:7890/path", "host:0", "host:70000")
            .forEach { assertThrows(IllegalArgumentException::class.java) { parseGitHubProxy(it) } }
        assertFalse(config.toString().contains(config.token))
    }

    @Test
    fun legacyMetadataMergesProgressCategoriesAndDeduplicatesBookmarks() {
        val old = Json.decodeFromString<SyncManifest>(
            """{"updatedAt":5,"records":[{"title":"Book","mediaType":"DOCX","lastPosition":7,"totalUnits":100,"progress":0.07,"lastOpenedAt":5}]}"""
        )
        val note = SyncBookmarkRecord("Book", "DOCX", "Here", 7, note = "Keep", createdAt = 4)
        val remote = old.copy(
            records = old.records + SyncProgressRecord("Remote only", "PDF", 3, 10, 0.3f, 12),
            bookmarks = listOf(note)
        )
        val local = SyncManifest(
            records = listOf(SyncProgressRecord("Book", "WORD", 2, 100, 0.02f, 9, "Novels", 3)),
            bookmarks = listOf(note.copy(mediaType = "WORD"), note.copy(createdAt = 8, note = "Another"))
        )
        val merged = mergeCloudMetadata(remote, local, 20)
        assertEquals(listOf("Book", "Remote only"), merged.records.map { it.title })
        assertEquals(2L, merged.records.first().lastPosition)
        assertEquals("Novels", merged.records.first().folderTag)
        assertEquals(listOf("Keep", "Another"), merged.bookmarks.map { it.note })
        assertEquals(merged, mergeCloudMetadata(merged, local, 21))
        assertEquals(merged, mergeCloudMetadata(local, remote, 20))
    }

    @Test
    fun localCategoryChangeOnlyWinsWhenObservedFolderChanges() {
        val remote = SyncProgressRecord("Book", "PDF", 1, 5, 0.2f, 7, "Remote", 10)
        assertEquals(null to null, categoryChange("Local", "Local", remote, 8))
        assertEquals(null to null, categoryChange("GitHub 云端", null, null, 8))
        assertEquals("默认书架" to 11L, categoryChange("默认书架", "Local", remote, 8))
    }

    @Test
    fun mrvDownloadRekeysLegacyAndModernFormatsInChunks() {
        val plaintext = ByteArray((CONTENTS_FILE_LIMIT + 311).toInt()) { (it / 11).toByte() }
        val cloudKey = SecretKeySpec(ByteArray(32) { 4 }, "AES")
        val localKey = SecretKeySpec(ByteArray(32) { 9 }, "AES")
        val legacy = ByteArrayOutputStream().also {
            ChunkedAesCrypto.encryptStreamLegacyWithoutAad(plaintext.inputStream(), it, plaintext.size.toLong(), cloudKey)
        }.toByteArray()
        val modern = ChunkedAesCrypto.encryptBytes(plaintext, cloudKey)
        for (bytes in listOf(legacy, modern)) {
            val restored = files.newFile()
            val length = writeCloudFile(restored) { rekeyCloudMrv(bytes.inputStream(), it, cloudKey, localKey) }
            assertEquals(plaintext.size.toLong(), length)
            assertEquals(restored.length(), localMrvLength(restored))
            assertArrayEquals(plaintext, ChunkedAesCrypto.decryptBytes(restored.readBytes(), localKey))
        }
    }

    @Test
    fun interruptedOrInvalidMrvDoesNotReplaceTheDestination() {
        val key = SecretKeySpec(ByteArray(32) { 1 }, "AES")
        val encrypted = ChunkedAesCrypto.encryptBytes(ByteArray(100_000), key)
        val target = files.newFile().apply { writeText("previous file") }
        val truncated = encrypted.copyOf(encrypted.size - 1)
        assertThrows(EOFException::class.java) {
            writeCloudFile(target) { rekeyCloudMrv(truncated.inputStream(), it, key, key) }
        }
        val wrongKey = SecretKeySpec(ByteArray(32) { 2 }, "AES")
        assertThrows(AEADBadTagException::class.java) {
            writeCloudFile(target) { rekeyCloudMrv(encrypted.inputStream(), it, wrongKey, key) }
        }
        assertThrows(IllegalStateException::class.java) {
            writeCloudFile(target) { rekeyCloudMrv((encrypted + 0.toByte()).inputStream(), it, key, key) }
        }
        assertEquals("previous file", target.readText())
        assertEquals(listOf(target), files.root.listFiles()!!.toList())
    }

    private val config = GitHubSyncConfig(token = "secret-token", owner = "owner", repo = "repo", branch = "work/topic")

    private fun cloud(reply: (Request) -> Response): GitHubCloudClient =
        GitHubCloudClient(config, OkHttpClient.Builder().addInterceptor { reply(it.request()) }.build())

    private fun contents(sha: String, bytes: ByteArray) =
        """{"sha":"$sha","encoding":"base64","size":${bytes.size},"content":"${Base64.getEncoder().encodeToString(bytes)}"}"""

    private fun Request.reply(code: Int, text: String = "", vararg headers: Pair<String, String>): Response =
        Response.Builder().request(this).protocol(Protocol.HTTP_1_1).code(code).message("Test response")
            .body(text.toResponseBody()).apply { headers.forEach { (key, value) -> header(key, value) } }.build()
}
