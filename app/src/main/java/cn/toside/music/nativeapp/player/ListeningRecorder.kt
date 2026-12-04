package cn.toside.music.nativeapp.player

import android.os.SystemClock
import cn.toside.music.nativeapp.data.ListeningStats
import cn.toside.music.nativeapp.data.Song
import java.util.UUID

/** Called from the playback service's main thread for both playback engines. */
internal class ListeningRecorder(private val stats: ListeningStats) {
    private data class Slice(val song: Song, val wallTime: Long, val elapsed: Long)

    private var slice: Slice? = null
    private var generation = stats.generation
    private var round = UUID.randomUUID().toString()
    private var listened = 0L
    private var counted = false
    private var lastHeard: Pair<Song, Long>? = null

    fun update(song: Song?) {
        syncGeneration()
        val now = SystemClock.elapsedRealtime()
        val current = slice
        if (current != null && song != null && current.song.source == song.source && current.song.id == song.id &&
            now - current.elapsed < CHECKPOINT_MS) return
        flush(now)
        slice = song?.let { Slice(it, System.currentTimeMillis(), now) }
    }

    fun beginRound() {
        update(null)
        resetRound()
    }

    fun complete(duration: Long) {
        syncGeneration()
        flush(SystemClock.elapsedRealtime())
        if (!counted && duration in 1 until MIN_PLAY_MS) {
            lastHeard?.let { (song, timestamp) -> stats.record(round, song, timestamp, timestamp, timestamp) }
        }
        resetRound()
    }

    private fun resetRound() {
        slice = null
        round = UUID.randomUUID().toString()
        listened = 0L
        counted = false
        lastHeard = null
    }

    private fun syncGeneration() {
        val current = stats.generation
        if (current == generation) return
        generation = current
        resetRound()
    }

    private fun flush(now: Long) {
        val current = slice ?: return
        val elapsed = now - current.elapsed
        if (elapsed <= 0) return
        val end = current.wallTime + elapsed
        val countAt = if (!counted && listened + elapsed >= MIN_PLAY_MS)
            current.wallTime + (MIN_PLAY_MS - listened).coerceAtMost(elapsed - 1) else null
        listened += elapsed
        lastHeard = current.song to end - 1
        if (countAt != null) counted = true
        stats.record(round, current.song, current.wallTime, end, countAt)
    }

    private companion object {
        const val CHECKPOINT_MS = 15_000L
        const val MIN_PLAY_MS = 30_000L
    }
}
