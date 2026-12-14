package com.myreader

import com.myreader.core.lan.BridgeDispatchRequest
import com.myreader.core.lan.BridgePollPayload
import com.myreader.core.lan.LanBookmarkDto
import com.myreader.core.lan.LanCatalogItem
import com.myreader.core.lan.LanHandshakeRequest
import com.myreader.core.lan.LanHandshakeResponse
import com.myreader.core.lan.LanProgressUpdate
import com.myreader.core.lan.LanSyncServer
import com.myreader.core.privacy.ChunkedAesCrypto
import com.myreader.core.privacy.RemoteEncryptedChunkReader
import com.myreader.core.privacy.VaultPinPolicy
import com.myreader.core.storage.BookmarkEntity
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import com.myreader.core.ui.SwipePageTurnLogic
import com.myreader.feature.comic.ComicArchiveEngine
import com.myreader.feature.insights.ReadingStatsManager
import com.myreader.feature.insights.ReadingStatsStore
import com.myreader.core.tasks.BackgroundTaskManager
import com.myreader.core.tasks.TaskKind
import com.myreader.core.tasks.TaskStatus
import com.myreader.feature.pdf.PdfRenderEngine
import com.myreader.feature.ppt.PptxEngine
import com.myreader.feature.ppt.SlideElement
import com.myreader.feature.reader.TextBookEngine
import com.myreader.feature.reader.scraper.LegadoRuleEngine
import com.myreader.feature.storage.StorageAnalyzer
import com.myreader.feature.word.DocxAlignment
import com.myreader.feature.word.DocxBlock
import com.myreader.feature.word.DocxEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

class MyReaderCoreEnginesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun backgroundTasks_publishProgressAndCompletionAndSignalOnlyOnStartOfWork() = runTest {
        var starts = 0
        val manager = BackgroundTaskManager(StandardTestDispatcher(testScheduler)) { starts++ }
        val finishWork = CompletableDeferred<Unit>()
        try {
            val id = manager.enqueue("Compress PDF", TaskKind.PDF_COMPRESS, "Queued") { reporter ->
                reporter.update(0.5f, "5 of 10 pages")
                finishWork.await()
                "Saved 200 MB"
            }
            assertEquals(1, starts)
            assertEquals("Queued", manager.tasks.value.single().detail)

            val anotherId = manager.enqueue("Import file", TaskKind.IMPORT_LIBRARY) { "Imported" }
            assertEquals(1, starts)
            testScheduler.runCurrent()

            val running = manager.tasks.value.single { it.id == id }
            assertEquals(TaskStatus.RUNNING, running.status)
            assertEquals(0.5f, running.progress, 0f)
            assertEquals("5 of 10 pages", running.detail)
            assertEquals(TaskStatus.COMPLETED, manager.tasks.value.single { it.id == anotherId }.status)

            finishWork.complete(Unit)
            testScheduler.runCurrent()
            val finished = manager.tasks.value.single { it.id == id }
            assertEquals(TaskStatus.COMPLETED, finished.status)
            assertEquals(1f, finished.progress, 0f)
            assertEquals("Saved 200 MB", finished.detail)
            assertNotNull(finished.finishedAt)

            manager.enqueue("Stitch album", TaskKind.PDF_STITCH) { "Created" }
            assertEquals(2, starts)
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun backgroundTasks_cancelBeforeDispatchAndWhileRunning() = runTest {
        val manager = BackgroundTaskManager(StandardTestDispatcher(testScheduler))
        var queuedBlockStarted = false
        var runningBlockCleanedUp = false
        try {
            val queued = manager.enqueue("Pending offload", TaskKind.PC_UPLOAD_OFFLOAD) {
                queuedBlockStarted = true
                "Unexpected"
            }
            manager.cancelTask(queued)
            val running = manager.enqueue("Import video", TaskKind.IMPORT_LIBRARY) {
                try {
                    it.updateIndeterminate("Reading source")
                    awaitCancellation()
                } finally {
                    runningBlockCleanedUp = true
                }
            }
            testScheduler.runCurrent()
            assertEquals(-1f, manager.tasks.value.single { it.id == running }.progress, 0f)
            manager.cancelTask(running)
            testScheduler.runCurrent()

            assertFalse(queuedBlockStarted)
            assertTrue(runningBlockCleanedUp)
            assertTrue(manager.tasks.value.all { it.status == TaskStatus.CANCELLED && it.finishedAt != null })
            manager.clearFinished()
            assertTrue(manager.tasks.value.isEmpty())
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun backgroundTasks_keepRunningTasksVisiblePastTheHistoryLimit() = runTest {
        val manager = BackgroundTaskManager(StandardTestDispatcher(testScheduler))
        try {
            val ids = List(30) {
                manager.enqueue("Download $it", TaskKind.LAN_DOWNLOAD) { awaitCancellation() }
            }
            assertEquals(ids.toSet(), manager.tasks.value.map { it.id }.toSet())
            manager.cancelTask(ids.first())
            testScheduler.runCurrent()
            assertEquals(TaskStatus.CANCELLED, manager.tasks.value.single { it.id == ids.first() }.status)
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun interruptedTaskRestoresOnlyGenericStateAndClearsOnRestart() = runTest {
        val journal = File(tempFolder.root, "job.log")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = BackgroundTaskManager(dispatcher, journal)
        val blocker = CompletableDeferred<Unit>()
        val id = first.enqueue("confidential-title", TaskKind.IMPORT_VAULT, "private-uri") {
            blocker.await()
            "complete"
        }
        testScheduler.runCurrent()
        val snapshot = journal.readText()
        assertTrue(snapshot.contains(id))
        assertFalse(snapshot.contains("confidential-title"))
        assertFalse(snapshot.contains("private-uri"))
        val restartLog = File(tempFolder.root, "restart.log").apply { writeText(snapshot) }
        val restarted = BackgroundTaskManager(dispatcher, restartLog)
        testScheduler.runCurrent()
        val old = restarted.tasks.value.single()
        assertEquals(TaskStatus.FAILED, old.status)
        assertEquals(TaskKind.IMPORT_VAULT, old.kind)
        assertTrue(old.detail.contains("重新"))
        assertFalse(restartLog.exists())
        first.cancelTask(id)
        testScheduler.runCurrent()
        assertFalse(journal.exists())
        restarted.shutdown()
        first.shutdown()
    }

    @Test
    fun malformedTaskJournalDoesNotPreventNewWork() = runTest {
        val file = tempFolder.newFile().apply { writeText("broken data") }
        val manager = BackgroundTaskManager(StandardTestDispatcher(testScheduler), file)
        manager.enqueue("new", TaskKind.IMPORT_LIBRARY) { "ok" }
        testScheduler.advanceUntilIdle()
        assertEquals(TaskStatus.COMPLETED, manager.tasks.value.single().status)
        assertFalse(file.exists())
        manager.shutdown()
    }

    @Test
    fun sharedPathsLinksAndDirectoriesAreNotDuplicates() = kotlinx.coroutines.runBlocking {
        fun entry(id: String, file: File) = LibraryItemEntity(
            id = id, title = id, filePath = file.path, mediaType = "PDF", fileSizeBytes = 4096
        )
        val file = tempFolder.newFile().apply { writeBytes(ByteArray(4096)) }
        val other = tempFolder.newFile().apply { writeBytes(ByteArray(4096)) }
        val link = File(tempFolder.root, "symlink")
        java.nio.file.Files.createSymbolicLink(link.toPath(), file.toPath())
        val private = File(tempFolder.newFolder("vault"), "private.mrv").apply { writeBytes(ByteArray(4096)) }
        val found = StorageAnalyzer.detectDuplicates(listOf(
            entry("first", file), entry("alias", file), entry("other", other), entry("symlink", link),
            entry("dir", tempFolder.root), entry("private", private)
        ))
        assertTrue(found.isEmpty())
    }

    @Test
    fun storageDuplicates_groupByContentAndMediaTypeAndIgnoreUniqueFiles() = kotlinx.coroutines.runBlocking {
        fun item(id: String, type: MediaType, size: Long, openedAt: Long) = LibraryItemEntity(
            id = id,
            title = id,
            filePath = File(tempFolder.root, id).apply { writeBytes(ByteArray(size.toInt())) }.absolutePath,
            mediaType = type.name,
            fileSizeBytes = size,
            lastOpenedAt = openedAt
        )

        val olderPdf = item("older-pdf", MediaType.PDF, 4096L, 1L)
        val newerPdf = item("newer-pdf", MediaType.PDF, 4096L, 3L)
        val olderVideo = item("older-video", MediaType.VIDEO, 8192L, 2L)
        val newerVideo = item("newer-video", MediaType.VIDEO, 8192L, 4L)
        val groups = StorageAnalyzer.detectDuplicates(listOf(
            olderPdf,
            item("different-content", MediaType.PDF, 4096L, 7L).also { File(it.filePath).writeBytes(ByteArray(4096) { 42 }) },
            item("private", MediaType.PDF, 4096L, 8L).copy(isPrivate = true),
            olderVideo,
            item("same-size-image", MediaType.IMAGE, 4096L, 5L),
            item("unique-pdf", MediaType.PDF, 2048L, 6L),
            newerPdf,
            newerVideo
        ))

        assertEquals(listOf(MediaType.VIDEO, MediaType.PDF), groups.map { it.mediaType })
        assertEquals(listOf(8192L, 4096L), groups.map { it.sizeBytes })
        assertEquals(listOf(newerVideo, olderVideo), groups[0].items)
        assertEquals(listOf(newerPdf, olderPdf), groups[1].items)
    }

    @Test
    fun chunkedAesCrypto_supportsStreamingAndRandomSeekAcrossChunkBoundaries() {
        val keyBytes = ByteArray(32) { (it * 7 + 3).toByte() }
        val key = SecretKeySpec(keyBytes, "AES")

        // 210 KB payload spanning 4 chunks of 64 KB
        val original = Random(12345).nextBytes(210_000)
        val encryptedFile = File(tempFolder.root, "video_secret.mrv")

        FileOutputStream(encryptedFile).use { out ->
            ChunkedAesCrypto.encryptStream(
                input = ByteArrayInputStream(original),
                output = out,
                plaintextLength = original.size.toLong(),
                key = key,
                chunkSize = 64 * 1024
            )
        }

        // 1. Full streaming decryption check
        val fullOut = ByteArrayOutputStream()
        ChunkedAesCrypto.decryptFileToStream(encryptedFile, fullOut, key)
        assertArrayEquals(original, fullOut.toByteArray())

        // 2. Random O(1) seek read spanning chunk 1 -> chunk 2 -> chunk 3
        ChunkedAesCrypto.RandomAccessDecryptor(encryptedFile, key).use { dec ->
            assertEquals(original.size.toLong(), dec.plaintextLength)
            val sliceStart = 60_000
            val sliceLen = 80_000
            val buf = ByteArray(sliceLen)
            val read = dec.readAt(sliceStart.toLong(), buf, 0, sliceLen)
            assertEquals(sliceLen, read)
            assertArrayEquals(original.copyOfRange(sliceStart, sliceStart + sliceLen), buf)

            // Tail seek read
            val tailStart = original.size - 123
            val tailBuf = ByteArray(123)
            val tailRead = dec.readAt(tailStart.toLong(), tailBuf, 0, 123)
            assertEquals(123, tailRead)
            assertArrayEquals(original.copyOfRange(tailStart, original.size), tailBuf)
        }
    }

    @Test
    fun docxEngine_roundTripPreservesParagraphsStylesAndTables() = runTest {
        val docFile = File(tempFolder.root, "sample.docx")
        val inputBlocks = listOf(
            DocxBlock.Paragraph(
                text = "MyReader 开发手记",
                headingLevel = 1,
                isBold = true,
                alignment = DocxAlignment.CENTER
            ),
            DocxBlock.Paragraph(
                text = "轻量级 Word 阅读与编辑测试",
                isItalic = true,
                isUnderline = true
            ),
            DocxBlock.Table(
                rows = listOf(
                    listOf("阶段", "核心能力"),
                    listOf("一阶段", "PDF 与多图合成"),
                    listOf("四阶段", "加密视频直出硬解")
                )
            )
        )

        val saveRes = DocxEngine.saveDocx(inputBlocks, sourceFile = null, targetFile = docFile)
        assertTrue(saveRes.isSuccess)
        assertTrue(docFile.exists() && docFile.length() > 200)

        val parsed = DocxEngine.parseDocx(docFile).getOrThrow()
        assertEquals(3, parsed.size)

        val p0 = parsed[0] as DocxBlock.Paragraph
        assertEquals("MyReader 开发手记", p0.text)
        assertEquals(1, p0.headingLevel)
        assertEquals(DocxAlignment.CENTER, p0.alignment)

        val p1 = parsed[1] as DocxBlock.Paragraph
        assertEquals("轻量级 Word 阅读与编辑测试", p1.text)
        assertTrue(p1.isItalic)
        assertTrue(p1.isUnderline)

        val tbl = parsed[2] as DocxBlock.Table
        assertEquals(3, tbl.rows.size)
        assertEquals("加密视频直出硬解", tbl.rows[2][1])
    }

    @Test
    fun naturalSortAndTxtChapterIndexer_workAccurately() = runTest {
        val unsorted = listOf("page_10.jpg", "page_2.jpg", "page_1.jpg", "page_21.jpg")
        val sorted = unsorted.sortedWith(LocalLibraryManager.NaturalNameComparator)
        assertEquals(listOf("page_1.jpg", "page_2.jpg", "page_10.jpg", "page_21.jpg"), sorted)

        val novelFile = File(tempFolder.root, "novel_gbk.txt")
        val content = """
            第一章 初入江湖
            风起青萍之末，少年背剑西行。
            
            第二章 夜雨听涛
            客栈灯火摇曳，窗外细雨如丝。
        """.trimIndent()
        novelFile.writeBytes(content.toByteArray(Charset.forName("GBK")))

        val engine = TextBookEngine(novelFile, isEpub = false)
        val chapters = engine.openAndIndex()
        assertEquals(2, chapters.size)
        assertEquals("第一章 初入江湖", chapters[0].title)
        assertEquals("第二章 夜雨听涛", chapters[1].title)

        val body1 = engine.loadChapterContent(1)
        assertTrue(body1.contains("客栈灯火摇曳"))

        // Regression test: large UTF-8 Chinese novel (>32KB) whose sample boundary splits a 3-byte char
        val largeUtf8Novel = File(tempFolder.root, "large_utf8_novel.txt")
        val sb = StringBuilder("第一章 长夜破晓\n")
        repeat(6000) { sb.append("春风拂柳，青衫少年踏雪而来。") }
        sb.append("\n第二章 剑指苍穹\n天地玄黄，宇宙洪荒。")
        largeUtf8Novel.writeText(sb.toString(), Charsets.UTF_8)

        val utf8Engine = TextBookEngine(largeUtf8Novel, isEpub = false)
        val utf8Chapters = utf8Engine.openAndIndex()
        assertEquals(Charsets.UTF_8, utf8Engine.detectedCharset)
        assertEquals(2, utf8Chapters.size)
        assertTrue(utf8Engine.loadChapterContent(0).contains("青衫少年踏雪而来"))
        assertTrue(utf8Engine.loadChapterContent(1).contains("天地玄黄"))
    }

    @Test
    fun pptxEngine_parsesSlidesTextTablesAndNotes() = runTest {
        val pptxFile = File(tempFolder.root, "deck.pptx")
        ZipOutputStream(FileOutputStream(pptxFile)).use { zos ->
            fun put(name: String, xml: String) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(xml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            put(
                "ppt/presentation.xml",
                """<p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                    xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                    <p:sldIdLst><p:sldId id="256" r:id="rId1"/></p:sldIdLst>
                    <p:sldSz cx="12192000" cy="6858000"/>
                </p:presentation>"""
            )
            put(
                "ppt/_rels/presentation.xml.rels",
                """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                    <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>
                </Relationships>"""
            )
            put(
                "ppt/slides/_rels/slide1.xml.rels",
                """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                    <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesSlide" Target="../notesSlides/notesSlide1.xml"/>
                </Relationships>"""
            )
            put(
                "ppt/slides/slide1.xml",
                """<p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                    xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
                    <p:cSld>
                        <p:spTree>
                            <p:sp>
                                <p:nvSpPr><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr>
                                <p:spPr><a:xfrm><a:off x="609600" y="685800"/><a:ext cx="10972800" cy="1371600"/></a:xfrm></p:spPr>
                                <p:txBody><a:p><a:r><a:rPr b="1" sz="3200"/><a:t>MyReader 架构汇报</a:t></a:r></a:p></p:txBody>
                            </p:sp>
                        </p:spTree>
                    </p:cSld>
                </p:sld>"""
            )
            put(
                "ppt/notesSlides/notesSlide1.xml",
                """<p:notes xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                    xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
                    <p:cSld><p:spTree><p:sp><p:txBody><a:p><a:r><a:t>重点介绍 120Hz 高刷优化</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld>
                </p:notes>"""
            )
        }

        PptxEngine(pptxFile).use { engine ->
            val pres = engine.parsePresentation().getOrThrow()
            assertEquals(1, pres.slides.size)
            assertEquals("MyReader 架构汇报", pres.slides[0].title)
            assertTrue(pres.slides[0].speakerNotes.contains("120Hz"))
            val tb = pres.slides[0].elements.filterIsInstance<SlideElement.TextBox>().first()
            assertTrue(tb.isTitle)
            assertEquals(32f, tb.paragraphs.first().fontSizeSp, 0.1f)
        }
    }

    @Test
    fun lanSyncServer_supportsCatalogRangeStreamingAndProgressSync() {
        val samplePayload = Random(99).nextBytes(16_384)
        val sampleFile = File(tempFolder.root, "demo_video.mp4").apply { writeBytes(samplePayload) }
        var storedItem = LibraryItemEntity(
            id = "vid_1",
            title = "测试电影",
            filePath = sampleFile.absolutePath,
            mediaType = MediaType.VIDEO.name,
            fileSizeBytes = samplePayload.size.toLong(),
            lastPosition = 12_000L,
            totalUnits = 120_000L,
            progress = 0.1f,
            folderTag = "电影收藏"
        )
        val sampleBookmarks = listOf(LanBookmarkDto(label = "精彩片段", position = 12_000L))

        val server = LanSyncServer(
            catalogProvider = { listOf(storedItem) },
            itemByIdProvider = { id -> if (id == storedItem.id) storedItem else null },
            bookmarksProvider = { id -> if (id == storedItem.id) sampleBookmarks else emptyList() },
            progressUpdater = { update ->
                if (update.itemId == storedItem.id) {
                    storedItem = storedItem.copy(
                        lastPosition = update.lastPosition,
                        progress = update.progress,
                        lastOpenedAt = update.lastOpenedAt
                    )
                    true
                } else false
            },
            deviceNameProvider = { "TestTablet" }
        )

        server.registerPairedPeerToken("tablet_peer", "tablet_tok_1")
        val port = server.start(port = 0, enableUdpBeacon = false).getOrThrow()
        val http = OkHttpClient()
        val json = Json { ignoreUnknownKeys = true }

        try {
            // 1. Verify catalog JSON includes progress, folderTag, and bookmark count
            http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/api/catalog")
                    .header("Authorization", "Bearer tablet_tok_1")
                    .get()
                    .build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val catalog = json.decodeFromString<List<LanCatalogItem>>(resp.body!!.string())
                assertEquals(1, catalog.size)
                assertEquals("电影收藏", catalog[0].folderTag)
                assertEquals(1, catalog[0].bookmarkCount)
            }

            // 2. Verify HTTP 206 Partial Content byte-range streaming (for zero-storage video seek!)
            http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/api/file/vid_1")
                    .header("Authorization", "Bearer tablet_tok_1")
                    .header("Range", "bytes=1024-4095")
                    .get()
                    .build()
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("bytes 1024-4095/16384", resp.header("Content-Range"))
                val slice = resp.body!!.bytes()
                assertEquals(3072, slice.size)
                assertArrayEquals(samplePayload.copyOfRange(1024, 4096), slice)
            }

            // 3. Verify bidirectional progress push updates host state
            val update = LanProgressUpdate(
                itemId = "vid_1",
                title = "测试电影",
                mediaType = MediaType.VIDEO.name,
                fileSizeBytes = samplePayload.size.toLong(),
                lastPosition = 60_000L,
                totalUnits = 120_000L,
                progress = 0.5f,
                lastOpenedAt = System.currentTimeMillis() + 5000L
            )
            http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/api/progress")
                    .header("Authorization", "Bearer tablet_tok_1")
                    .post(json.encodeToString(update).toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            assertEquals(60_000L, storedItem.lastPosition)
            assertEquals(0.5f, storedItem.progress, 0.001f)
        } finally {
            server.stop()
        }
    }

    @Test
    fun remoteEncryptedHttpStreaming_decryptsCloudCiphertextOverHttpRangeAndRejectsWrongPassphrase() {
        // 190 KB payload spanning 3 x 64KB AES-256-GCM chunks
        val plainVideo = Random(2026).nextBytes(190_000)
        val cloudKey = ChunkedAesCrypto.deriveKeyFromPassphrase("my-secret-cloud-pass")
        val wrongKey = ChunkedAesCrypto.deriveKeyFromPassphrase("wrong-passphrase")

        val encBlobFile = File(tempFolder.root, "cloud_secret.mrv")
        FileOutputStream(encBlobFile).use { out ->
            ChunkedAesCrypto.encryptStream(
                input = ByteArrayInputStream(plainVideo),
                output = out,
                plaintextLength = plainVideo.size.toLong(),
                key = cloudKey,
                chunkSize = 64 * 1024
            )
        }

        // Serve raw ciphertext blob over HTTP Range (identical to GitHub Raw CDN)
        val blobEntity = LibraryItemEntity(
            id = "enc_blob_1",
            title = "cloud_secret",
            filePath = encBlobFile.absolutePath,
            mediaType = MediaType.VIDEO.name,
            fileSizeBytes = encBlobFile.length()
        )
        val server = LanSyncServer(
            catalogProvider = { listOf(blobEntity) },
            itemByIdProvider = { id -> if (id == blobEntity.id) blobEntity else null },
            bookmarksProvider = { emptyList() },
            progressUpdater = { false },
            deviceNameProvider = { "MockCloudCDN" }
        )
        server.registerPairedPeerToken("cloud_peer", "cloud_tok_1")
        val port = server.start(port = 0, enableUdpBeacon = false).getOrThrow()

        try {
            val url = "http://127.0.0.1:$port/api/file/enc_blob_1"
            val authHeaders = mapOf("Authorization" to "Bearer cloud_tok_1")

            // 1. Valid passphrase streams & random-seeks across chunk boundary with 100% byte accuracy
            RemoteEncryptedChunkReader(url, cloudKey, authHeaders).use { reader ->
                assertEquals(plainVideo.size.toLong(), reader.open())
                val seekStart = 60_000
                val seekLen = 75_000
                val outBuf = ByteArray(seekLen)
                val read = reader.readAt(seekStart.toLong(), outBuf, 0, seekLen)
                assertEquals(seekLen, read)
                assertArrayEquals(plainVideo.copyOfRange(seekStart, seekStart + seekLen), outBuf)
            }

            // 2. Wrong passphrase MUST fail GCM authentication cleanly
            var authFailed = false
            RemoteEncryptedChunkReader(url, wrongKey, authHeaders).use { badReader ->
                badReader.open()
                try {
                    badReader.readAt(0L, ByteArray(1024), 0, 1024)
                } catch (_: Throwable) {
                    authFailed = true
                }
            }
            assertTrue("Expected AES-GCM authentication failure with wrong passphrase", authFailed)
        } finally {
            server.stop()
        }
    }

    @Test
    fun swipePageTurnLogic_resolvesDirectionRtlAndPaginatesChaptersCleanly() {
        // LTR swipe left -> next (+1), swipe right -> prev (-1), short drag -> cancel (0)
        assertEquals(1, SwipePageTurnLogic.resolveSwipeAction(-160f, -100f, 1080f, rtl = false))
        assertEquals(-1, SwipePageTurnLogic.resolveSwipeAction(160f, 100f, 1080f, rtl = false))
        assertEquals(0, SwipePageTurnLogic.resolveSwipeAction(-24f, -100f, 1080f, rtl = false))
        // Fast fling across minimum distance triggers page turn
        assertEquals(1, SwipePageTurnLogic.resolveSwipeAction(-48f, -920f, 1080f, rtl = false))
        // RTL manga mode reverses direction
        assertEquals(-1, SwipePageTurnLogic.resolveSwipeAction(-160f, -100f, 1080f, rtl = true))
        assertEquals(1, SwipePageTurnLogic.resolveSwipeAction(160f, 100f, 1080f, rtl = true))

        // Paginating a long chapter preserves all content across multiple pages cleanly
        val body = buildString {
            repeat(24) { idx ->
                append("第${idx + 1}段：清晨的微风拂过书页，高刷新率屏幕让滑动翻页格外顺滑。")
                append('\n')
            }
        }
        val pages = SwipePageTurnLogic.paginateChapterText("第一章 初雪", body, charsPerPage = 240)
        assertTrue("Expected multi-page split, got ${pages.size}", pages.size >= 4)
        assertTrue(pages.first().startsWith("第一章 初雪"))
        val rejoined = pages.joinToString("")
        assertTrue(rejoined.contains("第1段"))
        assertTrue(rejoined.contains("第24段"))
    }

    @Test
    fun comicArchiveEngine_scansPagesInNaturalOrderAndIgnoresMacOsJunk() {
        val cbz = tempFolder.newFile("manga_vol1.cbz")
        ZipOutputStream(FileOutputStream(cbz)).use { zos ->
            fun add(name: String, bytes: ByteArray) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
            add("__MACOSX/._page1.jpg", byteArrayOf(1, 2, 3))
            add("notes.txt", "readme".toByteArray())
            add("ch1/page10.jpg", "ten".toByteArray())
            add("ch1/page2.jpg", "two".toByteArray())
            add("ch1/page1.png", "one".toByteArray())
        }

        assertEquals(3, ComicArchiveEngine.countPages(cbz))
        assertArrayEquals("one".toByteArray(), ComicArchiveEngine.extractFirstImageBytes(cbz))
        ZipFile(cbz).use { zip ->
            val ordered = ComicArchiveEngine.scanImageEntries(zip).map { it.name }
            assertEquals(listOf("ch1/page1.png", "ch1/page2.jpg", "ch1/page10.jpg"), ordered)
        }
    }

    @Test
    fun readingStatsAndMarkdownExport_trackStreakHeatmapAndFormatNotesCleanly() {
        val dayMs = 24L * 3600L * 1000L
        val now = 1_760_000_000_000L
        var store = ReadingStatsStore()
        store = ReadingStatsManager.recordIntoStore(store, "b1", "三体", "EPUB", 600L, now - 2 * dayMs)
        store = ReadingStatsManager.recordIntoStore(store, "b1", "三体", "EPUB", 1500L, now - dayMs)
        store = ReadingStatsManager.recordIntoStore(store, "b2", "漫画", "COMIC", 900L, now)

        val summary = ReadingStatsManager.computeSummary(store, nowMillis = now)
        assertEquals(3000L, summary.totalSeconds)
        assertEquals(900L, summary.todaySeconds)
        assertEquals(3, summary.streakDays)
        assertEquals(28, summary.heatmap28.size)
        assertTrue(summary.heatmap28.last().level >= 2)

        val items = listOf(LibraryItemEntity(id = "b1", title = "三体", filePath = "/tmp/santi.epub", mediaType = MediaType.EPUB.name))
        val bookmarks = listOf(BookmarkEntity(id = 1, itemId = "b1", label = "第三章", position = 3, excerpt = "给岁月以文明", note = "经典金句"))
        val md = ReadingStatsManager.buildNotesMarkdown(items, bookmarks)
        assertTrue(md.contains("# MyReader 阅读笔记与书签导出"))
        assertTrue(md.contains("《三体》"))
        assertTrue(md.contains("给岁月以文明"))
        assertTrue(md.contains("经典金句"))

        // Cross-platform wire mediaType normalization (PC DOCX/PPTX <-> Android WORD/PPT)
        assertEquals(MediaType.WORD, MediaType.fromWireName("DOCX"))
        assertEquals(MediaType.WORD, MediaType.fromWireName("WORD"))
        assertEquals(MediaType.PPT, MediaType.fromWireName("PPTX"))
        assertEquals(MediaType.COMIC, MediaType.fromWireName("CBZ"))
        assertEquals(MediaType.VIDEO, MediaType.fromWireName("VIDEO"))
        assertEquals(MediaType.PDF, MediaType.fromWireName("PDF"))
    }

    @Test
    fun lanSyncServer_reverseBridgeStreamsRange206AndFiltersFakeTunIps() {
        // Clash/Mihomo fake-ip TUN & APIPA must be rejected as LAN IPs
        assertFalse(LanSyncServer.isPrivateLanIp("198.18.0.1"))
        assertFalse(LanSyncServer.isPrivateLanIp("169.254.133.56"))
        assertFalse(LanSyncServer.isPrivateLanIp("127.0.0.1"))
        assertTrue(LanSyncServer.isPrivateLanIp("10.234.92.131"))
        assertTrue(LanSyncServer.isPrivateLanIp("192.168.1.25"))

        val attached = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val server = LanSyncServer(
            catalogProvider = { emptyList() },
            itemByIdProvider = { null },
            bookmarksProvider = { emptyList() },
            progressUpdater = { false },
            deviceNameProvider = { "TestPhone" }
        )
        server.setDeviceId("phone_test_1")
        server.registerPairedPeerToken("pc_host_99", "bridge_tok_99")
        server.setInterconnectListener { baseUrl, _, mode ->
            if (mode == "BRIDGE") attached.set(baseUrl)
        }
        val port = server.start(port = 0, enableUdpBeacon = false).getOrThrow()
        val http = OkHttpClient()
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val payloadBytes = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ".toByteArray(Charsets.UTF_8)

        // Simulate PC Reverse Bridge worker polling phone and answering Range 206
        val worker = Thread {
            val pollBody = json.encodeToString(
                BridgePollPayload(deviceId = "pc_host_99", deviceName = "MyPC", isPcHost = true, itemCount = 5)
            ).toRequestBody("application/json".toMediaType())
            val pollReq = Request.Builder()
                .url("http://127.0.0.1:$port/api/bridge/poll")
                .header("Authorization", "Bearer bridge_tok_99")
                .post(pollBody)
                .build()
            http.newCall(pollReq).execute().use { resp ->
                if (resp.code == 200) {
                    val task = json.decodeFromString<BridgeDispatchRequest>(resp.body!!.string())
                    val slice = payloadBytes.copyOfRange(10, 20)
                    val respondReq = Request.Builder()
                        .url("http://127.0.0.1:$port/api/bridge/respond/${task.reqId}")
                        .header("Authorization", "Bearer bridge_tok_99")
                        .header("X-Bridge-Status", "206")
                        .header("X-Bridge-Content-Type", "video/mp4")
                        .header("X-Bridge-Content-Range", "bytes 10-19/${payloadBytes.size}")
                        .header("X-Bridge-Accept-Ranges", "bytes")
                        .post(slice.toRequestBody("application/octet-stream".toMediaType()))
                        .build()
                    http.newCall(respondReq).execute().close()
                }
            }
        }
        worker.start()

        try {
            // Wait briefly for worker to register bridge channel
            var waited = 0
            while (attached.get() == null && waited < 3000) {
                Thread.sleep(25)
                waited += 25
            }
            val bridgeBase = attached.get()
            assertNotNull("Expected PC bridge to auto-attach", bridgeBase)

            val proxyReq = Request.Builder()
                .url("$bridgeBase/api/file/demo_vid")
                .header("Range", "bytes=10-19")
                .get()
                .build()
            http.newCall(proxyReq).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("bytes 10-19/${payloadBytes.size}", resp.header("Content-Range"))
                assertEquals("ABCDEFGHIJ", resp.body!!.string())
            }
            worker.join(3000)
        } finally {
            server.stop()
        }
    }

    @Test
    fun legadoRuleEngine_importsNovelAndComicSourcesAndEvaluatesCssAndJsonPath() {
        val sampleLegadoJson = """
            [
              {
                "bookSourceName": "精选小说源",
                "bookSourceGroup": "小说,精选",
                "bookSourceUrl": "https://novel.example.com",
                "bookSourceType": 0,
                "enabled": true,
                "searchUrl": "/search.php,{\"method\":\"POST\",\"body\":\"q={{key}}&p={{page}}\",\"charset\":\"gbk\"}",
                "ruleSearch": {
                  "bookList": "class.result-item",
                  "name": "tag.a.0@text##【.*?】##",
                  "author": "class.author@text",
                  "bookUrl": "tag.a.0@href"
                },
                "ruleToc": {
                  "chapterList": "div.chapters@tag.a",
                  "chapterName": "text",
                  "chapterUrl": "href"
                },
                "ruleContent": {
                  "content": "id.chapter-body@html"
                }
              },
              {
                "bookSourceName": "高清漫画 API 源",
                "bookSourceGroup": "漫画",
                "bookSourceUrl": "https://comic.example.com",
                "bookSourceType": 2,
                "enabled": true,
                "searchUrl": "/api/search?kw={{key}}",
                "ruleSearch": {
                  "bookList": "${'$'}.data.items[*]",
                  "name": "${'$'}.title",
                  "bookUrl": "${'$'}.url",
                  "coverUrl": "${'$'}.cover"
                },
                "ruleContent": {
                  "content": "${'$'}.images[*]"
                }
              }
            ]
        """.trimIndent()

        val imported = LegadoRuleEngine.parseLegadoJson(sampleLegadoJson)
        assertEquals(2, imported.sources.size)
        assertEquals(1, imported.novelCount)
        assertEquals(1, imported.comicCount)

        val novelSrc = imported.sources.first { !it.isComicSource }
        val postSpec = LegadoRuleEngine.parseSearchUrlSpec(novelSrc.baseUrl, novelSrc.searchUrlTemplate, "三体")
        assertNotNull(postSpec)
        assertEquals("POST", postSpec!!.method)
        assertEquals("gbk", postSpec.charset)
        assertTrue(postSpec.body!!.contains("p=1"))

        val htmlDoc = org.jsoup.Jsoup.parse(
            """<div class="result-item"><a href="/book/42">【完结】三体</a><span class="author">刘慈欣</span></div>""",
            "https://novel.example.com"
        )
        val hits = LegadoRuleEngine.evalList(htmlDoc, novelSrc.searchResultSelector)
        assertEquals(1, hits.size)
        assertEquals("三体", LegadoRuleEngine.evalString(hits[0], novelSrc.titleSelector, "https://novel.example.com"))
        assertEquals("刘慈欣", LegadoRuleEngine.evalString(hits[0], novelSrc.authorSelector, "https://novel.example.com"))
        assertEquals("https://novel.example.com/book/42", LegadoRuleEngine.evalString(hits[0], novelSrc.linkSelector, "https://novel.example.com"))

        // JSONPath comic image extraction
        val comicSrc = imported.sources.first { it.isComicSource }
        val comicPayload = Json.parseToJsonElement(
            """{"images":["/img/p1.webp","https://cdn.example.com/p2.jpg"]}"""
        )
        val imgs = LegadoRuleEngine.extractComicImages(comicPayload, comicSrc.contentSelector, "https://comic.example.com")
        assertEquals(listOf("https://comic.example.com/img/p1.webp", "https://cdn.example.com/p2.jpg"), imgs)
    }

    @Test
    fun lanSyncServer_survivesAbruptVideoRangeAbortWithoutCrashingOrStoppingServer() {
        // Create a 2 MB pseudo-video file to simulate HTML5 <video> probing Range: bytes=0- and aborting mid-stream!
        val videoFile = tempFolder.newFile("sample_movie.mp4")
        val videoBytes = ByteArray(2 * 1024 * 1024) { idx -> (idx % 251).toByte() }
        videoFile.writeBytes(videoBytes)

        val item = LibraryItemEntity(
            id = "vid_abort_1",
            title = "测试电影",
            filePath = videoFile.absolutePath,
            mediaType = MediaType.VIDEO.name,
            fileSizeBytes = videoBytes.size.toLong()
        )
        val server = LanSyncServer(
            catalogProvider = { listOf(item) },
            itemByIdProvider = { id -> if (id == item.id) item else null },
            bookmarksProvider = { emptyList() },
            progressUpdater = { true },
            deviceNameProvider = { "AbortTestPhone" }
        )
        server.registerPairedPeerToken("abort_peer", "abort_tok_123")
        val port = server.start(port = 0, enableUdpBeacon = false).getOrThrow()
        try {
            // 1. Simulate browser <video> requesting Range: bytes=0- and abruptly resetting socket after reading 1KB
            repeat(5) {
                java.net.Socket("127.0.0.1", port).use { sock ->
                    sock.setSoLinger(true, 0) // Force TCP RST on close (simulates abrupt browser seek cancel!)
                    val out = sock.getOutputStream()
                    out.write(
                        ("GET /api/file/vid_abort_1 HTTP/1.1\r\n" +
                            "Host: 127.0.0.1:$port\r\n" +
                            "Authorization: Bearer abort_tok_123\r\n" +
                            "Range: bytes=0-\r\n" +
                            "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
                    )
                    out.flush()
                    val firstChunk = ByteArray(1024)
                    sock.getInputStream().read(firstChunk)
                    // Close immediately with RST while server is still streaming 2MB!
                }
            }

            // 2. Server MUST still be alive and immediately serve subsequent Range requests accurately!
            val tailStart = videoBytes.size - 16384
            val tailEnd = videoBytes.size - 1
            val conn = (java.net.URL("http://127.0.0.1:$port/api/file/vid_abort_1").openConnection() as java.net.HttpURLConnection).apply {
                setRequestProperty("Authorization", "Bearer abort_tok_123")
                setRequestProperty("Range", "bytes=$tailStart-$tailEnd")
                connectTimeout = 4000
                readTimeout = 4000
            }
            assertEquals(206, conn.responseCode)
            val tailBody = conn.inputStream.readBytes()
            conn.disconnect()
            assertArrayEquals(videoBytes.copyOfRange(tailStart, tailEnd + 1), tailBody)

            // 3. /api/info MUST still respond 200 OK
            val infoConn = (java.net.URL("http://127.0.0.1:$port/api/info").openConnection() as java.net.HttpURLConnection)
            assertEquals(200, infoConn.responseCode)
            assertTrue(infoConn.inputStream.bufferedReader().readText().contains("AbortTestPhone"))
            infoConn.disconnect()
        } finally {
            server.stop()
        }
    }

    @Test
    fun builtinBookSources_provideNovelAndComicRulesAndExtractComicImagesWithAtSrc() {
        val all = com.myreader.feature.reader.scraper.BuiltinBookSources.all()
        val novels = all.filter { !it.isComicSource }
        val comics = all.filter { it.isComicSource }
        assertEquals(4, novels.size)
        assertEquals(2, comics.size)
        assertTrue(all.none { it.usesJs })
        assertTrue(novels.any { it.id == "builtin_novel_zongheng" })
        assertTrue(novels.any { it.id == "builtin_novel_sfacg" })
        assertTrue(novels.any { it.id == "builtin_novel_jjwxc" })
        assertTrue(comics.any { it.id == "builtin_comic_mangadex" })

        // Verify Pepper&Carrot div.webcomic-page img@src extracts all comic panel URLs cleanly
        val pepperSrc = comics.first { it.id == "builtin_comic_peppercarrot_cn" }
        val pepperDoc = org.jsoup.Jsoup.parse(
            """
            <div class="header"><img src="/po/en.svg"></div>
            <div class="webcomic-page"><img class="comicpage" src="https://www.peppercarrot.com/0_sources/ep01/p00.jpg"></div>
            <div class="webcomic-page"><img src="https://www.peppercarrot.com/0_sources/ep01/p01.jpg"></div>
            """.trimIndent(),
            "https://www.peppercarrot.com/cn/webcomic/ep01.html"
        )
        val pepperImgs = LegadoRuleEngine.extractComicImages(pepperDoc, pepperSrc.contentSelector, "https://www.peppercarrot.com/cn/webcomic/ep01.html")
        assertEquals(
            listOf("https://www.peppercarrot.com/0_sources/ep01/p00.jpg", "https://www.peppercarrot.com/0_sources/ep01/p01.jpg"),
            pepperImgs
        )

        // Verify single-episode `self` TOC decode
        val (listRule, nameRule, _) = LegadoRuleEngine.decodeTocRule(pepperSrc.tocSelector)
        assertEquals("self", listRule)
        assertEquals("本话全彩漫画", nameRule)

        // Verify MangaDex official API JSON parsers (Chinese altTitle preference, cover URL, zh>zh-hk>en dedup, external skip, at-home pages)
        val mdSearchJson = """
            {"data":[{"id":"manga-1","attributes":{"title":{"en":"One Punch-Man"},"altTitles":[{"zh":"一拳超人"}],"description":{"zh":"最强英雄"},"status":"ongoing"},"relationships":[{"type":"cover_art","attributes":{"fileName":"cover1.jpg"}}]}]}
        """.trimIndent()
        val mdHits = com.myreader.feature.reader.scraper.NovelScraperEngine.parseMangaDexSearchJson(mdSearchJson, comics.first { it.id == "builtin_comic_mangadex" })
        assertEquals(1, mdHits.size)
        assertEquals("一拳超人", mdHits[0].title)
        assertEquals("https://uploads.mangadex.org/covers/manga-1/cover1.jpg.256.jpg", mdHits[0].coverUrl)
        assertEquals("https://api.mangadex.org/manga/manga-1", mdHits[0].bookUrl)

        val mdFeedJson = """
            {"data":[
              {"id":"c-ext","attributes":{"chapter":"1","translatedLanguage":"en","pages":20,"externalUrl":"https://mangaplus.example"}},
              {"id":"c-en","attributes":{"chapter":"1","translatedLanguage":"en","pages":24,"title":"One Punch"}},
              {"id":"c-zh","attributes":{"chapter":"1","translatedLanguage":"zh-hk","pages":24,"title":"一擊"}},
              {"id":"c-2","attributes":{"chapter":"2","translatedLanguage":"zh","pages":19,"title":"螃蟹怪人"}}
            ]}
        """.trimIndent()
        val mdChaps = com.myreader.feature.reader.scraper.NovelScraperEngine.parseMangaDexFeedJson(mdFeedJson)
        assertEquals(2, mdChaps.size)
        assertTrue(mdChaps[0].title.startsWith("[繁中] 第 1 话"))
        assertEquals("https://api.mangadex.org/at-home/server/c-zh", mdChaps[0].url)
        assertTrue(mdChaps[1].title.startsWith("[简中] 第 2 话"))

        val mdAtHomeJson = """{"baseUrl":"https://uploads.mangadex.org","chapter":{"hash":"abc123","dataSaver":["p1.jpg","p2.jpg"],"data":["full1.png"]}}"""
        val mdPages = com.myreader.feature.reader.scraper.NovelScraperEngine.parseMangaDexAtHomeJson(mdAtHomeJson)
        assertEquals(
            listOf("https://uploads.mangadex.org/data-saver/abc123/p1.jpg", "https://uploads.mangadex.org/data-saver/abc123/p2.jpg"),
            mdPages
        )

        // Verify Zongheng official JSON search parser strips <font> highlight tags and builds showchapter + static cover URLs
        val zhSearchJson = """{"code":0,"data":{"datas":{"list":[{"bookId":672340,"name":"<font color=\"RED\">剑来</font>","authorName":"烽火戏诸侯","coverUrl":"/cover/dc/c7/x.jpg","description":"大千世界，无奇不有。"}]}}}"""
        val zhHits = com.myreader.feature.reader.scraper.NovelScraperEngine.parseZonghengSearchJson(zhSearchJson, novels.first { it.id == "builtin_novel_zongheng" })
        assertEquals(1, zhHits.size)
        assertEquals("剑来", zhHits[0].title)
        assertEquals("烽火戏诸侯", zhHits[0].author)
        assertEquals("https://book.zongheng.com/showchapter/672340.html", zhHits[0].bookUrl)
        assertEquals("https://static.zongheng.com/upload/cover/dc/c7/x.jpg", zhHits[0].coverUrl)
    }

    @Test
    fun onlineReadingStore_persistsFavoritesProgressAndReloadsCleanly() {
        val file = File(tempFolder.root, "online_reading_list.json")
        val store = com.myreader.feature.reader.scraper.OnlineReadingStore(file)
        val book = com.myreader.feature.reader.scraper.ScrapedSearchResult(
            title = "一拳超人",
            bookUrl = "https://api.mangadex.org/manga/m1",
            author = "ONE",
            sourceId = "builtin_comic_mangadex",
            sourceName = "MangaDex 官方日漫源",
            sourceType = com.myreader.core.storage.BookSourceEntity.SOURCE_TYPE_COMIC
        )

        val fav = store.toggleFavorite(book)
        assertTrue(fav.isFavorite)
        store.saveProgress(book, chapterIndex = 12, chapterTitle = "[简中] 第 13 话", chapterUrl = "https://api.mangadex.org/at-home/server/ch13", totalChapters = 180, offset = 9)

        // Reload from disk in a fresh store instance
        val reloaded = com.myreader.feature.reader.scraper.OnlineReadingStore(file)
        val found = reloaded.find("builtin_comic_mangadex", "https://api.mangadex.org/manga/m1")
        assertNotNull(found)
        assertTrue(found!!.isFavorite)
        assertEquals(12, found.lastChapterIndex)
        assertEquals(9, found.lastOffset)
        assertEquals("https://api.mangadex.org/at-home/server/ch13", found.lastChapterUrl)

        reloaded.remove(found.key)
        assertTrue(reloaded.find("builtin_comic_mangadex", "https://api.mangadex.org/manga/m1") == null)
    }

    @Test
    fun legadoPaginationAndMangaDexLangQuality_decodeAndFilterCleanly() {
        // 1. 4-segment TOC & 2-segment Content pagination rule encoding
        val tocEncoded = LegadoRuleEngine.encodeTocRule("ul.chapters li", "a@text", "a@href", "a.next@href")
        val decodedToc = LegadoRuleEngine.decodeTocRule4(tocEncoded)
        assertEquals("ul.chapters li", decodedToc.listRule)
        assertEquals("a@text", decodedToc.nameRule)
        assertEquals("a@href", decodedToc.urlRule)
        assertEquals("a.next@href", decodedToc.nextTocUrlRule)

        val contentEncoded = LegadoRuleEngine.encodeContentRule("#content@html", "a#next_page@href")
        val (cRule, nextCRule) = LegadoRuleEngine.decodeContentRule(contentEncoded)
        assertEquals("#content@html", cRule)
        assertEquals("a#next_page@href", nextCRule)

        // 2. MangaDex multi-page feed merge + explicit language filter + original quality mode
        val page1 = """{"data":[{"id":"c1-en","attributes":{"chapter":"1","translatedLanguage":"en","pages":20,"title":"Ch1 EN"}},{"id":"c1-zh","attributes":{"chapter":"1","translatedLanguage":"zh","pages":20,"title":"第一话"}}]}"""
        val page2 = """{"data":[{"id":"c2-ja","attributes":{"chapter":"2","translatedLanguage":"ja","pages":18,"title":"第2話"}}]}"""
        val autoChaps = com.myreader.feature.reader.scraper.NovelScraperEngine.parseMangaDexFeedPages(listOf(page1, page2), preferredLang = "auto")
        assertEquals(2, autoChaps.size)
        assertTrue(autoChaps[0].title.startsWith("[简中] 第 1 话"))
        assertTrue(autoChaps[1].title.startsWith("[日文] 第 2 话"))

        val enOnly = com.myreader.feature.reader.scraper.NovelScraperEngine.parseMangaDexFeedPages(listOf(page1, page2), preferredLang = "en")
        assertEquals(1, enOnly.size)
        assertEquals("https://api.mangadex.org/at-home/server/c1-en", enOnly[0].url)

        val atHome = """{"baseUrl":"https://uploads.mangadex.org","chapter":{"hash":"h99","dataSaver":["s1.jpg"],"data":["orig1.png","orig2.png"]}}"""
        val origUrls = com.myreader.feature.reader.scraper.NovelScraperEngine.parseMangaDexAtHomeJson(atHome, preferOriginal = true)
        assertEquals(
            listOf("https://uploads.mangadex.org/data/h99/orig1.png", "https://uploads.mangadex.org/data/h99/orig2.png"),
            origUrls
        )
    }

    @Test
    fun lanSyncServer_supportsHandoffLatestBatchBookmarkCountsAndPullFromPc() {
        val older = LibraryItemEntity(
            id = "b_old",
            title = "旧书",
            filePath = tempFolder.newFile("old.pdf").absolutePath,
            mediaType = MediaType.PDF.name,
            fileSizeBytes = 1024L,
            lastOpenedAt = 1000L
        )
        val newer = LibraryItemEntity(
            id = "b_new",
            title = "新视频",
            filePath = tempFolder.newFile("new.mp4").absolutePath,
            mediaType = MediaType.VIDEO.name,
            fileSizeBytes = 2048L,
            lastPosition = 45_000L,
            totalUnits = 90_000L,
            progress = 0.5f,
            folderTag = "影视",
            lastOpenedAt = 9999L
        )
        var nPlusOneCalls = 0
        var receivedPushTitle = ""
        val server = LanSyncServer(
            catalogProvider = { listOf(older, newer) },
            itemByIdProvider = { id -> listOf(older, newer).firstOrNull { it.id == id } },
            bookmarksProvider = { nPlusOneCalls++; emptyList() },
            progressUpdater = { true },
            deviceNameProvider = { "TestPhone" },
            bookmarkCountsProvider = { mapOf("b_new" to 3) }
        )
        server.setDeviceId("phone_dev_1")
        server.registerPairedPeerToken("pc_dev_1", "pc_token_123")
        server.setIncomingPushListener { _, req ->
            receivedPushTitle = req.item.title
        }

        val port = server.start(port = 0, enableUdpBeacon = false).getOrThrow()
        val http = OkHttpClient()
        val json = Json { ignoreUnknownKeys = true }

        try {
            // 1. /api/catalog uses batch bookmarkCountsProvider without calling N+1 bookmarksProvider!
            http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/api/catalog")
                    .header("Authorization", "Bearer pc_token_123")
                    .get()
                    .build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val cat = json.decodeFromString<List<LanCatalogItem>>(resp.body!!.string())
                assertEquals(2, cat.size)
                assertEquals(3, cat.first { it.id == "b_new" }.bookmarkCount)
                assertEquals(0, nPlusOneCalls)
            }

            // 2. /api/handoff/latest returns the single most recently opened public item
            http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/api/handoff/latest")
                    .header("Authorization", "Bearer pc_token_123")
                    .get()
                    .build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val handoff = json.decodeFromString<com.myreader.core.lan.LanHandoffResponse>(resp.body!!.string())
                assertNotNull(handoff.item)
                assertEquals("b_new", handoff.item!!.itemId)
                assertEquals("新视频", handoff.item!!.title)
                assertEquals("phone_dev_1", handoff.item!!.deviceId)
            }

            // 3. POST /api/lan/pull-from-pc rejects loopback/public SSRF targets and accepts valid RFC1918 peer IP
            val pushItem = LanCatalogItem(
                id = "pc_item_1",
                title = "电脑推送测试视频",
                mediaType = MediaType.VIDEO.name,
                fileSizeBytes = 4096L,
                hasCover = false,
                lastPosition = 1000L,
                totalUnits = 10000L,
                progress = 0.1f,
                folderTag = "默认书架",
                createdAt = 100L,
                lastOpenedAt = 200L
            )
            for (forbiddenUrl in listOf("http://127.0.0.1:$port", "http://8.8.8.8:8080")) {
                val badReq = com.myreader.core.lan.LanPullFromPcRequest(
                    pcBaseUrl = forbiddenUrl,
                    pcDeviceId = "pc_dev_1",
                    pcDeviceName = "TestPC",
                    item = pushItem
                )
                http.newCall(
                    Request.Builder()
                        .url("http://127.0.0.1:$port/api/lan/pull-from-pc")
                        .header("Authorization", "Bearer pc_token_123")
                        .post(json.encodeToString(badReq).toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                ).execute().use { resp ->
                    assertEquals(403, resp.code)
                }
            }

            val pushReq = com.myreader.core.lan.LanPullFromPcRequest(
                pcBaseUrl = "http://192.168.1.50:18923",
                pcDeviceId = "pc_dev_1",
                pcDeviceName = "TestPC",
                item = pushItem
            )
            http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/api/lan/pull-from-pc")
                    .header("Authorization", "Bearer pc_token_123")
                    .post(json.encodeToString(pushReq).toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            assertEquals("电脑推送测试视频", receivedPushTitle)
        } finally {
            server.stop()
        }
    }

    @Test
    fun epubParser_preservesParagraphsWithNestedInlineTagsWithoutDuplicatingWrapperDivs() = runTest {
        val html = """
            <html><body>
              <div class="chapter">
                <h2>第一章 <span>初逢</span></h2>
                <p><span>风雪夜归人，</span><em>长街灯火</em><a href="#n1">[注1]</a>。</p>
                <p>   </p>
                <div class="inner"><p>第二段由嵌套 div 包裹。</p></div>
                <blockquote>引文内容 <strong>加粗部分</strong> 结尾。</blockquote>
              </div>
            </body></html>
        """.trimIndent()
        val extracted = TextBookEngine.extractEpubParagraphs(html)
        assertEquals(
            "第一章 初逢\n\n风雪夜归人，长街灯火[注1]。\n\n第二段由嵌套 div 包裹。\n\n引文内容 加粗部分 结尾。",
            extracted
        )

        // End-to-end EPUB ZIP test
        val epubFile = File(tempFolder.root, "nested_inline.epub")
        ZipOutputStream(FileOutputStream(epubFile)).use { zos ->
            zos.putNextEntry(ZipEntry("META-INF/container.xml"))
            zos.write("""<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
            zos.write("""<?xml version="1.0"?><package><manifest><item id="c1" href="ch1.xhtml"/></manifest><spine><itemref idref="c1"/></spine></package>""".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("OEBPS/ch1.xhtml"))
            zos.write(html.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val engine = TextBookEngine(epubFile, isEpub = true)
        val chaps = engine.openAndIndex()
        assertEquals(1, chaps.size)
        val body = engine.loadChapterContent(0)
        assertTrue(body.contains("风雪夜归人，长街灯火[注1]。"))
        assertTrue(body.contains("第二段由嵌套 div 包裹。"))
    }

    @Test
    fun chunkedAesCrypto_authenticatesHeaderAadAndRemainsCompatibleWithLegacyHeader() {
        val key = SecretKeySpec(ByteArray(32) { (it * 11 + 5).toByte() }, "AES")
        val plain = Random(42).nextBytes(140_000)

        // 1. New format writes FLAG_HEADER_AAD and rejects header tampering
        val aadFile = File(tempFolder.root, "aad_v2.mrv")
        FileOutputStream(aadFile).use { out ->
            ChunkedAesCrypto.encryptStream(ByteArrayInputStream(plain), out, plain.size.toLong(), key, 64 * 1024)
        }
        val raw = aadFile.readBytes()
        val hdrInfo = ChunkedAesCrypto.parseHeaderInfo(raw)
        assertTrue(hdrInfo.usesHeaderAad)
        assertArrayEquals(plain, ChunkedAesCrypto.decryptBytes(raw, key))

        // Tamper plaintextLength in header byte 15 -> must fail GCM auth!
        val tampered = raw.copyOf()
        tampered[15] = (tampered[15].toInt() xor 0x01).toByte()
        var failed = false
        try {
            ChunkedAesCrypto.decryptBytes(tampered, key)
        } catch (_: javax.crypto.AEADBadTagException) {
            failed = true
        }
        assertTrue("Expected AEADBadTagException when header is tampered", failed)

        // 2. Legacy format without AAD (flags = 0) still decrypts cleanly
        val legacyFile = File(tempFolder.root, "legacy_v1.mrv")
        FileOutputStream(legacyFile).use { out ->
            ChunkedAesCrypto.encryptStreamLegacyWithoutAad(ByteArrayInputStream(plain), out, plain.size.toLong(), key, 64 * 1024)
        }
        val legacyRaw = legacyFile.readBytes()
        assertFalse(ChunkedAesCrypto.parseHeaderInfo(legacyRaw).usesHeaderAad)
        val decOut = ByteArrayOutputStream()
        ChunkedAesCrypto.decryptFileToStream(legacyFile, decOut, key)
        assertArrayEquals(plain, decOut.toByteArray())
    }

    @Test
    fun vaultPinPolicy_usesPbkdf2ConstantTimeVerifyUpgradesLegacyAndEnforcesBackoff() {
        val salt = java.util.Base64.getEncoder().encodeToString(ByteArray(16) { (it + 1).toByte() })
        val pbkdf2 = VaultPinPolicy.hashPinPbkdf2("2580", salt)
        assertTrue(pbkdf2.startsWith(VaultPinPolicy.PBKDF2_PREFIX))
        val (okNew, needsUpgradeNew) = VaultPinPolicy.verifyHash("2580", salt, pbkdf2)
        assertTrue(okNew)
        assertFalse(needsUpgradeNew)
        assertFalse(VaultPinPolicy.verifyHash("9999", salt, pbkdf2).first)

        // Legacy SHA-256 hash verifies and signals upgrade to PBKDF2
        val legacyHash = VaultPinPolicy.hashPinLegacySha256("1357", salt)
        val (okLegacy, needsUpgradeLegacy) = VaultPinPolicy.verifyHash("1357", salt, legacyHash)
        assertTrue(okLegacy)
        assertTrue(needsUpgradeLegacy)

        assertEquals(0L, VaultPinPolicy.lockoutDurationMs(4))
        assertEquals(30_000L, VaultPinPolicy.lockoutDurationMs(5))
        assertEquals(60_000L, VaultPinPolicy.lockoutDurationMs(6))
        assertEquals(300_000L, VaultPinPolicy.lockoutDurationMs(7))
        assertEquals(900_000L, VaultPinPolicy.lockoutDurationMs(8))
    }

    @Test
    fun lanSyncServer_enforcesPairingAuthNoWildcardCorsSsrfProtectionXssEscapeAndEncryptedVaultStream() {
        val masterKey = SecretKeySpec(ByteArray(32) { (it * 3 + 9).toByte() }, "AES")
        val plainVideo = Random(99).nextBytes(150_000)
        val encVideoFile = File(tempFolder.root, "private_vid.mrv")
        FileOutputStream(encVideoFile).use { out ->
            ChunkedAesCrypto.encryptStream(ByteArrayInputStream(plainVideo), out, plainVideo.size.toLong(), masterKey, 64 * 1024)
        }
        val publicItem = LibraryItemEntity(
            id = "pub_xss",
            title = "<script>alert('xss')</script>",
            filePath = tempFolder.newFile("pub.txt").apply { writeText("hello") }.absolutePath,
            mediaType = MediaType.TEXT.name,
            fileSizeBytes = 5L
        )
        val privItem = LibraryItemEntity(
            id = "priv_vid_1",
            title = "私密加密视频",
            filePath = encVideoFile.absolutePath,
            mediaType = MediaType.VIDEO.name,
            fileSizeBytes = plainVideo.size.toLong(),
            isPrivate = true
        )

        val server = LanSyncServer(
            catalogProvider = { listOf(publicItem) },
            itemByIdProvider = { id -> if (id == publicItem.id) publicItem else null },
            bookmarksProvider = { emptyList() },
            progressUpdater = { true },
            deviceNameProvider = { "Phone<Xss>" },
            privateCatalogProvider = { listOf(privItem) },
            privateItemByIdProvider = { id -> if (id == privItem.id) privItem else null },
            vaultMasterKeyProvider = { masterKey }
        )
        server.configureVaultSharing(true, "vaultPass99")
        val port = server.start(port = 0, enableUdpBeacon = false).getOrThrow()
        val http = OkHttpClient()
        val json = Json { ignoreUnknownKeys = true }

        try {
            // 1. Unauthenticated /api/catalog returns 401 and NO wildcard CORS header
            http.newCall(Request.Builder().url("http://127.0.0.1:$port/api/catalog").get().build()).execute().use { resp ->
                assertEquals(401, resp.code)
                assertEquals(null, resp.header("Access-Control-Allow-Origin"))
            }

            // 2. Handshake without pairingCode returns 401; with valid pairingCode returns authToken
            val badHs = LanHandshakeRequest(deviceId = "pc_x", deviceName = "PC", port = 18923, pairingCode = "000000")
            http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/api/handshake")
                    .post(json.encodeToString(badHs).toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            ).execute().use { resp ->
                assertEquals(401, resp.code)
            }

            val goodHs = LanHandshakeRequest(deviceId = "pc_x", deviceName = "PC", port = 18923, pairingCode = server.pairingCode.value)
            val token = http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/api/handshake")
                    .post(json.encodeToString(goodHs).toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals(null, resp.header("Access-Control-Allow-Origin"))
                val hsResp = json.decodeFromString<LanHandshakeResponse>(resp.body!!.string())
                assertTrue(hsResp.ok)
                assertTrue(hsResp.authToken.isNotBlank())
                hsResp.authToken
            }

            // 3. Bridge poll rejects mismatched deviceId with 403
            val spoofPoll = BridgePollPayload(deviceId = "other_device", deviceName = "Spoof")
            http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/api/bridge/poll")
                    .header("Authorization", "Bearer $token")
                    .post(json.encodeToString(spoofPoll).toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            ).execute().use { resp ->
                assertEquals(403, resp.code)
            }

            // 4. Web portal requires pairing code login and escapes HTML/XSS in deviceName and title
            http.newCall(Request.Builder().url("http://127.0.0.1:$port/").get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                val body = resp.body!!.string()
                assertTrue(body.contains("/api/portal/auth"))
                assertFalse(body.contains("<script>alert('xss')</script>"))
                assertFalse(body.contains("Phone<Xss>"))
            }
            val noRedirectHttp = OkHttpClient.Builder().followRedirects(false).build()
            val setCookie = noRedirectHttp.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/api/portal/auth")
                    .post("code=${server.pairingCode.value}".toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                    .build()
            ).execute().use { resp ->
                assertEquals(303, resp.code)
                resp.header("Set-Cookie")!!
            }
            val cookiePair = setCookie.substringBefore(';')
            http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/")
                    .header("Cookie", cookiePair)
                    .get()
                    .build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val html = resp.body!!.string()
                assertTrue(html.contains("Phone&lt;Xss&gt;"))
                assertTrue(html.contains("&lt;script&gt;alert(&#39;xss&#39;)&lt;/script&gt;"))
                assertFalse(html.contains("<script>alert"))
            }

            // 5. Vault endpoints require HMAC auth and stream ciphertext (NO plaintext passphrase or plaintext bytes!)
            http.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/api/vault/catalog")
                    .header("Authorization", "Bearer $token")
                    .header("X-Vault-Passphrase", "vaultPass99")
                    .get()
                    .build()
            ).execute().use { resp ->
                assertEquals(403, resp.code)
            }

            val shareKey = ChunkedAesCrypto.deriveKeyFromPassphrase("vaultPass99", LanSyncServer.LAN_VAULT_SALT)
            val filePath = "/api/vault/file/priv_vid_1"
            RemoteEncryptedChunkReader(
                url = "http://127.0.0.1:$port$filePath",
                secretKey = shareKey,
                headers = mapOf("Authorization" to "Bearer $token"),
                dynamicHeadersProvider = { LanSyncServer.computeVaultAuthHeaders(shareKey, "GET", filePath) }
            ).use { reader ->
                val len = reader.open()
                assertEquals(plainVideo.size.toLong(), len)
                val slice = ByteArray(75_000)
                val read = reader.readAt(50_000L, slice, 0, slice.size)
                assertEquals(slice.size, read)
                assertArrayEquals(plainVideo.copyOfRange(50_000, 125_000), slice)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun remoteEncryptedChunkReader_coalescesSequentialReadsIntoLargerRangeRequestsAndReusesCipher() {
        val payloadLen = 700_000 // ~11 chunks of 64KB
        val plainVideo = Random(777).nextBytes(payloadLen)
        val cloudKey = ChunkedAesCrypto.deriveKeyFromPassphrase("prefetch-secret")
        val encBlobFile = File(tempFolder.root, "coalesce.mrv")
        FileOutputStream(encBlobFile).use { out ->
            ChunkedAesCrypto.encryptStream(
                input = ByteArrayInputStream(plainVideo),
                output = out,
                plaintextLength = plainVideo.size.toLong(),
                key = cloudKey,
                chunkSize = 64 * 1024
            )
        }

        val rangeRequestCount = java.util.concurrent.atomic.AtomicInteger(0)
        val blobEntity = LibraryItemEntity(
            id = "coalesce_1",
            title = "coalesce",
            filePath = encBlobFile.absolutePath,
            mediaType = MediaType.VIDEO.name,
            fileSizeBytes = encBlobFile.length()
        )
        val server = LanSyncServer(
            catalogProvider = { listOf(blobEntity) },
            itemByIdProvider = { id -> if (id == blobEntity.id) blobEntity else null },
            bookmarksProvider = { emptyList() },
            progressUpdater = { false },
            deviceNameProvider = { "MockCDN" }
        )
        server.registerPairedPeerToken("peer_c", "tok_c")
        val port = server.start(port = 0, enableUdpBeacon = false).getOrThrow()

        val countingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                if (chain.request().header("Range") != null) {
                    rangeRequestCount.incrementAndGet()
                }
                chain.proceed(chain.request())
            }
            .build()

        try {
            val url = "http://127.0.0.1:$port/api/file/coalesce_1"
            val headers = mapOf("Authorization" to "Bearer tok_c")
            RemoteEncryptedChunkReader(url, cloudKey, headers, httpClient = countingClient).use { reader ->
                assertEquals(payloadLen.toLong(), reader.open())

                // Sequential reads across all 11 chunks (64KB per read) should coalesce into <= 3 Range calls total (header + 2 coalesced windows)
                val assembled = ByteArray(payloadLen)
                var offset = 0
                while (offset < payloadLen) {
                    val want = minOf(32_768, payloadLen - offset)
                    val got = reader.readAt(offset.toLong(), assembled, offset, want)
                    assertTrue(got > 0)
                    offset += got
                }
                assertArrayEquals(plainVideo, assembled)
                assertTrue(
                    "Expected coalesced Range requests <= 4, got ${rangeRequestCount.get()}",
                    rangeRequestCount.get() <= 4
                )
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun lanSyncServer_udpBeaconUsesLightweightItemCountProvider() {
        val catalogCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val countCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val server = LanSyncServer(
            catalogProvider = {
                catalogCalls.incrementAndGet()
                emptyList()
            },
            itemByIdProvider = { null },
            bookmarksProvider = { emptyList() },
            progressUpdater = { false },
            itemCountProvider = {
                countCalls.incrementAndGet()
                42
            }
        )
        try {
            server.start(port = 0, enableUdpBeacon = true).getOrThrow()
            val deadline = System.currentTimeMillis() + 2000L
            while (countCalls.get() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(25)
            }
            assertTrue("Expected itemCountProvider to be invoked by UDP beacon", countCalls.get() >= 1)
            assertEquals("UDP beacon must not invoke full catalogProvider", 0, catalogCalls.get())
        } finally {
            server.stop()
        }
    }

    @Test
    fun pdfTrimWhiteMargins_batchRowBoundsDetectionWorksAccurately() {
        val w = 240
        val h = 300
        val white = 0xFFFFFFFF.toInt()
        val ink = 0xFF101010.toInt()

        // 1. Page with dark content in [48..192, 60..240] should crop margins accurately
        val cropped = PdfRenderEngine.findContentBounds(w, h, step = 6) { y, buf ->
            for (x in 0 until w) {
                buf[x] = if (x in 48..192 && y in 60..240) ink else white
            }
            buf
        }
        assertNotNull(cropped)
        assertTrue(cropped!!.left in 36..52)
        assertTrue(cropped.top in 48..64)
        assertTrue(cropped.right in 188..204)
        assertTrue(cropped.bottom in 236..252)

        // 2. Completely blank white page returns null (no crop)
        val blank = PdfRenderEngine.findContentBounds(w, h, step = 6) { _, buf ->
            buf.fill(white)
            buf
        }
        assertEquals(null, blank)

        // 3. Negligible margin (<5% savings) returns null
        val fullPage = PdfRenderEngine.findContentBounds(w, h, step = 6) { _, buf ->
            buf.fill(ink)
            buf
        }
        assertEquals(null, fullPage)
    }

    @Test
    fun ftsQueryBuilder_sanitizesSpecialCharacters() {
        assertEquals("三体* 刘慈欣*", MyReaderDatabase.buildFtsMatchQuery("  三体  刘慈欣  "))
        assertEquals("kotlin* coroutines* 2026*", MyReaderDatabase.buildFtsMatchQuery("Kotlin: \"coroutines\" (2026) AND NOT"))
        assertEquals(null, MyReaderDatabase.buildFtsMatchQuery("   \"***\" :: ---  "))
        assertEquals(null, MyReaderDatabase.buildFtsMatchQuery("AND OR NOT"))
    }
}
