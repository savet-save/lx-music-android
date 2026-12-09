@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package cn.toside.music.nativeapp.player

import cn.toside.music.nativeapp.data.AppPreferences
import cn.toside.music.nativeapp.data.Song

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.TreeSet
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/** One process-wide cache avoids overlapping SimpleCache directory locks across service restarts. */
internal class AudioStreamCache(private val context: Context, private val directory: File = context.cacheDir.resolve("audio-stream")) : AutoCloseable {
    private val evictor = AdjustableLruEvictor(AppPreferences(context).audioCacheBytes) { key ->
        if (!key.startsWith(KARAOKE_PREFIX)) revision.update { it + 1 }
    }
    private val database = StandaloneDatabaseProvider(context)
    internal val cache = SimpleCache(directory, evictor, database)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(13, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).build()
    private val recoveryClient = httpClient.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)).build()
    private val prefetchMutex = Mutex()
    fun dataSource(headers: Map<String, String> = emptyMap(), listener: TransferListener? = null,
        readFromStart: () -> Boolean = { false },
        freshConnection: () -> Boolean = { false },
        cacheOnly: Boolean = false,
        onCall: (Call) -> Unit = {}): CacheDataSource.Factory {
        val upstream = OkHttpDataSource.Factory { request ->
            val upstreamRequest = if (readFromStart()) request.newBuilder().removeHeader("Range").build() else request
            val client = if (freshConnection()) recoveryClient else httpClient
            client.newCall(upstreamRequest).also(onCall)
        }
            .setDefaultRequestProperties(headers)
        if (listener != null) upstream.setTransferListener(listener)
        return CacheDataSource.Factory().setCache(cache).apply {
            if (cacheOnly) setCacheWriteDataSinkFactory(null)
            else setUpstreamDataSourceFactory(DefaultDataSource.Factory(context, upstream)).setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        }
    }
    fun updateLimit(bytes: Long) = synchronized(cache) { evictor.update(cache, bytes) }
    val bytes: Long get() = cache.cacheSpace

    internal data class Usage(val playbackBytes: Long, val karaokeBytes: Long)

    internal fun usage(): Usage = synchronized(cache) {
        val karaokeBytes = cache.keys.asSequence().filter { it.startsWith(KARAOKE_PREFIX) }
            .sumOf { key -> cache.getCachedSpans(key).sumOf { it.length } }
        Usage(cache.cacheSpace - karaokeBytes, karaokeBytes)
    }

    internal fun clearPlayback() = clearCategory(karaoke = false)
    internal fun clearKaraoke() = clearCategory(karaoke = true)

    private fun clearCategory(karaoke: Boolean) = synchronized(cache) {
        cache.keys.filter { it.startsWith(KARAOKE_PREFIX) == karaoke }.forEach(cache::removeResource)
    }

    internal fun remove(key: String) {
        cache.removeResource(key)
        if (key in cache.keys) cache.applyContentMetadataMutations(key,
            ContentMetadataMutations().remove("native_uri").remove("native_preferred_quality").also {
            ContentMetadataMutations.setContentLength(it, C.LENGTH_UNSET.toLong())
            ContentMetadataMutations.setRedirectedUri(it, null)
        })
    }
    internal fun removeSong(prefix: String) {
        cache.keys.filter { it.startsWith(prefix) || it.startsWith(KARAOKE_PREFIX + prefix) }.forEach(cache::removeResource)
    }
    fun cachedUri(key: String): Uri? {
        val metadata = cache.getContentMetadata(key)
        val length = ContentMetadata.getContentLength(metadata)
        val url = metadata.get("native_uri", "") ?: ""
        return if (length > 0 && url.isNotBlank() && cache.isCached(key, 0, length)) Uri.parse(url) else null
    }
    internal fun playbackUri(key: String): Uri? {
        if (cache.getCachedSpans(key).isEmpty()) return null
        return cache.getContentMetadata(key).get("native_uri", "")?.takeIf { it.isNotBlank() }?.let(Uri::parse)
    }
    internal fun hasCachedStart(key: String): Boolean = cache.isCached(key, 0, 1)
    internal fun playbackKey(song: Song, quality: String, preferred: String): String {
        val original = key(song, quality)
        val preferredKey = "$original@$preferred"
        val metadata = cache.getContentMetadata(original)
        val savedPreference = metadata.get("native_preferred_quality", quality)
        val hasAddress = !metadata.get("native_uri", "").isNullOrEmpty()
        // A lower bitrate from an earlier preference stays available for offline playback.
        return if (playbackUri(preferredKey) != null || hasAddress && savedPreference != preferred) {
            preferredKey
        } else original
    }

    internal fun completeTrackKeys(): Set<String> = synchronized(cache) {
        cache.keys.asSequence().filterNot { it.startsWith(KARAOKE_PREFIX) }.filter { cachedUri(it) != null }
            .map { it.substringBeforeLast(':') + ":" }.toSet()
    }

    /** Only one speculative writer runs, including while a previous service is tearing down. */
    internal suspend fun prefetch(uri: Uri, key: String, headers: Map<String, String>, limit: Long): Boolean =
        withContext(Dispatchers.IO) {
            if (!prefetchMutex.tryLock()) return@withContext false
            try {
                val budget = minOf(limit, directory.usableSpace)
                val length = ContentMetadata.getContentLength(cache.getContentMetadata(key))
                if (budget <= 0 || length > budget) return@withContext false
                suspendCancellableCoroutine { continuation ->
                    val upstream = AtomicReference<Call?>()
                    val reader = dataSource(headers, onCall = { call ->
                        upstream.set(call)
                        if (!continuation.isActive) call.cancel()
                    }).createDataSource()
                    val request = DataSpec.Builder().setUri(uri).setKey(key)
                        .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION).build()
                    val writer = CacheWriter(reader, request, null) { requestLength, cached, _ ->
                        if (requestLength > budget || requestLength == C.LENGTH_UNSET.toLong() && cached >= budget) {
                            throw IOException("Prefetch exceeded the audio cache budget")
                        }
                    }
                    continuation.invokeOnCancellation {
                        writer.cancel()
                        upstream.getAndSet(null)?.cancel()
                    }
                    val result = try {
                        writer.cache()
                        Result.success(cachedUri(key) != null)
                    } catch (error: IOException) {
                        Result.failure(error)
                    } finally {
                        runCatching { reader.close() }
                    }
                    continuation.resumeWith(result)
                }
            } finally {
                prefetchMutex.unlock()
            }
        }

    fun remember(key: String, uri: Uri, bitrate: Long? = null, durationMs: Long? = null, trackId: Long? = null,
        resetRedirect: Boolean = false, preferredQuality: String? = null) {
        val previous = cache.getContentMetadata(key)
        if (trackId != null && previous.get("native_audio_track", trackId) != trackId) remove(key)
        val metadata = ContentMetadataMutations().set("native_uri", uri.toString())
        if (resetRedirect || previous.get("native_uri", "") != uri.toString()) ContentMetadataMutations.setRedirectedUri(metadata, null)
        bitrate?.takeIf { it > 0 }?.let { metadata.set("native_bitrate", it) }
        durationMs?.takeIf { it > 0 }?.let { metadata.set("native_duration", it) }
        trackId?.takeIf { it > 0 }?.let { metadata.set("native_audio_track", it) }
        preferredQuality?.let { metadata.set("native_preferred_quality", it) }
        cache.applyContentMetadataMutations(key, metadata)
        if (cachedUri(key) != null) revision.update { it + 1 }
    }
    internal data class CompleteAudio(val key: String, val uri: Uri, val length: Long, val bitrate: Long? = null, val durationMs: Long? = null)
    internal fun completeAudio(song: Song, quality: String): CompleteAudio? {
        val requested = key(song, quality)
        // Playback uses "original"; explicit downloads use the stable Bilibili audio track ID.
        val original = key(song, "original")
        val trackId = quality.removePrefix("aac-").toLongOrNull()
        val audio = completeAudio(requested) ?: cache.keys.asSequence().filter { it.startsWith("$requested@") }
            .sorted().firstNotNullOfOrNull(::completeAudio)
        if (audio != null) return audio
        return if (song.source == "bili" && quality.startsWith("aac-") && trackId != null &&
            cache.getContentMetadata(original).get("native_audio_track", 0L) == trackId) completeAudio(original) else null
    }

    private fun completeAudio(key: String): CompleteAudio? {
        val uri = cachedUri(key) ?: return null
        val metadata = cache.getContentMetadata(key)
        return CompleteAudio(key, uri, ContentMetadata.getContentLength(metadata),
            metadata.get("native_bitrate", 0L).takeIf { it > 0 }, metadata.get("native_duration", 0L).takeIf { it > 0 })
    }
    internal fun completeAudios(song: Song): List<Pair<String, CompleteAudio>> {
        val prefix = key(song, "")
        return cache.keys.filter { it.startsWith(prefix) }.sorted().mapNotNull { key ->
            val quality = key.removePrefix(prefix).substringBefore('@')
            completeAudio(key)?.let { quality to it }
        }
    }
    /** Cache spans are fragments, not standalone audio files. Never fetch missing bytes here. */
    internal suspend fun copyComplete(
        audio: CompleteAudio,
        output: OutputStream,
        onCopied: ((Long) -> Unit)? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        val reader = CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(null)
            .setCacheWriteDataSinkFactory(null).createDataSource()
        try {
            reader.open(DataSpec.Builder().setUri(audio.uri).setKey(audio.key).setLength(audio.length).build())
            val buffer = ByteArray(64 * 1024)
            var copied = 0L
            while (copied < audio.length) {
                currentCoroutineContext().ensureActive()
                val count = reader.read(buffer, 0, minOf(buffer.size.toLong(), audio.length - copied).toInt())
                if (count < 0) break
                output.write(buffer, 0, count)
                copied += count
                onCopied?.invoke(copied)
            }
            copied == audio.length
        } catch (e: CancellationException) { throw e }
        catch (_: java.io.IOException) { false }
        finally { reader.close() }
    }

    /** Give a session its own name for a WAV, so eviction cannot remove audio in use. */
    internal suspend fun restoreFile(key: String, target: File): Boolean {
        val audio = synchronized(cache) {
            if (!cache.isCached(key, 0, 1)) return false
            val span = cache.startReadWriteNonBlocking(key, 0, 1) ?: return false
            if (!span.isCached) {
                cache.releaseHoleSpan(span)
                return false
            }
            val file = span.file ?: return false
            if (span.position != 0L || file.length() != span.length) return false
            if (linkFile(file, target)) return true
            CompleteAudio(key, Uri.fromFile(file), span.length)
        }
        return target.outputStream().buffered().use { copyComplete(audio, it) }
    }

    internal suspend fun storeFile(key: String, source: File) {
        val length = source.length()
        if (length <= 0 || length > AppPreferences(context).audioCacheBytes) return
        val span = cache.startReadWriteNonBlocking(key, 0, length) ?: return
        if (span.isCached) return
        try {
            val destination = cache.startFile(key, 0, length)
            try {
                if (!linkFile(source, destination)) copyFileAtomically(source, destination)
                currentCoroutineContext().ensureActive()
                cache.commitFile(destination, length)
            } catch (e: Exception) {
                destination.delete()
                throw e
            }
        } finally { cache.releaseHoleSpan(span) }
    }

    private fun linkFile(source: File, target: File): Boolean = try {
        Files.createLink(target.toPath(), source.toPath())
        true
    } catch (_: IOException) { false }
    catch (_: UnsupportedOperationException) { false }

    private suspend fun copyFileAtomically(source: File, target: File) {
        val staging = File.createTempFile("backing-", ".tmp", target.parentFile)
        try {
            source.inputStream().use { input ->
                staging.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
            if (!staging.renameTo(target)) throw IOException("Could not publish cached audio")
        } finally { staging.delete() }
    }
    override fun close() { cache.release(); database.close() }
    companion object {
        const val KARAOKE_PREFIX = "karaoke:"
        @Volatile private var instance: AudioStreamCache? = null
        private val revision = MutableStateFlow(0L)
        internal val changes = revision.asStateFlow()
        fun get(context: Context): AudioStreamCache = instance ?: synchronized(this) {
            instance ?: AudioStreamCache(context.applicationContext).also { instance = it }
        }
        fun existing(): AudioStreamCache? = instance
        fun key(song: Song, quality: String): String {
            val info = song.sourceInfo?.let(::JSONObject)
            return "${song.source}:${info?.optString("songmid") ?: song.id}:${info?.optString("hash").orEmpty()}:$quality"
        }
    }
}

/** Cache callbacks run under SimpleCache's monitor. Limits can change without closing active readers. */
private class AdjustableLruEvictor(private var maxBytes: Long, private val changed: (String) -> Unit) : CacheEvictor {
    private val spans = TreeSet<CacheSpan>(compareBy<CacheSpan> { it.lastTouchTimestamp }.thenBy { it.key }.thenBy { it.position })
    private var bytes = 0L
    override fun requiresCacheSpanTouches() = true
    override fun onCacheInitialized() = Unit
    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) { evict(cache, if (length == C.LENGTH_UNSET.toLong()) 0 else length) }
    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        if (spans.add(span)) { bytes += span.length; changed(span.key) }
        evict(cache, 0)
    }
    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        if (spans.remove(span)) { bytes -= span.length; changed(span.key) }
    }
    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        spans.remove(oldSpan)
        spans.add(newSpan)
    }
    fun update(cache: Cache, value: Long) { maxBytes = value.coerceAtLeast(0); evict(cache, 0) }
    private fun evict(cache: Cache, required: Long) {
        while (bytes + required > maxBytes && spans.isNotEmpty()) cache.removeSpan(spans.first())
    }
}
