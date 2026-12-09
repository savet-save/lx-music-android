package cn.toside.music.nativeapp.update

import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PersistableBundle
import android.os.SystemClock
import cn.toside.music.nativeapp.R
import cn.toside.music.nativeapp.ui.MainActivity
import cn.toside.music.nativeapp.ui.UiPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** JobScheduler owns when the transfer runs, and the app owns the HTTP request and metered-network choice. */
class UpdateDownloadJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val updates by lazy { NativeUpdates(applicationContext) }
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java)!! }
    private val notifications by lazy { getSystemService(NotificationManager::class.java)!! }
    private val strings by lazy { UiPreferences.context(this, scaleFonts = false) }
    private var work: Job? = null
    private var activeTransfer: UpdateTransfer? = null
    private var activeId: Long? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.extras.getLong(DOWNLOAD_ID)
        val download = updates.pending(id) ?: return false
        val network = params.network
        notifications.createNotificationChannel(NotificationChannel(CHANNEL,
            strings.getString(R.string.update_download), NotificationManager.IMPORTANCE_LOW))
        showProgress(params, download, 0, download.size)
        activeId = id
        work = scope.launch {
            var reason: Int? = null
            var retry = false
            try {
                if (network == null) throw NetworkUnavailable()
                val transfer = UpdateTransfer(downloadClient(network))
                activeTransfer = transfer
                withContext(Dispatchers.IO) {
                    transferLock.withLock { download(params, download, transfer) }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: NetworkUnavailable) { retry = true }
            catch (e: UpdateHttpFailure) { reason = e.code }
            catch (_: IOException) {
                retry = !networkAllowed(params, download)
                if (!retry) reason = DownloadManager.ERROR_HTTP_DATA_ERROR
            } catch (_: Exception) { reason = DownloadManager.ERROR_UNKNOWN }
            updates.endTransfer(id, reason)
            activeId = null
            activeTransfer = null
            work = null
            if (Build.VERSION.SDK_INT < 34) notifications.cancel(NOTIFICATION_ID)
            jobFinished(params, retry)
        }
        return true
    }

    private suspend fun download(params: JobParameters, download: UpdateDownload, transfer: UpdateTransfer) {
        if (!networkAllowed(params, download)) throw NetworkUnavailable()
        val partial = updates.beginTransfer(download)
        var nextProgress = 0L
        var previousBytes = -1L
        var previousTotal = -1L
        transfer.download(partial, requireNotNull(download.apkUrl), download.size) { current, total ->
            val now = SystemClock.elapsedRealtime()
            val changed = current < previousBytes || total != previousTotal
            if (changed || now >= nextProgress) {
                if (!networkAllowed(params, download)) throw NetworkUnavailable()
                updates.reportProgress(download, current, total)
                withContext(Dispatchers.Main) {
                    if (Build.VERSION.SDK_INT >= 34 && changed && total > 0) updateEstimatedNetworkBytes(params, total - current, 0)
                    showProgress(params, download, current, total)
                }
                previousBytes = current
                previousTotal = total
                nextProgress = now + 500
            }
        }
        coroutineContext.ensureActive()
        updates.finishTransfer(download, partial)
    }

    private fun networkAllowed(params: JobParameters, download: UpdateDownload): Boolean {
        val network = params.network ?: return false
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
        return download.allowMetered || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun showProgress(params: JobParameters, download: UpdateDownload, current: Long, total: Long) {
        val open = PendingIntent.getActivity(this, NOTIFICATION_ID, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle(strings.getString(R.string.update_download_title, download.version))
            .setSmallIcon(android.R.drawable.stat_sys_download).setOnlyAlertOnce(true)
            .setContentIntent(open).setOngoing(true)
            .setProgress(100, if (total > 0) (current * 100 / total).toInt() else 0, total <= 0)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            setNotification(params, NOTIFICATION_ID, notification, JOB_END_NOTIFICATION_POLICY_REMOVE)
        } else {
            notifications.notify(NOTIFICATION_ID, notification)
        }
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val id = params.extras.getLong(DOWNLOAD_ID)
        if (activeId == id) stopTransfer()
        return updates.saved()?.id == id
    }

    private fun stopTransfer() {
        work?.cancel()
        activeTransfer?.cancel()
        activeId?.let { updates.endTransfer(it) }
        activeId = null
        work = null
        activeTransfer = null
        if (Build.VERSION.SDK_INT < 34) notifications.cancel(NOTIFICATION_ID)
    }

    override fun onDestroy() {
        stopTransfer()
        scope.cancel()
        super.onDestroy()
    }

    private class NetworkUnavailable : IOException()

    companion object {
        internal const val ID = 0x4c585550
        internal const val DOWNLOAD_ID = "download-id"
        private const val CHANNEL = "native-update-download"
        private const val NOTIFICATION_ID = 103
        // A replacement job can start before the old OkHttp call has finished closing its file.
        private val transferLock = Mutex()

        @Suppress("DEPRECATION")
        internal fun request(context: Context, download: UpdateDownload, remaining: Long = download.size): JobInfo =
            JobInfo.Builder(ID, ComponentName(context, UpdateDownloadJob::class.java))
                .setExtras(PersistableBundle().apply { putLong(DOWNLOAD_ID, download.id) })
                .setRequiredNetworkType(if (download.allowMetered) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_UNMETERED)
                .setEstimatedNetworkBytes(remaining.takeIf { it > 0 } ?: JobInfo.NETWORK_BYTES_UNKNOWN.toLong(), 0)
                .apply {
                    if (Build.VERSION.SDK_INT >= 34) setUserInitiated(true)
                    else setImportantWhileForeground(true)
                }.build()
    }
}

internal fun downloadClient(network: Network, followSslRedirects: Boolean = false): OkHttpClient =
    OkHttpClient.Builder().socketFactory(network.socketFactory)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = network.getAllByName(hostname).toList()
        })
        .followSslRedirects(followSslRedirects)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
