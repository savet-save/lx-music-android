package cn.toside.music.nativeapp.ui

import android.content.Context
import android.content.res.ColorStateList
import android.view.View
import android.widget.ImageView
import cn.toside.music.nativeapp.R
import cn.toside.music.nativeapp.data.Downloads
import cn.toside.music.nativeapp.data.Song
import cn.toside.music.nativeapp.player.AudioStreamCache

internal data class SongStorage(
    val downloads: Downloads.Available = Downloads.Available(),
    val cachedTracks: Set<String> = emptySet(),
    val playingCache: Pair<String, Long>? = null,
) {
    fun badge(song: Song): Int = when {
        playingCache == (song.source to song.id) -> R.string.song_cached_badge
        (song.source to song.id) in downloads.songs || song.uri in downloads.files -> R.string.song_downloaded_badge
        song.source != "local" && runCatching { AudioStreamCache.key(song, "") in cachedTracks }.getOrDefault(false) ->
            R.string.song_cached_badge
        else -> 0
    }
}

internal class SongStorageBadge(context: Context, palette: UiPalette) : ImageView(context) {
    init {
        tag = "song-storage-badge"
        scaleType = ScaleType.CENTER_INSIDE
        imageTintList = ColorStateList.valueOf(palette.muted)
    }

    fun bind(song: Song, storage: SongStorage) {
        val label = storage.badge(song)
        if (label == 0) {
            visibility = View.GONE
            return
        }
        visibility = View.VISIBLE
        contentDescription = context.getString(label)
        tooltipText = contentDescription
        setImageResource(if (label == R.string.song_downloaded_badge) R.drawable.ic_song_downloaded else R.drawable.ic_song_cached)
    }
}
