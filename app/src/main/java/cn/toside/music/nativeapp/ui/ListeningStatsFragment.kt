package cn.toside.music.nativeapp.ui

import android.app.AlertDialog
import android.app.DatePickerDialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import cn.toside.music.nativeapp.R
import cn.toside.music.nativeapp.data.AppPreferences
import cn.toside.music.nativeapp.data.ListeningBucket
import cn.toside.music.nativeapp.data.ListeningPeriod
import cn.toside.music.nativeapp.data.ListeningStats
import cn.toside.music.nativeapp.data.ListeningSummary
import cn.toside.music.nativeapp.utils.StoreHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class ListeningStatsFragment : PageFragment() {
    private data class Selection(val period: ListeningPeriod, val date: LocalDate)

    private val selection = MutableStateFlow(Selection(ListeningPeriod.MONTH, LocalDate.now()))
    private val host get() = requireActivity() as MainActivity
    private val stats get() = ListeningStats.get(requireContext())
    private lateinit var palette: UiPalette
    private lateinit var styles: LxStyles
    private var results: LinearLayout? = null
    private var scroll: ScrollView? = null
    private var summary: ListeningSummary? = null
    private var loadFailed = false
    private var scrollPosition = 0
    private var dialog: android.app.Dialog? = null
    private var menu: PopupMenu? = null
    private val themeListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in SettingsPage.themeKeys) (activity as? MainActivity)?.refreshSettingsAppearance(recreate = false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState?.containsKey("date") == true) {
            selection.value = Selection(ListeningPeriod.valueOf(savedInstanceState.getString("period")!!),
                LocalDate.ofEpochDay(savedInstanceState.getLong("date")))
            scrollPosition = savedInstanceState.getInt("scroll")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("period", selection.value.period.name)
        outState.putLong("date", selection.value.date.toEpochDay())
        outState.putInt("scroll", scroll?.scrollY ?: scrollPosition)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        FrameLayout(requireContext()).apply { isFocusableInTouchMode = true }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        view.requestFocus()
        applyTheme()
        StoreHelper.getSP().registerOnSharedPreferenceChangeListener(themeListener)
        val repository = stats
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(selection, repository.changes) { selected, _ -> selected }.collectLatest { selected ->
                    try {
                        val data = repository.summary(selected.period, selected.date, ZoneId.systemDefault())
                        if (summary != data || loadFailed) {
                            loadFailed = false
                            summary = data
                            renderResults()
                            restoreScroll()
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        showLoadError()
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        StoreHelper.getSP().unregisterOnSharedPreferenceChangeListener(themeListener)
        dialog?.dismiss(); dialog = null
        menu?.dismiss(); menu = null
        scrollPosition = scroll?.scrollY ?: scrollPosition
        results = null
        scroll = null
        super.onDestroyView()
    }

    internal fun applyTheme() {
        val root = view as? FrameLayout ?: return
        val position = scroll?.scrollY ?: scrollPosition
        val appearance = host.listeningStatsAppearance()
        palette = appearance.first
        styles = appearance.second
        root.setBackgroundColor(palette.surface)
        root.removeAllViews()
        root.addView(buildPage(), FrameLayout.LayoutParams(-1, -1, Gravity.CENTER_HORIZONTAL))
        scrollPosition = position
        renderResults()
        restoreScroll()
    }

    private fun dp(value: Int) = styles.dp(value)
    private fun column() = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(requireContext()).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun bold(value: CharSequence, size: Float = 18f) = styles.label(value, size).apply {
        setTypeface(null, Typeface.BOLD)
    }
    private fun LinearLayout.weight(view: View, margin: Int = 0) {
        addView(view, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(margin) })
    }
    private fun LinearLayout.divider() {
        addView(View(context).apply { setBackgroundColor(palette.divider) }, LinearLayout.LayoutParams(-1, dp(1)))
    }

    private fun buildPage(): View = column().apply {
        val header = row().apply {
            addView(styles.backButton { host.navigationController().popBackStack() }, LinearLayout.LayoutParams(dp(48), dp(52)))
            weight(bold(getString(R.string.listening_stats_title), 22f))
            val more = styles.icon(59680, getString(R.string.listening_stats_options)) { }
            more.setOnClickListener { showOptions(more) }
            addView(more, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        addView(header)
        val body = column().apply {
            setPadding(dp(16), dp(10), dp(16), dp(24))
            val selected = selection.value
            addView(periodSelector(selected))
            addView(dateSelector(selected))
            results = column().also { addView(it, LinearLayout.LayoutParams(-1, -2)) }
        }
        val width = resources.configuration.screenWidthDp
        scroll = ScrollView(context).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(FrameLayout(context).apply {
                addView(body, FrameLayout.LayoutParams(if (width > 840) dp(680) else -1, -2, Gravity.CENTER_HORIZONTAL))
            })
        }.also { addView(it, LinearLayout.LayoutParams(-1, 0, 1f)) }
    }

    private fun periodSelector(selected: Selection): View = row().apply {
        background = styles.shape(palette.surface, 10, palette.primary)
        clipToOutline = true
        val onPrimary = if (ColorUtils.calculateContrast(Color.BLACK, palette.primary or Color.BLACK) >= 4.5)
            Color.BLACK else Color.WHITE
        ListeningPeriod.entries.forEach { period ->
            val active = period == selected.period
            val title = getString(when (period) {
                ListeningPeriod.DAY -> R.string.listening_stats_day
                ListeningPeriod.MONTH -> R.string.listening_stats_month
                ListeningPeriod.YEAR -> R.string.listening_stats_year
            })
            addView(styles.label(title, 15f, if (active) onPrimary else palette.foreground).apply {
                gravity = Gravity.CENTER
                background = styles.touch(if (active) palette.primary else Color.TRANSPARENT, 0)
                isSelected = active
                isFocusable = true
                setOnClickListener { select(selected.copy(period = period)) }
            }, LinearLayout.LayoutParams(0, dp(44), 1f))
        }
    }

    private fun dateSelector(selected: Selection): View = row().apply {
        val first = selected.period.start(selected.date)
        val next = selected.period.shift(first, 1)
        val previous = selected.period.shift(first, -1)
        val pattern = getString(when (selected.period) {
            ListeningPeriod.DAY -> R.string.listening_stats_date_day
            ListeningPeriod.MONTH -> R.string.listening_stats_date_month
            ListeningPeriod.YEAR -> R.string.listening_stats_date_year
        })
        addView(dateArrow(R.string.listening_stats_previous, false, previous >= earliestDate) { select(selected.copy(date = previous)) })
        weight(bold(first.format(formatter(pattern)), 17f).apply {
            gravity = Gravity.CENTER
            background = styles.touch()
            minHeight = dp(48)
            isFocusable = true
            setOnClickListener { pickDate(selected) }
        })
        addView(dateArrow(R.string.listening_stats_next, true, next <= LocalDate.now()) { select(selected.copy(date = next)) })
    }

    private fun dateArrow(label: Int, forward: Boolean, enabled: Boolean, click: () -> Unit) =
        styles.icon(59664, getString(label), 20f, click).apply {
            scaleX = if (forward) -1f else 1f
            isEnabled = enabled
            setTextColor(if (enabled) palette.primary else palette.faint)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(52))
        }

    private fun formatter(pattern: String): DateTimeFormatter =
        DateTimeFormatter.ofPattern(pattern, resources.configuration.locales[0])

    private fun pickDate(current: Selection) {
        val date = current.date
        val picker = DatePickerDialog(requireContext(), { _, year, month, day ->
            select(current.copy(date = LocalDate.of(year, month + 1, day)))
        }, date.year, date.monthValue - 1, date.dayOfMonth)
        picker.datePicker.maxDate = System.currentTimeMillis()
        picker.datePicker.minDate = earliestDate.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        picker.show()
        picker.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(palette.primary)
        dialog = picker
    }

    private fun select(next: Selection) {
        val date = next.date.coerceIn(earliestDate, LocalDate.now())
        val selected = next.copy(date = date)
        if (selection.value == selected) return
        selection.value = selected
        summary = null
        loadFailed = false
        scrollPosition = 0
        scroll?.scrollTo(0, 0)
        applyTheme()
    }

    private fun restoreScroll() {
        if (summary == null || scrollPosition == 0) return
        val target = scroll ?: return
        val position = scrollPosition
        scrollPosition = 0
        target.post { if (scroll === target) target.scrollTo(0, position) }
    }

    private fun renderResults() {
        val content = results ?: return
        content.removeAllViews()
        val data = summary
        if (data == null) {
            if (loadFailed) content.message(R.string.listening_stats_unavailable)
            else content.addView(LoadingSkeleton(requireContext(), palette, LoadingSkeleton.Kind.STATS).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                contentDescription = getString(R.string.listening_stats_loading)
            }, LinearLayout.LayoutParams(-1, dp(368)))
            return
        }
        val average = if (selection.value.period == ListeningPeriod.DAY) R.string.listening_stats_track_average
            else R.string.listening_stats_daily_average
        content.addView(row().apply {
            weight(metric(R.string.listening_stats_total, data.totalMillis))
            weight(metric(average, data.averageMillis), margin = 10)
        })
        if (data.totalMillis == 0L) {
            content.message(if (AppPreferences(requireContext()).recordHistory) R.string.listening_stats_empty
                else R.string.listening_stats_recording_off)
            return
        }
        content.heading(R.string.listening_stats_trend)
        if (data.trend.size <= 7) showBarRows(content, data.trend) else showScrollableChart(content, data.trend)
        content.heading(R.string.listening_stats_tracks)
        if (data.tracks.isEmpty()) content.message(R.string.listening_stats_no_tracks)
        data.tracks.forEachIndexed { index, track ->
            val plays = resources.getQuantityString(R.plurals.listening_stats_plays, track.plays, track.plays)
            content.addView(rank(index, track.title, track.artist, plays))
            if (index < data.tracks.lastIndex) content.divider()
        }
        content.heading(R.string.listening_stats_artists)
        if (data.artists.isEmpty()) content.message(R.string.listening_stats_no_artists)
        data.artists.forEachIndexed { index, artist ->
            content.addView(rank(index, artist.name, "", duration(artist.millis)))
            if (index < data.artists.lastIndex) content.divider()
        }
    }

    private fun metric(label: Int, millis: Long) = column().apply {
        background = styles.shape(styles.selected, 10)
        setPadding(dp(12), dp(12), dp(12), dp(12))
        addView(styles.label(getString(label), 13f, palette.muted).apply { maxLines = 2 })
        addView(bold(duration(millis), 19f).apply {
            maxLines = 3
            setPadding(0, dp(4), 0, 0)
        })
    }

    private fun LinearLayout.heading(title: Int) {
        addView(bold(getString(title), 18f).apply { setPadding(0, dp(18), 0, dp(8)) })
    }
    private fun LinearLayout.message(text: Int) {
        addView(styles.label(getString(text), 14f, palette.muted).apply {
            maxLines = Int.MAX_VALUE
            setPadding(0, dp(12), 0, dp(12))
        })
    }
    private fun showLoadError() {
        summary = null
        loadFailed = true
        renderResults()
    }

    private fun duration(millis: Long): String {
        val minutes = millis / 60_000
        return when {
            minutes >= 60 -> getString(R.string.listening_stats_duration_hours, minutes / 60, minutes % 60)
            minutes > 0 -> getString(R.string.listening_stats_duration_minutes, minutes)
            millis > 0 -> getString(R.string.listening_stats_duration_seconds, (millis / 1_000).coerceAtLeast(1))
            else -> getString(R.string.listening_stats_duration_minutes, 0)
        }
    }

    private fun bucketName(bucket: ListeningBucket): String = bucket.start.format(formatter(when (selection.value.period) {
        ListeningPeriod.DAY -> "HH:mm"
        ListeningPeriod.MONTH -> getString(R.string.listening_stats_bucket_day)
        ListeningPeriod.YEAR -> getString(R.string.listening_stats_bucket_month)
    }))

    private fun showBarRows(content: LinearLayout, buckets: List<ListeningBucket>) {
        val peak = buckets.maxOfOrNull { it.millis }?.coerceAtLeast(1) ?: 1
        buckets.forEach { bucket ->
            val ratio = (bucket.millis.toDouble() / peak).toFloat()
            content.addView(row().apply {
                val name = styles.label(bucketName(bucket), 13f, palette.muted)
                addView(name, LinearLayout.LayoutParams(dp(72), -2))
                val bar = LinearLayout(context).apply {
                    weightSum = 1f
                    if (ratio > 0f) addView(View(context).apply { background = styles.shape(palette.primary, 3) },
                        LinearLayout.LayoutParams(0, dp(13), ratio))
                }
                weight(bar)
                addView(styles.label(duration(bucket.millis), 13f).apply {
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    maxLines = 2
                    setPadding(dp(8), 0, 0, 0)
                }, LinearLayout.LayoutParams(dp(100), -2))
            }, LinearLayout.LayoutParams(-1, dp(32)))
        }
    }

    private fun showScrollableChart(content: LinearLayout, buckets: List<ListeningBucket>) {
        val peak = buckets.maxOf { it.millis }.coerceAtLeast(1)
        val bars = row().apply {
            buckets.forEach { bucket ->
                val filled = (56 * bucket.millis.toDouble() / peak).toInt().coerceAtLeast(if (bucket.millis == 0L) 0 else 2)
                val label = bucketName(bucket)
                val detail = getString(R.string.listening_stats_bucket_detail, label, duration(bucket.millis))
                addView(column().apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    contentDescription = detail
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    tooltipText = detail
                    addView(FrameLayout(context).apply {
                        addView(View(context).apply { background = styles.shape(palette.primary, 3) },
                            FrameLayout.LayoutParams(dp(16), dp(filled), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
                    }, LinearLayout.LayoutParams(-1, dp(56)))
                    addView(styles.label(label, 11f, palette.muted).apply {
                        gravity = Gravity.CENTER
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, LinearLayout.LayoutParams(-1, dp(24)))
                }, LinearLayout.LayoutParams(dp(55), -2))
            }
        }
        content.addView(HorizontalScrollView(requireContext()).apply { addView(bars) })
    }

    private fun rank(index: Int, title: String, subtitle: String, value: String): View = row().apply {
        minimumHeight = dp(if (subtitle.isBlank()) 42 else 50)
        addView(bold((index + 1).toString(), 14f).apply {
            gravity = Gravity.CENTER
            background = styles.shape(styles.selected, 20)
        }, LinearLayout.LayoutParams(dp(27), dp(27)))
        weight(column().apply {
            addView(bold(title, 15f))
            if (subtitle.isNotBlank()) addView(styles.label(subtitle, 12f, palette.muted))
        }, margin = 10)
        addView(styles.label(value, 13f).apply { setPadding(dp(8), 0, 0, 0) })
    }

    private fun showOptions(anchor: View) {
        menu?.dismiss()
        menu = PopupMenu(requireContext(), anchor).also { popup ->
            popup.menu.add(R.string.listening_stats_clear).setOnMenuItemClickListener {
                confirmClear()
                true
            }
            popup.show()
        }
    }

    private fun confirmClear() {
        val repository = stats
        dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.listening_stats_clear)
            .setMessage(R.string.listening_stats_clear_confirm)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    try { repository.clear() }
                    catch (error: CancellationException) { throw error }
                    catch (_: Exception) { showLoadError() }
                }
            }.show().also { it.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(palette.primary) }
    }

    private companion object {
        val earliestDate: LocalDate = LocalDate.of(1900, 1, 1)
    }
}
