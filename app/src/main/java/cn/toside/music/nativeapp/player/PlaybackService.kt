package cn.toside.music.nativeapp.player

import cn.toside.music.nativeapp.R
import cn.toside.music.nativeapp.data.AppPreferences
import cn.toside.music.nativeapp.data.Artwork
import cn.toside.music.nativeapp.data.DislikeStore
import cn.toside.music.nativeapp.data.DownloadStatus
import cn.toside.music.nativeapp.data.DownloadTask
import cn.toside.music.nativeapp.data.Downloads
import cn.toside.music.nativeapp.data.LocalTags
import cn.toside.music.nativeapp.data.QueueSnapshot
import cn.toside.music.nativeapp.data.QueueStore
import cn.toside.music.nativeapp.data.RecentSongs
import cn.toside.music.nativeapp.data.Song
import cn.toside.music.nativeapp.data.nextAllowedSongIndex
import cn.toside.music.nativeapp.data.previousAllowedSongIndex
import cn.toside.music.nativeapp.karaoke.KaraokeSource
import cn.toside.music.nativeapp.lyrics.LrcParser
import cn.toside.music.nativeapp.lyrics.LyricFormats
import cn.toside.music.nativeapp.lyrics.LyricLine
import cn.toside.music.nativeapp.lyrics.Lyrics
import cn.toside.music.nativeapp.online.OnlineLyrics
import cn.toside.music.nativeapp.source.UserSources
import cn.toside.music.nativeapp.source.SourceAudio
import cn.toside.music.nativeapp.source.SourceAudioResolver
import cn.toside.music.nativeapp.data.DownloadProbe
import cn.toside.music.nativeapp.source.UserSourceCatalog
import cn.toside.music.nativeapp.source.PLAYBACK_QUALITIES
import cn.toside.music.nativeapp.ui.DesktopLyrics
import cn.toside.music.nativeapp.ui.MainActivity
import cn.toside.music.nativeapp.ui.UiPreferences
import cn.toside.music.nativeapp.utils.DiagnosticLog
import cn.toside.music.nativeapp.utils.ExternalLinks

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.net.Uri
import android.graphics.Bitmap
import cn.toside.music.nativeapp.utils.ToastUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import cn.toside.music.nativeapp.utils.StoreHelper
import org.json.JSONObject

data class PlayerState(val song: Song? = null, val playing: Boolean = false, val preparing: Boolean = false,
    val position: Int = 0, val duration: Int = 0, val error: String? = null, val mode: PlayMode = PlayMode.LIST_LOOP,
    val playbackRate: Float = 1f, val volume: Float = 1f, val playRequested: Boolean = false,
    val usingPlaybackCache: Boolean = false)
internal data class PlayerLyrics(val key: String? = null, val lines: List<LyricLine> = emptyList(), val error: String? = null)
internal data class PlayerArtwork(val key: String? = null, val bitmap: Bitmap? = null)

