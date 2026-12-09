package cn.toside.music.nativeapp.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import cn.toside.music.nativeapp.online.BilibiliApi
import cn.toside.music.nativeapp.player.SongMatcher
import cn.toside.music.nativeapp.source.SourceAudioResolver
import cn.toside.music.nativeapp.source.UserSources
import cn.toside.music.nativeapp.update.UpdateHttpFailure
import cn.toside.music.nativeapp.update.UpdateTransfer
import cn.toside.music.nativeapp.update.downloadClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException

/** JobScheduler supplies an eligible network; the app owns the queue, HTTP transfer, and output. */
class MusicDownloadJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val downloads by lazy { Downloads(applicationContext) }
    private val connectivity by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    private val work = mutableMapOf<Int, Session>()

    override fun onStartJob(params: JobParameters): Boolean {
        val allowMetered = params.jobId == METERED
        val session = Session()
        work[params.jobId] = session
        session.job = scope.launch {
            val retry = try {
                withContext(Dispatchers.IO) {
                    transferLocks.getValue(allowMetered).withLock { drain(params, allowMetered, session) }
                }
                false
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { true }
            work.remove(params.jobId)
            jobFinished(params, retry)
            if (!retry && withContext(Dispatchers.IO) { downloads.pendingTransfers(allowMetered).isNotEmpty() }) {
                // A task can arrive after the worker's last queue check and before jobFinished.
                schedule(this@MusicDownloadJob, allowMetered, replace = true)
            }
        }
        return true
    }

    private suspend fun drain(params: JobParameters, allowMetered: Boolean, session: Session) {
        val network = params.network ?: throw NetworkUnavailable()
        val client = downloadClient(network, followSslRedirects = true)
        val sources = UserSources(applicationContext)
        try {
            val matcher = SongMatcher(applicationContext, CoroutineScope(currentCoroutineContext()))
            val resolver = SourceAudioResolver(sources, matcher::find, AppPreferences(this).bool("player.autoSwitchSource", true))
            while (true) {
                currentCoroutineContext().ensureActive()
                val task = downloads.pendingTransfers(allowMetered).firstOrNull() ?: return
                val headers = if (task.song.source == "bili") BilibiliApi.audioHeaders else emptyMap()
                val transfer = UpdateTransfer(client, Downloads.MAX_TRANSFER_BYTES, headers)
                session.use(transfer)
                if (!downloads.beginTransfer(task.key, transfer::cancel)) continue
                try {
                    transferTask(params, allowMetered, task, transfer, resolver)
                } finally {
                    downloads.endTransfer(task.key)
                }
            }
        } finally {
            sources.close()
        }
    }

    private suspend fun transferTask(params: JobParameters, allowMetered: Boolean, task: Downloads.QueuedTransfer,
        transfer: UpdateTransfer, resolver: SourceAudioResolver) {
        var address = task.address
        val part = downloads.partial(task.key)
        try {
            if (!task.staged) {
                checkNetwork(params, allowMetered)
                if (address == null) {
                    val song = if (task.song.source == "bili" && JSONObject(task.song.sourceInfo ?: "{}").optLong("cid") <= 0)
                        BilibiliApi(applicationContext).firstPart(task.song) else task.song
                    address = downloads.storeAddress(task.key, song, resolver.resolve(song, task.quality, task.excluded)) ?: return
                }
                check(part.directory.isDirectory || part.directory.mkdirs())
                checkNetwork(params, allowMetered)
                var nextProgress = 0L
                transfer.download(part, address, 0) { bytes, total ->
                    val now = SystemClock.elapsedRealtime()
                    if (now >= nextProgress) {
                        checkNetwork(params, allowMetered)
                        downloads.reportProgress(task.key, bytes, total)
                        nextProgress = now + 250L
                    }
                }
                if (!downloads.markStaged(task.key)) return
            }
            downloads.reportProgress(task.key, part.file.length(), part.file.length())
            downloads.publishTransfer(task.key, part)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is NetworkUnavailable) throw e
            if (e is IOException) checkNetwork(params, allowMetered)
            if (e is IOException && e !is UpdateHttpFailure && downloads.retryPartialTransfer(task.key, part)) throw e
            downloads.failTransfer(task.key, e, (e as? UpdateHttpFailure)?.code ?: 0, resolvingLink = address == null)
        }
    }

    private fun checkNetwork(params: JobParameters, allowMetered: Boolean) {
        val capabilities = params.network?.let(connectivity::getNetworkCapabilities) ?: throw NetworkUnavailable()
        if (!allowMetered && !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) throw NetworkUnavailable()
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work.remove(params.jobId)?.stop()
        return true
    }

    override fun onDestroy() {
        work.values.forEach(Session::stop)
        scope.cancel()
        super.onDestroy()
    }

    private class Session {
        var job: Job? = null
        private var transfer: UpdateTransfer? = null
        private var stopped = false

        @Synchronized fun use(value: UpdateTransfer) {
            if (stopped) throw CancellationException()
            transfer = value
        }

        @Synchronized fun stop() {
            stopped = true
            job?.cancel()
            transfer?.cancel()
        }
    }

    private class NetworkUnavailable : IOException()

    companion object {
        private const val METERED = 0x4c584d44
        private const val UNMETERED = 0x4c585544
        private val transferLocks = mapOf(false to Mutex(), true to Mutex())
        internal fun jobId(allowMetered: Boolean) = if (allowMetered) METERED else UNMETERED

        @Synchronized internal fun schedule(context: Context, allowMetered: Boolean, replace: Boolean = false) {
            val scheduler = requireNotNull(context.getSystemService(JobScheduler::class.java))
            val id = jobId(allowMetered)
            if (!replace && scheduler.getPendingJob(id) != null) return
            val request = JobInfo.Builder(id, ComponentName(context, MusicDownloadJob::class.java))
                .setRequiredNetworkType(if (allowMetered) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_UNMETERED)
                .setPersisted(true)
                .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            check(scheduler.schedule(request) == JobScheduler.RESULT_SUCCESS) { "无法安排下载任务" }
        }

        internal suspend fun restore(context: Context) = withContext(Dispatchers.IO) {
            val downloads = Downloads(context)
            for (allowMetered in listOf(false, true)) {
                if (downloads.pendingTransfers(allowMetered).isNotEmpty()) schedule(context, allowMetered)
            }
        }
    }
}
