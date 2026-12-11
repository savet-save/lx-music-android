package cn.toside.music.nativeapp.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import cn.toside.music.nativeapp.R
import cn.toside.music.nativeapp.data.AppPreferences
import cn.toside.music.nativeapp.data.CacheMaintenance
import cn.toside.music.nativeapp.data.PlaylistCredentials
import cn.toside.music.nativeapp.karaoke.MdxParameters
import cn.toside.music.nativeapp.karaoke.MdxSeparation
import cn.toside.music.nativeapp.player.PlaybackService
import cn.toside.music.nativeapp.source.OnlineSourceImport
import cn.toside.music.nativeapp.source.UserSourceEntry
import cn.toside.music.nativeapp.source.UserSourceCatalog
import cn.toside.music.nativeapp.source.UserSourceLibrary
import cn.toside.music.nativeapp.source.UserSourceUpdate
import cn.toside.music.nativeapp.sync.BackgroundSyncState
import cn.toside.music.nativeapp.update.NativeReleases
import cn.toside.music.nativeapp.utils.DiagnosticLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class SettingsActions(
    val importLocal: () -> Unit,
    val sourceActions: (View, UserSourceEntry, () -> Unit) -> Unit,
    val desktopLyrics: () -> Unit,
    val setDesktopLyricsEnabled: (Boolean) -> Unit = {},
    val syncState: () -> BackgroundSyncState = { BackgroundSyncState() },
    val connectSync: (String, String) -> Unit = { _, _ -> },
    val disconnectSync: () -> Unit = {},
    val chooseSync: (Long, String) -> Boolean = { _, _ -> false },
    val exportLogs: () -> Unit = {},
    val sourceUpdate: () -> UserSourceUpdate? = { null },
    val dismissSourceUpdate: () -> Unit = {},
    val playbackContent: (LxStyles) -> View? = { null },
)