class PlaybackService : Service() {
    private fun message(resource: Int, vararg arguments: Any): String =
        UiPreferences.context(this, scaleFonts = false).getString(resource, *arguments)
    inner class LocalBinder : Binder() { val service: PlaybackService get() = this@PlaybackService }
    private val binder = LocalBinder()
    private val mutableState = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = mutableState
    private lateinit var session: MediaSession
    private lateinit var audio: AudioManager
    private lateinit var equalizer: PlaybackEqualizer
    private var focusRequest: AudioFocusRequest? = null
    private var player: MediaPlayer? = null
    private var nativePlayer: NativeAudioPlayer? = null
    private var queue = emptyList<Song>()
    private var index = -1
    private var queueEpoch = 0L
    private val mutableQueue = MutableStateFlow<QueueSnapshot?>(null)
    internal val queueState: StateFlow<QueueSnapshot?> = mutableQueue
    private var foreground = false
    private var resumeOnFocus = false
    private var focusVolumeMultiplier = 1f
    private val playWhenReady get() = mutableState.value.playRequested
    private var pendingSeek: Int? = null
    private data class Seek(var target: Int, var refreshed: Boolean = false)
    private var activeSeek: Seek? = null
    private var mediaPlayerSeeking = false
    private lateinit var listeningRecorder: ListeningRecorder
    private var seekRecovery: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val localLevels = LocalPlaybackLevels(this, scope)
    private var playbackLevelsEnabled = false
    private val sourceMutex = Mutex()
    private lateinit var userSource: UserSources
    private lateinit var queueStore: QueueStore
    private var lastQueueSaveAt = 0L
    private lateinit var settings: PlayerSettings
    private lateinit var preferences: AppPreferences
    private var preferBilibiliSubtitles = false
    private lateinit var matcher: SongMatcher
    private lateinit var lyrics: Lyrics
    private var lyricLoadJob: Job? = null
    private val mutableLyrics = MutableStateFlow(PlayerLyrics())
    internal val lyricState: StateFlow<PlayerLyrics> = mutableLyrics
    private lateinit var desktopLyrics: DesktopLyrics
    private var artworkLoadJob: Job? = null
    private val mutableArtwork = MutableStateFlow(PlayerArtwork())
    internal val artworkState: StateFlow<PlayerArtwork> = mutableArtwork
    private var lastBluetoothLine: String? = null
    private var lastLoggedError: String? = null
    private var resolveJob: Job? = null
    private var prefetchJob: Job? = null
    private var prefetchStableSince: Long? = null
    private var prefetchAttempted = false
    private var reservedShuffleIndex: Int? = null
    private val prefetchPreferencesListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in PREFETCH_SETTINGS) resetPrefetch()
    }
    private var sleepJob: Job? = null
    internal var sleepAfterCurrent = false
        private set
    private var mode = PlayMode.LIST_LOOP
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (preferences.handleAudioFocus) when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                pause()
                setFocusVolumeMultiplier(1f)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                resumeOnFocus = resumeOnFocus || playWhenReady
                pausePlayback()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> setFocusVolumeMultiplier(0.2f)
            AudioManager.AUDIOFOCUS_GAIN -> {
                setFocusVolumeMultiplier(1f)
                if (resumeOnFocus) { resumeOnFocus = false; resume() }
            }
        }
    }
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { pause() }
    }
    private val downloadedCoverReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            mutableState.value.song?.takeIf { it.source == "local" }?.let(::loadArtwork)
        }
    }

    override fun onCreate() {
        super.onCreate()
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        queueStore = QueueStore.get(this)
        settings = PlayerSettings(applicationContext)
        equalizer = PlaybackEqualizer(applicationContext, audio, settings)
        preferences = AppPreferences(applicationContext)
        listeningRecorder = ListeningRecorder(cn.toside.music.nativeapp.data.ListeningStats.get(this))
        preferBilibiliSubtitles = preferences.preferBilibiliSubtitles
        matcher = SongMatcher(applicationContext, scope)
        lyrics = Lyrics(applicationContext)
        desktopLyrics = DesktopLyrics(this, ::lyricPlaybackPosition)
        mode = runCatching { PlayMode.valueOf(getSharedPreferences("player", MODE_PRIVATE).getString("mode", null) ?: "LIST_LOOP") }.getOrDefault(PlayMode.LIST_LOOP)
        mutableState.value = mutableState.value.copy(mode = mode, playbackRate = settings.playbackRate, volume = settings.volume)
        userSource = UserSources(applicationContext)
        StoreHelper.getSP().registerOnSharedPreferenceChangeListener(prefetchPreferencesListener)
        getSharedPreferences("player", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(prefetchPreferencesListener)
        scope.launch { DislikeStore(this@PlaybackService).syncChanges.collect { resetPrefetch() } }
        cn.toside.music.nativeapp.data.DownloadFallbackJob.schedule(applicationContext)
        scope.launch {
            try { cn.toside.music.nativeapp.data.MusicDownloadJob.restore(applicationContext) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { DiagnosticLog(this@PlaybackService).record("downloads", e.message.orEmpty(), "WARN") }
        }
        cn.toside.music.nativeapp.data.Mp3ConversionJob.schedule(applicationContext)
        cn.toside.music.nativeapp.data.Mp3ConversionJob.schedule(applicationContext)
        scope.launch { sourceMutex.withLock { runCatching { userSource.loadSaved() } } }
        session = MediaSession(this, "LXMusic").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = resume()
                override fun onPause() = pause()
                override fun onSkipToNext() = next()
                override fun onSkipToPrevious() = previous()
                override fun onSeekTo(pos: Long) = seekTo(pos.toInt())
            })
            isActive = true
        }
        if (Build.VERSION.SDK_INT >= 26) {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
                NotificationChannel(CHANNEL, message(R.string.playback_channel), NotificationManager.IMPORTANCE_LOW))
        }
        registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        androidx.core.content.ContextCompat.registerReceiver(this, downloadedCoverReceiver,
            IntentFilter(cn.toside.music.nativeapp.data.DownloadCoverJob.ACTION_UPDATED), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        scope.launch { mutableState.map { it.song }.distinctUntilChanged().collect { loadLyrics(it); loadArtwork(it) } }
        scope.launch { combine(state, lyricState) { state, lyrics -> state to lyrics }.collect { (state, lyrics) -> desktopLyrics.render(state, lyrics) } }
        scope.launch {
            val saved = runCatching { queueStore.load() }.getOrNull()
            if (saved != null && queueEpoch == 0L && queue.isEmpty() && mutableState.value.song == null) {
                queue = saved.songs; index = saved.index
                mutableQueue.value = saved
                val song = queue[index]
                mutableState.value = PlayerState(song = song, position = if (preferences.savePlayTime) saved.position else 0,
                    duration = song.duration.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), mode = mode,
                    playbackRate = settings.playbackRate, volume = settings.volume)
                publish()
                if (preferences.startupAutoPlay) resume()
            }
        }
        scope.launch {
            while (true) {
                delay(200)
                updateListeningStats()
                updatePrefetch()
                if (mutableState.value.playing) {
                    updatePosition()
                    if (SystemClock.elapsedRealtime() - lastQueueSaveAt >= POSITION_SAVE_INTERVAL_MS) saveQueue()
                }
            }
        }
    }
    override fun onBind(intent: Intent?): IBinder = binder
    override fun onTaskRemoved(rootIntent: Intent?) {
        savePlaybackPosition()
        super.onTaskRemoved(rootIntent)
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_EXIT -> { pause(); stopForeground(STOP_FOREGROUND_REMOVE); foreground = false; stopSelf() }
            ACTION_TOGGLE -> if (playWhenReady) pause() else resume()
            ACTION_NEXT -> next()
            ACTION_PREVIOUS -> previous()
        }
        return START_NOT_STICKY
    }

    fun play(songs: List<Song>, selected: Int) {
        if (selected !in songs.indices) return
        queueEpoch++
        queue = songs.toList(); index = selected
        openCurrent()
    }
    internal fun enqueue(songs: List<Song>, next: Boolean = false) {
        if (songs.isEmpty()) return
        resetPrefetch()
        queueEpoch++
        val additions = songs.toList()
        val insertion = if (next && index >= 0) index + 1 else queue.size
        queue = queue.toMutableList().apply { addAll(insertion.coerceIn(0, size), additions) }
        if (index < 0) { index = 0; selectPausedQueueSong() } else saveQueue()
    }
    internal fun playQueued(position: Int) {
        if (position !in queue.indices) return
        if (position == index) resume() else { index = position; openCurrent() }
    }
    internal fun moveQueued(from: Int, to: Int) {
        if (from !in queue.indices || to !in queue.indices || from == to) return
        resetPrefetch()
        queueEpoch++
        queue = queue.toMutableList().apply { add(to, removeAt(from)) }
        index = when {
            index == from -> to
            from < index && to >= index -> index - 1
            from > index && to <= index -> index + 1
            else -> index
        }
        saveQueue()
    }
    internal fun removeQueued(position: Int) {
        if (position !in queue.indices) return
        if (queue.size == 1) { clearQueue(); return }
        resetPrefetch()
        queueEpoch++
        val resume = mutableState.value.playing || mutableState.value.preparing && playWhenReady
        val removingCurrent = position == index
        queue = queue.toMutableList().apply { removeAt(position) }
        if (position < index) index-- else if (removingCurrent) index = position.coerceAtMost(queue.lastIndex)
        if (removingCurrent) {
            if (resume) openCurrent() else selectPausedQueueSong()
        } else saveQueue()
    }
    private fun selectPausedQueueSong() {
        resolveJob?.cancel(); releasePlayback(); pendingSeek = null
        listeningRecorder.beginRound()
        activeSeek = null
        playbackSourceSearch?.close(); playbackSourceSearch = null; startup = null
        val song = queue.getOrNull(index)
        mutableState.value = PlayerState(song = song, duration = song?.duration?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt() ?: 0,
            mode = mode, playbackRate = settings.playbackRate, volume = settings.volume)
        saveQueue(); publish()
    }
    internal fun clearQueue() {
        resetPrefetch()
        queueEpoch++; resolveJob?.cancel(); releasePlayback(); pendingSeek = null; resumeOnFocus = false
        listeningRecorder.beginRound()
        activeSeek = null
        playbackSourceSearch?.close(); playbackSourceSearch = null; startup = null
        queue = emptyList(); index = -1; mutableQueue.value = null
        mutableState.value = PlayerState(mode = mode, playbackRate = settings.playbackRate, volume = settings.volume)
        val revision = queueStore.nextRevision()
        scope.launch { withContext(NonCancellable) { queueStore.clear(revision) } }
        publish()
        if (foreground) { stopForeground(STOP_FOREGROUND_REMOVE); foreground = false; stopSelf() }
        focusRequest?.let { audio.abandonAudioFocusRequest(it) }
    }
    suspend fun importSource(script: String): JSONObject = sourceMutex.withLock { userSource.import(script) }
    internal val sourceUpdates get() = userSource.updates
    internal suspend fun sourceCatalog(): UserSourceCatalog = sourceMutex.withLock { userSource.catalog() }
    internal val matchingCacheCount get() = matcher.cacheCount
    internal fun clearMatchingCache() = matcher.clearCache()
    internal suspend fun selectSource(id: String?) = sourceMutex.withLock { userSource.select(id) }
    internal suspend fun setSourceEnabled(id: String, enabled: Boolean) = sourceMutex.withLock { userSource.setEnabled(id, enabled) }
    internal suspend fun moveSource(id: String, delta: Int) = sourceMutex.withLock { userSource.move(id, delta) }
    internal suspend fun setEnabledSources(ids: List<String>) = sourceMutex.withLock { userSource.setEnabledOrder(ids) }
    internal suspend fun bilibiliEnabled() = userSource.bilibiliEnabled()
    internal suspend fun bilibiliDownloadOptions(song: Song): List<SourceAudio> =
        sourceMutex.withLock { userSource.bilibiliAudioOptions(JSONObject(requireNotNull(song.sourceInfo))) }
    internal suspend fun removeSource(id: String) = sourceMutex.withLock { userSource.remove(id) }
    internal suspend fun allowSourceUpdates(id: String, allowed: Boolean) = sourceMutex.withLock { userSource.allowUpdates(id, allowed) }
    internal suspend fun otherSources(song: Song): List<Song> = matcher.find(song)
    internal fun dismissSourceUpdate() = userSource.dismissUpdate()
    internal fun metadataChanged(song: Song) {
        resetPrefetch()
        queueEpoch++
        queue = queue.map { if (it.id == song.id && it.source == song.source) song else it }
        if (mutableState.value.song?.let { it.id == song.id && it.source == song.source } == true) {
            mutableState.value = mutableState.value.copy(song = song)
            loadArtwork(song); loadLyrics(song)
        }
        saveQueue(); publish()
    }
    internal suspend fun clearSongCache(song: Song) {
        if (song.source == "local") return
        stopPrefetchForCacheClear()
        withContext(Dispatchers.IO) {
            val prefix = AudioStreamCache.key(song, "")
            AudioStreamCache.get(this@PlaybackService).removeSong(prefix)
            matcher.clearSong(song)
        }
    }
    internal fun refreshLyricPreferences() {
        val preferSubtitles = preferences.preferBilibiliSubtitles
        if (preferSubtitles != preferBilibiliSubtitles) {
            preferBilibiliSubtitles = preferSubtitles
            if (state.value.song?.source == "bili") reloadLyrics()
        }
        refreshDesktopLyricAppearance()
        publish()
    }
    internal fun refreshDesktopLyricAppearance() = desktopLyrics.render(state.value, lyricState.value)
    internal fun refreshPreferences() {
        if (!preferences.handleAudioFocus) {
            resumeOnFocus = false
            focusRequest?.let { audio.abandonAudioFocusRequest(it) }
            setFocusVolumeMultiplier(1f)
        }
        else if (state.value.playing && !requestFocus()) pause()
        refreshLyricPreferences()
        scope.launch { withContext(Dispatchers.IO) { AudioStreamCache.existing()?.updateLimit(preferences.audioCacheBytes) } }
    }
    private suspend fun <T> attemptMetadata(load: suspend () -> T): Result<T> = try {
        Result.success(load())
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { Result.failure(e) }

    private suspend fun <T : Any> loadOnlineMetadata(song: Song, load: suspend (Song) -> T?): T? {
        val primary = attemptMetadata { load(song) }
        primary.getOrNull()?.let { return it }
        if (preferences.bool("player.autoSwitchSource", true)) {
            val matches = attemptMetadata { matcher.find(song) }.getOrNull().orEmpty()
            for (match in matches) {
                attemptMetadata { load(match) }.getOrNull()?.let { return it }
            }
        }
        return primary.getOrThrow()
    }

    private fun loadArtwork(song: Song?) {
        artworkLoadJob?.cancel()
        val key = song?.let { "${it.source}:${it.id}" }
        mutableArtwork.value = PlayerArtwork(key); publish()
        if (song == null) return
        artworkLoadJob = scope.launch {
            try {
                val loader = Artwork(this@PlaybackService)
                var bitmap = if (song.source == "local") attemptMetadata { loader.load(song) }.getOrNull()
                    else loadOnlineMetadata(song, loader::load)
                if (bitmap == null && song.source == "local") {
                    val url = sourceMutex.withLock {
                        if (!userSource.supports("local", "pic")) null else userSource.sourceRequest("local", "pic", JSONObject()
                            .put("name", song.title).put("singer", song.artist).put("songmid", song.id).put("filePath", song.uri.toString())).optString("data")
                    }
                    if (!url.isNullOrBlank()) bitmap = loader.loadUrl(url)
                }
                if (mutableState.value.song == song) { mutableArtwork.value = PlayerArtwork(key, bitmap); publish() }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }
    }
    internal fun reloadLyrics(forceOnline: Boolean = false) = loadLyrics(mutableState.value.song, forceOnline)
    private fun loadLyrics(song: Song?, forceOnline: Boolean = false) {
        lyricLoadJob?.cancel()
        val key = song?.let { "${it.source}:${it.id}" }
        mutableLyrics.value = PlayerLyrics(key)
        if (song == null) return
        val preferSubtitles = preferences.preferBilibiliSubtitles
        lyricLoadJob = scope.launch {
            try {
                if (forceOnline) lyrics.clearOnlineCache(song)
                var lines = lyrics.load(song.id, song.source, preferSubtitles)
                val fromCache = lines.isNotEmpty()
                if (lines.isEmpty() && song.source == "local") {
                    lines = attemptMetadata { Downloads(applicationContext).localLyrics(song) }.getOrNull().orEmpty()
                }
                if (lines.isEmpty() && song.source == "local") {
                    val text = try { LocalTags.lyric(this@PlaybackService, song) }
                    catch (e: CancellationException) { throw e } catch (_: Exception) { "" }
                    lines = LrcParser.parse(text)
                }
                if (lines.isEmpty() && song.source == "local") {
                    val info = JSONObject().put("name", song.title).put("singer", song.artist).put("songmid", song.id)
                        .put("filePath", song.uri.toString()).put("interval", song.duration / 1000)
                    lines = sourceMutex.withLock {
                        if (!userSource.supports("local", "lyric")) emptyList() else {
                            val data = userSource.sourceRequest("local", "lyric", info).getJSONObject("data")
                            LyricFormats.merge(LrcParser.parse(data.optString("lxlyric").takeUnless { it.isBlank() || it == "null" } ?: data.optString("lyric")),
                                LrcParser.parse(data.optString("tlyric")), LrcParser.parse(data.optString("rlyric")))
                        }
                    }
                }
                if (lines.isEmpty() && song.source != "local") {
                    val online = OnlineLyrics()
                    lines = if(song.source == "bili") cn.toside.music.nativeapp.online.BilibiliLyrics(applicationContext).find(song, preferSubtitles) else loadOnlineMetadata(song) { candidate ->
                        online.forSong(candidate).takeIf { result -> result.any { it.text.isNotBlank() } }
                    }.orEmpty()
                }
                if (mutableState.value.song == song) { mutableLyrics.value = PlayerLyrics(key, lines); publish() }
                if (!fromCache && lines.isNotEmpty()) attemptMetadata { lyrics.cache(song, lines, preferSubtitles) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (mutableState.value.song == song) mutableLyrics.value = PlayerLyrics(key, error = message(R.string.playback_lyrics_error, e.localizedMessage.orEmpty())) }
        }
    }
    fun cycleMode() {
        resetPrefetch()
        mode = mode.next()
        getSharedPreferences("player", MODE_PRIVATE).edit().putString("mode", mode.name).apply()
        mutableState.value = mutableState.value.copy(mode = mode)
    }
    fun setPlaybackRate(value: Float) {
        require(value.isFinite() && value in PlayerSettings.MIN_RATE..PlayerSettings.MAX_RATE) { message(R.string.playback_rate_range) }
        val current = player
        if (current != null && mutableState.value.playing) {
            try { applyRate(current, value) }
            catch (e: RuntimeException) {
                // Keep the last working rate if a device/decoder rejects time stretching.
                runCatching { applyRate(current, mutableState.value.playbackRate) }
                throw IllegalStateException(message(R.string.playback_rate_unsupported), e)
            }
        }
        // Non-zero PlaybackParams starts a prepared MediaPlayer: defer changes while paused/preparing.
        nativePlayer?.rate(value)
        settings.setPlaybackRate(value)
        mutableState.value = mutableState.value.copy(playbackRate = value)
        updatePosition(); publish()
    }
    fun setVolume(value: Float) {
        require(value.isFinite() && value in 0f..1f) { message(R.string.playback_volume_range) }
        applyPlaybackVolume(value)
        settings.setVolume(value)
        mutableState.value = mutableState.value.copy(volume = value)
    }
    private fun setFocusVolumeMultiplier(multiplier: Float) {
        if (focusVolumeMultiplier == multiplier) return
        focusVolumeMultiplier = multiplier
        applyPlaybackVolume(state.value.volume)
    }
    private fun applyPlaybackVolume(volume: Float) {
        val outputVolume = volume * focusVolumeMultiplier
        if (!state.value.preparing && state.value.error == null) player?.setVolume(outputVolume, outputVolume)
        nativePlayer?.volume(outputVolume)
    }
    internal val equalizerState: EqualizerState? get() = equalizer.state

    internal fun setPlaybackLevelsEnabled(enabled: Boolean) {
        playbackLevelsEnabled = enabled
        nativePlayer?.measureAudioLevels = enabled
        if (!enabled) localLevels.close()
    }

    internal fun playbackLevel(): Float {
        val current = state.value
        val song = current.song ?: return 0f
        if (!playbackLevelsEnabled || !current.playing || current.preparing) return 0f
        val level = nativePlayer?.playbackLevel() ?: player?.let { localLevels.at(song.uri, it.currentPosition) } ?: 0f
        return level * current.volume
    }

    internal fun setEqualizerEnabled(enabled: Boolean): Boolean {
        if (!equalizer.setEnabled(enabled)) return false
        nativePlayer?.setEqualizerEnabled(enabled)
        return true
    }

    internal fun setEqualizerGain(index: Int, gainMillibels: Int) = equalizer.setGain(index, gainMillibels)

    internal fun resetEqualizer() = equalizer.reset()

    private fun applyRate(current: MediaPlayer, rate: Float) {
        current.playbackParams = PlaybackParams().allowDefaults().setPitch(1f).setSpeed(rate)
            .setAudioFallbackMode(PlaybackParams.AUDIO_FALLBACK_MODE_FAIL)
    }
    private fun startPlayer(current: MediaPlayer) {
        val state = mutableState.value
        val outputVolume = state.volume * focusVolumeMultiplier
        current.setVolume(outputVolume, outputVolume)
        applyRate(current, state.playbackRate)
        current.start()
    }
    fun setSleepTimer(minutes: Int, finishCurrent: Boolean = false) {
        sleepJob?.cancel(); sleepJob = null
        sleepAfterCurrent = finishCurrent && minutes == 0
        if (minutes > 0) sleepJob = scope.launch {
            delay(minutes.toLong() * 60_000)
            if (finishCurrent && (state.value.playing || state.value.preparing && playWhenReady)) sleepAfterCurrent = true else pause()
            sleepJob = null
        }
    }
    private data class ResolvedAudio(val url: String, val quality: String, val bitrate: Long? = null, val trackId: Long? = null,
        val backupUrls: List<String> = emptyList())
    private var playbackSourceSearch: SourceAudioResolver.Playback? = null
    private var startup: PlaybackStartup? = null
    private var playbackPreferredQuality = "128k"
    private val failedDownloads = mutableSetOf<Uri>()
    private var playbackRetries = PlaybackRetryBudget()
    private var playbackAddresses = PlaybackAddresses()
    private val failedPlaybackCacheKeys = mutableSetOf<String>()
    private var playbackFailureReported = false
    private fun preferredQuality() = getSharedPreferences("player", MODE_PRIVATE).getString("quality", "128k") ?: "128k"
    private fun audioResolver() = SourceAudioResolver(userSource, matcher::find, preferences.bool("player.autoSwitchSource", true))
    suspend fun resolveUrl(song: Song): String {
        val preferred = preferredQuality()
        return if (song.source == "bili") resolveAudio(song, preferred).url else kotlinx.coroutines.coroutineScope {
            sourceMutex.withLock { audioResolver().Playback(song, sourceQualities(song, preferred), this).use { it.next().url } }
        }
    }
    internal suspend fun karaokeInput(song: Song, quality: String, target: java.io.File, progress: (Int) -> Unit): Uri {
        Downloads(applicationContext).playbackUri(song, quality)?.let { return it }
        val cache = AudioStreamCache.existing()
        val cached = cache != null && withContext(Dispatchers.IO) {
            val complete = cache.completeAudio(song, if (song.source == "bili") "original" else quality)
                ?: cache.completeAudios(song).firstOrNull()?.second
            complete != null && complete.length <= KaraokeSource.MAX_BYTES &&
                target.outputStream().buffered().use { output ->
                    cache.copyComplete(complete, output) { bytes ->
                        progress((bytes * 100 / complete.length).coerceAtMost(99).toInt())
                    }
                }
        }
        if (cached) return Uri.fromFile(target)
        val input = if (song.source == "bili" && JSONObject(song.sourceInfo ?: "{}").optLong("cid") <= 0)
            cn.toside.music.nativeapp.online.BilibiliApi(applicationContext).firstPart(song) else song
        val headers = if (input.source == "bili") cn.toside.music.nativeapp.online.BilibiliApi.audioHeaders else emptyMap()
        return KaraokeSource.copy(resolveAudio(input, quality).url, headers, target, progress)
    }
    internal suspend fun resolveDownloadUrl(song: Song, quality: String): String = resolveDownloadAddress(song, quality).url
    internal suspend fun resolveDownloadAddress(song: Song, quality: String, excluded: Set<String> = emptySet()): SourceAudio =
        sourceMutex.withLock { audioResolver().resolve(song, quality, excluded) }
    internal suspend fun probeDownload(song: Song, quality: String, progress: (Int) -> Unit) {
        sourceMutex.withLock { audioResolver().resolve(song, quality) { DownloadProbe().check(it, progress) } }
    }
    private fun sourceQualities(song: Song, quality: String): List<String> {
        require(song.source != "local") { message(R.string.playback_local_download) }
        val info = JSONObject(song.sourceInfo ?: error(message(R.string.playback_source_missing)))
        return if (song.source == "bili") listOf("original") else if (preferences.autoLowerQuality) PLAYBACK_QUALITIES.drop(PLAYBACK_QUALITIES.indexOf(quality).coerceAtLeast(0))
            .filter { it == quality || it == "128k" || info.optJSONObject("_types")?.has(it) == true } else listOf(quality)
    }

    private fun SourceAudio.resolved() = ResolvedAudio(url, quality, bitrate, trackId, backupUrls)

    private fun playbackCacheQualities(song: Song, preferred: String): List<String> =
        when {
            song.source == "bili" -> listOf("original")
            preferences.autoLowerQuality -> PLAYBACK_QUALITIES.drop(PLAYBACK_QUALITIES.indexOf(preferred)
                .takeIf { it >= 0 } ?: PLAYBACK_QUALITIES.lastIndex)
            else -> listOf(preferred)
        }

    private fun cachePreference(song: Song, preferred: String) = if (song.source == "bili") "original" else preferred

    private suspend fun resolveAudio(song: Song, quality: String): ResolvedAudio {
        var original: Exception? = null
        for (candidate in sourceQualities(song, quality)) {
            try {
                return sourceMutex.withLock { audioResolver().resolve(song, candidate).resolved() }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (original == null) original = e }
        }
        throw checkNotNull(original)
    }

    private fun nextPlaybackIndex(completed: Boolean): Int? {
        val rules = DislikeStore(this).get()
        if (mode == PlayMode.SHUFFLE && preferences.prefetchNextTrack) {
            reservedShuffleIndex?.let { reserved ->
                if (queue.getOrNull(reserved)?.let { !rules.matches(it) } == true) return reserved
            }
        }
        return nextAllowedSongIndex(mode, index, queue, completed, rules::matches, kotlin.random.Random::nextInt)
    }

    private fun pausePrefetch() {
        prefetchStableSince = null
        prefetchJob?.takeIf { it.isActive }?.let {
            prefetchAttempted = false
            it.cancel()
        }
    }

    private fun resetPrefetch() {
        pausePrefetch()
        prefetchAttempted = false
        reservedShuffleIndex = null
    }

    internal suspend fun stopPrefetchForCacheClear() = withContext(Dispatchers.Main.immediate) {
        pausePrefetch()
        prefetchAttempted = true
        prefetchJob?.join()
    }

    private fun updatePrefetch() {
        val current = state.value
        val limit = preferences.audioCacheBytes
        if (!preferences.prefetchNextTrack || limit == 0L || index !in queue.indices || queue.size < 2 ||
            mode == PlayMode.SINGLE || sleepAfterCurrent || !current.playing || current.preparing ||
            mediaPlayerSeeking || activeSeek != null || nativePlayer?.hasPrefetchBuffer == false) {
            pausePrefetch()
            return
        }
        if (prefetchAttempted || prefetchJob?.isCompleted == false) return
        val now = SystemClock.elapsedRealtime()
        val stableSince = prefetchStableSince ?: now.also { prefetchStableSince = it }
        if (now - stableSince < PREFETCH_STABILITY_MS) return

        val candidates = when (mode) {
            PlayMode.SHUFFLE -> {
                val next = nextPlaybackIndex(completed = true)
                reservedShuffleIndex = next
                listOfNotNull(next?.takeIf { it != index }?.let(queue::get))
            }
            PlayMode.ORDER -> queue.subList(index + 1, queue.size)
            PlayMode.LIST_LOOP -> queue.drop(index + 1) + queue.take(index)
            PlayMode.SINGLE -> emptyList()
        }
        val preferred = preferredQuality()
        val playing = queue[index]
        prefetchAttempted = true
        if (candidates.none { it.source != "local" }) return
        val rules = DislikeStore(this).get()
        prefetchJob = scope.launch {
            try {
                prefetchFirstMissing(candidates, playing, rules::matches, preferred, limit)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Speculative transfers leave playback's own error handling and retry budget intact.
            }
        }
    }

    private suspend fun prefetchFirstMissing(candidates: List<Song>, playing: Song, blocked: (Song) -> Boolean,
        preferred: String, limit: Long) = withContext(Dispatchers.IO) {
        val downloads = Downloads(applicationContext)
        val cache = AudioStreamCache.get(applicationContext).also { it.updateLimit(limit) }
        val playingKey = runCatching { AudioStreamCache.key(playing, "") }.getOrNull()
        var completedDownloads: Map<Pair<String, Long>, List<DownloadTask>>? = null
        for (song in candidates) {
            currentCoroutineContext().ensureActive()
            if (song.source == "local" || blocked(song)) continue
            val prefix = runCatching { AudioStreamCache.key(song, "") }.getOrNull() ?: continue
            if (prefix == playingKey) continue
            val downloaded = completedDownloads ?: downloads.list().filter { it.status == DownloadStatus.COMPLETE }
                .groupBy { it.song.source to it.song.id }.also { completedDownloads = it }
            if (downloads.playbackUri(song, candidates = downloaded[song.source to song.id].orEmpty()) != null) continue
            val cachePreference = cachePreference(song, preferred)
            val cached = playbackCacheQualities(song, preferred).firstNotNullOfOrNull { quality ->
                cache.playbackUri(cache.playbackKey(song, quality, cachePreference))?.let { ResolvedAudio(it.toString(), quality) }
            }
            val resolved = cached ?: resolvePrefetch(song, preferred) ?: return@withContext
            val key = cache.playbackKey(song, resolved.quality, cachePreference)
            if (cache.cachedUri(key) != null) continue
            val uri = Uri.parse(resolved.url)
            val headers = if (song.source == "bili") cn.toside.music.nativeapp.online.BilibiliApi.audioHeaders else emptyMap()
            currentCoroutineContext().ensureActive()
            if (cached == null) {
                cache.remember(key, uri, resolved.bitrate, song.duration, resolved.trackId, preferredQuality = cachePreference)
            }
            cache.prefetch(uri, key, headers, limit)
            return@withContext
        }
    }

    private suspend fun resolvePrefetch(song: Song, preferred: String): ResolvedAudio? =
        withTimeoutOrNull(PREFETCH_RESOLVE_TIMEOUT_MS) {
            sourceMutex.withLock {
                val resolver = audioResolver()
                if (song.source == "bili") resolver.resolve(song, "original").resolved()
                else coroutineScope {
                    resolver.Playback(song, sourceQualities(song, preferred), this).use { it.next().resolved() }
                }
            }
        }

    private fun openCurrent(resumePosition: Int = 0) {
        resetPrefetch()
        pendingSeek = null
        activeSeek = null
        playbackSourceSearch?.close()
        playbackSourceSearch = null
        startup = null
        val preferred = preferredQuality()
        playbackPreferredQuality = preferred
        failedDownloads.clear()
        playbackRetries = PlaybackRetryBudget()
        playbackAddresses = PlaybackAddresses(); failedPlaybackCacheKeys.clear()
        playbackFailureReported = false
        val song = queue.getOrNull(index) ?: return
        if (song.source != "local" && preferences.bool(DiagnosticLog.SOURCE)) {
            startup = PlaybackStartup(DiagnosticLog(this), song.source, preferred)
        }
        resolveJob?.cancel()
        if (!requestFocus()) {
            startup?.finish("focus-denied")
            mutableState.value = PlayerState(song = song, position = resumePosition, error = message(R.string.playback_focus_error), mode = mode,
                playbackRate = settings.playbackRate, volume = settings.volume)
            return
        }
        releasePlayback()
        listeningRecorder.beginRound()
        mutableState.value = PlayerState(song = song, preparing = true, playRequested = true, position = resumePosition,
            duration = song.duration.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), mode = mode,
            playbackRate = settings.playbackRate, volume = settings.volume)
        saveQueue(resumePosition)
        val serviceIntent = Intent(this, PlaybackService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
        startForeground(NOTIFICATION_ID, notification())
        foreground = true
        publish()
        resolveJob = scope.launch {
            try {
                if (song.source == "local" && !preferences.audioOffload) preparePlayer(song, song.uri, resumePosition)
                else prepareStreamingPlayer(song, preferred, resumePosition)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                failNativePlayback(song, resumePosition, null, null, null, e.localizedMessage.orEmpty(), tryNext = false)
            }
        }
    }
    private fun releasePlayback() {
        pausePrefetch()
        listeningRecorder.update(null)
        mediaPlayerSeeking = false
        seekRecovery?.cancel(); seekRecovery = null
        localLevels.close()
        player?.release(); player = null
        val previous = nativePlayer; nativePlayer = null; previous?.release()
    }
    private suspend fun prepareStreamingPlayer(song: Song, preferred: String, position: Int, useDownloads: Boolean = true, skipCache: Boolean = false) {
        if (song.source == "local") { prepareNativePlayer(song, song.uri, position, null, null); return }
        if (useDownloads) Downloads(applicationContext).playbackUri(song, excluded = failedDownloads.toSet())?.let {
            startup?.buffer("download", null)
            prepareNativePlayer(song, it, position, null, null, downloaded = true); return
        }
        val cache = withContext(Dispatchers.IO) { AudioStreamCache.get(applicationContext).also { it.updateLimit(preferences.audioCacheBytes) } }
        val qualities = playbackCacheQualities(song, preferred)
        val cached = if (skipCache) null else withContext(Dispatchers.IO) {
            qualities.firstNotNullOfOrNull { quality ->
                val key = cache.playbackKey(song, quality, cachePreference(song, preferred))
                cache.playbackUri(key)?.let { ResolvedAudio(it.toString(), quality) }
            }
        }
        if(cached == null && song.source == "bili" && JSONObject(song.sourceInfo ?: "{}").optLong("cid") <= 0) {
            check(userSource.bilibiliEnabled()) { "请在设置 → 自定义音源中启用 B站音源" }
            val target=cn.toside.music.nativeapp.online.BilibiliApi(applicationContext).firstPart(song)
            if(mutableState.value.song == song) {
                queue=queue.mapIndexed { at,item -> if(at == index) target else item }; mutableState.value=mutableState.value.copy(song=target,duration=target.duration.toInt())
                loadLyrics(target); saveQueue(); publish()
            }
            prepareStreamingPlayer(target,preferred,position,useDownloads=false,skipCache=skipCache); return
        }
        val resolved = cached ?: if (song.source == "bili") resolveAudio(song, preferred) else sourceMutex.withLock {
            val timing = startup
            val search = playbackSourceSearch ?: audioResolver().Playback(song, sourceQualities(song, preferred), scope) { timing?.record(it) }
                .also { playbackSourceSearch = it }
            search.next().resolved()
        }
        prepareResolvedStream(song, resolved, position, cache, cached != null)
    }

    private suspend fun prepareResolvedStream(song: Song, resolved: ResolvedAudio, position: Int, cache: AudioStreamCache,
        cached: Boolean = false, refreshFrom: String? = null) {
        val selected = playbackAddresses.choose(resolved.url, resolved.backupUrls)
        val uri = Uri.parse(selected)
        // A refreshed address can be the same URL even when its byte ranges failed.
        val readFromStart = selected == refreshFrom
        val key = withContext(Dispatchers.IO) {
            val preferred = cachePreference(song, playbackPreferredQuality)
            val cacheKey = cache.playbackKey(song, resolved.quality, preferred)
            // Different script providers can return different encodings at the same nominal quality.
            if (song.source != "bili" && !cached && !readFromStart && cacheKey in failedPlaybackCacheKeys) cache.remove(cacheKey)
            cache.remember(cacheKey, uri, resolved.bitrate, if (cached) null else song.duration, resolved.trackId,
                resetRedirect = refreshFrom != null, preferredQuality = preferred.takeUnless { cached })
            cacheKey
        }
        startup?.buffer(if (cached) "cache" else "stream", resolved.quality)
        prepareNativePlayer(song, uri, position, cache, key, resolved.quality, readFromStart = readFromStart, cached = cached)
    }

    private fun failNativePlayback(song: Song, position: Int, cache: AudioStreamCache?, key: String?, quality: String?, error: String,
        exhausted: Boolean = false, skipCache: Boolean = true, discardCache: Boolean = false, tryNext: Boolean = true,
        refreshFrom: String? = null, retryDownloads: Boolean = false, offlineCache: Boolean = false) {
        val current = mutableState.value.song ?: return
        if (current.id != song.id || current.source != song.source || playbackFailureReported) return
        val seek = activeSeek
        val target = seek?.target ?: position
        startup?.bufferFailed()
        releasePlayback()
        val retry = song.source != "local"
        if (!retry) activeSeek = null
        if (key != null) failedPlaybackCacheKeys.add(key)
        mutableState.value = mutableState.value.copy(preparing = retry, playing = false, position = target,
            playRequested = retry && playWhenReady, usingPlaybackCache = false,
            error = if (retry) null else message(R.string.playback_error, error))
        publish()
        if (!retry) return
        resolveJob?.cancel()
        val refreshBilibili = song.source == "bili"
        val retryDelay = when {
            offlineCache -> null
            retryDownloads -> 0L
            refreshBilibili -> playbackRetries.nextDelayMs()
            else -> 0L.takeIf { tryNext }
        }
        resolveJob = scope.launch {
            if (discardCache && key != null) withContext(Dispatchers.IO) { cache?.remove(key) }
            if (retryDelay == null) {
                finishFailedPlayback(song, cache, error)
                return@launch
            }
            try {
                if (refreshBilibili && !retryDownloads) {
                    DiagnosticLog(this@PlaybackService).record("playback", "$error; automatic retry ${playbackRetries.used}/3${if (exhausted) "; HTTP load budget exhausted" else ""}", "WARN")
                    delay(retryDelay)
                } else {
                    if (seek != null && !seek.refreshed && cache != null && refreshFrom != null) {
                        seek.refreshed = true
                        if (refreshSeekStream(current, seek, cache, refreshFrom, error)) return@launch
                    }
                    DiagnosticLog(this@PlaybackService).record("playback", "$error; trying the next audio source", "WARN")
                }
                val preferred = if (refreshBilibili) quality ?: preferredQuality() else playbackPreferredQuality
                prepareStreamingPlayer(current, preferred, seek?.target ?: target, useDownloads = retryDownloads, skipCache = skipCache)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (refreshBilibili) failNativePlayback(current, seek?.target ?: target, cache, key, quality, e.localizedMessage.orEmpty())
                else finishFailedPlayback(current, cache, e.localizedMessage.orEmpty())
            }
        }
    }

    private suspend fun refreshSeekStream(song: Song, seek: Seek, cache: AudioStreamCache, previousUrl: String, error: String): Boolean {
        val search = playbackSourceSearch ?: return false
        DiagnosticLog(this).record("playback", "$error; requesting a fresh address for the current audio source", "WARN")
        return try {
            val refreshed = sourceMutex.withLock { search.refresh() } ?: return false
            prepareResolvedStream(song, refreshed.resolved(), seek.target, cache, refreshFrom = previousUrl)
            true
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            DiagnosticLog(this).record("playback", "Seek address refresh failed: ${e.message.orEmpty()}", "WARN")
            false
        }
    }

    private suspend fun finishFailedPlayback(song: Song, cache: AudioStreamCache?, error: String) {
        playbackSourceSearch?.close(); playbackSourceSearch = null
        val failedKeys = failedPlaybackCacheKeys.toList()
        val audioCache = cache ?: AudioStreamCache.existing()
        val fallback = withContext(Dispatchers.IO) {
            failedKeys.forEach { failedKey ->
                if (audioCache?.cachedUri(failedKey) == null) audioCache?.remove(failedKey)
            }
            audioCache?.completeAudios(song)?.filterNot { it.second.key in failedKeys }
                ?.minByOrNull { (quality, _) ->
                    if (quality == cachePreference(song, playbackPreferredQuality)) -1 else
                        PLAYBACK_QUALITIES.indexOf(quality).takeIf { it >= 0 } ?: Int.MAX_VALUE
                }
        }
        if (fallback != null) {
            val (quality, audio) = fallback
            startup?.buffer("cache", quality)
            prepareNativePlayer(song, audio.uri, state.value.position, audioCache, audio.key, quality,
                cached = true, offlineCache = true)
            return
        }
        startup?.finish("failed")
        playbackFailureReported = true
        val notice = when {
            activeSeek != null -> message(R.string.playback_seek_failed)
            song.source == "bili" -> message(R.string.playback_retries_failed, error.take(240))
            else -> message(if (failedKeys.isNotEmpty()) R.string.playback_cache_failed else R.string.playback_stream_failed)
        }
        activeSeek = null
        DiagnosticLog(this).record("playback", error)
        pendingSeek = null
        mutableState.value = mutableState.value.copy(preparing = false, playing = false, playRequested = false, error = notice)
        ToastUtils.show(this, notice, ToastUtils.LONG)
        publish()
    }

    private fun retryDownloadedPlayback(song: Song, uri: Uri, position: Int, error: String) {
        failedDownloads.add(uri)
        DiagnosticLog(this).record("playback", "$error; downloaded audio could not be played", "WARN")
        failNativePlayback(song, position, null, null, null, error, skipCache = false, retryDownloads = true)
    }

    private fun prepareNativePlayer(song: Song, uri: Uri, position: Int, cache: AudioStreamCache?, key: String?, quality: String? = null,
        downloaded: Boolean = false, readFromStart: Boolean = false, cached: Boolean = false,
        offlineCache: Boolean = false) {
        mutableState.value = state.value.copy(usingPlaybackCache = cached)
        val current = NativeAudioPlayer(this, cache, preferences.audioOffload, { engine ->
            if (nativePlayer === engine) {
                if (!engine.preparing) { seekRecovery?.cancel(); seekRecovery = null; activeSeek = null }
                mutableState.value = mutableState.value.copy(preparing = engine.preparing, playing = engine.isPlaying,
                    duration = engine.duration.takeIf { it > 0 } ?: mutableState.value.duration, position = engine.position)
                if (engine.isPlaying && !engine.recorded) { startup?.finish("playing"); engine.recorded = true; recordHistory(song) }
                publish()
            }
        }, { engine -> if (nativePlayer === engine) onCompleted() }, { engine, error ->
            if (nativePlayer === engine) {
                if (downloaded) retryDownloadedPlayback(song, uri, engine.position, error)
                else {
                    playbackAddresses.failed(uri.toString(), engine.failedHttpStatus in setOf(401, 403, 404, 410))
                    val detail = engine.failedHttpStatus?.let { message(R.string.playback_http_error, it) } ?: error
                    failNativePlayback(song, engine.position, cache, key, quality, detail, engine.streamRetriesExhausted,
                        discardCache = engine.contentError || engine.failedHttpStatus == 416,
                        refreshFrom = uri.toString().takeIf { cache != null && !engine.contentError }, offlineCache = offlineCache)
                }
            }
        }, if(song.source == "bili") cn.toside.music.nativeapp.online.BilibiliApi.audioHeaders else emptyMap(), playbackRetries,
            audioSessionId = equalizer.audioSessionId, equalizerEnabled = equalizer.state?.enabled == true, readFromStart = readFromStart,
            freshConnection = activeSeek != null, cacheOnly = offlineCache)
        current.measureAudioLevels = playbackLevelsEnabled
        nativePlayer = current
        val startAt = pendingSeek ?: position
        pendingSeek = null
        try {
            current.prepare(uri, key, startAt, state.value.playbackRate, state.value.volume * focusVolumeMultiplier, playWhenReady)
            if (nativePlayer === current && current.preparing) activeSeek?.let { watchSeek(current, it) }
        }
        catch (e: Exception) {
            if (downloaded) retryDownloadedPlayback(song, uri, startAt, e.localizedMessage.orEmpty())
            else failNativePlayback(song, startAt, cache, key, quality, e.localizedMessage.orEmpty(), offlineCache = offlineCache)
        }
    }
    private fun preparePlayer(song: Song, uri: Uri, resumePosition: Int) {
        val current = MediaPlayer()
        player = current
        try {
            if (equalizer.audioSessionId > 0) current.audioSessionId = equalizer.audioSessionId
            current.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            current.setDataSource(this, uri)
            current.setOnPreparedListener { mp ->
                if (player !== mp) return@setOnPreparedListener
                val position = (pendingSeek ?: resumePosition).coerceIn(0, mp.duration.coerceAtLeast(0))
                pendingSeek = null
                if (position > 0) {
                    mediaPlayerSeeking = true
                    mp.seekTo(position)
                }
                try {
                    if (playWhenReady) startPlayer(mp)
                    mutableState.value = mutableState.value.copy(preparing = false, playing = playWhenReady, duration = mp.duration, position = position)
                    if (playWhenReady) recordHistory(song)
                } catch (e: RuntimeException) {
                    runCatching { mp.pause() }
                    mutableState.value = mutableState.value.copy(preparing = false, playing = false, playRequested = false,
                        error = message(R.string.playback_settings_error, e.localizedMessage.orEmpty()))
                }
                publish()
            }
            current.setOnSeekCompleteListener { mp ->
                if (player === mp) {
                    mediaPlayerSeeking = false
                    updateListeningStats()
                }
            }
            current.setOnCompletionListener { mp -> if (player === mp) onCompleted() }
            current.setOnErrorListener { mp, what, extra ->
                recoverMediaPlayer(mp, song, uri, if (state.value.preparing) resumePosition else state.value.position, "MediaPlayer error $what/$extra")
                true
            }
            current.prepareAsync()
            publish()
        } catch (e: Exception) {
            recoverMediaPlayer(current, song, uri, resumePosition, "${e.javaClass.simpleName}: ${e.localizedMessage}")
        }
    }
    /** One-way fallback; late callbacks from a released MediaPlayer cannot replace the current engine. */
    internal fun recoverMediaPlayer(current: MediaPlayer, song: Song, uri: Uri, position: Int, reason: String) {
        if (player !== current || state.value.song != song) return
        localLevels.close()
        player = null; runCatching { current.release() }
        DiagnosticLog(this).record("playback", "$reason; retrying with Media3", "WARN")
        mutableState.value = mutableState.value.copy(preparing = true, playing = false, error = null)
        try { prepareNativePlayer(song, uri, position, null, null) }
        catch (e: Exception) {
            mutableState.value = mutableState.value.copy(preparing = false, playing = false, playRequested = false,
                error = message(R.string.playback_open_error, e.localizedMessage.orEmpty()))
            publish()
        }
    }

    fun pause() {
        resumeOnFocus = false
        pausePlayback()
    }
    private fun pausePlayback() {
        pausePrefetch()
        val state = mutableState.value
        if (!state.playRequested && !state.playing) return
        mutableState.value = state.copy(playRequested = false)
        if (!state.preparing) player?.pause()
        nativePlayer?.pause()
        mutableState.value = mutableState.value.copy(playing = false, position = currentPosition(state))
        saveQueue()
        publish()
    }
    fun resume() {
        if (mutableState.value.playing) return
        if (mutableState.value.preparing) {
            if (requestFocus()) {
                mutableState.value = mutableState.value.copy(playRequested = true)
                nativePlayer?.play(); publish()
            }
            return
        }
        nativePlayer?.let { current ->
            if (mutableState.value.error != null) { openCurrent(mutableState.value.position); return }
            if (requestFocus()) { mutableState.value = mutableState.value.copy(playRequested = true); current.play(); publish() }; return
        }
        val mp = player ?: run { if (mutableState.value.song != null) openCurrent(mutableState.value.position); return }
        if (!requestFocus()) return
        try {
            startPlayer(mp); mutableState.value = mutableState.value.copy(playing = true, playRequested = true, error = null)
            mutableState.value.song?.let { recordHistory(it) }; publish()
        } catch (e: RuntimeException) {
            runCatching { mp.pause() }
            mutableState.value = mutableState.value.copy(playing = false, playRequested = false,
                error = message(R.string.playback_settings_error, e.localizedMessage.orEmpty())); publish()
        }
    }
    private fun onCompleted() {
        listeningRecorder.complete(state.value.duration.toLong())
        seekRecovery?.cancel(); seekRecovery = null
        activeSeek = null
        if (sleepAfterCurrent) {
            sleepAfterCurrent = false
            nativePlayer?.pause()
            mutableState.value = mutableState.value.copy(playing = false, playRequested = false, position = mutableState.value.duration)
            saveQueue(); publish(); return
        }
        val target = nextPlaybackIndex(completed = true)
        if (target == null) {
            nativePlayer?.pause()
            mutableState.value = mutableState.value.copy(playing = false, playRequested = false, position = mutableState.value.duration)
            saveQueue()
            publish()
        } else {
            if (preferences.autoCleanQueue && mode == PlayMode.ORDER && target != index) {
                val previous = index
                queue = queue.toMutableList().apply { removeAt(previous) }
                index = if (target > previous) target - 1 else target
            } else index = target
            openCurrent()
        }
    }
    fun next() {
        val target = nextPlaybackIndex(completed = false) ?: return
        index = target; openCurrent()
    }
    fun previous() {
        val rules = DislikeStore(this).get()
        val target = previousAllowedSongIndex(index, queue, rules::matches) ?: return
        index = target; openCurrent()
    }
    fun seekTo(position: Int) {
        val state = mutableState.value
        if (state.song == null || state.duration <= 0) return
        pausePrefetch()
        try {
            val target = position.coerceIn(0, state.duration)
            localLevels.close()
            val native = nativePlayer
            when {
                native != null -> {
                    seekRecovery?.cancel()
                    val seek = (activeSeek ?: Seek(target)).also { it.target = target; activeSeek = it }
                    native.seekTo(target)
                    if (nativePlayer === native && native.preparing && activeSeek === seek) watchSeek(native, seek)
                    else if (!native.preparing && activeSeek === seek) activeSeek = null
                }
                state.preparing -> { pendingSeek = target; activeSeek?.target = target }
                else -> player?.let { current ->
                    current.seekTo(target)
                    mediaPlayerSeeking = true
                    updateListeningStats()
                }
            }
            mutableState.value = mutableState.value.copy(position = target)
            saveQueue(); publish()
        } catch (_: IllegalStateException) { }
    }
    private fun watchSeek(engine: NativeAudioPlayer, seek: Seek) {
        seekRecovery = scope.launch {
            val started = SystemClock.elapsedRealtime()
            val idleTimeout = if (engine.reconnecting) SEEK_RECONNECT_IDLE_TIMEOUT_MS else SEEK_IDLE_TIMEOUT_MS
            val maxWait = if (engine.reconnecting) SEEK_RECONNECT_MAX_WAIT_MS else SEEK_MAX_WAIT_MS
            delay(SEEK_RESTART_DELAY_MS)
            if (nativePlayer !== engine || activeSeek !== seek || !engine.preparing) return@launch
            try {
                if (engine.restartBlockedSeek(seek.target)) {
                    DiagnosticLog(this@PlaybackService).record("playback", "Seek blocked by the previous load; reopening at ${seek.target} ms", "WARN")
                }
            }
            catch (_: IllegalStateException) { engine.failSeek(); return@launch }
            while (nativePlayer === engine && activeSeek === seek && engine.preparing) {
                val lastActivity = maxOf(started, engine.lastUpstreamActivity)
                val deadline = minOf(lastActivity + idleTimeout, started + maxWait)
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) { engine.failSeek(); return@launch }
                delay(remaining)
            }
        }
    }
    private fun currentPosition(state: PlayerState): Int {
        if (state.preparing) return state.position
        return try { nativePlayer?.position ?: player?.currentPosition ?: state.position }
        catch (_: IllegalStateException) { state.position }
    }
    internal fun lyricPlaybackPosition(): Int {
        val state = mutableState.value
        return if (state.playing && !mediaPlayerSeeking) currentPosition(state) else state.position
    }
    private fun updatePosition() {
        val state = mutableState.value
        if (!state.playing) return
        mutableState.value = state.copy(position = currentPosition(state))
        if (preferences.bluetoothLyric && bluetoothLine() != lastBluetoothLine) publish()
    }
    internal fun savePlaybackPosition() {
        val state = mutableState.value
        saveQueue(if (state.playing) currentPosition(state) else state.position)
    }
    private fun saveQueue(position: Int = mutableState.value.position) {
        if (index !in queue.indices) return
        lastQueueSaveAt = SystemClock.elapsedRealtime()
        val snapshot = QueueSnapshot(queue.toList(), index, if (preferences.savePlayTime) position.coerceAtLeast(0) else 0)
        mutableQueue.value = snapshot
        val revision = queueStore.nextRevision()
        scope.launch {
            val failure = runCatching { withContext(NonCancellable) { queueStore.save(snapshot, revision) } }.exceptionOrNull()
            if (failure != null) mutableState.value = mutableState.value.copy(error = message(R.string.playback_queue_error, failure.localizedMessage.orEmpty()))
        }
    }
    private fun recordHistory(song: Song) {
        if (!preferences.recordHistory) return
        scope.launch { runCatching { withContext(NonCancellable) { RecentSongs(this@PlaybackService).record(song) } } }
    }
    private fun requestFocus(): Boolean {
        if (!preferences.handleAudioFocus) return true
        val result = if (Build.VERSION.SDK_INT >= 26) {
            val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setOnAudioFocusChangeListener(focusListener).build().also { focusRequest = it }
            audio.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        setFocusVolumeMultiplier(1f)
        return true
    }
    // notification() always uses MediaStyle with this active MediaSession's token. Media session
    // notifications are exempt from POST_NOTIFICATIONS, including on Android 13 and later:
    // https://developer.android.com/develop/ui/views/notifications/notification-permission#exemptions
    @SuppressLint("NotificationPermission")
    private fun publish() {
        updateListeningStats()
        val s = mutableState.value
        if (!s.playing || s.preparing) pausePrefetch()
        if (s.error != lastLoggedError) {
            s.error?.let { DiagnosticLog(this).record("playback", it) }
            lastLoggedError = s.error
        }
        val line = bluetoothLine(); lastBluetoothLine = line
        val title = if (preferences.bluetoothLyric && !line.isNullOrBlank()) {
            if (preferences.bluetoothFullLyric) "$line · ${s.song?.title} · ${s.song?.artist}" else line
        } else s.song?.title
        session.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, s.song?.artist)
            .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, if (preferences.notificationImage) artworkState.value.bitmap else null)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, s.duration.toLong()).build())
        val playbackState = when { s.preparing -> PlaybackState.STATE_BUFFERING; s.playing -> PlaybackState.STATE_PLAYING; else -> PlaybackState.STATE_PAUSED }
        session.setPlaybackState(PlaybackState.Builder().setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO)
            .setState(playbackState, s.position.toLong(), if (s.playing) s.playbackRate else 0f).build())
        if (foreground) (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification())
    }
    private fun updateListeningStats() {
        val current = state.value
        listeningRecorder.update(current.song.takeIf { current.playing && !current.preparing &&
            !mediaPlayerSeeking && preferences.recordHistory })
    }
    private fun bluetoothLine(): String? {
        val song = state.value.song ?: return null
        val lines = lyricState.value.takeIf { it.key == "${song.source}:${song.id}" }?.lines ?: return null
        val position = LyricTiming.lyricPosition(state.value.position.toLong(), LyricOffsets(this).get(song))
        return LrcParser.lineAt(lines, position)?.let(settings::lyricText)
    }
    private fun notification(): Notification {
        val strings = UiPreferences.context(this, scaleFonts = false)
        fun command(action: String, code: Int): PendingIntent = PendingIntent.getService(this, code,
            Intent(this, PlaybackService::class.java).setAction(action), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val s = mutableState.value
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        return builder.setSmallIcon(android.R.drawable.ic_media_play).setContentTitle(s.song?.title ?: "LX Music")
            .setLargeIcon(if (preferences.notificationImage) artworkState.value.bitmap else null)
            .setContentText(s.song?.artist).setContentIntent(open).setOngoing(s.playing || s.preparing)
            .addAction(android.R.drawable.ic_media_previous, strings.getString(R.string.ui_8c747908bf69), command(ACTION_PREVIOUS, 1))
            .addAction(if (s.playRequested) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                strings.getString(if (s.playRequested) R.string.ui_8d12fc0d4eb2 else R.string.ui_c3396195e91c), command(ACTION_TOGGLE, 2))
            .addAction(android.R.drawable.ic_media_next, strings.getString(R.string.ui_486e42475adb), command(ACTION_NEXT, 3))
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2)).build()
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshDesktopLyricAppearance()
    }

    override fun onDestroy() {
        savePlaybackPosition()
        resetPrefetch()
        StoreHelper.getSP().unregisterOnSharedPreferenceChangeListener(prefetchPreferencesListener)
        getSharedPreferences("player", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(prefetchPreferencesListener)
        unregisterReceiver(noisyReceiver)
        unregisterReceiver(downloadedCoverReceiver)
        scope.cancel()
        desktopLyrics.close()
        userSource.close()
        releasePlayback()
        equalizer.close()
        if (Build.VERSION.SDK_INT >= 26) focusRequest?.let { audio.abandonAudioFocusRequest(it) }
        else @Suppress("DEPRECATION") audio.abandonAudioFocus(focusListener)
        session.release()
        super.onDestroy()
    }
    companion object {
        private const val PREFETCH_STABILITY_MS = 2_000L
        private const val PREFETCH_RESOLVE_TIMEOUT_MS = 6_000L
        private val PREFETCH_SETTINGS = setOf(AppPreferences.PREFETCH_NEXT_TRACK, "quality", "player.cacheSize",
            "player.autoLowerQuality", "player.autoSwitchSource")
        private const val POSITION_SAVE_INTERVAL_MS = 5_000L
        private const val SEEK_RESTART_DELAY_MS = 2_500L
        private const val SEEK_IDLE_TIMEOUT_MS = 12_000L
        private const val SEEK_MAX_WAIT_MS = 24_000L
        private const val SEEK_RECONNECT_IDLE_TIMEOUT_MS = 22_000L
        private const val SEEK_RECONNECT_MAX_WAIT_MS = 40_000L
        private const val CHANNEL = "playback"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_TOGGLE = "cn.toside.music.nativeapp.TOGGLE"
        private const val ACTION_NEXT = "cn.toside.music.nativeapp.NEXT"
        private const val ACTION_PREVIOUS = "cn.toside.music.nativeapp.PREVIOUS"
        internal const val ACTION_EXIT = "cn.toside.music.nativeapp.EXIT"
    }
}
