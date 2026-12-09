package cn.toside.music.nativeapp.data

import android.app.DownloadManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.toside.music.nativeapp.DownloadTestScheduler
import cn.toside.music.nativeapp.MultiSourceAudioServer
import cn.toside.music.nativeapp.source.SourceAudio
import cn.toside.music.nativeapp.source.SourceResolutionException
import cn.toside.music.nativeapp.source.UserSources
import cn.toside.music.nativeapp.source.UserSourceLibrary
import cn.toside.music.nativeapp.utils.PermissionPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MultiSourceDownloadsTest {
    private suspend fun isolated(test: suspend (Context, Downloads, Song) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        PermissionPolicy.downloadWrite(Build.VERSION.SDK_INT)?.let {
            if (target.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED) instrumentation.uiAutomation.grantRuntimePermission(target.packageName, it)
        }
        val context = target
        val downloads = Downloads(context, {}, {})
        val id = System.nanoTime()
        val song = Song(id, Uri.EMPTY, "Multi source download $id", "test", 12000, "kw", """{"songmid":$id}""")
        try { test(context, downloads, song) }
        finally { downloads.list().filter { it.song == song }.forEach { downloads.remove(it) } }
    }
    private suspend fun waitFor(downloads: Downloads, key: String, desired: DownloadStatus): DownloadTask {
        val scheduler = DownloadTestScheduler()
        val completed = withTimeoutOrNull(90_000) {
            var task = downloads.list().single { it.key == key }
            while (task.status != desired) {
                val waitingToRetry = task.status == DownloadStatus.PAUSED && task.reason == DownloadManager.PAUSED_WAITING_TO_RETRY
                if (task.status == DownloadStatus.QUEUED || waitingToRetry) {
                    scheduler.runIfEligible(ignoreBackoff = waitingToRetry)
                }
                delay(200)
                task = downloads.list().single { it.key == key }
            }
            task
        }
        return completed ?: error("Expected $desired, last task: " +
            downloads.list().firstOrNull { it.key == key } + "; scheduler: " + scheduler.diagnostics)
    }
    @Test fun interruptedTransferUsesNextSourceAfterHistoryReloadAndKeepsQuality() = runBlocking {
        isolated { context, downloads, song -> MultiSourceAudioServer().use { server ->
            val qualities = mutableListOf<String>()
            val resolve: suspend (Song, String, Set<String>) -> SourceAudio = { _, quality, excluded ->
                qualities.add(quality)
                if ("a" !in excluded) SourceAudio(server.url("broken"), quality, "a", listOf("a"), "First")
                else SourceAudio(server.url("good"), quality, "b", listOf("a", "b"), "Second")
            }
            assertTrue(downloads.startWithSources(song, "320k", resolve = resolve))
            val key = downloads.list().single { it.song == song }.key
            waitFor(downloads, key, DownloadStatus.FAILED)
            assertTrue(server.requestHeaders.any { it["range"] == "bytes=2048-" && it["if-range"] == "\"multi-source-test\"" })
            val restored = Downloads(context, {}, {})
            assertTrue(restored.pendingLegacySourceRetries().isEmpty())
            assertTrue(restored.retryNextSource(key, resolve))
            val task = waitFor(restored, key, DownloadStatus.COMPLETE)
            assertEquals(listOf("320k", "320k"), qualities)
            assertEquals(2, task.sourceAttempts); assertEquals("Second", task.sourceName)
            val bytes = context.contentResolver.openInputStream(task.localUri!!)!!.use { it.readBytes() }
            assertArrayEquals(server.bytes, bytes)
            assertTrue(restored.pendingLegacySourceRetries().isEmpty())
        } }
    }
    @Test fun allFailedTransfersStopAfterEachSourceAndManualRetryStartsFresh() = runBlocking {
        isolated { _, downloads, song -> MultiSourceAudioServer().use { server ->
            val resolve: suspend (Song, String, Set<String>) -> SourceAudio = { _, quality, excluded ->
                val next = listOf("a", "b", "c").firstOrNull { it !in excluded }
                    ?: throw SourceResolutionException(excluded.toList(), "all sources exhausted")
                SourceAudio(server.url("bad-$next"), quality, next, excluded.toList() + next)
            }
            downloads.startWithSources(song, "320k", resolve = resolve)
            val key = downloads.list().single { it.song == song }.key
            repeat(3) { index ->
                val task = waitFor(downloads, key, DownloadStatus.FAILED)
                assertEquals(index + 1, task.sourceAttempts)
                if (index < 2) assertTrue(downloads.retryNextSource(key, resolve))
            }
            try { downloads.retryNextSource(key, resolve); fail("All sources exhausted") } catch (_: SourceResolutionException) { }
            assertTrue(downloads.pendingLegacySourceRetries().isEmpty())
            assertEquals(DownloadStatus.LINK_FAILED, downloads.list().single { it.key == key }.status)
            var fresh = false
            try {
                downloads.startWithSources(song, "320k", key) { _, _, excluded ->
                    fresh = excluded.isEmpty()
                    throw IllegalStateException("manual retry fixture")
                }
                fail("fixture should throw")
            } catch (_: IllegalStateException) { }
            assertTrue(fresh)
        } }
    }
    @Test fun removingWhileSwitchingDoesNotEnqueueOrResurrectTheTask() = runBlocking {
        isolated { _, downloads, song -> MultiSourceAudioServer().use { server ->
            downloads.startWithSources(song, "320k") { _, quality, _ -> SourceAudio(server.url("bad"), quality, "a", listOf("a")) }
            val key = downloads.list().single { it.song == song }.key
            waitFor(downloads, key, DownloadStatus.FAILED)
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val retry = async {
                downloads.retryNextSource(key) { _, quality, excluded ->
                    entered.complete(Unit); release.await()
                    SourceAudio(server.url("good"), quality, "b", excluded.toList() + "b")
                }
            }
            entered.await()
            downloads.remove(downloads.list().single { it.key == key })
            release.complete(Unit)
            assertFalse(retry.await())
            assertTrue(downloads.pendingLegacySourceRetries().isEmpty())
            assertFalse(downloads.list().any { it.key == key })
        } }
    }
    @Test fun internalWorkerRunsBackgroundFallbackWithoutManualRetry() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sources = UserSources(context)
        val before = sources.catalog()
        val added = mutableListOf<String>()
        val downloads = Downloads(context, {})
        val settings = context.getSharedPreferences("app-settings", 0)
        val oldSwitch = settings.all["player.autoSwitchSource"] as? Boolean
        val id = System.nanoTime()
        val song = Song(id, Uri.EMPTY, "Background source fallback $id", "test", 12000, "kw", """{"songmid":$id}""")
        try { MultiSourceAudioServer().use { server ->
            settings.edit().putBoolean("player.autoSwitchSource", false).commit()
            for (path in listOf("bad-background", "good-background")) {
                val script = "/**\n * @name $path $id\n */\n" +
                    "lx.on(lx.EVENT_NAMES.request,async ({info})=>{if(info.type!=='320k')throw Error('quality changed');return '${server.url(path)}';});" +
                    "lx.send(lx.EVENT_NAMES.inited,{sources:{kw:{type:'music',actions:['musicUrl'],qualitys:['320k']}}});"
                sources.import(script); added.add(UserSourceLibrary.metadata(script).id)
            }
            sources.setEnabledOrder(added)
            assertTrue(downloads.queue(song, "320k", null, allowMetered = true))
            val key = downloads.list().single { it.song == song }.key
            val task = waitFor(downloads, key, DownloadStatus.COMPLETE)
            assertEquals(2, task.sourceAttempts)
            assertTrue(task.sourceName!!.startsWith("good-background"))
            assertTrue(server.requests.any { it.startsWith("/bad-background") })
            assertTrue(server.requests.any { it.startsWith("/good-background") })
            assertTrue(downloads.pendingLegacySourceRetries().isEmpty())
        } } finally {
            downloads.list().filter { it.song == song }.forEach { downloads.remove(it) }
            added.forEach { sources.remove(it) }
            sources.setEnabledOrder(before.enabled)
            sources.close()
            settings.edit().apply { if (oldSwitch == null) remove("player.autoSwitchSource") else putBoolean("player.autoSwitchSource", oldSwitch) }.commit()
        }
    }
}
