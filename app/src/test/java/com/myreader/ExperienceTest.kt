package com.myreader

import com.myreader.core.lan.*
import com.myreader.core.storage.readBoundedBytes
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExperienceTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun nestedToolsRestoreParent() {
        val nav = MyReaderNavigation()
        nav.open(SubRoute.StorageSense)
        nav.open(SubRoute.PdfCompressor("test"))
        nav.back()
        assertEquals(SubRoute.StorageSense, nav.activeSubRoute.value)
        nav.open(SubRoute.LanSync)
        nav.back()
        assertEquals(SubRoute.StorageSense, nav.activeSubRoute.value)
        nav.back()
        assertNull(nav.activeSubRoute.value)
    }

    @Test fun capUsesActualByteCount() {
        val bytes = ByteArray(20000)
        assertArrayEquals(bytes, bytes.inputStream().readBoundedBytes(bytes.size))
        assertThrows(IOException::class.java) { bytes.inputStream().readBoundedBytes(bytes.size - 1) }
    }

    @Test fun neverResumeAcrossDevicesOrRevisions() {
        val item = LanCatalogItem("id","book","PDF",10,false,0,0,0f,"shelf",0,0,contentFingerprint="abc")
        assertNotEquals(recoveryKey("a",item), recoveryKey("b",item))
        assertNotEquals(recoveryKey("a",item), recoveryKey("a",item.copy(contentFingerprint="def")))
        assertNull(recoveryKey("a",item.copy(contentFingerprint="")))
    }

    @Test fun cancelStalledPreviewCleansOnlyItsPart() = runBlocking {
        val dir = tmp.newFolder()
        val other = File(dir, "keep.pdf").apply { writeText("other") }
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon=true) {
            server.accept().use { socket ->
                socket.soTimeout = 3000
                val input = socket.getInputStream().bufferedReader()
                while (!input.readLine().isNullOrEmpty()) Unit
                socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n1".toByteArray())
                received.countDown()
                release.await(8,TimeUnit.SECONDS)
            }
        }
        val transfer = LanDownloadTransfer(OkHttpClient(), LanFingerprints()) { r, _ -> r }
        val job = launch(Dispatchers.IO) {
            runCatching { transfer.download("http://127.0.0.1:${server.localPort}/api/file/test",
                File(dir,"test.pdf"), 10, { _, _ -> }, "abc", allowResume=false) }
        }
        try {
            assertTrue(received.await(4,TimeUnit.SECONDS))
            withTimeout(3000) { job.cancelAndJoin() }
            assertEquals(listOf(other),dir.walkTopDown().filter { it.isFile }.toList())
        } finally {
            release.countDown()
            server.close()
            worker.join(1500)
        }
    }
}
