package cn.toside.music.nativeapp.update

import cn.toside.music.nativeapp.R

import android.app.Activity
import android.app.DownloadManager
import android.app.job.JobScheduler
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.os.Build
import android.provider.Settings
import android.util.AtomicFile
import androidx.core.content.FileProvider
import cn.toside.music.nativeapp.karaoke.KARAOKE_MODEL_ASSETS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile
import kotlin.coroutines.coroutineContext
import kotlin.random.Random

internal data class UpdateDownload(
    val id: Long, val version: String, val size: Long, val digest: String?, val withModel: Boolean,
    val apkUrl: String? = null, val allowMetered: Boolean = false,
) {
    fun matches(release: NativeRelease): Boolean = apkUrl != null && apkUrl == release.apkUrl && version == release.version &&
        size == release.size && digest == release.digest && withModel == release.withModel
}
internal data class UpdateProgress(val download: UpdateDownload, val status: Int, val current: Long, val total: Long, val reason: Int = 0)
class UpdateFileProvider : FileProvider()

internal class NativeUpdates(private val context: Context) {
    private val manager by lazy { requireNotNull(context.getSystemService(DownloadManager::class.java)) }
    private val jobs = requireNotNull(context.getSystemService(JobScheduler::class.java))
    private val preferences = context.getSharedPreferences("native-updates", Context.MODE_PRIVATE)
    private val privateDirectory = File(context.filesDir, "updates")
    private val downloadDirectory = File(context.filesDir, "update-downloads")
    private val withModel by lazy { NativeReleases.hasBundledModel(context) }
    private fun legacyDirectory(): File? = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.resolve("updates")
    private fun legacyApks(): List<File> =
        legacyDirectory()?.listFiles()?.filter { it.isFile && LEGACY_APK_PATTERN.matches(it.name) }.orEmpty()

    private fun file(download: UpdateDownload): File = if (download.apkUrl != null) {
        File(downloadDirectory, "${download.id}.apk")
    } else {
        File(requireNotNull(legacyDirectory()), "native-v${download.version}.apk")
    }

