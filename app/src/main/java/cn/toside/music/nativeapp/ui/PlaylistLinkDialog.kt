package cn.toside.music.nativeapp.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.widget.doAfterTextChanged
import cn.toside.music.nativeapp.R

internal fun showPlaylistLinkDialog(
    activity: Activity,
    palette: UiPalette,
    styles: LxStyles,
    initial: String,
    submit: (String) -> Unit,
) {
    val title = activity.getString(R.string.ui_02a61399982d)
    val dialog = Dialog(activity).apply {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setTitle(title)
        setCanceledOnTouchOutside(true)
    }
    val accent = styles.actionColor
    val input = EditText(activity).apply {
        tag = "playlist-link-input"
        setHint(R.string.ui_fd2c0650c75b)
        setTextColor(palette.foreground)
        setHintTextColor(palette.muted)
        textSize = 15f
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        maxLines = 4
        minHeight = styles.dp(56)
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), styles.shape(styles.panel, radius = 8, border = accent))
            addState(intArrayOf(), styles.shape(styles.panel, radius = 8, border = palette.divider))
        }
        backgroundTintList = null
        setPaddingRelative(styles.dp(12), styles.dp(12), styles.dp(12), styles.dp(12))
        setText(initial)
        setSelection(text.length)
    }
    var submitted: String? = null
    val next = styles.button(activity.getString(R.string.ui_acfc4e74a650), primary = true) {
        val value = input.text.toString().trim()
        if (value.isNotEmpty()) {
            submitted = value
            dialog.dismiss()
        }
    }.apply {
        tag = "playlist-link-next"
        background = styles.touch(accent, radius = 8)
        setTextColor(palette.surface)
    }
    fun updateNext(enabled: Boolean) {
        next.isEnabled = enabled
        next.alpha = if (enabled) 1f else .5f
    }
    updateNext(initial.isNotBlank())
    input.doAfterTextChanged { updateNext(!it.isNullOrBlank()) }

    val panel = ScrollView(activity).apply {
        tag = "playlist-link-dialog"
        background = styles.shape(palette.surface, radius = 12, border = palette.divider)
        clipToOutline = true
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(styles.dp(18), styles.dp(16), styles.dp(18), styles.dp(14))
            addView(styles.label(title, 20f).apply {
                setTypeface(null, Typeface.BOLD)
                maxLines = Int.MAX_VALUE
                ellipsize = null
                isAccessibilityHeading = true
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(input, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = styles.dp(14) })
            addView(styles.label(activity.getString(R.string.playlist_link_source_hint), 13f, palette.muted).apply {
                maxLines = Int.MAX_VALUE
                ellipsize = null
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = styles.dp(8) })
            addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.END
                addView(styles.button(activity.getString(R.string.ui_2cd0f3be8738), click = dialog::dismiss).apply {
                    tag = "playlist-link-cancel"
                    setTextColor(palette.foreground)
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = styles.dp(8) })
                addView(next, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = styles.dp(14) })
        })
    }
    dialog.setContentView(panel)
    dialog.setOnDismissListener { submitted?.let(submit) }
    dialog.window?.apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        @Suppress("DEPRECATION")
        setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
    }
    dialog.show()
    val availableWidth = activity.window.decorView.width.takeIf { it > 0 }
        ?: styles.dp(activity.resources.configuration.screenWidthDp)
    val width = (availableWidth - styles.dp(32)).coerceIn(1, styles.dp(360))
    dialog.window?.setLayout(width, WRAP_CONTENT)
}