/** Desktop category sidebar on wide windows, mobile category tabs on narrow windows. */
internal class SettingsPage(
    private val activity: Activity,
    parentScope: CoroutineScope,
    private val player: () -> PlaybackService?,
    private val actions: SettingsActions,
    private val layout: AdaptiveLayout,
    state: Bundle? = null,
    private val onClose: () -> Unit = {},
    private val refresh: () -> Unit,
) {
    private val preferences = AppPreferences(activity)
    private var palette = UiPalette(activity, NativeThemes(activity).active())
    private val icons = Typeface.createFromAsset(activity.assets, "fonts/icomoon.ttf")
    private var styles = LxStyles(activity, palette, icons)
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private var pageJob: Job? = null
    private var importJob: Job? = null
    private val cacheOperations = Mutex()
    private var current = state?.getString("category")?.takeIf { id -> categories.any { it.first == id } } ?: "basic"
    private var sourceUrl = state?.getString("source-url").orEmpty()
    private val positions = categories.associate { it.first to (state?.getInt("scroll-${it.first}") ?: 0) }.toMutableMap()
    private val tabs = mutableMapOf<String, TextView>()
    private var tabStrip: HorizontalScrollView? = null
    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private var sourceStatus: TextView? = null
    private var sourceList: LinearLayout? = null
    private var sourceNotice: LinearLayout? = null
    private var sourceInput: EditText? = null
    private var importButton: TextView? = null
    private var localImport: View? = null
    private var progress: ProgressBar? = null
    private var sourceMessage: String? = null
    private val choicePopup = PlatformPopup("settings-choice")
    private var section: AutoCloseable? = null
    private var syncSection: SyncSettingsSection? = null
    private var syncAddress = state?.getString("sync-address")

    init {
        NativeUpdateNotice.restore(activity)
        scope.launch { NativeUpdateNotice.release.collect { updateVersionNotice() } }
    }

    private fun updateVersionNotice() {
        @Suppress("DEPRECATION") val version = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
        val release = NativeUpdateNotice.release.value
        val available = release != null && NativeReleases.compare(release.version, version) > 0 && preferences.string("version.ignored", "") != release.version
        tabs["about"]?.text = text(R.string.settings_about) + if (available) " •" else ""
    }

    internal val backgroundColor get() = palette.surface
    internal fun close() { choicePopup.dismiss(); section?.close(); scope.cancel() }
    internal fun dismissPopups() { choicePopup.dismiss() }
    internal fun cancelImport() { importJob?.cancel() }
    internal fun renderSyncState(value: BackgroundSyncState) {
        syncSection?.render(value)
        tabs["sync"]?.text = text(R.string.ui_727036c7fc2a) + if (value.conflict != null) " •" else ""
    }
    internal fun selectCategory(id: String) { if (categories.any { it.first == id }) select(id) }
    internal fun refreshDesktopLyricEnabled(enabled: Boolean) {
        content.findViewWithTag<Switch>("desktop-lyrics-enabled")?.isChecked = enabled
    }
    internal fun refreshPlayback() {
        if (current != "playback") return
        if (!scroll.isLayoutRequested) positions[current] = scroll.scrollY
        render()
    }
    internal fun applyTheme(): View {
        if (::scroll.isInitialized) positions[current] = scroll.scrollY
        sourceInput?.let { sourceUrl = it.text.toString() }
        syncSection?.let { syncAddress = it.addressDraft() }
        palette = UiPalette(activity, NativeThemes(activity).active())
        styles = LxStyles(activity, palette, icons)
        return createContent()
    }

    internal fun saveState() = Bundle().apply {
        putString("category", current); putString("source-url", sourceInput?.text?.toString() ?: sourceUrl)
        putString("sync-address", syncSection?.addressDraft() ?: syncAddress)
        categories.forEach { putInt("scroll-${it.first}", if (it.first == current && ::scroll.isInitialized) scroll.scrollY else positions[it.first] ?: 0) }
    }

    // Measure the same real Views offscreen to cover phone, tablet and split-screen dimensions.
    internal fun createContent(): View {
        tabs.clear(); tabStrip = null
        val root = column().apply { tag = "settings-root"; setBackgroundColor(palette.surface) }
        val header = LinearLayout(activity).apply { tag = "settings-header"; gravity = Gravity.CENTER_VERTICAL; isBaselineAligned = false; setPadding(dp(4), dp(4), dp(12), dp(4)) }
        header.addView(styles.backButton { onClose() }, LinearLayout.LayoutParams(dp(48), dp(48)))
        header.addView(label(text(R.string.settings_title), 21f).apply { tag = "settings-title"; includeFontPadding = false; gravity = Gravity.CENTER_VERTICAL; setTypeface(null, Typeface.BOLD) }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(header); divider(root)
        val body = LinearLayout(activity).apply { orientation = if (layout.expanded) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }
        val nav = LinearLayout(activity).apply {
            tag = if (layout.expanded) "settings-sidebar" else "settings-tabs"
            orientation = if (layout.expanded) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(8), dp(8), dp(8)); setBackgroundColor(styles.panel)
        }
        categories.forEach { (id, title) ->
            val tab = label(text(title), 14f).apply {
                tag = "settings-category-$id"; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14)); minHeight = dp(48)
                isFocusable = true; setOnClickListener { select(id) }
            }
            tabs[id] = tab
            nav.addView(tab, LinearLayout.LayoutParams(if (layout.expanded) -1 else -2, -2).apply { bottomMargin = if (layout.expanded) dp(4) else 0 })
        }
        if (layout.expanded) {
            body.addView(ScrollView(activity).apply { isFillViewport = true; isVerticalScrollBarEnabled = false; addView(nav) }, LinearLayout.LayoutParams(dp(if (layout.widthDp >= 840) 208 else 168), -1))
            body.addView(View(activity).apply { setBackgroundColor(palette.divider) }, LinearLayout.LayoutParams(dp(1), -1))
        } else body.addView(HorizontalScrollView(activity).apply {
            tabStrip = this; isHorizontalScrollBarEnabled = false; addView(nav)
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> centerSelectedCategory(animate = false) }
        }, LinearLayout.LayoutParams(-1, -2))
        content = column().apply { setPadding(dp(if (layout.expanded) 28 else 20), dp(12), dp(if (layout.expanded) 28 else 20), dp(32)) }
        scroll = ScrollView(activity).apply {
            tag = "settings-content"; isFillViewport = true
            addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        body.addView(scroll, if (layout.expanded) LinearLayout.LayoutParams(0, -1, 1f) else LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f)); render()
        palette.textStyle(root)
        return root
    }

    private fun select(id: String) {
        if (id == current) { centerSelectedCategory(animate = true); return }
        positions[current] = scroll.scrollY
        sourceInput?.let { sourceUrl = it.text.toString() }
        current = id; render()
    }
    private fun render() {
        choicePopup.dismiss()
        syncSection?.let { syncAddress = it.addressDraft() }
        section?.close(); section = null; syncSection = null
        pageJob?.cancel(); content.removeAllViews()
        sourceInput = null; sourceStatus = null; sourceList = null; sourceNotice = null; progress = null; importButton = null; localImport = null
        tabs.forEach { (id, tab) ->
            tab.isSelected = id == current; tab.setTextColor(if (tab.isSelected) palette.primary else palette.foreground)
            tab.background = styles.touch(if (tab.isSelected) styles.selected else Color.TRANSPARENT)
            tab.setTypeface(null, if (tab.isSelected) Typeface.BOLD else Typeface.NORMAL)
        }
        if (current != "about") heading(text(categories.first { it.first == current }.second))
        when (current) {
            "basic" -> basic()
            "playback" -> playback()
            "vocal-separation" -> vocalSeparation()
            "desktop-lyrics" -> desktopLyrics()
            "list" -> lists()
            "sources" -> sources()
            "theme" -> themes()
            "cache" -> cache()
            "sync" -> { syncSection = SyncSettingsSection(activity, scope, content, styles, palette, actions, syncAddress); section = syncSection }
            "about" -> { section = AboutPage(activity, scope, content, styles, palette, ::updateVersionNotice) }
            "diagnostics" -> diagnostics()
        }
        renderSyncState(actions.syncState()); updateVersionNotice()
        val selected = current
        val target = scroll
        target.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(view: View, left: Int, top: Int, right: Int, bottom: Int, oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int) {
                target.removeOnLayoutChangeListener(this)
                if (current == selected && scroll === target) target.scrollTo(0, positions[selected] ?: 0)
            }
        })
        tabs[current]?.post { centerSelectedCategory(animate = true) }
    }

    private fun centerSelectedCategory(animate: Boolean) {
        val strip = tabStrip ?: return
        val tab = tabs[current] ?: return
        val viewport = strip.width - strip.paddingLeft - strip.paddingRight
        if (viewport <= 0 || tab.width <= 0) return
        val maxScroll = ((strip.getChildAt(0)?.width ?: 0) - viewport).coerceAtLeast(0)
        val target = (tab.left + (tab.width - viewport) / 2).coerceIn(0, maxScroll)
        if (animate) strip.smoothScrollTo(target, 0) else strip.scrollTo(target, 0)
    }

    private fun basic() {
        note(text(R.string.settings_apply_hint))
        choice(R.string.interface_language, "common.langId", arrayOf(text(R.string.language_system), "简体中文", "繁體中文", "English"), arrayOf("", "zh-CN", "zh-TW", "en"), "")
        choice(R.string.ui_6089721beb10, "common.fontScale", arrayOf("80%", "90%", "100%", "110%", "120%", "130%", "150%"), arrayOf("0.8", "0.9", "1.0", "1.1", "1.2", "1.3", "1.5"), "1.0")
        choice(R.string.comments_image_limit, "common.commentImageMaxSize", arrayOf("1 MiB", "2 MiB", "4 MiB", "8 MiB", "16 MiB", "32 MiB"), arrayOf("1", "2", "4", "8", "16", "32"), "16")
        note(text(R.string.comments_image_limit_hint))
        toggle(R.string.settings_confirm_metered_downloads, AppPreferences.CONFIRM_METERED_DOWNLOADS, true,
            R.string.settings_confirm_metered_downloads_hint)
        toggle(R.string.ui_11c5a044b748, "common.showBackBtn")
        toggle(R.string.ui_c9edbe7646fb, "common.showExitBtn", true)
        choice(R.string.ui_d715550e650d, "common.drawerLayoutPosition", arrayOf(text(R.string.ui_6a24b14f33c7), text(R.string.ui_1cf1d4d0b24b)), arrayOf("left", "right"), "left")
        toggle(R.string.home_page_swipe, "common.homePageScroll", true)
        toggle(R.string.settings_predictive_back, AppPreferences.PREDICTIVE_BACK, true, R.string.settings_predictive_back_hint)
        toggle(R.string.reserve_status_bar, "common.alwaysKeepStatusbarHeight")
        toggle(R.string.ui_e3b61ed71904, "common.allowProgressBarSeek", true)
        toggle(R.string.ui_d7295a6e9a5a, "common.autoHidePlayBar")
        choice(R.string.ui_729baeb8ad16, "common.shareType", arrayOf(text(R.string.ui_13a1c63fb5dc), text(R.string.ui_ae788c9d4b50)), arrayOf("system", "clipboard"), "system")
        choice(R.string.ui_b23ed4004e18, "common.sourceNameType", arrayOf(text(R.string.ui_7bc846cd34a3), text(R.string.ui_23fbf53da512)), arrayOf("alias", "real"), "alias")
    }
    private fun playback() {
        val qualities = listOf("128k", "320k", "flac", "flac24bit")
        val playerPreferences = activity.getSharedPreferences("player", Activity.MODE_PRIVATE)
        lateinit var row: LinearLayout
        row = action(text(R.string.ui_599818eb56df), downloadQualityLabel(playerPreferences.getString("quality", "128k") ?: "128k")) {
            choicePopup.show(row, qualities, qualities.map(::downloadQualityLabel), playerPreferences.getString("quality", "128k") ?: "128k", palette) { value ->
                playerPreferences.edit().putString("quality", value).apply()
                ((row.getChildAt(0) as LinearLayout).getChildAt(1) as TextView).text = downloadQualityLabel(value)
            }
        }
        row.tag = "settings-playback-quality"
        toggle(R.string.settings_auto_lower_quality, "player.autoLowerQuality", true)
        toggle(R.string.settings_prefetch_next_track, AppPreferences.PREFETCH_NEXT_TRACK, true,
            description = R.string.settings_prefetch_next_track_description)
        player()?.let { service ->
            content.addView(equalizerSettingsContent(activity, styles, palette, layout, service), LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(12)
                bottomMargin = dp(12)
            })
        }
        actions.playbackContent(styles)?.let { content.addView(it) }
        action(text(R.string.ui_486b54a7b0af), click = actions.desktopLyrics)
        toggle(R.string.ui_8a47499c40e0, "player.startupAutoPlay")
        toggle(R.string.ui_d6320dc2f6f6, "player.startupPushPlayDetailScreen")
        toggle(R.string.ui_5da5740ba417, "player.isSavePlayTime", true)
        toggle(R.string.ui_4a79cf8d0791, "player.recordHistory", true)
        toggle(R.string.ui_1a232faf3bfe, "player.autoSwitchSource", true)
        toggle(R.string.ui_4affe217c432, "player.isAutoCleanPlayedList")
        toggle(R.string.ui_2f9d06b47ed2, "player.isHandleAudioFocus", true)
        toggle(R.string.ui_ff6ed64098b9, "player.isEnableAudioOffload")
        toggle(R.string.ui_46749ca81e12, "player.isShowNotificationImage", true)
        toggle(R.string.ui_d5b0714beafd, "player.isShowBluetoothLyric")
        toggle(R.string.ui_7a36a9f3c4ab, "player.isShowBluetoothFullLyric")
    }

    private fun desktopLyrics() {
        val settings = DesktopLyricSettings(activity)
        fun refreshLyrics() { player()?.refreshLyricPreferences() }

        switchRow(R.string.ui_fbd649d1c94d, "desktop-lyrics-enabled", settings.isActive).apply {
            setOnClickListener {
                actions.setDesktopLyricsEnabled(isChecked)
                isChecked = settings.isActive
            }
        }
        fun desktopToggle(title: Int, key: String, fallback: Boolean = false, description: Int? = null) {
            switchRow(title, "desktop-lyrics-$key", settings.bool(key, fallback), description)
                .setOnCheckedChangeListener { _, checked ->
                    settings.set(key, checked)
                    refreshLyrics()
                }
        }
        desktopToggle(R.string.ui_6de595beb4c0, "locked",
            description = if (Build.VERSION.SDK_INT >= 31) R.string.ui_ad6fb7bbb54d else null)
        desktopToggle(R.string.ui_1c3ff44df48b, "single")
        desktopToggle(R.string.ui_7459e7da0ad4, "animation", true)

        fun slider(title: Int, key: String, min: Int, max: Int, fallback: Int) {
            val name = text(title)
            val initial = settings.int(key, fallback).coerceIn(min, max)
            val valueLabel = label("$name：$initial").apply {
                setPadding(dp(4), dp(12), dp(4), 0)
            }
            content.addView(valueLabel)
            content.addView(SeekBar(activity).apply {
                contentDescription = name
                this.min = min
                this.max = max
                progress = initial
                thumbTintList = ColorStateList.valueOf(palette.primary)
                progressTintList = ColorStateList.valueOf(palette.primary)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                        valueLabel.text = "$name：$progress"
                        if (fromUser) {
                            settings.set(key, progress)
                            refreshLyrics()
                        }
                    }
                    override fun onStartTrackingTouch(bar: SeekBar) = Unit
                    override fun onStopTrackingTouch(bar: SeekBar) = Unit
                })
            }, LinearLayout.LayoutParams(-1, dp(48)))
        }
        slider(R.string.ui_f71561b5af0a, "font", 10, 40, 18)
        slider(R.string.ui_4b7334f3d8ae, "width", 20, 100, 90)
        slider(R.string.ui_eda53a9cf5c1, "lines", 1, 10, 5)
        slider(R.string.ui_04405e4a9ffd, "opacity", 10, 100, 100)

        fun desktopChoice(title: Int, key: String, labels: List<Int>, values: List<Int>, fallback: Int) {
            choiceRow(title, "desktop-lyrics-$key", labels.map(::text), values.map(Int::toString),
                { settings.int(key, fallback).takeIf { it in values }?.toString() ?: fallback.toString() }) { value ->
                settings.set(key, value.toInt())
                refreshLyrics()
            }
        }
        desktopChoice(R.string.ui_d1b14abbc00a, "align",
            listOf(R.string.ui_4cc3885c182e, R.string.ui_2bd74486069f, R.string.ui_331c711e0660),
            listOf(DesktopLyricSettings.DEFAULT_ALIGNMENT, 0, 2), DesktopLyricSettings.DEFAULT_ALIGNMENT)
        desktopChoice(R.string.ui_128f6e763147, "vertical",
            listOf(R.string.ui_6f2a4a02e60e, R.string.ui_4cc3885c182e, R.string.ui_3f049887991b), listOf(0, 1, 2), 0)
        val colors = listOf(Color.WHITE, DesktopLyricSettings.GREEN_COLOR, Color.CYAN, Color.RED, Color.BLACK, Color.YELLOW)
        val colorLabels = listOf(R.string.ui_f56e7eff58bf, R.string.ui_30c83dc25b12, R.string.ui_67035e6b7f82,
            R.string.ui_789f61dbfcc7, R.string.ui_ed7d2c54184b, R.string.ui_d451c07d739b)
        desktopChoice(R.string.ui_6f6364983f72, "unplayed", colorLabels, colors, Color.WHITE)
        desktopChoice(R.string.ui_5b4844acaf2f, "played", listOf(R.string.desktop_lyrics_follow_theme) + colorLabels,
            listOf(DesktopLyricSettings.FOLLOW_THEME_COLOR) + colors, DesktopLyricSettings.FOLLOW_THEME_COLOR)
        desktopChoice(R.string.ui_2b40dbdb39f9, "shadow", colorLabels, colors, Color.BLACK)
        note(text(R.string.ui_d874760c91f0))
        action(text(R.string.ui_8143c43db805)) {
            settings.resetPosition()
            refreshLyrics()
        }
    }

    private fun vocalSeparation() {
        note(text(R.string.mdx_settings_intro))
        val model = MdxSeparation(activity)
        val status = note(text(R.string.mdx_settings_checking)).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        lateinit var download: TextView
        var downloading = false
        download = styles.button(text(R.string.karaoke_model_download), primary = true) {
            if (downloading) return@button
            downloading = true
            download.isEnabled = false
            status.text = activity.getString(R.string.karaoke_model_downloading, 0)
            pageJob = scope.launch {
                try {
                    model.install { percent ->
                        status.post {
                            if (downloading) status.text = activity.getString(R.string.karaoke_model_downloading, percent)
                        }
                    }
                    status.setText(R.string.mdx_settings_installed)
                    download.visibility = View.GONE
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    status.setText(R.string.karaoke_model_download_error)
                    download.isEnabled = true
                } finally {
                    downloading = false
                }
            }
        }.apply {
            tag = "settings-mdx-download"
            visibility = View.GONE
        }
        content.addView(download, LinearLayout.LayoutParams(if (layout.expanded) -2 else -1, -2))
        pageJob = scope.launch {
            val installed = try {
                model.installedModel() != null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            status.setText(if (installed) R.string.mdx_settings_installed else R.string.mdx_settings_missing)
            download.visibility = if (installed) View.GONE else View.VISIBLE
        }

        toggle(R.string.mdx_settings_enabled, MdxParameters.ENABLED_KEY, true)
        note(text(R.string.mdx_settings_enabled_hint))
        section(text(R.string.mdx_settings_parameters))
        fun parameter(title: Int, key: String, values: List<Int>, default: Int, unit: Int, help: Int) {
            choice(title, key, values.map { activity.getString(unit, it) }.toTypedArray(),
                values.map(Int::toString).toTypedArray(), default.toString())
            note(text(help))
        }
        val defaults = MdxParameters.Default
        parameter(R.string.mdx_settings_strength, MdxParameters.STRENGTH_KEY, MdxParameters.strengths,
            defaults.strengthPercent, R.string.mdx_value_percent, R.string.mdx_settings_strength_hint)
        parameter(R.string.mdx_settings_overlap, MdxParameters.OVERLAP_KEY, MdxParameters.overlaps,
            defaults.overlapMs, R.string.mdx_value_millis, R.string.mdx_settings_overlap_hint)
        val threadCounts = MdxParameters.threadCounts
        val automatic = activity.getString(R.string.mdx_value_threads_auto, MdxParameters.availableThreads)
        choice(R.string.mdx_settings_threads, MdxParameters.THREADS_KEY,
            (listOf(automatic) + threadCounts.map { activity.getString(R.string.mdx_value_threads, it) }).toTypedArray(),
            (listOf(MdxParameters.AUTO_THREADS) + threadCounts.map(Int::toString)).toTypedArray(), MdxParameters.AUTO_THREADS)
        note(text(R.string.mdx_settings_threads_hint))
        note(text(R.string.mdx_settings_apply_hint))
    }

    private fun lists() {
        toggle(R.string.ui_0aec06d42251, "list.isClickPlayList")
        toggle(R.string.ui_c41fc8ebc9bb, "list.isShowSource", true)
        toggle(R.string.ui_1855017a0392, "list.isShowAlbumName")
        toggle(R.string.ui_5b5ca57648a2, "list.isShowInterval", true)
        toggle(R.string.ui_3b432f3fe1df, "list.isSaveScrollLocation", true)
        toggle(R.string.ui_9d379ca17d16, "search.isShowHistorySearch", true)
        toggle(R.string.ui_02eeee3c6016, "search.isShowHotSearch")
        choice(R.string.ui_0e32883df479, "list.addMusicLocationType", arrayOf(text(R.string.ui_6f2a4a02e60e), text(R.string.ui_3f049887991b)), arrayOf("top", "bottom"), "bottom")
        choice(R.string.ui_94cbb4dbf89e, "download.fileName", arrayOf(text(R.string.ui_7df84c1fad91), text(R.string.ui_5b43dcf6bbaa), text(R.string.ui_a01594f78908)), arrayOf("歌名 - 歌手", "歌手 - 歌名", "歌名"), "歌名 - 歌手")
    }

    private fun sources() {
        sourceNotice = column().apply { tag = "settings-source-update"; content.addView(this) }
        note(text(R.string.sources_fallback_hint))
        section(text(R.string.bili_settings))
        action(text(R.string.bili_login), text(R.string.bili_account_settings)) {
            activity.startActivity(android.content.Intent(activity,BilibiliLoginActivity::class.java))
        }.tag = "settings-bilibili-login"
        choice(R.string.bili_lyrics_mode, "bilibili.lyricsMode",
            arrayOf(text(R.string.bili_lyrics_subtitle), text(R.string.bili_lyrics_match)),
            arrayOf("subtitle", "match"), "match")
        note(text(R.string.bili_lyrics_mode_hint))
        section(text(R.string.settings_source_installed))
        sourceList = column().apply { tag = "settings-source-list"; content.addView(this) }
        section(text(R.string.settings_source_online))
        val fieldLabel = label(text(R.string.settings_source_url), 13f, palette.muted).also { content.addView(it) }
        sourceInput = EditText(activity).apply {
            id = View.generateViewId(); tag = "settings-source-url"; hint = "https://example.com/source.js"
            contentDescription = text(R.string.settings_source_url); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true); filters = arrayOf(InputFilter.LengthFilter(8192)); imeOptions = EditorInfo.IME_ACTION_GO; setText(sourceUrl)
            setTextColor(palette.foreground); setHintTextColor(palette.muted); textSize = 14f
            backgroundTintList = ColorStateList.valueOf(palette.primary); fieldLabel.labelFor = id
            setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_GO) { startImport(); true } else false }
            content.addView(this, LinearLayout.LayoutParams(-1, dp(56)))
        }
        note(text(R.string.settings_source_url_hint))
        importButton = styles.button(text(R.string.settings_source_online), true) { startImport() }.apply { tag = "settings-source-import" }
        content.addView(importButton, LinearLayout.LayoutParams(if (layout.expanded) -2 else -1, -2).apply { topMargin = dp(8) })
        progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true; indeterminateTintList = ColorStateList.valueOf(palette.primary) }
        content.addView(progress, LinearLayout.LayoutParams(-1, dp(4)).apply { topMargin = dp(12) })
        sourceStatus = note(sourceMessage.orEmpty()).apply { tag = "settings-source-status"; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        updateImportState()
        localImport = action(text(R.string.ui_3158c8d56b7b)) { if (importJob?.isActive != true) actions.importLocal() }.apply { tag = "settings-source-local-import" }
        updateImportState()
        refreshSources()
    }
    private fun startImport() {
        if (importJob?.isActive == true) return
        sourceUrl = sourceInput?.text?.toString() ?: return
        sourceMessage = text(R.string.settings_source_downloading)
        importJob = scope.launch {
            try {
                val service = checkNotNull(player()) { text(R.string.ui_7ca47a28e695) }
                val script = OnlineSourceImport(activity).download(sourceUrl)
                sourceMessage = text(R.string.settings_source_validating); updateImportState()
                service.importSource(script)
                sourceMessage = text(if (player()?.sourceCatalog()?.enabled?.contains(UserSourceLibrary.metadata(script).id) == true) R.string.settings_source_success else R.string.sources_import_disabled); sourceUrl = ""; sourceInput?.text?.clear(); refreshSources()
            } catch (e: CancellationException) { sourceMessage = null; throw e }
            catch (e: Exception) { sourceMessage = activity.getString(R.string.ui_03f6f90cdb7a, e.localizedMessage.orEmpty()) }
            finally { importJob = null; updateImportState() }
        }
        updateImportState()
    }
    private fun updateImportState() {
        val busy = importJob?.isActive == true
        sourceInput?.isEnabled = !busy
        importButton?.apply { isEnabled = !busy; alpha = if (busy) .6f else 1f; text = if (busy) text(R.string.settings_source_importing) else text(R.string.settings_source_online) }
        progress?.visibility = if (busy) View.VISIBLE else View.GONE
        sourceStatus?.apply { text = sourceMessage.orEmpty(); visibility = if (text.isEmpty()) View.GONE else View.VISIBLE }
        localImport?.apply { isEnabled = !busy; alpha = if (busy) .6f else 1f }
        sourceList?.let { list ->
            list.alpha = if (busy) .6f else 1f
            for (index in 0 until list.childCount) list.getChildAt(index).isEnabled = !busy
        }
    }
    internal fun refreshSources() {
        if (current != "sources") return
        sourceNotice?.let { notice ->
            notice.removeAllViews()
            actions.sourceUpdate()?.let { update ->
                notice.addView(label(activity.getString(R.string.ui_7894327145b0, update.name), color = palette.primary))
                notice.addView(noteView(update.log))
                update.url?.let { url -> action(text(R.string.ui_d74a71e7af34), parent = notice) {
                    runCatching { activity.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
                } }
                action(text(R.string.ui_3fd47edce45b), parent = notice) { actions.dismissSourceUpdate(); refreshSources() }
            }
        }
        val list = sourceList ?: return
        pageJob?.cancel()
        pageJob = scope.launch {
            try {
                val service = player() ?: return@launch
                val catalog = service.sourceCatalog(); list.removeAllViews()
                renderSourceRows(list, service, catalog)
                updateImportState()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { list.removeAllViews(); list.addView(noteView(activity.getString(R.string.ui_b0f9363c052f, e.localizedMessage.orEmpty()))) }
        }
    }

    private fun renderSourceRows(list: LinearLayout, service: PlaybackService, catalog: UserSourceCatalog) {
        fun heading(value: String, tagName: String) {
            list.addView(label(value, 15f, palette.primary).apply {
                tag = tagName; isAccessibilityHeading = true; setPadding(0, dp(18), 0, dp(10))
            })
        }
        fun change(action: suspend () -> Unit) {
            if (importJob?.isActive == true) return
            scope.launch {
                try { action(); refresh(); refreshSources() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { sourceMessage = e.localizedMessage; updateImportState(); refreshSources() }
            }
        }
        fun entry(entry: UserSourceEntry, position: Int?) {
            val active = position != null
            val details = listOf(
                if (position == 0) text(R.string.settings_selected) else if (active) text(R.string.sources_enabled) else text(R.string.sources_disabled),
                position?.let { activity.getString(R.string.sources_priority, it + 1) }.orEmpty(), entry.version, entry.author,
            ).filter { it.isNotBlank() }.joinToString(" · ")
            lateinit var row: LinearLayout
            row = action(entry.name, details, list) { if (importJob?.isActive != true) actions.sourceActions(row, entry, ::refreshSources) }
            row.tag = "source-row-${entry.id}"
            row.removeViewAt(row.childCount - 1)
            if (active) {
                listOf(-1 to "↑", 1 to "↓").forEach { (delta, glyph) ->
                    row.addView(label(glyph, 22f, palette.muted).apply {
                        tag = "source-move-${entry.id}-$delta"; gravity = Gravity.CENTER
                        contentDescription = text(if (delta < 0) R.string.sources_move_up else R.string.sources_move_down)
                        background = styles.touch(); isFocusable = true
                        isEnabled = if (delta < 0) position!! > 0 else position!! < catalog.enabled.size - 1
                        alpha = if (isEnabled) 1f else .25f
                        setOnClickListener { change { service.moveSource(entry.id, delta) } }
                    }, LinearLayout.LayoutParams(dp(40), dp(48)))
                }
            }
            @Suppress("UseSwitchCompatOrMaterialCode")
            val toggle = Switch(activity).apply {
                tag = "source-enabled-${entry.id}"; contentDescription = entry.name
                isChecked = active; isEnabled = active || catalog.enabled.size < UserSourceLibrary.MAX_ENABLED
                thumbTintList = ColorStateList.valueOf(if (active) palette.primary else palette.muted)
                minHeight = dp(48)
                setOnCheckedChangeListener { _, checked -> change { service.setSourceEnabled(entry.id, checked) } }
            }
            row.addView(toggle, LinearLayout.LayoutParams(dp(52), dp(48)))
            val description = if (UserSourceLibrary(activity).isBilibili(entry.id)) text(R.string.bili_source_description) else entry.description
            if (description.isNotBlank()) list.addView(noteView(description))
        }
        heading(activity.getString(R.string.sources_enabled_count, catalog.enabled.size), "sources-enabled-heading")
        if (catalog.enabled.isEmpty()) list.addView(noteView(text(R.string.sources_none_enabled)))
        catalog.enabledEntries.forEachIndexed { index, source -> entry(source, index) }
        heading(text(R.string.sources_disabled), "sources-disabled-heading")
        if (catalog.enabled.size == UserSourceLibrary.MAX_ENABLED) list.addView(noteView(text(R.string.sources_limit)))
        if (catalog.disabledEntries.isEmpty()) list.addView(noteView(text(R.string.sources_none_disabled)))
        catalog.disabledEntries.forEach { entry(it, null) }
    }

    private fun themes() {
        note(text(R.string.ui_8874d3825cf1))
        toggle(R.string.ui_c7970c3d538e, "common.isAutoTheme"); toggle(R.string.ui_76a0950acd56, "theme.hideBgDark")
        toggle(R.string.ui_7c0f1e4ec56f, "theme.dynamicBg"); toggle(R.string.ui_490573c22811, "theme.fontShadow")
        section(text(R.string.ui_788db1cfec2a))
        val themes = NativeThemes(activity)
        themes.all().forEach { theme ->
            action(themes.name(theme), if (theme.id == preferences.string("theme.id", "green")) text(R.string.settings_selected) else "") {
                preferences.set("common.isAutoTheme", false)
                preferences.set("theme.id", theme.id); preferences.set(if (theme.dark) "theme.darkId" else "theme.lightId", theme.id)
                positions[current] = scroll.scrollY; render()
            }.apply {
                tag = "settings-theme-${theme.id}"
                addView(View(activity).apply { background = styles.shape(theme.primary, 12) }, 0, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(12) })
            }
        }
        note(text(R.string.settings_apply_hint))
    }
    private fun cache() {
        val cache = CacheMaintenance(activity)
        val status = noteView(text(R.string.ui_3ea7896aff54)).apply { tag = "settings-cache-usage" }
        fun size(bytes: Long) = Formatter.formatShortFileSize(activity, bytes)
        suspend fun updateSize() {
            val audio = cache.audioUsage()
            val mediaUsage = activity.getString(R.string.ui_31b0dd704fee, size(audio.playbackBytes), size(audio.karaokeBytes),
                size(cache.resourceBytes()), size(cache.lyricBytes()))
            val updateUsage = activity.getString(R.string.update_cache_usage, size(cache.updateBytes()))
            status.text = "$mediaUsage\n$updateUsage"
        }
        fun updateAfter(block: suspend () -> Unit) {
            scope.launch {
                try { cacheOperations.withLock { block(); updateSize() } }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { status.text = activity.getString(R.string.ui_ca88f243ff2a, e.localizedMessage.orEmpty()) }
            }
        }
        choice(R.string.ui_0269e7020043, "player.cacheSize",
            arrayOf(text(R.string.ui_363b6afc345c), "128 MB", "512 MB", "1 GB", "2 GB", "4 GB", "8 GB"),
            arrayOf("0", "128", "512", "1024", "2048", "4096", "8192"), "1024") { updateAfter(cache::updateAudioLimit) }
        content.addView(status)
        pageJob = scope.launch {
            try { cacheOperations.withLock { updateSize() } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { status.text = e.localizedMessage }
        }
        fun clear(title: Int, block: suspend () -> Unit) = action(text(title)) { updateAfter(block) }
        clear(R.string.ui_12ccb655405b, cache::clearResources)
        clear(R.string.ui_26cc8d0af3e5) {
            player()?.stopPrefetchForCacheClear()
            cache.clearPlayback()
        }.tag = "settings-clear-playback-cache"
        clear(R.string.karaoke_cache_clear, cache::clearKaraoke).tag = "settings-clear-karaoke-cache"
        clear(R.string.ui_a84c68e6881a) { cache.clearLyrics(); refresh() }
        action(text(R.string.update_cache_clear)) {
            AlertDialog.Builder(activity)
                .setTitle(R.string.update_cache_clear)
                .setMessage(R.string.update_cache_clear_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.update_cache_clear) { _, _ -> updateAfter(cache::clearUpdates) }
                .show()
        }.tag = "settings-clear-update-cache"
        val matches = note(activity.getString(R.string.matching_cache_count, player()?.matchingCacheCount ?: 0))
        action(text(R.string.matching_cache_clear)) { player()?.clearMatchingCache(); matches.text = activity.getString(R.string.matching_cache_count, player()?.matchingCacheCount ?: 0) }
        action(text(R.string.ui_e4272bc9fe9f)) { scope.launch {
            try { withContext(Dispatchers.IO) { PlaylistCredentials(activity).clear() }; status.text = text(R.string.ui_2619b193e7ef) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { status.text = activity.getString(R.string.ui_2ff467120772, e.localizedMessage.orEmpty()) }
        } }
    }

    private fun diagnostics() {
        listOf(R.string.ui_c7520af426a5 to DiagnosticLog.SYNC, R.string.ui_8a57b342c746 to DiagnosticLog.SOURCE).forEach { (title, key) ->
            switchRow(title, "settings-$key", preferences.bool(key))
                .setOnCheckedChangeListener { _, value -> preferences.set(key, value) }
        }

        val log = DiagnosticLog(activity)
        val entries = label("", 13f).apply {
            tag = "diagnostics-content"
            background = styles.shape(styles.panel, radius = 12, border = palette.divider)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            minHeight = dp(96)
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextIsSelectable(true)
        }
        fun refreshEntries(clear: Boolean = false) {
            pageJob?.cancel()
            pageJob = scope.launch {
                if (clear) log.clear()
                val value = log.read()
                val empty = value.isBlank()
                entries.setTextColor(if (empty) palette.muted else palette.foreground)
                entries.text = if (empty) text(R.string.ui_10fafbeaa7fd) else value
            }
        }

        val buttons = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            addView(styles.button(text(R.string.ui_76420433f22d), primary = true, click = actions.exportLogs).apply {
                tag = "diagnostics-export"
                background = styles.touch(styles.actionColor, radius = 8)
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addView(styles.button(text(R.string.ui_1ef3de06b32e)) { refreshEntries(clear = true) }.apply {
                tag = "diagnostics-clear"
                setTextColor(styles.actionColor)
                background = styles.touch(palette.surface, radius = 8, border = palette.divider)
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        content.addView(buttons, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        content.addView(entries, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        refreshEntries()
    }

    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun label(value: String, size: Float = 15f, color: Int = palette.foreground) = TextView(activity).apply { text = value; textSize = size; setTextColor(color) }
    private fun heading(value: String) { content.addView(label(value, 22f, palette.primary).apply { setTypeface(null, Typeface.BOLD); setPadding(0, dp(12), 0, dp(20)); isAccessibilityHeading = true }) }
    private fun section(value: String) { content.addView(label(value, 15f, palette.primary).apply { setTypeface(null, Typeface.BOLD); setPadding(0, dp(24), 0, dp(12)); isAccessibilityHeading = true }) }
    private fun noteView(value: String) = label(value, 13f, palette.muted).apply { setPadding(0, dp(4), 0, dp(16)); setLineSpacing(dp(3).toFloat(), 1f) }
    private fun note(value: String) = noteView(value).also { content.addView(it) }
    private fun divider(parent: LinearLayout) { parent.addView(View(activity).apply { setBackgroundColor(palette.divider) }, LinearLayout.LayoutParams(-1, dp(1))) }
    private fun action(title: String, value: String = "", parent: LinearLayout = content, click: () -> Unit): LinearLayout {
        val row = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(64); setPadding(dp(4), dp(12), dp(4), dp(12))
            background = styles.touch(); isFocusable = true; setOnClickListener { click() }
        }
        val labels = column().apply { addView(label(title)); if (value.isNotBlank()) addView(label(value, 12f, palette.muted).apply { setPadding(0, dp(6), 0, 0) }) }
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(label("›", 22f, palette.muted).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(32), -2))
        parent.addView(row, LinearLayout.LayoutParams(-1, -2)); divider(parent)
        return row
    }
    private fun toggle(title: Int, key: String, fallback: Boolean = false, description: Int? = null) {
        switchRow(title, "settings-$key", preferences.bool(key, fallback), description)
            .setOnCheckedChangeListener { _, checked -> preferences.set(key, checked); refresh() }
    }
    private fun switchRow(title: Int, switchTag: String, checked: Boolean, description: Int? = null): Switch {
        val row = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(64); setPadding(dp(4), dp(8), dp(4), dp(8)) }
        val labels = if (description == null) label(text(title)) else column().apply {
            addView(label(text(title)))
            addView(label(text(description), 12f, palette.muted).apply { setPadding(0, dp(6), 0, 0) })
        }
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(16) })
        @Suppress("UseSwitchCompatOrMaterialCode")
        val toggle = Switch(activity).apply {
            tag = switchTag; contentDescription = text(title); isChecked = checked
            thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(palette.primary, palette.muted))
            minHeight = dp(48)
        }
        row.addView(toggle); row.setOnClickListener { toggle.performClick() }
        content.addView(row, LinearLayout.LayoutParams(-1, -2)); divider(content)
        return toggle
    }
    private fun choice(title: Int, key: String, labels: Array<String>, values: Array<String>, fallback: String, onChanged: () -> Unit = {}) {
        choiceRow(title, "settings-$key", labels.toList(), values.toList(),
            { preferences.string(key, fallback).takeIf { it in values } ?: fallback }) { value ->
            preferences.set(key, value)
            refresh()
            onChanged()
        }
    }
    private fun choiceRow(
        title: Int,
        tag: String,
        labels: List<String>,
        values: List<String>,
        selected: () -> String,
        onChanged: (String) -> Unit,
    ) {
        lateinit var row: LinearLayout
        row = action(text(title), labels[values.indexOf(selected()).coerceAtLeast(0)]) {
            choicePopup.show(row, values, labels, selected(), palette) { value ->
                ((row.getChildAt(0) as LinearLayout).getChildAt(1) as TextView).text = labels[values.indexOf(value)]
                onChanged(value)
            }
        }
        row.tag = tag
    }
    private fun text(id: Int) = activity.getString(id)
    private fun dp(value: Int) = styles.dp(value)
    companion object {
        private val categories = listOf("basic" to R.string.settings_basic, "playback" to R.string.settings_playback,
            "vocal-separation" to R.string.mdx_settings_title,
            "sources" to R.string.settings_sources, "list" to R.string.ui_6e34875b6fe3, "theme" to R.string.ui_788db1cfec2a,
            "cache" to R.string.ui_e3ca04a9cb13, "sync" to R.string.ui_727036c7fc2a, "about" to R.string.settings_about,
            "desktop-lyrics" to R.string.ui_486b54a7b0af, "diagnostics" to R.string.ui_bb1d19b85634)
        internal val recreationKeys = setOf("common.drawerLayoutPosition", "common.fontScale", "common.langId", "common.alwaysKeepStatusbarHeight")
        internal val themeKeys = setOf("theme.id", "theme.darkId", "theme.lightId", "common.isAutoTheme", "theme.hideBgDark", "theme.dynamicBg", "theme.fontShadow")
    }
}
