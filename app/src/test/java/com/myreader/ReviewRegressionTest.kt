package com.myreader

import com.myreader.feature.word.DocxBlock
import com.myreader.feature.word.DocxEngine
import com.myreader.core.lan.LanSyncServer
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.MediaType
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ReviewRegressionTest {
    @get:Rule val temp = TemporaryFolder()
    private fun paragraph(s: String) = DocxBlock.Paragraph(text=s)
    private fun table(s: String) = DocxBlock.Table(rows=listOf(listOf(s)))
    private fun roundtrip(expected: String, times: Int = 1, edit: (List<DocxBlock>) -> List<DocxBlock>) = runBlocking {
        val doc = File(temp.root, "test.docx")
        DocxEngine.saveDocx(listOf(paragraph("A"), paragraph("B"), table("old")), null, doc).getOrThrow()
        val blocks = edit(DocxEngine.parseDocx(doc).getOrThrow())
        repeat(times) { DocxEngine.saveDocx(blocks, doc, doc).getOrThrow() }
        val actual = DocxEngine.parseDocx(doc).getOrThrow().joinToString(",") { block ->
            when(block) {
                is DocxBlock.Paragraph -> block.text
                is DocxBlock.Table -> block.rows.flatten().joinToString()
                else -> "image"
            }
        }
        assertEquals(expected, actual)
    }
    @Test fun deleteParagraph() = roundtrip("B,old") { it.drop(1) }
    @Test fun insertParagraph() = roundtrip("A,C,B,old") { it.toMutableList().apply { add(1,paragraph("C")) } }
    @Test fun doubleSave() = roundtrip("A,B,old,C",2) { it + paragraph("C") }
    @Test fun editTable() = roundtrip("A,B,new") { it.dropLast(1) + table("new") }
    @Test fun insertTable() = roundtrip("A,B,old,new") { it + table("new") }
    @Test fun changeTextControl() = roundtrip("D,B,old") { listOf((it.first() as DocxBlock.Paragraph).copy(text="D")) + it.drop(1) }
    @Test fun missingFileShouldNotBeAdvertised() {
        val item = LibraryItemEntity(id="missing_pdf", title="Old", filePath=File(temp.root,"missing.pdf").absolutePath,
            mediaType=MediaType.PDF.name, fileSizeBytes=500L, folderTag="Main")
        val server = LanSyncServer({listOf(item)}, {item}, {emptyList()}, {false}, {"test"})
        server.registerPairedPeerToken("test", "local_test_token")
        val port=server.start(port=0,enableUdpBeacon=false).getOrThrow()
        val client=OkHttpClient()
        fun get(path:String)=client.newCall(Request.Builder().url("http://127.0.0.1:$port/api/$path")
            .header("Authorization","Bearer local_test_token").build()).execute()
        try {
            val shown=get("catalog").use { assertEquals(200,it.code); it.body!!.string().contains("missing_pdf") }
            val code=get("file/missing_pdf").use { it.code }
            assertFalse("In catalog=$shown, GET file=$code",shown && code==404)
        } finally { server.stop() }
    }
}
