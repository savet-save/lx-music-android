package cn.toside.music.nativeapp.data

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.ConnectivityManager
import android.os.Environment
import cn.toside.music.nativeapp.R
import cn.toside.music.nativeapp.lyrics.Lyrics
import cn.toside.music.nativeapp.lyrics.LyricLine
import cn.toside.music.nativeapp.lyrics.LrcParser
import cn.toside.music.nativeapp.lyrics.exportLrc
import cn.toside.music.nativeapp.online.OnlineLyrics
import cn.toside.music.nativeapp.player.AudioStreamCache
import cn.toside.music.nativeapp.source.PLAYBACK_QUALITIES
import cn.toside.music.nativeapp.source.SourceAudio
import cn.toside.music.nativeapp.source.SourceResolutionException
import cn.toside.music.nativeapp.update.PartialUpdate
import cn.toside.music.nativeapp.utils.readBounded
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.util.UUID

internal enum class DownloadStatus { RESOLVING, QUEUED, RUNNING, CONVERTING, PAUSED, LINK_FAILED, FAILED, INTERRUPTED, COMPLETE }
internal enum class DownloadLyricStatus { PENDING, SAVED, UNAVAILABLE, FAILED }
internal enum class DownloadCoverStatus { PENDING, SAVED, UNAVAILABLE, FAILED }

internal data class DownloadTask(
    val key: String, val song: Song, val quality: String?, val status: DownloadStatus,
    val systemId: Long? = null, val bytes: Long = 0, val total: Long = -1,
    val reason: Int = 0, val fileName: String? = null,
    val localUri: Uri? = null, val lyricStatus: DownloadLyricStatus? = null, val lyricUri: Uri? = null,
    val directory: String = DownloadFiles.RELATIVE_PATH,
    val sourceName: String? = null, val sourceAttempts: Int = 0, val error: String? = null,
    val isConversion: Boolean = false,
    val coverStatus: DownloadCoverStatus? = null, val coverUri: Uri? = null,
) {
    val failed get() = status in setOf(DownloadStatus.LINK_FAILED, DownloadStatus.FAILED, DownloadStatus.INTERRUPTED)
    val percent get() = if (status == DownloadStatus.COMPLETE) 100 else if (total > 0)
        (100.0 * bytes / total).toInt().coerceIn(0, 100) else 0
}