    fun saved(): UpdateDownload? = runCatching {
        val json = JSONObject(preferences.getString("download", null) ?: return@runCatching null)
        UpdateDownload(json.getLong("id"), json.getString("version"), json.optLong("size"),
            json.optString("digest").takeIf { it.isNotBlank() && it != "null" }, json.optBoolean("withModel"),
            json.optString("apkUrl").takeIf { it.isNotBlank() }, json.optBoolean("allowMetered"))
            .also { require(it.id > 0 && it.version.matches(VERSION_PATTERN) && it.size in 0..MAX_BYTES) }
    }.getOrNull()
    fun start(release: NativeRelease, allowMetered: Boolean = false): UpdateDownload = synchronized(lock) {
        require(release.size in 0..MAX_BYTES)
        require(release.version.matches(VERSION_PATTERN))
        val url = release.apkUrl ?: error(context.getString(R.string.update_no_apk))
        check(release.withModel == withModel) { context.getString(R.string.update_edition_invalid) }
        val previous = saved()?.takeIf { it.matches(release) && !file(it).isFile }
        if (previous != null && isQueued(previous.id)) return previous
        if (previous == null) cancel()
        val download = previous?.copy(allowMetered = allowMetered) ?: UpdateDownload(Random.nextLong(1, Long.MAX_VALUE),
            release.version, release.size, release.digest, release.withModel, url, allowMetered)
        val state = JSONObject().put("id", download.id).put("version", download.version).put("size", download.size)
            .put("digest", download.digest).put("withModel", download.withModel).put("apkUrl", url).put("allowMetered", allowMetered)
        check(preferences.edit().putString("download", state.toString()).remove("download-error").commit()) {
            context.getString(R.string.update_save_failed)
        }
        val resume = partial(download).resume(download.size)
        val remaining = if (resume != null) resume.total - resume.offset else download.size
        check(jobs.schedule(UpdateDownloadJob.request(context, download, remaining)) == JobScheduler.RESULT_SUCCESS) {
            context.getString(R.string.update_schedule_failed)
        }
        download
    }
    fun progress(): UpdateProgress? = synchronized(lock) {
        val download = saved() ?: return null
        if (!isCurrentEditionAndNewer(download)) { cancel(); return null }
        if (download.apkUrl != null) {
            val target = file(download)
            if (target.isFile) return UpdateProgress(download, DownloadManager.STATUS_SUCCESSFUL, target.length(), target.length())
            inProgress?.takeIf { it.download.id == download.id }?.let { return it }
            val resume = partial(download).resume(download.size)
            val status = if (isQueued(download.id)) DownloadManager.STATUS_PENDING else DownloadManager.STATUS_FAILED
            return UpdateProgress(download, status, resume?.offset ?: 0, resume?.total ?: download.size,
                preferences.getInt("download-error", DownloadManager.ERROR_UNKNOWN))
        }
        manager.query(DownloadManager.Query().setFilterById(download.id))?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            fun number(name: String) = cursor.getLong(cursor.getColumnIndexOrThrow(name))
            UpdateProgress(download, number(DownloadManager.COLUMN_STATUS).toInt(), number(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR),
                number(DownloadManager.COLUMN_TOTAL_SIZE_BYTES), number(DownloadManager.COLUMN_REASON).toInt())
        }?.also { if (it.current > MAX_BYTES || it.total > MAX_BYTES) { cancel(); error(context.getString(R.string.update_size_invalid)) } }
    }
    fun cacheBytes(): Long = synchronized(lock) {
        downloadDirectory.walkTopDown().filter(File::isFile).sumOf(File::length) +
            privateDirectory.walkTopDown().filter(File::isFile).sumOf(File::length) +
            legacyApks().sumOf(File::length)
    }

    fun cancel() = synchronized(lock) {
        val download = saved()
        check(preferences.edit().remove("download").remove("download-error").commit()) { context.getString(R.string.update_save_failed) }
        if (download != null && download.apkUrl == null) manager.remove(download.id)
        jobs.cancel(UpdateDownloadJob.ID)
        inProgress = null
        val downloadsCleared = downloadDirectory.deleteRecursively()
        val installCopiesCleared = privateDirectory.deleteRecursively()
        val legacyApksCleared = legacyApks().map { it.delete() || !it.exists() }.all { it }
        check(downloadsCleared && installCopiesCleared && legacyApksCleared) { context.getString(R.string.update_cache_clear_failed) }
    }

    fun pending(id: Long): UpdateDownload? = synchronized(lock) {
        saved()?.takeIf { it.id == id && it.apkUrl != null && !file(it).isFile && isCurrentEditionAndNewer(it) }
    }

    private fun isQueued(id: Long): Boolean = jobs.getPendingJob(UpdateDownloadJob.ID)?.extras?.getLong(UpdateDownloadJob.DOWNLOAD_ID) == id

    private fun partial(download: UpdateDownload) = PartialUpdate(File(downloadDirectory, download.id.toString()))

    fun beginTransfer(download: UpdateDownload): PartialUpdate = synchronized(lock) {
        require(saved()?.id == download.id) { context.getString(R.string.update_expired) }
        val partial = partial(download)
        check(partial.directory.isDirectory || partial.directory.mkdirs()) { context.getString(R.string.update_save_failed) }
        partial
    }

    fun reportProgress(download: UpdateDownload, current: Long, total: Long) = synchronized(lock) {
        if (saved()?.id == download.id) inProgress = UpdateProgress(download, DownloadManager.STATUS_RUNNING, current, total)
    }

    fun finishTransfer(download: UpdateDownload, partial: PartialUpdate) = synchronized(lock) {
        require(saved()?.id == download.id) { context.getString(R.string.update_expired) }
        check(partial.file.renameTo(file(download))) { context.getString(R.string.update_save_failed) }
        partial.directory.deleteRecursively()
    }

    fun endTransfer(downloadId: Long, reason: Int? = null) = synchronized(lock) {
        if (inProgress?.download?.id == downloadId) inProgress = null
        if (reason != null && saved()?.id == downloadId) preferences.edit().putInt("download-error", reason).apply()
    }

    private fun isCurrentEditionAndNewer(download: UpdateDownload): Boolean {
        @Suppress("DEPRECATION") val installed = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        return download.withModel == withModel && NativeReleases.compare(download.version, installed) > 0
    }

    suspend fun verify(download: UpdateDownload): File = withContext(Dispatchers.IO) {
        check(download.withModel == withModel) { context.getString(R.string.update_edition_invalid) }
        val file = file(download)
        val staged = AtomicFile(File(privateDirectory, "incoming-${UUID.randomUUID()}.apk"))
        try {
            val digest = MessageDigest.getInstance("SHA-256"); var total = 0L
            val output = synchronized(lock) {
                require(saved()?.id == download.id) { context.getString(R.string.update_expired) }
                check(file.isFile && file.length() in 1..MAX_BYTES && (download.size == 0L || file.length() == download.size)) {
                    context.getString(R.string.update_size_invalid)
                }
                staged.startWrite()
            }
            try {
                file.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive(); val count = input.read(buffer); if (count < 0) break
                        total += count; check(total <= MAX_BYTES) { context.getString(R.string.update_size_invalid) }
                        digest.update(buffer, 0, count); output.write(buffer, 0, count)
                    }
                }
                staged.finishWrite(output)
            } catch (e: Exception) { staged.failWrite(output); throw e }
            check(total > 0 && (download.size == 0L || total == download.size)) { context.getString(R.string.update_size_invalid) }
            val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            if (download.digest != null) check("sha256:$hash".equals(download.digest, ignoreCase = true)) { context.getString(R.string.update_hash_invalid) }
            // Parse and install the same immutable private copy, never the externally writable download.
            verifyArchive(context, staged.baseFile, download.version)
            synchronized(lock) {
                check(saved()?.id == download.id) { context.getString(R.string.update_expired) }
                val committed = File(privateDirectory, "$hash.apk")
                check(committed.isFile || staged.baseFile.renameTo(committed)) { context.getString(R.string.update_save_failed) }
                committed
            }
        } finally { staged.delete() }
    }
    suspend fun install(activity: Activity, download: UpdateDownload): Boolean {
        val intent = installIntent(download)
        if (!context.packageManager.canRequestPackageInstalls()) {
            activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
            return false
        }
        activity.startActivity(intent); return true
    }
    suspend fun installIntent(download: UpdateDownload): Intent {
        val verified = verify(download)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", verified)
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    companion object {
        internal const val MAX_BYTES = 512L * 1024 * 1024
        private val VERSION_PATTERN = Regex("\\d{1,5}\\.\\d{1,5}\\.\\d{1,5}")
        private val LEGACY_APK_PATTERN = Regex("native-v${VERSION_PATTERN.pattern}\\.apk")
        private val lock = Any()
        private var inProgress: UpdateProgress? = null
        @Suppress("DEPRECATION")
        internal fun verifyArchive(context: Context, file: File, version: String) {
            val manager = context.packageManager
            // Android 9 only collects archive certificates when GET_SIGNATURES is also requested.
            val archiveFlags = PackageManager.GET_SIGNING_CERTIFICATES or
                if (Build.VERSION.SDK_INT == 28) PackageManager.GET_SIGNATURES else 0
            val candidate = manager.getPackageArchiveInfo(file.absolutePath, archiveFlags) ?: error(context.getString(R.string.update_apk_invalid))
            val installed = manager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            check(candidate.packageName == context.packageName && candidate.versionName == version && candidate.longVersionCode > installed.longVersionCode) { context.getString(R.string.update_version_invalid) }
            check(signaturesMatch(installed, candidate)) { context.getString(R.string.update_signature_invalid) }
            val bundled = ZipFile(file).use { apk ->
                apk.entries().asSequence().any { entry ->
                    val name = entry.name.substringAfterLast('/')
                    name.endsWith(".onnx") && entry.name == "assets/$KARAOKE_MODEL_ASSETS/$name"
                }
            }
            check(bundled == NativeReleases.hasBundledModel(context)) { context.getString(R.string.update_edition_invalid) }
        }
        private fun signaturesMatch(installed: PackageInfo, candidate: PackageInfo): Boolean {
            val old = installed.signingInfo ?: return false; val next = candidate.signingInfo ?: return false
            val current = old.apkContentsSigners.map { it.toCharsString() }.toSet()
            if (current.isEmpty()) return false
            if (old.hasMultipleSigners() || next.hasMultipleSigners()) return current == next.apkContentsSigners.map { it.toCharsString() }.toSet()
            return next.signingCertificateHistory?.any { it.toCharsString() in current } == true
        }
    }
}
