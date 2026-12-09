package cn.toside.music.nativeapp.lyrics

import java.text.BreakIterator
import java.util.Locale

internal data class LyricHighlight(val completedEnd: Int = 0, val sweepingEnd: Int = completedEnd, val fraction: Float = 0f)

/** Distribute a timed segment over whole characters, including marks attached to a base character. */
internal class LyricHighlightTiming(private val line: LyricLine) {
    private val boundaries = buildList {
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(line.text)
        add(iterator.first())
        var boundary = iterator.next()
        while (boundary != BreakIterator.DONE) {
            add(boundary)
            boundary = iterator.next()
        }
    }.toIntArray()
    private val segments = line.words.mapNotNull { word ->
        val start = word.start.coerceIn(0, line.text.length)
        val end = word.end.coerceIn(start, line.text.length)
        if (start == end) return@mapNotNull null
        val first = boundaries.binarySearch(start).let { if (it >= 0) it else -it - 2 }
        val last = boundaries.binarySearch(end).let { if (it >= 0) it else -it - 1 }
        Segment(word.startMs, word.durationMs, first, last - first)
    }

    fun at(positionMs: Long): LyricHighlight {
        if (positionMs < line.timeMs) return LyricHighlight()
        var progress = 0.0
        for (segment in segments) {
            if (positionMs < segment.startMs) continue
            val elapsed = positionMs - segment.startMs
            val fraction = if (segment.durationMs > 0) (elapsed.toDouble() / segment.durationMs).coerceAtMost(1.0) else 1.0
            progress = maxOf(progress, segment.start + segment.count * fraction)
        }
        val completed = progress.toInt()
        val fraction = (progress - completed).toFloat()
        return if (fraction > 0f) LyricHighlight(boundaries[completed], boundaries[completed + 1], fraction)
        else LyricHighlight(boundaries[completed])
    }

    private data class Segment(val startMs: Long, val durationMs: Long, val start: Int, val count: Int)
}
