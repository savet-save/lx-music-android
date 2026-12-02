package cn.toside.music.nativeapp.update

import cn.toside.music.nativeapp.R
import android.app.DownloadManager
import android.app.job.JobInfo
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.toside.music.nativeapp.ui.ForegroundTestActivities
import cn.toside.music.nativeapp.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class NativeUpdatesTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    @Suppress("DEPRECATION")
    private val installed get() = context.packageManager.getPackageInfo(context.packageName, 0)
    private val updateVersion: String get() {
        val parts = requireNotNull(installed.versionName).split('.').map { it.toInt() }
        return "${parts[0]}.${parts[1]}.${parts[2] + 1}"
    }
    private fun digest(file: File) = file.inputStream().use { input ->
        val hash = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(65536)
        while (true) { val size = input.read(buffer); if (size < 0) break; hash.update(buffer, 0, size) }
        "sha256:" + hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun fixture(): File {
        val path = InstrumentationRegistry.getArguments().getString("updateFixture").orEmpty()
        assumeTrue("Pass updateFixture pointing to a signed native $updateVersion APK with a newer versionCode", path.isNotEmpty())
        return File(path).also { assertTrue("Missing upgrade fixture: $path", it.isFile) }
    }
    private fun download(
        file: File,
        size: Long = file.length(),
        hash: String? = digest(file),
        sendLength: Boolean = true,
        expectedStatus: Int = DownloadManager.STATUS_SUCCESSFUL,
        action: suspend (NativeUpdates, UpdateDownload) -> Unit,
    ) = runBlocking {
        val updates = NativeUpdates(context); val server = ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))
        val failure = AtomicReference<Throwable?>()
        val worker = thread(name = "update-fixture-http") {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 20000
                    val reader = socket.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) { /* consume request headers */ }
                    socket.getOutputStream().use { output ->
                        val length = if (sendLength) "Content-Length: ${file.length()}\r\n" else ""
                        output.write("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n${length}Connection: close\r\n\r\n".toByteArray())
                        file.inputStream().use { it.copyTo(output) }
                    }
                }
            } catch (e: Throwable) { if (!server.isClosed) failure.set(e) }
        }
        val host = if (Build.VERSION.SDK_INT >= 34) ForegroundTestActivities.start(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) else null
        try {
            val record = updates.start(NativeRelease(updateVersion, "", "fixture", "http://127.0.0.1:${server.localPort}/update.apk",
                size, hash, NativeReleases.hasBundledModel(context)), allowMetered = true)
            val restored = NativeUpdates(context)
            assertEquals(record, restored.saved())
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val forceJob = InstrumentationRegistry.getArguments().getString("runDownloadJobs") == "true"
            var lastKick = 0L
            var schedulerMessage = "automatic scheduling"
            val deadline = SystemClock.elapsedRealtime() + 60_000
            var progress = restored.progress()
            while (progress?.status !in setOf(DownloadManager.STATUS_SUCCESSFUL, DownloadManager.STATUS_FAILED) && SystemClock.elapsedRealtime() < deadline) {
                if (forceJob && progress?.status == DownloadManager.STATUS_PENDING && SystemClock.elapsedRealtime() - lastKick >= 1000) {
                    lastKick = SystemClock.elapsedRealtime()
                    val result = instrumentation.uiAutomation.executeShellCommand("cmd jobscheduler run -f ${context.packageName} ${UpdateDownloadJob.ID}")
                    schedulerMessage = ParcelFileDescriptor.AutoCloseInputStream(result).bufferedReader().use { it.readText().trim() }
                }
                SystemClock.sleep(100)
                progress = restored.progress()
            }
            assertEquals("Unexpected download state: $progress / ${failure.get()}; scheduler: $schedulerMessage", expectedStatus, progress?.status)
            if (expectedStatus == DownloadManager.STATUS_SUCCESSFUL) assertEquals(file.length(), progress!!.current)
            action(restored, record)
        } finally {
            updates.cancel()
            server.close()
            worker.join(2000)
            host?.let { InstrumentationRegistry.getInstrumentation().runOnMainSync { it.finish() } }
        }
    }
    @Test fun backgroundDownloadPersistsAndInstallerReceivesVerifiedPrivateCopy() {
        val fixture = fixture()
        download(fixture) { updates, record ->
            val verified = updates.verify(record)
            assertEquals(File(context.filesDir, "updates").canonicalFile, verified.canonicalFile.parentFile)
            assertEquals(digest(fixture), digest(verified))
            val intent = updates.installIntent(record)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals("application/vnd.android.package-archive", intent.type)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags)
            assertEquals("${context.packageName}.updates", intent.data!!.authority)
            val sharedHash = context.contentResolver.openInputStream(intent.data!!)!!.use { input ->
                val hash = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(65536)
                while (true) { val count = input.read(buffer); if (count < 0) break; hash.update(buffer, 0, count) }
                "sha256:" + hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            }
            assertEquals(digest(fixture), sharedHash)
            updates.cancel(); assertNull(updates.saved()); assertFalse(verified.exists())
        }
    }
    @Test fun untrustedOrIncompleteDownloadsAreRejectedBeforeInstallation() {
        val file = File(context.cacheDir, "invalid-update.apk").apply { writeBytes(ByteArray(8192) { 31 }) }
        try {
            download(file, hash = "sha256:" + "0".repeat(64)) { updates, record ->
                assertTrue(runCatching { updates.verify(record) }.exceptionOrNull()?.message.orEmpty().contains(context.getString(R.string.update_hash_invalid)))
            }
            download(file, size = file.length() + 1, expectedStatus = DownloadManager.STATUS_FAILED) { updates, record ->
                assertTrue(runCatching { updates.verify(record) }.exceptionOrNull()?.message.orEmpty().contains(context.getString(R.string.update_size_invalid)))
            }
            download(file) { updates, record -> assertTrue(runCatching { updates.verify(record) }.isFailure) }
        } finally { file.delete() }
    }

    @Test fun publishedSizeAllowsDownloadWithoutContentLength() {
        val file = File(context.cacheDir, "update-without-length.apk").apply { writeBytes(ByteArray(8192) { 31 }) }
        try {
            download(file, sendLength = false) { updates, record ->
                assertEquals(file.length(), updates.progress()?.total)
                assertEquals(record.id, updates.saved()?.id)
            }
        } finally { file.delete() }
    }

    @Test fun updateJobRequiresUnmeteredNetworkUnlessUserAllowsMetered() {
        val download = UpdateDownload(1, updateVersion, 8192, null, false, "https://example.test/update.apk")
        val wifiOnly = UpdateDownloadJob.request(context, download)
        val anyNetwork = UpdateDownloadJob.request(context, download.copy(allowMetered = true))
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, wifiOnly.networkType)
        assertEquals(JobInfo.NETWORK_TYPE_ANY, anyNetwork.networkType)
        assertEquals(download.size, wifiOnly.estimatedNetworkDownloadBytes)
    }
    @Test fun archivePolicyRejectsDowngradeWrongPackageAndChangedSigningKey() {
        assertEquals(context.getString(R.string.update_version_invalid), runCatching {
            NativeUpdates.verifyArchive(context, File(context.applicationInfo.sourceDir), requireNotNull(installed.versionName))
        }.exceptionOrNull()?.message)
        val testContext = InstrumentationRegistry.getInstrumentation().context
        assertTrue(runCatching { NativeUpdates.verifyArchive(context, File(testContext.applicationInfo.sourceDir), updateVersion) }.isFailure)
        val path = InstrumentationRegistry.getArguments().getString("wrongSignerFixture").orEmpty()
        assumeTrue("Pass wrongSignerFixture for a different-key upgrade APK", path.isNotEmpty())
        val exception = runCatching { NativeUpdates.verifyArchive(context, File(path), updateVersion) }.exceptionOrNull()
        assertEquals(context.getString(R.string.update_signature_invalid), exception?.message)
    }

    @Test fun downloadPolicyRejectsAnUpdateForTheOtherModelEdition() {
        val release = NativeRelease(updateVersion, "", "fixture", "http://127.0.0.1/update.apk",
            withModel = !NativeReleases.hasBundledModel(context))
        val error = runCatching { NativeUpdates(context).start(release) }.exceptionOrNull()
        assertEquals(context.getString(R.string.update_edition_invalid), error?.message)
    }

    @Test fun archivePolicyAcceptsOnlyTheInstalledModelEdition() {
        val otherPath = InstrumentationRegistry.getArguments().getString("otherEditionFixture").orEmpty()
        assumeTrue("Pass otherEditionFixture for a newer APK of the other model edition", otherPath.isNotEmpty())
        NativeUpdates.verifyArchive(context, fixture(), updateVersion)
        val error = runCatching { NativeUpdates.verifyArchive(context, File(otherPath), updateVersion) }.exceptionOrNull()
        assertEquals(context.getString(R.string.update_edition_invalid), error?.message)
    }
}
