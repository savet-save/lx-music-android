package cn.toside.music.nativeapp.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import androidx.core.graphics.ColorUtils

internal enum class PlaylistGridLayout(private val columnWidth: Int, private val maxColumns: Int) {
    SEARCH(110, 8), BROWSE(150, 7);

    fun columns(widthDp: Float) = (widthDp / columnWidth).toInt().coerceIn(3, maxColumns)

    companion object {
        const val PADDING = 12
        const val COLUMN_GAP = 14
        const val ROW_GAP = 18
    }
}

/** The empty view for an adapter, or the placeholder overlay for a page with custom empty handling. */
@SuppressLint("ViewConstructor")
internal class LoadingContent(
    context: Context,
    private val empty: View,
    private val skeleton: LoadingSkeleton,
    private val loadingDescription: CharSequence,
) : FrameLayout(context) {
    init {
        addView(empty, LayoutParams(-1, -1))
        addView(skeleton, LayoutParams(-1, -1))
        showLoading(false)
    }

    fun showLoading(loading: Boolean) {
        empty.visibility = if (loading) GONE else VISIBLE
        skeleton.visibility = if (loading) VISIBLE else GONE
        importantForAccessibility = if (loading) IMPORTANT_FOR_ACCESSIBILITY_YES else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        contentDescription = if (loading) loadingDescription else null
    }
}

