// Kotlin · EmojiDownloadTest.kt · JUnit 4/JVM 17 · 真实 HTTP 慢流、超限及取消回归
package io.github.fplus.core.hook.logic

import com.freegang.ktutils.net.KHttpUtils
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EmojiDownloadTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun downloads_complete_response_and_preserves_existing_destination() = server({ response ->
        val body = "GIF89a-complete-response".toByteArray()
        response.header(body.size)
        response.output.write(body)
    }) { url ->
        val existing = temp.newFile("kept.gif").apply { writeText("original") }
        val saved = KHttpUtils.downloadBounded(url, existing, 1024)
        assertEquals("original", existing.readText())
        assertNotEquals(existing, saved)
        assertEquals("GIF89a-complete-response", saved.readText())
    }

    @Test fun continuous_slow_response_obeys_total_deadline_and_removes_partial_file() = server({ response ->
        response.header(2000)
        runCatching {
            repeat(2000) { response.output.write(65); response.output.flush(); Thread.sleep(25) }
        }
    }) { url ->
        val folder = temp.newFolder()
        val started = System.nanoTime()
        assertThrows(IOException::class.java) {
            KHttpUtils.downloadBounded(url, java.io.File(folder, "slow.bin"), 4096, 180)
        }
        assertTrue("持续来字节也必须及时结束", (System.nanoTime() - started) / 1_000_000 < 3000)
        assertTrue(folder.listFiles()!!.isEmpty())
    }

    @Test fun rejects_oversize_before_reading_body() = server({ response ->
        response.header(4096)
        runCatching { response.output.write(ByteArray(4096)) }
    }) { url ->
        val folder = temp.newFolder()
        assertThrows(IOException::class.java) {
            KHttpUtils.downloadBounded(url, java.io.File(folder, "large.bin"), 100)
        }
        assertTrue(folder.listFiles()!!.isEmpty())
    }

    @Test fun cancellation_propagates_and_cleans_download() = server({ response ->
        response.header(32768)
        runCatching { response.output.write(ByteArray(32768)) }
    }) { url ->
        val checks = AtomicInteger()
        val folder = temp.newFolder()
        assertThrows(CancellationException::class.java) {
            KHttpUtils.downloadBounded(url, java.io.File(folder, "cancel.bin"), 65536) {
                if (checks.incrementAndGet() >= 3) throw CancellationException("本次测试取消")
            }
        }
        assertTrue(folder.listFiles()!!.isEmpty())
    }

    private class Response(val output: OutputStream) {
        fun header(length: Int) {
            output.write("HTTP/1.1 200 OK\r\nContent-Length: $length\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        }
    }

    private fun server(handle: (Response) -> Unit, test: (String) -> Unit) {
        val executor = Executors.newSingleThreadExecutor { work -> Thread(work).apply { isDaemon = true } }
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val worker = executor.submit {
            server.accept().use { socket ->
                socket.soTimeout = 3000
                val request = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                while (!request.readLine().isNullOrEmpty()) { }
                handle(Response(socket.getOutputStream()))
            }
        }
        try { test("http://127.0.0.1:${server.localPort}/emoji") }
        finally { server.close(); worker.cancel(true); executor.shutdownNow() }
    }
}
