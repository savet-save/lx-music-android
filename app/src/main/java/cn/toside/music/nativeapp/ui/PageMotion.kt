package cn.toside.music.nativeapp.ui

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.animation.AnimationUtils
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentTransaction
import androidx.navigation.NavOptions
import cn.toside.music.nativeapp.R
import cn.toside.music.nativeapp.data.AppPreferences

internal object PageMotion {
    fun options(grid: Boolean = false) = NavOptions.Builder()
        .setEnterAnim(if (grid) R.animator.grid_page_enter else R.animator.page_enter)
        .setExitAnim(if (grid) R.animator.grid_page_hold else R.animator.page_hold)
        .setPopEnterAnim(if (grid) R.animator.grid_page_hold else R.animator.page_hold)
        .setPopExitAnim(if (grid) R.animator.grid_page_exit else R.animator.page_exit)

    fun apply(transaction: FragmentTransaction): FragmentTransaction = transaction.setCustomAnimations(
        R.animator.page_enter, R.animator.page_hold, R.animator.page_hold, R.animator.page_exit)

    fun fadeIn(view: View) {
        view.animate().cancel()
        if (!ValueAnimator.areAnimatorsEnabled()) {
            view.alpha = 1f
            return
        }
        view.alpha = 0f
        view.animate().alpha(1f)
            .setDuration(view.resources.getInteger(R.integer.page_transition_duration).toLong())
            .setInterpolator(easing(view.context)).start()
    }

    fun reset(view: View) {
        view.alpha = 1f
        view.scaleX = 1f
        view.scaleY = 1f
        view.clipBounds = null
    }

    fun easing(context: Context) = AnimationUtils.loadInterpolator(context, android.R.interpolator.fast_out_slow_in)
}

abstract class PageFragment : Fragment() {
    override fun onResume() {
        super.onResume()
        view?.let(PageMotion::reset)
    }
}

/** Activity destinations share the same motion while retaining their window and result contracts. */
abstract class PageActivity : FragmentActivity() {
    private val committedBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = finish()
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, committedBack)
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, R.anim.page_window_enter, R.anim.page_window_hold)
            overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, R.anim.page_window_hold, R.anim.page_window_exit)
        } else {
            overridePendingTransition(R.anim.page_window_enter, R.anim.page_window_hold)
        }
    }

    override fun onResume() {
        super.onResume()
        committedBack.isEnabled = !AppPreferences(this).predictiveBack
    }

    @Suppress("DEPRECATION")
    override fun finish() {
        super.finish()
        if (Build.VERSION.SDK_INT < 34) overridePendingTransition(R.anim.page_window_hold, R.anim.page_window_exit)
    }
}
