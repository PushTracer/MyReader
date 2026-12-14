package com.myreader.core.lan

import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class LanReadPolicyTest {
    @Test fun transientReadRecoversOnce() = runTest {
        var tries = 0
        val result = readLanMetadata {
            if (++tries == 1) throw SocketTimeoutException()
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(2, tries)
    }

    @Test fun neverRetriesPermanentFailure() = runTest {
        for (status in listOf(401, 403, 404, 429, 503)) {
            var tries = 0
            val failure = runCatching { readLanMetadata<Unit> { tries++; throw LanHttpException(status) } }
            assertEquals(status, (failure.exceptionOrNull() as LanHttpException).status)
            assertEquals(if (status == 503) 2 else 1, tries)
        }
    }

    @Test fun cancellingBackoffSuppressesRetry() = runTest {
        var attempts = 0
        val job = launch { readLanMetadata<Unit> { attempts++; throw SocketTimeoutException() } }
        testScheduler.runCurrent()
        job.cancel(CancellationException("stop"))
        job.join()
        assertEquals(1, attempts)
    }

    @Test fun rejectsInvalidAddresses() {
        assertTrue(validLanEndpoint("http://192.168.1.8:18923"))
        assertTrue(validLanEndpoint("http://reader.local:1234/"))
        for (bad in listOf("http://a:0", "http://a:65536", "http://x@y:88", "http://a:88/private", "http://a:88?key=x")) {
            assertFalse(bad, validLanEndpoint(bad))
        }
    }

    @Test fun uiDoesNotExposeRemoteErrorDetails() {
        val secret = "123456"
        assertFalse(lanFailure(IllegalStateException("连接失败 $secret")).contains(secret))
        assertTrue(lanFailure(LanHttpException(401)).contains("配对"))
        assertTrue(lanFailure(LanHttpException(404)).contains("端口"))
    }
}