/** A single view and pulse for the whole placeholder, with shapes sized to the content it precedes. */
@SuppressLint("ViewConstructor")
internal class LoadingSkeleton(
    context: Context,
    palette: UiPalette,
    kind: Kind,
    private val wide: Boolean = false,
    private val showDuration: Boolean = true,
    private val showAlbum: Boolean = false,
    private val showSource: Boolean = true,
) : View(context) {
    enum class Kind { SONGS, CHART, QUEUE, HISTORY, TERMS, PLAYLIST_SEARCH, PLAYLIST_BROWSE, COMMENTS, DOWNLOADS, STATS, IMAGE }

    var kind = kind
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val shape = Paint(Paint.ANTI_ALIAS_FLAG)
    private val faint = ColorUtils.blendARGB(palette.surface, palette.foreground, if (palette.theme.dark) .12f else .08f)
    private val strong = ColorUtils.blendARGB(palette.surface, palette.foreground, if (palette.theme.dark) .20f else .15f)
    private val pulse = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 780L
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        interpolator = AccelerateDecelerateInterpolator()
        addUpdateListener {
            shape.color = ColorUtils.blendARGB(faint, strong, it.animatedFraction)
            invalidate()
        }
    }

    init {
        tag = "loading-skeleton"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        shape.color = strong
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible && (Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled())) {
            if (!pulse.isStarted) pulse.start()
        } else {
            pulse.cancel()
            shape.color = strong
        }
    }

    override fun onDetachedFromWindow() {
        pulse.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width / density
        val h = height / density
        val save = canvas.save()
        canvas.scale(density, density)
        if (layoutDirection == LAYOUT_DIRECTION_RTL && kind != Kind.IMAGE) {
            canvas.translate(w, 0f)
            canvas.scale(-1f, 1f)
        }
        when (kind) {
            Kind.SONGS, Kind.CHART -> drawSongs(canvas, w, h, kind == Kind.CHART)
            Kind.QUEUE, Kind.HISTORY -> drawPlayback(canvas, w, h, kind == Kind.QUEUE)
            Kind.TERMS -> repeat(rowsIn(h, 48f)) { index -> canvas.block(16f, index * 48f + 19f, (w - 32f) * titleFraction(index), 10f) }
            Kind.PLAYLIST_SEARCH -> drawGrid(canvas, w, h, PlaylistGridLayout.SEARCH)
            Kind.PLAYLIST_BROWSE -> drawGrid(canvas, w, h, PlaylistGridLayout.BROWSE)
            Kind.COMMENTS -> drawComments(canvas, w, h)
            Kind.DOWNLOADS -> drawDownloads(canvas, w, h)
            Kind.STATS -> drawStats(canvas, w)
            Kind.IMAGE -> canvas.block(0f, 0f, w, h, 8f)
        }
        canvas.restoreToCount(save)
    }

    private fun drawSongs(canvas: Canvas, w: Float, h: Float, chart: Boolean) {
        val row = if (chart) 56f else if (wide) 52f else 64f
        val rank = if (chart) 32f else if (wide) 48f else 40f
        val menu = if (chart) 44f else 48f
        val time = when { chart -> 44f; !showDuration -> 0f; wide -> 60f; else -> 46f }
        val left = rank + if (chart) 2f else if (wide) 8f else 0f
        val info = (w - rank - menu - time).coerceAtLeast(0f)
        val column = if (wide) info / if (showAlbum) 4f else 3f else info
        val titleWidth = if (wide) column * 2f else column
        repeat(rowsIn(h, row)) { index ->
            val center = index * row + row / 2
            canvas.block(if (chart) 14f else rank / 2 - 4f, center - 4f, 8f, 8f)
            canvas.block(left, center - 13f, (titleWidth - 12f) * titleFraction(index), 10f)
            if (!wide || showSource) canvas.block(left, center + 4f, (titleWidth - 12f) * .39f, 7f)
            if (wide) {
                canvas.block(rank + titleWidth + 8f, center - 4f, (column - 14f) * .68f, 8f)
                if (showAlbum) canvas.block(rank + titleWidth + column + 8f, center - 4f, (column - 14f) * .56f, 8f)
            }
            if (time > 0f) canvas.block(w - menu - time / 2 - 12f, center - 4f, 24f, 8f)
            canvas.block(w - menu / 2 - 2f, center - 7f, 4f, 14f)
        }
    }

    private fun drawGrid(canvas: Canvas, w: Float, h: Float, layout: PlaylistGridLayout) {
        val columns = layout.columns(w)
        val pad = PlaylistGridLayout.PADDING.toFloat()
        val gap = PlaylistGridLayout.COLUMN_GAP
        val size = ((w - 2 * pad - gap * (columns - 1)) / columns).coerceAtLeast(1f)
        val row = size + 42f + PlaylistGridLayout.ROW_GAP
        repeat(rowsIn(h - pad, row)) { index ->
            for (column in 0 until columns) {
                val left = pad + column * (size + gap)
                val top = pad + index * row
                canvas.block(left, top, size, size, 5f)
                canvas.block(left, top + size + 9f, size * .90f, 9f)
                canvas.block(left, top + size + 25f, size * titleFraction(index + column), 8f)
            }
        }
    }

    private fun drawPlayback(canvas: Canvas, w: Float, h: Float, queue: Boolean) {
        val left = if (queue) 48f else 16f
        val available = w - left - if (queue) 56f else 8f
        repeat(rowsIn(h, 60f)) { index ->
            val top = index * 60f
            canvas.block(left, top + 17f, available * titleFraction(index), 10f)
            canvas.block(left, top + 34f, available * .38f, 8f)
            if (queue) {
                canvas.block(22f, top + 26f, 8f, 8f)
                canvas.block(w - 34f, top + 23f, 4f, 14f)
            }
        }
    }

    private fun drawComments(canvas: Canvas, w: Float, h: Float) {
        val body = w - 80f
        repeat(rowsIn(h, 108f)) { index ->
            val top = index * 108f + 15f
            canvas.block(16f, top, 36f, 36f, 5f)
            canvas.block(64f, top + 1f, body * .34f, 10f)
            canvas.block(64f, top + 19f, body * .23f, 7f)
            canvas.block(w - 44f, top + 10f, 28f, 8f)
            canvas.block(64f, top + 39f, body * .94f, 11f)
            canvas.block(64f, top + 59f, body * titleFraction(index), 11f)
        }
    }

    private fun drawDownloads(canvas: Canvas, w: Float, h: Float) {
        if (!wide) {
            repeat(rowsIn(h, 72f)) { index ->
                val top = index * 72f
                canvas.block(12f, top + 14f, (w - 115f) * titleFraction(index), 10f)
                canvas.block(12f, top + 30f, (w - 115f) * .46f, 8f)
                canvas.block(12f, top + 47f, (w - 115f) * .28f, 8f)
                canvas.block(w - 88f, top + 30f, 16f, 12f)
                canvas.block(w - 39f, top + 30f, 16f, 12f)
            }
            return
        }
        val track = (w - 240f) / 4.8f
        repeat(rowsIn(h, 52f)) { index ->
            val top = index * 52f + 22f
            canvas.block(8f, top, 10f, 8f)
            canvas.block(44f, top, track * 2.4f * titleFraction(index), 10f)
            canvas.block(44f + track * 2.4f, top, track * .54f, 8f)
            canvas.block(44f + track * 3.25f, top, track * .84f, 8f)
            canvas.block(w - 196f, top, 30f, 8f)
            for (action in 0..2) canvas.block(w - 118f + action * 44f, top - 2f, 14f, 12f)
        }
    }

    private fun drawStats(canvas: Canvas, w: Float) {
        val card = (w - 10f) / 2
        canvas.block(0f, 0f, card, 66f, 10f)
        canvas.block(card + 10f, 0f, card, 66f, 10f)
        canvas.block(0f, 86f, 96f, 12f)
        repeat(4) { index ->
            val top = 114f + index * 32
            canvas.block(0f, top, 39f, 8f)
            canvas.block(72f, top - 2, (w - 172f) * titleFraction(index), 12f)
            canvas.block(w - 42f, top, 42f, 8f)
        }
        canvas.block(0f, 256f, 76f, 12f)
        repeat(2) { index ->
            val top = 286f + index * 44
            canvas.block(4f, top, 14f, 10f)
            canvas.block(35f, top - 2f, (w - 120f) * titleFraction(index), 10f)
            canvas.block(35f, top + 13f, (w - 120f) * .38f, 8f)
            canvas.block(w - 42f, top, 42f, 8f)
        }
    }

    private fun rowsIn(height: Float, row: Float) = (height.coerceAtLeast(0f) / row).toInt() + 1
    private fun titleFraction(index: Int) = when (index % 4) { 0 -> .68f; 1 -> .48f; 2 -> .83f; else -> .57f }

    private fun Canvas.block(x: Float, y: Float, w: Float, h: Float, radius: Float = 3f) {
        if (w > 0 && h > 0) drawRoundRect(x, y, x + w, y + h, radius, radius, shape)
    }
}
