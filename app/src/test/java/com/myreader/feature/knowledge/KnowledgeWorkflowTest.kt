package com.myreader.feature.knowledge

import com.myreader.MyReaderNavigation
import com.myreader.PrimaryTab
import com.myreader.SubRoute
import com.myreader.core.storage.BookmarkEntity
import com.myreader.core.storage.LibraryItemEntity
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class KnowledgeWorkflowTest {

    private fun book(
        id: String,
        title: String,
        mediaType: String = "TEXT",
        folderTag: String = "小说",
        isPrivate: Boolean = false
    ) = LibraryItemEntity(
        id = id,
        title = title,
        filePath = "/tmp/$id.txt",
        mediaType = mediaType,
        folderTag = folderTag,
        isPrivate = isPrivate
    )

    @Test
    fun assistantUrl_validatesHttpsOrLocalAndNormalizesEndpoint() {
        assertEquals(
            "http://127.0.0.1:11434/v1/chat/completions",
            assistantUrl("http://127.0.0.1:11434").toString()
        )
        assertEquals(
            "http://localhost:1234/v1/chat/completions",
            assistantUrl("http://localhost:1234/v1/").toString()
        )
        assertEquals(
            "https://api.example.com/openai/chat/completions",
            assistantUrl("https://api.example.com/openai/chat/completions").toString()
        )
        assertThrows(IllegalArgumentException::class.java) {
            assistantUrl("http://api.example.com/v1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            assistantUrl("https://user:pass@api.example.com/v1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            assistantUrl("https://api.example.com/v1?foo=bar")
        }
    }

    @Test
    fun recapIndices_excludesCurrentAndSubsequentSections() {
        assertEquals(0 until 0, recapIndices(current = 0, sectionCount = 20))
        assertEquals(0 until 4, recapIndices(current = 4, sectionCount = 20))
        assertEquals(4 until 20, recapIndices(current = 20, sectionCount = 20, limit = 16))
        assertEquals(0 until 5, recapIndices(current = 99, sectionCount = 5))
    }

    @Test
    fun clippings_filterOutPrivateAndEncryptedInk_andMatchTagsAndQueries() {
        val publicBook = book("b1", "三体", mediaType = "EPUB", folderTag = "科幻")
        val privateBook = book("b2", "私密文档", mediaType = "PDF", isPrivate = true)
        val marks = listOf(
            BookmarkEntity(
                id = 1L,
                itemId = "b1",
                label = "黑暗森林",
                position = 9L,
                excerpt = "宇宙就是一座黑暗森林。",
                note = "关键设定 #世界观 #科幻",
                createdAt = 1_700_000_000_000L
            ),
            BookmarkEntity(
                id = 2L,
                itemId = "b1",
                label = "加密笔迹",
                position = 2L,
                excerpt = "myreader:ink:1:gcm:deadbeef",
                note = "should be excluded",
                createdAt = 1_700_000_001_000L
            ),
            BookmarkEntity(
                id = 3L,
                itemId = "b2",
                label = "私密书签",
                position = 1L,
                excerpt = "secret",
                note = "#secret",
                createdAt = 1_700_000_002_000L
            )
        )

        val rows = publicClippings(listOf(publicBook, privateBook), marks)
        assertEquals(1, rows.size)
        assertEquals("10", rows.single().location)
        assertEquals(listOf("科幻", "世界观"), rows.single().tags)

        assertEquals(1, filterClippings(rows, query = "黑暗森林", bookId = "b1", tag = "世界观").size)
        assertTrue(filterClippings(rows, query = "不存在", bookId = null, tag = null).isEmpty())

        val scoped = filterClippings(rows, "", "b1", null)
        assertEquals("b1", noteReferences(scoped, "黑暗森林").single().note?.book?.id)
        assertTrue(noteReferences(filterClippings(rows, "", "b2", null), "secret").isEmpty())
        val evidence = noteEvidence(rows, "黑暗森林 世界观")
        assertTrue(evidence.contains("[1] 三体"))
        assertTrue(evidence.contains("宇宙就是一座黑暗森林。"))
    }

    @Test
    fun writeNotebookZip_writesMarkdownFrontmatterAndWikilinks() {
        val sampleBook = book("book-1", "测试笔记本", mediaType = "VIDEO", folderTag = "学习")
        val mark = BookmarkEntity(
            id = 42L,
            itemId = "book-1",
            label = "重点片段",
            position = 65_000L,
            excerpt = "第一行摘录",
            note = "个人思考 #重点",
            createdAt = 1_700_000_000_000L
        )
        val row = Clipping(sampleBook, mark)
        assertEquals("00:01:05", row.location)

        val out = ByteArrayOutputStream()
        writeNotebookZip(out, listOf(row)) { null }

        val entries = linkedMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
                zip.closeEntry()
            }
        }

        val indexMd = entries["Index.md"] ?: error("Missing Index.md")
        assertTrue(indexMd.contains("[[books/book-"))
        val bookEntry = entries.entries.first { it.key.startsWith("books/") }
        assertTrue(bookEntry.value.contains("[[Index]]"))
        assertTrue(bookEntry.value.contains("[[notes/note-"))
        val noteEntry = entries.entries.first { it.key.startsWith("notes/") }
        assertTrue(noteEntry.value.startsWith("---\n"))
        assertTrue(noteEntry.value.contains("tags: [\"学习\", \"重点\"]"))
        assertTrue(noteEntry.value.contains("> 第一行摘录"))
        assertTrue(noteEntry.value.contains("个人思考 #重点"))
        assertFalse(entries.keys.any { it.startsWith("assets/") })
    }

    @Test
    fun structuredAssistantEvidenceIncludesCitableLocationsButNotInventedNumbers() {
        val evidence = prepareAssistantEvidence(listOf(
            AssistantReference("First", "history", 0),
            AssistantReference("Empty", "", 1),
            AssistantReference("Second", "2".repeat(MAX_ASSISTANT_CONTEXT), 2),
            AssistantReference("Excluded", "future", 3)
        ))
        assertEquals(listOf(0L, 2L), evidence.references.map { it.position })
        assertTrue(evidence.text.length <= MAX_ASSISTANT_CONTEXT)
        assertTrue(evidence.text.contains("[2] Second"))
        assertFalse(evidence.text.contains("future"))
        assertEquals(listOf(2, 1), citedAssistantReferences("[2] [999] [1] [2] [0] [01]", evidence.references.size))
    }

    @Test
    fun notebookIncrementalZipUsesStableTopicLinksAndListsRemovedNotesWithoutCopyingUnchanged() {
        val sampleBook = book("book-1", "测试笔记本")
        val rows = (1L..2L).map { id ->
            Clipping(sampleBook, BookmarkEntity(id = id, itemId = sampleBook.id, label = "Note $id",
                position = id, note = "#topic"))
        }
        fun archive(rows: List<Clipping>, baseline: NotebookArchiveManifest? = null): Map<String, ByteArray> {
            val out = ByteArrayOutputStream()
            writeNotebookZip(out, rows, previous = baseline) { null }
            return buildMap {
                ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        put(entry.name, zip.readBytes())
                        zip.closeEntry()
                    }
                }
            }
        }
        val initial = archive(rows)
        val previous = readNotebookManifest(ByteArrayInputStream(initial.getValue(NotebookManifestName)))
        assertTrue(previous.compatibleWith(notebookScope(null, null, "")))
        assertFalse(previous.compatibleWith(notebookScope(null, "other", "")))
        assertFalse(previous.copy(files = mapOf("../external.md" to "a".repeat(64))).compatibleWith(previous.scope))
        assertEquals(setOf(NotebookManifestName), archive(rows, previous).keys)
        val topics = initial.filterKeys { it.startsWith("topics/") }
        assertEquals(2, topics.size)
        assertEquals(setOf("# 小说", "# topic"), topics.values.map { it.toString(Charsets.UTF_8).lineSequence().first() }.toSet())
        assertTrue(topics.values.all { it.toString(Charsets.UTF_8).contains("[[notes/") })
        val delta = archive(rows.takeLast(1), previous)
        assertTrue(delta.keys.containsAll(topics.keys))
        assertFalse(delta.keys.any { it.startsWith("notes/") })
        val manifest = readNotebookManifest(ByteArrayInputStream(delta.getValue(NotebookManifestName)))
        assertEquals(listOf(previous.files.keys.single { it.startsWith("notes/") && it.endsWith("-1.md") }), manifest.removed)
    }

    @Test
    fun myReaderNavigation_updatesTabAndSubRouteStateFlows() {
        val nav = MyReaderNavigation()
        assertEquals(PrimaryTab.BOOKSHELF, nav.activeTab.value)
        assertEquals(null, nav.activeSubRoute.value)

        nav.selectTab(PrimaryTab.TOOLS)
        nav.open(SubRoute.Notebook)
        assertEquals(PrimaryTab.TOOLS, nav.activeTab.value)
        assertEquals(SubRoute.Notebook, nav.activeSubRoute.value)

        nav.open(null)
        assertEquals(null, nav.activeSubRoute.value)
    }
}
