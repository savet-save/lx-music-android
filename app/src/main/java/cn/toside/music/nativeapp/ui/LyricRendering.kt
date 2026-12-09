package cn.toside.music.nativeapp.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.CharacterStyle
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.UpdateAppearance
import android.widget.TextView
import cn.toside.music.nativeapp.lyrics.LyricHighlightTiming
import cn.toside.music.nativeapp.lyrics.LyricLine
import cn.toside.music.nativeapp.player.PlayerSettings

internal object LyricRendering {
    fun text(line: LyricLine, settings: PlayerSettings): String = listOf(line.text,
        line.translation.takeIf { settings.showTranslation }.orEmpty(),
        line.romanization.takeIf { settings.showRomanization }.orEmpty()).filter { it.isNotBlank() }.joinToString("\n").let(settings::lyricText)
}

/** Keep text and its layout in place while the highlighter crosses the current character. */
internal class LyricTextView(context: Context) : TextView(context) {
    private var active: TimedText? = null
    private var position = 0L
    private var livePosition: (() -> Long)? = null
    private val selection = Path()
    private val bounds = RectF()

    fun showPlain(value: String, restart: Boolean = false) {
        active = null
        livePosition = null
        if (restart || text is Spanned || !TextUtils.equals(text, value)) setText(value, BufferType.NORMAL)
    }

    fun showTimed(line: LyricLine, settings: PlayerSettings, position: Long, unplayed: Int, played: Int,
        livePosition: (() -> Long)? = null, restart: Boolean = false) {
        val value = LyricRendering.text(line, settings).ifBlank { "♪" }
        if (!settings.wordHighlight || line.words.isEmpty() || line.text.isBlank()) {
            showPlain(value, restart)
            return
        }
        val previous = active
        if (restart || previous == null || previous.line !== line || previous.unplayed != unplayed ||
            previous.played != played || !TextUtils.equals(text, value)) {
            active = TimedText(line, unplayed, played)
            val buffer = SpannableString(value)
            buffer.setSpan(ForegroundColorSpan(unplayed), 0, line.text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (value.length > line.text.length) {
                buffer.setSpan(RelativeSizeSpan(0.8f), line.text.length, value.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            setText(buffer, BufferType.SPANNABLE)
        }
        this.position = position
        this.livePosition = livePosition
        updateHighlight(position)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        updateHighlight(livePosition?.invoke() ?: position)
        super.onDraw(canvas)
        if (livePosition != null) postInvalidateOnAnimation()
    }

    private fun updateHighlight(position: Long) {
        val current = active ?: return
        val buffer = text as? Spannable ?: return
        val highlight = current.timing.at(position)
        buffer.updateRange(current.completed, 0, highlight.completedEnd)
        buffer.updateRange(current.sweeping, highlight.completedEnd, highlight.sweepingEnd)
        if (highlight.fraction > 0f) {
            current.sweeping.moveTo(sweepBoundary(highlight.completedEnd, highlight.sweepingEnd, highlight.fraction))
        }
    }

    private fun sweepBoundary(start: Int, end: Int, fraction: Float): Float? {
        val layout = layout ?: return null
        if (end > layout.text.length) return null
        // Layout coordinates also follow the native marquee as it translates the text.
        if (layout.getLineForOffset(start) == layout.getLineForOffset(end)) {
            layout.getSelectionPath(start, end, selection)
            selection.computeBounds(bounds, true)
            if (bounds.width() > 0f) return bounds.left + bounds.width() * fraction
        }
        // The ending caret of a character at a soft wrap belongs to the next line.
        val startX = layout.getPrimaryHorizontal(start)
        val width = paint.measureText(text, start, end)
        val left = if (layout.isRtlCharAt(start)) startX - width else startX
        return left + width * fraction
    }

    private fun Spannable.updateRange(span: CharacterStyle, start: Int, end: Int) {
        if (start == end) {
            if (getSpanStart(span) >= 0) removeSpan(span)
        } else if (getSpanStart(span) != start || getSpanEnd(span) != end) {
            setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private class TimedText(val line: LyricLine, val unplayed: Int, val played: Int) {
        val timing = LyricHighlightTiming(line)
        val completed = ForegroundColorSpan(played)
        val sweeping = SweepSpan(played, unplayed)
    }

    private class SweepSpan(played: Int, private val unplayed: Int) : CharacterStyle(), UpdateAppearance {
        private val gradient = LinearGradient(-0.75f, 0f, 0.75f, 0f, played, unplayed, Shader.TileMode.CLAMP)
        private val matrix = Matrix()
        private var boundary: Float? = null

        fun moveTo(x: Float?) {
            if (x == boundary) return
            boundary = x
            if (x != null) {
                matrix.setTranslate(x, 0f)
                gradient.setLocalMatrix(matrix)
            }
        }

        override fun updateDrawState(paint: TextPaint) {
            if (boundary == null) paint.color = unplayed
            else {
                paint.color = Color.WHITE
                paint.shader = gradient
            }
        }
    }
}
