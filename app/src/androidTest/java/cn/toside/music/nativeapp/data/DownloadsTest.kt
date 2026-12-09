package cn.toside.music.nativeapp.data

import android.net.Uri
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import cn.toside.music.nativeapp.DownloadTestScheduler
import cn.toside.music.nativeapp.utils.PermissionPolicy
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class DownloadsTest {
    @Test fun removingTaskWhileResolvingPreventsLateEnqueue() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val downloads = Downloads(context)
        val song = Song(-124, Uri.EMPTY, "待解析下载测试", "测试", 0, "kg", "{}")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val result = async {
            downloads.start(song, "128k") { _, _ ->
                entered.complete(Unit); release.await(); "http://127.0.0.1:1/test.mp3"
            }
        }
        try {
            entered.await()
            val task = downloads.list().single { it.song == song }
            assertEquals(DownloadStatus.RESOLVING, task.status)
            downloads.remove(task)
            release.complete(Unit)
            assertFalse(result.await())
            assertFalse(downloads.list().any { it.song == song })
        } finally {
            release.complete(Unit)
            downloads.list().filter { it.song == song }.forEach { downloads.remove(it) }
        }
    }

    @Test fun internalTransferWritesAndCompletes() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        // This test calls the downloader directly, after the UI permission-flow pass in CI.
        PermissionPolicy.downloadWrite(Build.VERSION.SDK_INT)?.let { permission ->
            if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission)
            }
        }
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val worker = thread {
            try { server.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader()
                while (reader.readLine()?.isNotEmpty() == true) { }
                val payload = "test audio"
                socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\nContent-Length: ${payload.length}\r\nConnection: close\r\n\r\n$payload".toByteArray())
            } } catch (_: java.net.SocketException) { }
        }
        val song = Song(-123, Uri.EMPTY, "LX 下载测试", "测试", 0, "kg", "{}")
        val downloads = Downloads(context)
        try {
            val audio = cn.toside.music.nativeapp.source.SourceAudio("http://127.0.0.1:${server.localPort}/test.mp3", "128k")
            assertTrue(downloads.queue(song, "128k", null, allowMetered = true, prepared = audio))
            val scheduler = DownloadTestScheduler()
            val deadline = SystemClock.elapsedRealtime() + 60000
            var task = downloads.list().single { it.song == song }
            while (!task.failed && task.status != DownloadStatus.COMPLETE && SystemClock.elapsedRealtime() < deadline) {
                if (task.status == DownloadStatus.QUEUED) scheduler.runIfEligible()
                delay(250)
                task = Downloads(context).list().single { it.song == song }
            }
            assertEquals("${task.error}; scheduler: ${scheduler.diagnostics}", DownloadStatus.COMPLETE, task.status)
            assertNull(task.systemId)
            val contents = context.contentResolver.openInputStream(requireNotNull(task.localUri))!!.bufferedReader().use { it.readText() }
            assertEquals("test audio", contents)
            assertEquals(100, task.percent)
        } finally {
            downloads.list().filter { it.song == song }.forEach { downloads.remove(it) }
            server.close(); worker.join(2_000)
        }
    }
}
