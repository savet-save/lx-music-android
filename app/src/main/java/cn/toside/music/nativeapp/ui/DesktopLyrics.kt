package cn.toside.music.nativeapp.ui

import cn.toside.music.nativeapp.R
import cn.toside.music.nativeapp.lyrics.LrcParser
import cn.toside.music.nativeapp.player.LyricOffsets
import cn.toside.music.nativeapp.player.LyricTiming
import cn.toside.music.nativeapp.player.PlayerLyrics
import cn.toside.music.nativeapp.player.PlayerSettings
import cn.toside.music.nativeapp.player.PlayerState

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.provider.Settings
import android.os.Build
import android.hardware.input.InputManager
import android.text.Layout
import android.text.TextUtils
import android.text.method.SingleLineTransformationMethod
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

internal class DesktopLyricSettings(private val context: Context, name: String = "desktop-lyrics") {
    private val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    fun bool(key: String, fallback: Boolean = false) = preferences.getBoolean(key, fallback)
    fun int(key: String, fallback: Int) = preferences.getInt(key, fallback)
    fun set(key: String, value: Boolean) { preferences.edit().putBoolean(key, value).apply() }
    fun set(key: String, value: Int) { preferences.edit().putInt(key, value).apply() }
    var enabled: Boolean
        get() = bool("enabled")
        set(value) = set("enabled", value)
    val hasPermission: Boolean get() = Settings.canDrawOverlays(context)
    val isActive: Boolean get() = enabled && hasPermission

    fun resetPosition() { preferences.edit().remove("x").putInt("y", 0).apply() }

    companion object {
        const val DEFAULT_ALIGNMENT = 1
    }
}

/** Attached to playback rather than an Activity, so lyric rendering continues after leaving the app. */
internal class DesktopLyrics(private val context: Context, private val playbackPosition: () -> Int) : AutoCloseable {
    private val settings = DesktopLyricSettings(context)
    private val playerSettings = PlayerSettings(context)
    private val offsets = LyricOffsets(context)
    private val manager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var view: LyricTextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var renderedKey = ""
    private var dragging = false