class Downloads(private val context: Context, private val scheduleLyrics: (Context) -> Unit = DownloadLyricsJob::schedule,
    private val scheduleFallback: (Context) -> Unit = DownloadFallbackJob::schedule,
    private val scheduleConversion: (Context) -> Unit = Mp3ConversionJob::schedule) {
    private val manager by lazy { requireNotNull(context.getSystemService(DownloadManager::class.java)) }
    private val history = context.getSharedPreferences("music-downloads", Context.MODE_PRIVATE)
    private val files = DownloadFiles(context)

    private data class Record(
        val key: String, val song: Song, val quality: String, val created: Long,
        val systemId: Long? = null, val fileName: String? = null, val failure: DownloadStatus? = null,
        val localUri: Uri? = null, val localBytes: Long = 0,
        val lyricStatus: DownloadLyricStatus? = DownloadLyricStatus.PENDING, val lyricUri: Uri? = null, val lyricAttempts: Int = 0,
        val ordered: Boolean = false, val exhausted: Boolean = false, val attemptedSources: List<String> = emptyList(),
        val sourceId: String? = null, val sourceName: String? = null, val error: String? = null,
        val conversionInput: Uri? = null,
        val coverStatus: DownloadCoverStatus = DownloadCoverStatus.PENDING, val coverUri: Uri? = null, val coverAttempts: Int = 0,
        val internal: Boolean = false, val allowMetered: Boolean = false, val resolveInJob: Boolean = false,
        val address: String? = null, val httpError: Int = 0, val staged: Boolean = false, val resumeAttempts: Int = 0,
    )
    private data class Transfer(
        val id: Long, val title: String, val artist: String, val fileName: String?, val updated: Long,
        val status: DownloadStatus, val bytes: Long, val total: Long, val reason: Int,
        val directory: String,
    )

    internal data class QueuedTransfer(val key: String, val song: Song, val quality: String, val address: String?,
        val excluded: Set<String>, val staged: Boolean)

    internal suspend fun queue(song: Song, quality: String, retryKey: String?, allowMetered: Boolean,
        prepared: SourceAudio? = null): Boolean = withContext(Dispatchers.IO) {
        val queued = synchronized(lock) {
            val record = prepareRecord(song, quality, retryKey, ordered = true, continued = false) ?: return@synchronized null
            val next = record.copy(allowMetered = allowMetered, resolveInJob = true)
            (if (prepared == null) next else next.withAddress(prepared)).also {
                write(it)
                resolving.add(it.key)
            }
        } ?: return@withContext false
        try {
            if (exportCached(queued)) scheduleLyrics(context)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            synchronized(lock) { read(queued.key)?.let {
                write(it.copy(failure = DownloadStatus.FAILED, error = e.localizedMessage?.take(1000)))
            } }
            throw e
        } finally {
            val needsTransfer = synchronized(lock) {
                resolving.remove(queued.key)
                read(queued.key)?.let { it.localBytes == 0L && it.failure == null } == true
            }
            if (needsTransfer) MusicDownloadJob.schedule(context, allowMetered)
        }
        true
    }

    private fun prepareRecord(song: Song, quality: String, retryKey: String?, ordered: Boolean, continued: Boolean): Record? {
        if (retryKey == null) return Record(UUID.randomUUID().toString(), song, quality, System.currentTimeMillis(),
            ordered = ordered, internal = true, allowMetered = true)
        val old = read(retryKey) ?: return null
        if (continued && old.exhausted) return null
        if (old.key in resolving || old.key in running || old.localBytes > 0 || old.conversionInput != null) return null
        if (old.internal && old.failure == null) return null
        val transfer = if (old.internal) null else find(old, transfers(setOfNotNull(old.systemId)))
        if (transfer != null && transfer.status != DownloadStatus.FAILED && !(old.quality == "mp3" && old.failure != null)) return null
        transfer?.let { manager.remove(it.id) }
        old.localUri?.let(files::delete); old.lyricUri?.let(files::delete); old.coverUri?.let(files::delete)
        if (old.internal) partial(old.key).discard()
        return old.copy(systemId = null, fileName = null, failure = null, localUri = null, localBytes = 0,
            lyricStatus = DownloadLyricStatus.PENDING, lyricUri = null, lyricAttempts = 0,
            coverStatus = DownloadCoverStatus.PENDING, coverUri = null, coverAttempts = 0,
            internal = true, ordered = ordered, exhausted = false, error = null, address = null, httpError = 0,
            staged = false, resumeAttempts = 0, attemptedSources = if (continued) old.attemptedSources else emptyList(),
            sourceId = null, sourceName = null)
    }

    private fun Record.withAddress(audio: SourceAudio): Record {
        val uri = Uri.parse(audio.url)
        validate(uri)
        return copy(address = audio.url, fileName = fileName(song, uri, quality),
            attemptedSources = (attemptedSources + audio.attemptedSources + listOfNotNull(audio.sourceId)).distinct(),
            sourceId = audio.sourceId, sourceName = audio.sourceName, error = null, httpError = 0)
    }

    internal suspend fun start(song: Song, quality: String, retryKey: String? = null,
        resolve: suspend (Song, String) -> String): Boolean =
        startInternal(song, quality, retryKey, false, false) { candidate, type, _ -> SourceAudio(resolve(candidate, type), type) }

    internal suspend fun startWithSources(song: Song, quality: String, retryKey: String? = null,
        resolve: suspend (Song, String, Set<String>) -> SourceAudio): Boolean =
        startInternal(song, quality, retryKey, true, false, resolve)

    /** A conversion owns only its new output; its input remains owned by the original task or library. */
    internal suspend fun startMp3Conversion(song: Song): Boolean = withContext(Dispatchers.IO) {
        var local = if (song.source == "local") song.uri else playbackUri(song, "original")
        val cachedQuality = if (local == null && song.source == "bili") AudioStreamCache.get(context).completeAudios(song)
            .sortedBy { it.first != "original" }.firstOrNull()?.first else null
        if (cachedQuality != null) {
            // Materialize cached AAC before converting, keeping a standalone original as well as its cache.
            startInternal(song, cachedQuality, null, false, false) { _, _, _ -> error(context.getString(R.string.mp3_download_first)) }
            local = playbackUri(song, cachedQuality)
        }
        val input = local
            ?: error(context.getString(R.string.mp3_download_first))
        require(input.scheme in setOf("file", "content")) { context.getString(R.string.mp3_download_first) }
        check(!ExternalAudio.name(context, input).endsWith(".mp3", ignoreCase = true)) { context.getString(R.string.mp3_already_mp3) }
        context.contentResolver.openFileDescriptor(input, "r")?.use { check(it.statSize != 0L) }
            ?: error(context.getString(R.string.mp3_download_first))
        val queued = synchronized(lock) {
            if (history.all.keys.mapNotNull(::read).any { it.conversionInput == input && it.localBytes == 0L && it.failure == null }) false
            else {
                write(Record(UUID.randomUUID().toString(), song, "mp3", System.currentTimeMillis(),
                    fileName = fileName(song, Uri.parse("file:///converted.mp3")), conversionInput = input))
                true
            }
        }
        scheduleConversion(context)
        queued
    }

    internal suspend fun retryMp3Conversion(key: String): Boolean = withContext(Dispatchers.IO) {
        val queued = synchronized(lock) {
            val record = read(key) ?: return@synchronized false
            if (record.conversionInput == null || record.localBytes > 0 || record.failure == null) false
            else { write(record.copy(failure = null, error = null)); true }
        }
        if (queued) scheduleConversion(context)
        queued
    }

    private suspend fun startInternal(song: Song, quality: String, retryKey: String?, ordered: Boolean, continued: Boolean,
        resolve: suspend (Song, String, Set<String>) -> SourceAudio): Boolean {
        val record = withContext(NonCancellable + Dispatchers.IO) {
            synchronized(lock) {
                val legacy = retryKey?.let(::read)?.internal == false
                val next = prepareRecord(song, quality, retryKey, ordered, continued)
                    ?.copy(internal = false, resolveInJob = continued && legacy)
                    ?: return@synchronized null
                write(next)
                resolving.add(next.key)
                next
            }
        } ?: return false
        var failure = DownloadStatus.FAILED
        try {
            currentCoroutineContext().ensureActive()
            if (exportCached(record)) {
                scheduleLyrics(context)
                return true
            }
            failure = DownloadStatus.LINK_FAILED
            val target = if (song.source == "bili" && JSONObject(song.sourceInfo ?: "{}").optLong("cid") <= 0)
                cn.toside.music.nativeapp.online.BilibiliApi(context).firstPart(song) else song
            withContext(Dispatchers.IO) { synchronized(lock) { read(record.key)?.let { write(it.copy(song = target)) } } }
            val address = try { resolve(target, record.quality, record.attemptedSources.toSet()) }
            catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                throw IllegalStateException(e.message, e)
            }
            failure = DownloadStatus.FAILED
            return withContext(Dispatchers.IO) {
                synchronized(lock) {
                    val current = read(record.key) ?: return@synchronized false
                    write(current.withAddress(address).copy(internal = true, allowMetered = true))
                    true
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            withContext(Dispatchers.IO) {
                synchronized(lock) { read(record.key)?.let {
                    write(it.copy(failure = failure, exhausted = ordered, error = e.localizedMessage?.take(1000),
                        attemptedSources = (e as? SourceResolutionException)?.attemptedSources ?: it.attemptedSources))
                } }
            }
            throw e
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                val needsTransfer = synchronized(lock) {
                    resolving.remove(record.key)
                    read(record.key)?.let { it.internal && it.address != null && it.failure == null } == true
                }
                // The worker filters out tasks that are still resolving and may start as soon as it is scheduled.
                if (needsTransfer) MusicDownloadJob.schedule(context, allowMetered = true)
            }
            if (ordered) scheduleFallback(context)
            if (record.quality == "mp3") scheduleConversion(context)
        }
    }

    internal suspend fun pendingLegacySourceRetries(): List<String> = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val records = history.all.keys.mapNotNull(::read).filter {
                !it.internal && it.ordered && !it.exhausted && it.key !in resolving && it.localBytes == 0L
            }
            val transfers = transfers(records.mapNotNull { it.systemId }.toSet())
            records.filter { record ->
                val transfer = find(record, transfers)
                transfer?.status == DownloadStatus.FAILED || transfer == null && record.systemId == null && record.failure == null
            }.map { it.key }
        }
    }
    internal suspend fun retryNextSource(key: String, resolve: suspend (Song, String, Set<String>) -> SourceAudio): Boolean {
        val record = withContext(Dispatchers.IO) { synchronized(lock) { read(key) } } ?: return false
        return startInternal(record.song, record.quality, key, true, true, resolve)
    }

    internal fun pendingTransfers(allowMetered: Boolean): List<QueuedTransfer> = synchronized(lock) {
        history.all.keys.mapNotNull(::read).filter { record ->
            record.internal && record.allowMetered == allowMetered && record.failure == null && record.localBytes == 0L &&
                record.conversionInput == null && record.key !in resolving
        }.sortedBy { it.created }.map {
            QueuedTransfer(it.key, it.song, it.quality, it.address, it.attemptedSources.toSet(), it.staged)
        }
    }

    internal fun storeAddress(key: String, song: Song, audio: SourceAudio): String? = synchronized(lock) {
        val current = read(key) ?: return@synchronized null
        val next = current.copy(song = song).withAddress(audio)
        write(next)
        next.address
    }

    internal fun failTransfer(key: String, error: Exception, httpError: Int = 0, resolvingLink: Boolean = false) =
        synchronized(lock) {
            val current = read(key) ?: return@synchronized
            val nextSource = !resolvingLink && !current.staged && current.resolveInJob && current.sourceId != null && httpError != 429
            val failure = when {
                nextSource -> null
                resolvingLink -> DownloadStatus.LINK_FAILED
                else -> DownloadStatus.FAILED
            }
            partial(key).discard()
            write(current.copy(address = null, failure = failure, exhausted = !nextSource && current.resolveInJob,
                staged = false, resumeAttempts = 0,
                attemptedSources = (error as? SourceResolutionException)?.attemptedSources ?: current.attemptedSources,
                httpError = httpError, error = if (httpError > 0) "HTTP $httpError" else error.localizedMessage?.take(1000)))
        }

    internal fun partial(key: String) = PartialUpdate(File(context.filesDir, "music-transfers/$key"), MAX_TRANSFER_BYTES)

    internal fun retryPartialTransfer(key: String, part: PartialUpdate): Boolean = synchronized(lock) {
        val current = read(key) ?: return@synchronized false
        if (current.staged || current.resumeAttempts >= 2 || part.resume(0) == null) return@synchronized false
        write(current.copy(resumeAttempts = current.resumeAttempts + 1))
        true
    }

    internal fun beginTransfer(key: String, cancel: () -> Unit): Boolean = synchronized(lock) {
        if (read(key) == null || key in running) return@synchronized false
        running[key] = RunningTransfer(cancel)
        true
    }

    internal fun reportProgress(key: String, bytes: Long, total: Long) = synchronized(lock) {
        running[key]?.let { it.bytes = bytes; it.total = total }
    }

    internal fun endTransfer(key: String) = synchronized(lock) { running.remove(key); Unit }

    internal fun markStaged(key: String): Boolean = synchronized(lock) {
        val current = read(key) ?: return@synchronized false
        write(current.copy(staged = true))
        true
    }

    internal suspend fun publishTransfer(key: String, part: PartialUpdate) {
        val size = part.file.length()
        check(size > 0) { "下载文件为空" }
        val record = synchronized(lock) { read(key) } ?: return
        if (record.quality == "mp3" && record.song.source == "bili") {
            val queued = synchronized(lock) {
                val current = read(key) ?: return@synchronized false
                write(current.copy(conversionInput = Uri.fromFile(part.file), address = null))
                true
            }
            if (queued) scheduleConversion(context)
            return
        }
        val name = requireNotNull(record.fileName)
        val uri = synchronized(lock) {
            val current = read(key) ?: return
            current.localUri?.let(files::delete)
            files.create(name, mimeType(name)).also { output ->
                try { write(current.copy(localUri = output)) }
                catch (e: Exception) { files.delete(output); throw e }
            }
        }
        var complete = false
        try {
            part.file.inputStream().use { input ->
                files.output(uri).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
            complete = synchronized(lock) {
                val current = read(key) ?: return@synchronized false
                files.publish(uri)
                write(current.copy(localBytes = size, staged = false, address = null))
                true
            }
            if (complete) {
                part.directory.deleteRecursively()
                scheduleLyrics(context)
            }
        } finally {
            if (!complete) synchronized(lock) {
                read(key)?.let {
                    if (it.localUri == uri) {
                        files.delete(uri)
                        write(it.copy(localUri = null))
                    }
                }
            }
        }
    }

    private suspend fun exportCached(record: Record): Boolean = withContext(Dispatchers.IO) {
        val cache = AudioStreamCache.get(context)
        val audio = cache.completeAudio(record.song, record.quality) ?: return@withContext false
        val name = fileName(record.song, audio.uri, record.quality)
        val uri = files.create(name, mimeType(name))
        var complete = false
        try {
            val exists = synchronized(lock) {
                val current = read(record.key) ?: return@synchronized false
                write(current.copy(fileName = name, localUri = uri, song = current.song.copy(duration = audio.durationMs ?: current.song.duration))); true
            }
            if (!exists) return@withContext false
            val copied = files.output(uri).use { cache.copyComplete(audio, it) }
            if (!copied) return@withContext false
            currentCoroutineContext().ensureActive()
            complete = synchronized(lock) {
                val current = read(record.key) ?: return@synchronized false
                files.publish(uri)
                write(current.copy(localBytes = audio.length)); true
            }
            complete
        } finally {
            if (!complete) withContext(NonCancellable) {
                files.delete(uri)
                synchronized(lock) {
                    read(record.key)?.let { write(it.copy(fileName = record.fileName, localUri = null, localBytes = 0)) }
                }
            }
        }
    }

    internal suspend fun list(): List<DownloadTask> = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val records = history.all.keys.mapNotNull(::read)
            val transfers = transfers(records.filterNot { it.internal }.mapNotNull { it.systemId }.toSet())
            val byId = transfers.associateBy { it.id }
            val byFile = transfers.mapNotNull { transfer -> transfer.fileName?.let { it to transfer } }.toMap()
            val claimed = mutableSetOf<Long>()
            val network = context.getSystemService(ConnectivityManager::class.java)
            val tasks = records.map { record ->
                val transfer = if (record.internal) null else {
                    byId[record.systemId]?.takeIf { it.fileName == null || it.fileName == record.fileName } ?: byFile[record.fileName]
                }
                transfer?.let { claimed.add(it.id) }
                val progress = running[record.key]
                val waiting = when {
                    network?.activeNetwork == null -> DownloadManager.PAUSED_WAITING_FOR_NETWORK
                    !record.allowMetered && network.isActiveNetworkMetered -> DownloadManager.PAUSED_QUEUED_FOR_WIFI
                    record.resumeAttempts > 0 -> DownloadManager.PAUSED_WAITING_TO_RETRY
                    else -> 0
                }
                val status = when {
                    record.localUri != null && record.localBytes > 0 -> DownloadStatus.COMPLETE
                    progress != null && record.failure != null -> DownloadStatus.RUNNING
                    record.internal && record.failure != null -> record.failure
                    record.quality == "mp3" && record.failure != null -> record.failure
                    record.conversionInput != null -> DownloadStatus.CONVERTING
                    record.quality == "mp3" && transfer?.status == DownloadStatus.COMPLETE -> DownloadStatus.CONVERTING
                    transfer != null -> transfer.status
                    record.key in resolving -> DownloadStatus.RESOLVING
                    progress != null -> if (record.address == null) DownloadStatus.RESOLVING else DownloadStatus.RUNNING
                    record.internal -> if (waiting != 0) DownloadStatus.PAUSED else DownloadStatus.QUEUED
                    record.ordered && !record.exhausted && record.systemId == null && record.failure == null -> DownloadStatus.RESOLVING
                    else -> record.failure ?: DownloadStatus.INTERRUPTED
                }
                record.created to DownloadTask(record.key, record.song, record.quality, status, transfer?.id,
                    transfer?.bytes ?: progress?.bytes ?: record.localBytes,
                    transfer?.total ?: progress?.total ?: record.localBytes.takeIf { it > 0 } ?: -1,
                    transfer?.reason ?: if (status == DownloadStatus.PAUSED) waiting else record.httpError,
                    transfer?.fileName ?: record.fileName, record.localUri, record.lyricStatus,
                    record.lyricUri, transfer?.directory ?: DownloadFiles.RELATIVE_PATH, record.sourceName, record.attemptedSources.size, record.error,
                    isConversion = record.conversionInput != null, coverStatus = record.coverStatus, coverUri = record.coverUri)
            }
            val older = transfers.filter { it.id !in claimed && it.fileName != null }.map { transfer ->
                val song = Song(-transfer.id, Uri.EMPTY, transfer.title, transfer.artist, 0)
                transfer.updated to DownloadTask("system:${transfer.id}", song, null, transfer.status, transfer.id,
                    transfer.bytes, transfer.total, transfer.reason, transfer.fileName, directory = transfer.directory)
            }
            (tasks + older).sortedByDescending { it.first }.map { it.second }
        }
    }

    internal suspend fun remove(task: DownloadTask) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (task.key.startsWith("system:")) {
                transfers().firstOrNull { "system:${it.id}" == task.key }?.let { manager.remove(it.id) }
            } else read(task.key)?.let { record ->
                val systemId = if (record.internal) null else find(record, transfers(setOfNotNull(record.systemId)))?.id
                systemId?.let { manager.remove(it) }
                record.localUri?.let(files::delete); record.lyricUri?.let(files::delete); record.coverUri?.let(files::delete)
                check(history.edit().remove(record.key).commit()) { "无法移除下载任务" }
                running[record.key]?.cancel?.invoke()
                if (record.internal) partial(record.key).directory.deleteRecursively()
            }
            notifyChanged()
        }
    }

    internal suspend fun downloadedSong(task: DownloadTask): Song? = withContext(Dispatchers.IO) {
        val uri = task.localUri ?: task.systemId?.let(manager::getUriForDownloadedFile) ?: return@withContext null
        context.contentResolver.openFileDescriptor(uri, "r")?.close() ?: return@withContext null
        val id = task.systemId?.let { -it } ?: -task.key.replace("-", "").take(15).toLong(16)
        val song = task.song.copy(id = id, uri = uri, source = "local", sourceInfo = null)
        if (task.song.source != "local") {
            try {
                val lyrics = Lyrics(context)
                val lines = lyrics.load(task.song.id, task.song.source)
                if (lines.isNotEmpty()) lyrics.cache(song, lines)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }
        song
    }

    internal suspend fun playbackUri(song: Song, preferred: String? = null, candidates: List<DownloadTask>? = null,
        excluded: Set<Uri> = emptySet()): Uri? = withContext(Dispatchers.IO) {
        val matches = (candidates ?: list()).filter {
            it.status == DownloadStatus.COMPLETE && it.song.source == song.source && it.song.id == song.id
        }
            .sortedWith(compareBy<DownloadTask> { it.quality != preferred }.thenBy {
                PLAYBACK_QUALITIES.indexOf(it.quality).takeIf { rank -> rank >= 0 } ?: Int.MAX_VALUE
            })
        matches.firstNotNullOfOrNull { readableUri(it)?.takeUnless(excluded::contains) }
    }

    internal data class Available(val songs: Set<Pair<String, Long>> = emptySet(), val files: Set<Uri> = emptySet())

    internal suspend fun downloadedTracks(): Available = withContext(Dispatchers.IO) {
        val songs = mutableSetOf<Pair<String, Long>>()
        val files = mutableSetOf<Uri>()
        for (task in list()) {
            if (task.status != DownloadStatus.COMPLETE) continue
            val uri = readableUri(task) ?: continue
            songs.add(task.song.source to task.song.id)
            files.add(uri)
        }
        Available(songs, files)
    }

    private fun readableUri(task: DownloadTask): Uri? = runCatching {
        val uri = task.localUri ?: task.systemId?.let(manager::getUriForDownloadedFile) ?: return null
        uri.takeIf {
            context.contentResolver.openFileDescriptor(uri, "r")?.use {
                it.statSize > 0 && (task.total <= 0 || it.statSize >= task.total)
            } == true
        }
    }.getOrNull()

    internal fun ownsSystemId(id: Long): Boolean = synchronized(lock) { history.all.keys.any { read(it)?.systemId == id } }

    internal suspend fun pendingLyrics(): List<DownloadTask> = list().filter {
        it.status == DownloadStatus.COMPLETE && it.lyricStatus == DownloadLyricStatus.PENDING
    }

    internal suspend fun pendingCovers(): List<DownloadTask> = list().filter {
        it.status == DownloadStatus.COMPLETE && it.coverStatus == DownloadCoverStatus.PENDING
    }

    /** Keep artwork beside the audio so original audio bytes remain unchanged. */
    internal suspend fun saveCover(key: String, load: suspend (Song) -> Bitmap? = { Artwork(context).load(it, strict = true) }): Boolean =
        coverMutex.withLock { withContext(Dispatchers.IO) {
            val record = synchronized(lock) { read(key)?.takeIf { it.coverStatus == DownloadCoverStatus.PENDING } } ?: return@withContext false
            var output: Uri? = null
            var saved = false
            try {
                val bitmap = load(record.song)
                if (bitmap == null) {
                    synchronized(lock) { read(key)?.let { write(it.copy(coverStatus = DownloadCoverStatus.UNAVAILABLE)) } }
                    return@withContext false
                }
                val name = requireNotNull(record.fileName).substringBeforeLast('.') + ".jpg"
                output = files.create(name, "image/jpeg")
                files.output(output).use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) { "无法保存封面" } }
                currentCoroutineContext().ensureActive()
                saved = synchronized(lock) {
                    val current = read(key)?.takeIf { it.fileName == record.fileName } ?: return@synchronized false
                    files.publish(output)
                    write(current.copy(coverStatus = DownloadCoverStatus.SAVED, coverUri = output)); true
                }
                if (saved) runCatching { context.sendBroadcast(Intent(DownloadCoverJob.ACTION_UPDATED).setPackage(context.packageName)) }
                false
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                synchronized(lock) { read(key)?.let {
                    val attempts = it.coverAttempts + 1
                    write(it.copy(coverAttempts = attempts, coverStatus = if (attempts >= 3) DownloadCoverStatus.FAILED else DownloadCoverStatus.PENDING))
                } }
                synchronized(lock) { read(key)?.coverStatus == DownloadCoverStatus.PENDING }
            } finally { if (!saved) output?.let(files::delete) }
        } }

    internal suspend fun localCover(song: Song): ByteArray? = withContext(Dispatchers.IO) {
        val records = synchronized(lock) { history.all.keys.mapNotNull(::read).filter { it.coverStatus == DownloadCoverStatus.SAVED } }
        // DownloadProvider may expose the song title as DISPLAY_NAME, instead of the actual filename.
        val direct = records.firstOrNull {
            it.localUri == song.uri || it.systemId?.let { id -> runCatching { manager.getUriForDownloadedFile(id) }.getOrNull() } == song.uri
        }
        val uri = direct?.coverUri ?: run {
            val name = runCatching { ExternalAudio.name(context, song.uri) }.getOrNull() ?: return@withContext null
            records.firstOrNull { it.fileName == name }?.coverUri
        } ?: return@withContext null
        runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBounded(8 * 1024 * 1024) } }.getOrNull()
    }

    /** MediaStore and the download page can identify the same file with different local IDs. */
    internal suspend fun localLyrics(song: Song): List<LyricLine> = withContext(Dispatchers.IO) {
        val name = ExternalAudio.name(context, song.uri)
        val record = synchronized(lock) { history.all.keys.mapNotNull(::read).firstOrNull { it.fileName == name } }
            ?: return@withContext emptyList()
        val cached = Lyrics(context).load(record.song.id, record.song.source)
        if (cached.isNotEmpty()) return@withContext cached
        val uri = record.lyricUri ?: return@withContext emptyList()
        val text = context.contentResolver.openInputStream(uri)?.use { it.readBounded(2 * 1024 * 1024).toString(Charsets.UTF_8) }
            ?: return@withContext emptyList()
        LrcParser.parse(text).groupBy { it.timeMs }.values.map { lines ->
            lines.first().copy(translation = lines.getOrNull(1)?.text.orEmpty(), romanization = lines.getOrNull(2)?.text.orEmpty())
        }
    }

    internal suspend fun saveLyrics(key: String, load: suspend (Song) -> List<LyricLine> = { song ->
        Lyrics(context).load(song.id, song.source).ifEmpty {
            (if (song.source == "local") localLyrics(song) else emptyList()).ifEmpty {
                when (song.source) {
                    "bili" -> cn.toside.music.nativeapp.online.BilibiliLyrics(context).find(song)
                    "local" -> cn.toside.music.nativeapp.online.MatchedLyrics(context).find(song)
                    else -> OnlineLyrics().forSong(song)
                }
            }
        }
    }): Boolean = lyricMutex.withLock { withContext(Dispatchers.IO) {
        val record = synchronized(lock) { read(key)?.takeIf { it.lyricStatus == DownloadLyricStatus.PENDING } } ?: return@withContext false
        var uri: Uri? = null
        var saved = false
        try {
            val lines = load(record.song).filter { it.text.isNotBlank() }
            if (lines.isEmpty()) {
                synchronized(lock) { read(key)?.let { write(it.copy(lyricStatus = DownloadLyricStatus.UNAVAILABLE)) } }
                return@withContext false
            }
            Lyrics(context).cache(record.song, lines)
            val name = requireNotNull(record.fileName).substringBeforeLast('.') + ".lrc"
            uri = files.create(name, "application/octet-stream")
            files.output(uri).use { it.write(exportLrc(lines).toByteArray(Charsets.UTF_8)) }
            currentCoroutineContext().ensureActive()
            saved = synchronized(lock) {
                val current = read(key) ?: return@synchronized false
                files.publish(uri)
                write(current.copy(lyricStatus = DownloadLyricStatus.SAVED, lyricUri = uri)); true
            }
            false
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            synchronized(lock) { read(key)?.let {
                val attempts = it.lyricAttempts + 1
                write(it.copy(lyricAttempts = attempts, lyricStatus = if (attempts >= 3) DownloadLyricStatus.FAILED else DownloadLyricStatus.PENDING))
            } }
            synchronized(lock) { read(key)?.lyricStatus == DownloadLyricStatus.PENDING }
        } finally {
            if (!saved) uri?.let(files::delete)
        }
    } }

    private fun find(record: Record, transfers: List<Transfer>) = transfers.firstOrNull {
        (it.id == record.systemId && it.fileName == null) || (record.fileName != null && it.fileName == record.fileName)
    }

    private fun transfers(tracked: Set<Long> = emptySet()): List<Transfer> = runCatching {
        legacyTransfers(tracked)
    }.getOrDefault(emptyList())

    private fun legacyTransfers(tracked: Set<Long>): List<Transfer> = manager.query(DownloadManager.Query())?.use { cursor ->
        fun string(column: String) = cursor.getString(cursor.getColumnIndexOrThrow(column)).orEmpty()
        fun number(column: String) = cursor.getLong(cursor.getColumnIndexOrThrow(column))
        buildList {
            while (cursor.moveToNext()) {
                val id = number(DownloadManager.COLUMN_ID)
                val uri = Uri.parse(string(DownloadManager.COLUMN_LOCAL_URI))
                val file = uri.path?.takeIf { uri.scheme == "file" }?.let(::File)
                val parent = file?.parentFile
                val name = file?.name?.takeIf { parent?.name == DownloadFiles.DIRECTORY && parent.parentFile?.name in setOf(Environment.DIRECTORY_MUSIC, Environment.DIRECTORY_DOWNLOADS) }
                if (name == null && (id !in tracked || uri.scheme == "file")) continue
                val status = when (number(DownloadManager.COLUMN_STATUS).toInt()) {
                    DownloadManager.STATUS_PENDING -> DownloadStatus.QUEUED
                    DownloadManager.STATUS_RUNNING -> DownloadStatus.RUNNING
                    DownloadManager.STATUS_PAUSED -> DownloadStatus.PAUSED
                    DownloadManager.STATUS_SUCCESSFUL -> DownloadStatus.COMPLETE
                    else -> DownloadStatus.FAILED
                }
                add(Transfer(id, string(DownloadManager.COLUMN_TITLE),
                    string(DownloadManager.COLUMN_DESCRIPTION), name, number(DownloadManager.COLUMN_LAST_MODIFIED_TIMESTAMP),
                    status, number(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR), number(DownloadManager.COLUMN_TOTAL_SIZE_BYTES),
                    number(DownloadManager.COLUMN_REASON).toInt(), "${parent?.parentFile?.name ?: Environment.DIRECTORY_DOWNLOADS}/${DownloadFiles.DIRECTORY}/"))
            }
        }
    }.orEmpty()

    private fun write(record: Record) {
        val song = record.song
        val value = JSONObject().put("id", song.id).put("uri", song.uri.toString()).put("title", song.title)
            .put("artist", song.artist).put("duration", song.duration).put("source", song.source).put("sourceInfo", song.sourceInfo)
            .put("quality", record.quality).put("created", record.created).put("systemId", record.systemId)
            .put("fileName", record.fileName).put("failure", record.failure?.name)
            .put("localUri", record.localUri?.toString()).put("localBytes", record.localBytes)
            .put("lyricStatus", record.lyricStatus?.name).put("lyricUri", record.lyricUri?.toString()).put("lyricAttempts", record.lyricAttempts)
            .put("ordered", record.ordered).put("exhausted", record.exhausted).put("attemptedSources", JSONArray(record.attemptedSources))
            .put("sourceId", record.sourceId).put("sourceName", record.sourceName).put("error", record.error)
            .put("conversionInput", record.conversionInput?.toString())
            .put("coverStatus", record.coverStatus.name).put("coverUri", record.coverUri?.toString()).put("coverAttempts", record.coverAttempts)
            .put("internal", record.internal).put("allowMetered", record.allowMetered).put("resolveInJob", record.resolveInJob)
            .put("address", record.address).put("httpError", record.httpError).put("staged", record.staged)
            .put("resumeAttempts", record.resumeAttempts)
        check(history.edit().putString(record.key, value.toString()).commit()) { "无法保存下载任务" }
        notifyChanged()
    }

    private fun read(key: String): Record? = history.getString(key, null)?.let { value ->
        runCatching {
            val json = JSONObject(value)
            fun optional(name: String) = if (json.isNull(name)) null else json.getString(name)
            val song = Song(json.getLong("id"), Uri.parse(json.getString("uri")), json.getString("title"),
                json.getString("artist"), json.getLong("duration"), json.getString("source"), optional("sourceInfo"))
            Record(key, song, json.getString("quality"), json.getLong("created"), json.optLong("systemId", -1).takeIf { it >= 0 },
                optional("fileName"), optional("failure")?.let(DownloadStatus::valueOf))
                .copy(localUri = optional("localUri")?.let(Uri::parse), localBytes = json.optLong("localBytes"),
                    lyricStatus = optional("lyricStatus")?.let(DownloadLyricStatus::valueOf), lyricUri = optional("lyricUri")?.let(Uri::parse),
                    lyricAttempts = json.optInt("lyricAttempts"), ordered = json.optBoolean("ordered"), exhausted = json.optBoolean("exhausted"),
                    attemptedSources = json.optJSONArray("attemptedSources")?.let { ids -> (0 until ids.length()).map { ids.optString(it) }.distinct() }.orEmpty(),
                    sourceId = optional("sourceId"), sourceName = optional("sourceName"), error = optional("error"),
                    conversionInput = optional("conversionInput")?.let(Uri::parse),
                    coverStatus = optional("coverStatus")?.let(DownloadCoverStatus::valueOf) ?: DownloadCoverStatus.PENDING,
                    coverUri = optional("coverUri")?.let(Uri::parse), coverAttempts = json.optInt("coverAttempts"),
                    internal = json.optBoolean("internal"), allowMetered = json.optBoolean("allowMetered"),
                    resolveInJob = json.optBoolean("resolveInJob"), address = optional("address"),
                    httpError = json.optInt("httpError"), staged = json.optBoolean("staged"),
                    resumeAttempts = json.optInt("resumeAttempts"))
        }.getOrNull()
    }

    private fun validate(uri: Uri) {
        require((uri.scheme == "https" || uri.scheme == "http") && !uri.host.isNullOrBlank()) { "音源返回了无效地址" }
    }

    private fun fileName(song: Song, uri: Uri, quality: String? = null): String {
        val ext = if(song.source == "bili" && (quality in setOf("original", "mp3") || quality?.startsWith("aac-") == true)) "m4a" else uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase()
            ?.takeIf { it in setOf("mp3", "m4a", "aac", "flac", "ogg", "wav") } ?: if (quality in setOf("flac", "flac24bit")) "flac" else "mp3"
        val display = when (AppPreferences(context).downloadPattern) {
            "歌手 - 歌名" -> "${song.artist} - ${song.title}"
            "歌名" -> song.title
            else -> "${song.title} - ${song.artist}"
        }
        val base = display.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .trim().take(120).ifBlank { "music" }
        return "$base-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}.$ext"
    }

    internal suspend fun pendingConversions(): List<String> = list().filter { it.status == DownloadStatus.CONVERTING }.map { it.key }
    internal suspend fun convertMp3(key: String): Boolean = conversionMutex.withLock { withContext(Dispatchers.IO) {
        val record = synchronized(lock) { read(key) } ?: return@withContext false
        if(record.quality != "mp3" || record.localUri != null || record.failure != null) return@withContext false
        val transfer = if (record.conversionInput == null) {
            synchronized(lock) { find(record,transfers(setOfNotNull(record.systemId))) }
                ?.takeIf { it.status == DownloadStatus.COMPLETE } ?: return@withContext false
        } else null
        val input = record.conversionInput ?: transfer?.id?.let(manager::getUriForDownloadedFile) ?: return@withContext false
        val name = requireNotNull(record.fileName).substringBeforeLast('.')+".mp3"
        var output: Uri? = null; var saved = false
        try {
            val expectedDuration = if (record.conversionInput != null && !record.internal)
                Mp3Transcoder.sourceDurationMs(context, input) else record.song.duration
            output = files.create(name,"audio/mpeg")
            files.output(output).use { Mp3Transcoder.convert(context,input,it) }
            currentCoroutineContext().ensureActive()
            val length = requireNotNull(context.contentResolver.openFileDescriptor(output,"r")).use { it.statSize }
            check(length > 0) { "MP3 文件为空" }
            val duration=Mp3Transcoder.durationMs(context,output)
            check(expectedDuration <= 0 || kotlin.math.abs(duration-expectedDuration) <= 5000) { "下载音频时长与视频不符，可能只提供了试听片段" }
            saved = synchronized(lock) {
                val current=read(key) ?: return@synchronized false
                files.publish(output)
                write(current.copy(localUri=output,localBytes=length,fileName=name,systemId=null, song=current.song.copy(duration=duration)))
                transfer?.let { manager.remove(it.id) }; true
            }
            if (saved) {
                if (record.internal) partial(key).directory.deleteRecursively()
                scheduleLyrics(context)
            }
            saved
        } catch(e: CancellationException) { throw e }
        catch(e: Exception) {
            synchronized(lock) { read(key)?.let { write(it.copy(failure=DownloadStatus.FAILED,exhausted=true,error=e.localizedMessage?.take(500))) } }
            false
        } finally { if(!saved && output!=null) withContext(NonCancellable) { files.delete(output) } }
    } }

    private class RunningTransfer(val cancel: () -> Unit, var bytes: Long = 0, var total: Long = -1)

    companion object {
        internal const val MAX_TRANSFER_BYTES = 8L * 1024 * 1024 * 1024
        private val lock = Any()
        private val resolving = mutableSetOf<String>()
        private val running = mutableMapOf<String, RunningTransfer>()
        private val lyricMutex = Mutex()
        private val conversionMutex = Mutex()
        private val coverMutex = Mutex()
        private val revision = MutableStateFlow(0L)
        internal val changes = revision.asStateFlow()
        internal fun notifyChanged() { revision.update { it + 1 } }
    }
    private fun mimeType(name: String) = when (name.substringAfterLast('.')) {
        "flac" -> "audio/flac"; "wav" -> "audio/wav"; "m4a" -> "audio/mp4"; "aac" -> "audio/aac"; "ogg" -> "audio/ogg"; else -> "audio/mpeg"
    }
}
