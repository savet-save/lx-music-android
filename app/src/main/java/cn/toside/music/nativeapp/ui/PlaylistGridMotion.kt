package cn.toside.music.nativeapp.ui

import android.animation.Animator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.GridView
import cn.toside.music.nativeapp.R
import kotlin.math.roundToInt

/** Records the last tap without changing GridView's click, scrolling or accessibility behavior. */
internal open class PlaylistGrid(context: Context) : GridView(context) {
    private data class Tap(val card: View, val x: Float, val y: Float, val time: Long)
    private var tap: Tap? = null

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL -> tap = null
            MotionEvent.ACTION_UP -> {
                val position = pointToPosition(event.x.toInt(), event.y.toInt())
                tap = getChildAt(position - firstVisiblePosition)?.let {
                    val location = IntArray(2).also(it::getLocationOnScreen)
                    Tap(it, event.rawX - location[0], event.rawY - location[1], SystemClock.uptimeMillis())
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    fun anchor(card: View?, viewport: View, source: Int): GridAnchor? {
        val hit = tap?.takeIf { it.card === card && SystemClock.uptimeMillis() - it.time < 350 }
        tap = null
        val tag = card?.tag as? String ?: return null
        val viewportBounds = viewport.windowBounds() ?: return null
        val cardBounds = card.windowBounds()?.takeIf { it.intersect(viewportBounds) } ?: return null
        val cardLocation = IntArray(2).also(card::getLocationInWindow)
        val x = if (hit == null) cardBounds.exactCenterX() else cardLocation[0] + hit.x
        val y = if (hit == null) cardBounds.exactCenterY() else cardLocation[1] + hit.y
        return GridAnchor(source, tag, viewportBounds, cardBounds,
            ((x - cardBounds.left) / cardBounds.width()).coerceIn(0f, 1f),
            ((y - cardBounds.top) / cardBounds.height()).coerceIn(0f, 1f))
    }

    fun visibleCard(tag: String) = (0 until childCount).asSequence()
        .mapNotNull(::getChildAt).firstOrNull { it.tag == tag }
}

private fun View.windowBounds(): Rect? {
    val bounds = Rect()
    if (!getLocalVisibleRect(bounds)) return null
    val location = IntArray(2).also(::getLocationInWindow)
    bounds.offset(location[0], location[1])
    return bounds
}

internal data class GridAnchor(
    val source: Int,
    val cardTag: String,
    val viewport: Rect,
    val bounds: Rect,
    val touchX: Float,
    val touchY: Float,
) {
    fun arguments() = Bundle().apply {
        putInt("grid-source", source)
        putString("grid-card", cardTag)
        putIntArray("grid-viewport", viewport.coordinates())
        putIntArray("grid-bounds", bounds.coordinates())
        putFloat("grid-touch-x", touchX)
        putFloat("grid-touch-y", touchY)
    }

    fun animator(view: View, container: View, sourceGrid: PlaylistGrid?, entering: Boolean): Animator? {
        val currentViewport = container.windowBounds() ?: return null
        val liveBounds = if (!entering && sourceGrid != null && sourceGrid.isAttachedToWindow &&
            sourceGrid.isLaidOut && !sourceGrid.isLayoutRequested && sourceGrid.childCount > 0) {
            val card = sourceGrid.visibleCard(cardTag) ?: return null
            card.windowBounds()?.takeIf { it.intersect(currentViewport) }
        } else null
        val currentBounds = liveBounds ?: run {
            if (currentViewport != viewport) return null
            Rect(bounds)
        }
        currentBounds.offset(-currentViewport.left, -currentViewport.top)
        val width = currentViewport.width().toFloat()
        val height = currentViewport.height().toFloat()
        if (width <= 2 || height <= 2 || currentBounds.isEmpty) return null
        val pivotX = (currentBounds.left + currentBounds.width() * touchX).coerceIn(1f, width - 1f)
        val pivotY = (currentBounds.top + currentBounds.height() * touchY).coerceIn(1f, height - 1f)
        // Keep the tapped point stationary and clip the uniformly scaled page to the card.
        val cardScale = maxOf(
            (pivotX - currentBounds.left) / pivotX,
            (pivotY - currentBounds.top) / pivotY,
            (currentBounds.right - pivotX) / (width - pivotX),
            (currentBounds.bottom - pivotY) / (height - pivotY)
        ).coerceIn(.02f, 1f)
        val ease = PageMotion.easing(view.context)
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = view.resources.getInteger(R.integer.grid_page_transition_duration).toLong()
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener {
                val fraction = it.animatedValue as Float
                val progress = if (entering) fraction else 1f - fraction
                // Keep a linear component so a short predictive drag visibly scales the page.
                val open = progress + (ease.getInterpolation(progress) - progress) * .55f
                val scale = cardScale + (1f - cardScale) * open
                val closed = 1f - open
                view.pivotX = pivotX
                view.pivotY = pivotY
                view.scaleX = scale
                view.scaleY = scale
                view.alpha = ((open - .12f) / .88f).coerceIn(0f, 1f)
                view.clipBounds = if (open >= 1f) null else Rect(
                    (pivotX + ((currentBounds.left * closed) - pivotX) / scale).roundToInt(),
                    (pivotY + ((currentBounds.top * closed) - pivotY) / scale).roundToInt(),
                    (pivotX + ((currentBounds.right + (width - currentBounds.right) * open) - pivotX) / scale).roundToInt(),
                    (pivotY + ((currentBounds.bottom + (height - currentBounds.bottom) * open) - pivotY) / scale).roundToInt(),
                )
            }
        }
    }

    private fun Rect.coordinates() = intArrayOf(left, top, right, bottom)

    companion object {
        fun from(arguments: Bundle?): GridAnchor? {
            val card = arguments?.getString("grid-card") ?: return null
            val viewport = arguments.getIntArray("grid-viewport").rect() ?: return null
            val bounds = arguments.getIntArray("grid-bounds").rect() ?: return null
            return GridAnchor(arguments.getInt("grid-source"), card, viewport, bounds,
                arguments.getFloat("grid-touch-x", .5f), arguments.getFloat("grid-touch-y", .5f))
        }

        private fun IntArray?.rect() = this?.takeIf { it.size == 4 }?.let { Rect(it[0], it[1], it[2], it[3]) }
    }
}