    @SuppressLint("ClickableViewAccessibility")
    fun render(state: PlayerState, lyrics: PlayerLyrics) {
        val song = state.song
        if (song == null || !settings.isActive) { close(); return }
        val metrics = context.resources.displayMetrics
        val width = (metrics.widthPixels * settings.int("width", 90).coerceIn(20, 100) / 100).coerceAtLeast(1)
        val defaultX = (metrics.widthPixels - width) / 2
        val target = view ?: LyricTextView(context).also { label ->
            view = label; label.contentDescription = context.getString(R.string.ui_37e60fc85ddb)
            label.setPadding(12, 8, 12, 8)
            label.marqueeRepeatLimit = -1
            label.setOnClickListener { context.startActivity(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("open-player", true)) }
            var startX = 0f; var startY = 0f; var x = 0; var y = 0; var moved = false
            label.setOnTouchListener { _, event ->
                val layout = params ?: return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { dragging = true; startX = event.rawX; startY = event.rawY; x = layout.x; y = layout.y; moved = false; true }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - startX; val dy = event.rawY - startY
                        if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > 8) moved = true
                        layout.x = (x + dx.toInt()).coerceIn(0, (metrics.widthPixels - layout.width).coerceAtLeast(0))
                        layout.y = (y + dy.toInt()).coerceIn(0, (metrics.heightPixels - label.height).coerceAtLeast(0))
                        runCatching { manager.updateViewLayout(label, layout) }; true
                    }
                    MotionEvent.ACTION_UP -> {
                        dragging = false
                        if (moved) { settings.set("x", layout.x); settings.set("y", layout.y) } else label.performClick()
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> { dragging = false; settings.set("x", layout.x); settings.set("y", layout.y); true }
                    else -> false
                }
            }
        }
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
            (if (settings.bool("locked")) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0)
        val layout = params ?: WindowManager.LayoutParams(width, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                x = settings.int("x", defaultX); y = settings.int("y", metrics.heightPixels / 3)
            }
        layout.width = width; layout.flags = flags
        val opacity = settings.int("opacity", 100).coerceIn(10, 100) / 100f
        // Android 12+ checks window alpha, not the TextView's alpha, for cross-app touch pass-through.
        layout.alpha = if (settings.bool("locked") && Build.VERSION.SDK_INT >= 31)
            minOf(opacity, context.getSystemService(InputManager::class.java)?.maximumObscuringOpacityForTouch ?: 0.8f) else opacity
        if (!dragging) {
            layout.x = settings.int("x", defaultX).coerceIn(0, (metrics.widthPixels - width).coerceAtLeast(0))
            layout.y = settings.int("y", layout.y).coerceIn(0, (metrics.heightPixels - target.height.coerceAtLeast(48)).coerceAtLeast(0))
        }
        target.textSize = settings.int("font", 18).coerceIn(10, 40).toFloat()
        val single = settings.bool("single")
        if (single != (target.ellipsize == TextUtils.TruncateAt.MARQUEE)) {
            target.setSingleLine(single)
            target.isSelected = single
            target.ellipsize = if (single) TextUtils.TruncateAt.MARQUEE else null
        }
        val maxLines = if (single) 1 else settings.int("lines", 5).coerceIn(1, 10)
        if (target.maxLines != maxLines) target.maxLines = maxLines
        target.setShadowLayer(3f, 1f, 1f, settings.int("shadow", Color.BLACK))
        val unplayed = settings.int("unplayed", Color.WHITE); val played = settings.int("played", Color.rgb(7, 197, 86))
        target.setTextColor(played)
        val offset = offsets.get(song)
        val position = LyricTiming.lyricPosition(state.position.toLong(), offset)
        val index = LrcParser.indexAt(lyrics.lines, position)
        val line = lyrics.lines.getOrNull(index)
        val key = "${lyrics.key}:$index"
        val lineChanged = key != renderedKey
        if (line == null || lyrics.key != "${song.source}:${song.id}") {
            target.showPlain("${song.title} · ${song.artist}", restart = lineChanged)
        } else {
            val livePosition = if (state.playing && !state.preparing) {
                { LyricTiming.lyricPosition(playbackPosition().toLong(), offset) }
            } else null
            target.showTimed(line, playerSettings, position, unplayed, played, livePosition, restart = lineChanged)
        }
        val horizontal = when (settings.int("align", DesktopLyricSettings.DEFAULT_ALIGNMENT)) {
            0 -> Gravity.LEFT
            2 -> Gravity.RIGHT
            else -> Gravity.CENTER_HORIZONTAL
        }
        // Start overflowing text at its leading edge, whichever alignment is used for shorter lines.
        val overflowing = single && Layout.getDesiredWidth(
            SingleLineTransformationMethod.getInstance().getTransformation(target.text, target), target.paint
        ) > width - target.compoundPaddingLeft - target.compoundPaddingRight
        target.gravity = (if (overflowing) Gravity.START else horizontal) or
            when (settings.int("vertical", 0)) { 1 -> Gravity.CENTER_VERTICAL; 2 -> Gravity.BOTTOM; else -> Gravity.TOP }
        if (lineChanged && settings.bool("animation", true)) { target.alpha = 0.4f; target.animate().alpha(1f).setDuration(180).start() }
        renderedKey = key
        try {
            if (params == null) { manager.addView(target, layout); params = layout } else manager.updateViewLayout(target, layout)
        } catch (_: RuntimeException) { close() }
    }

    override fun close() {
        view?.let { label -> label.animate().cancel(); runCatching { manager.removeView(label) } }
        view = null; params = null; renderedKey = ""; dragging = false
    }
}

internal fun desktopLyricSettingsContent(
    activity: Activity,
    popup: PlatformPopup,
    setEnabled: (Boolean) -> Unit,
    refresh: () -> Unit,
): View {
    val settings = DesktopLyricSettings(activity)
    val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 12, 24, 12) }
    content.addView(CheckBox(activity).apply {
        tag = "desktop-lyrics-enabled"
        text = activity.getString(R.string.ui_fbd649d1c94d)
        isChecked = settings.isActive
        setOnClickListener {
            setEnabled(isChecked)
            isChecked = settings.isActive
        }
    })
    fun toggle(label: String, key: String, fallback: Boolean = false) {
        content.addView(CheckBox(activity).apply {
            text = label; contentDescription = label; isChecked = settings.bool(key, fallback)
            setOnCheckedChangeListener { _, value ->
                settings.set(key, value)
                refresh()
            }
        })
    }
    toggle(activity.getString(R.string.ui_6de595beb4c0), "locked")
    if (Build.VERSION.SDK_INT >= 31) content.addView(TextView(activity).apply { text = activity.getString(R.string.ui_ad6fb7bbb54d) })
    toggle(activity.getString(R.string.ui_1c3ff44df48b), "single"); toggle(activity.getString(R.string.ui_7459e7da0ad4), "animation", true)
    fun slider(title: String, key: String, min: Int, max: Int, fallback: Int) {
        val label = TextView(activity).apply { text = "$title：${settings.int(key, fallback)}" }
        content.addView(label)
        content.addView(SeekBar(activity).apply {
            this.min = min; this.max = max; progress = settings.int(key, fallback).coerceIn(min, max); contentDescription = title
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, user: Boolean) {
                    label.text = "$title：$value"; if (user) { settings.set(key, value); refresh() }
                }
                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            })
        })
    }
    slider(activity.getString(R.string.ui_f71561b5af0a), "font", 10, 40, 18); slider(activity.getString(R.string.ui_4b7334f3d8ae), "width", 20, 100, 90)
    slider(activity.getString(R.string.ui_eda53a9cf5c1), "lines", 1, 10, 5); slider(activity.getString(R.string.ui_04405e4a9ffd), "opacity", 10, 100, 100)
    fun choices(title: String, key: String, labels: Array<String>, values: IntArray) {
        content.addView(Button(activity).apply {
            text = title
            setOnClickListener {
                val ids = values.map(Int::toString)
                popup.show(this, ids, labels.toList(), settings.int(key, values.first()).toString(), UiPalette(activity, NativeThemes(activity).active())) { value ->
                    settings.set(key, value.toInt()); refresh()
                }
            }
        })
    }
    choices(
        activity.getString(R.string.ui_d1b14abbc00a), "align",
        arrayOf(activity.getString(R.string.ui_4cc3885c182e), activity.getString(R.string.ui_2bd74486069f),
            activity.getString(R.string.ui_331c711e0660)),
        intArrayOf(DesktopLyricSettings.DEFAULT_ALIGNMENT, 0, 2),
    )
    choices(activity.getString(R.string.ui_128f6e763147), "vertical", arrayOf(activity.getString(R.string.ui_6f2a4a02e60e), activity.getString(R.string.ui_4cc3885c182e), activity.getString(R.string.ui_3f049887991b)), intArrayOf(0, 1, 2))
    val labels = arrayOf(activity.getString(R.string.ui_f56e7eff58bf), activity.getString(R.string.ui_30c83dc25b12), activity.getString(R.string.ui_67035e6b7f82), activity.getString(R.string.ui_789f61dbfcc7), activity.getString(R.string.ui_ed7d2c54184b), activity.getString(R.string.ui_d451c07d739b))
    val colors = intArrayOf(Color.WHITE, Color.rgb(7, 197, 86), Color.CYAN, Color.RED, Color.BLACK, Color.YELLOW)
    choices(activity.getString(R.string.ui_6f6364983f72), "unplayed", labels, colors); choices(activity.getString(R.string.ui_5b4844acaf2f), "played", labels, colors); choices(activity.getString(R.string.ui_2b40dbdb39f9), "shadow", labels, colors)
    content.addView(TextView(activity).apply { text = activity.getString(R.string.ui_d874760c91f0) })
    content.addView(Button(activity).apply {
        text = activity.getString(R.string.ui_8143c43db805)
        setOnClickListener { settings.resetPosition(); refresh() }
    })
    return content
}
