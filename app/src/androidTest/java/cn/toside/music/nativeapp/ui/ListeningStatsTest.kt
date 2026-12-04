package cn.toside.music.nativeapp.ui

import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.toside.music.nativeapp.R
import cn.toside.music.nativeapp.data.ListeningPeriod
import cn.toside.music.nativeapp.data.ListeningStats
import cn.toside.music.nativeapp.data.Song
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class ListeningStatsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun splitsPlaybackAtMidnightAndCountsAPlayOnceAcrossPeriods() = runBlocking {
        val stats = ListeningStats(instrumentation.targetContext, databaseName = null)
        val zone = ZoneId.of("Asia/Shanghai")
        val date = LocalDate.of(2025, 1, 2)
        val midnight = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val song = Song(1, Uri.EMPTY, "Fixture", "甲、乙", 200_000, "fixture")
        stats.record("round", song, midnight - 15_000, midnight, null)
        stats.record("round", song, midnight, midnight + 20_000, midnight + 15_000)
        withTimeout(5_000) { stats.changes.first { it == 2L } }

        val first = stats.summary(ListeningPeriod.DAY, date.minusDays(1), zone)
        val second = stats.summary(ListeningPeriod.DAY, date, zone)
        val month = stats.summary(ListeningPeriod.MONTH, date, zone)
        assertEquals(15_000L, first.totalMillis)
        assertEquals(15_000L, first.trend.last().millis)
        assertTrue(first.tracks.isEmpty())
        assertEquals(20_000L, second.averageMillis)
        assertEquals(20_000L, second.trend.first().millis)
        assertEquals(35_000L, month.totalMillis)
        assertEquals(35_000L / 31, month.averageMillis)
        assertEquals(1, month.tracks.single().plays)
        assertEquals(listOf(17_500L, 17_500L), month.artists.map { it.millis })
        stats.clear()
        assertEquals(0L, stats.summary(ListeningPeriod.YEAR, date, zone).totalMillis)
    }

    @Test fun changesAccentAndDarkSurfaceWhileStatsPageIsOpen() {
        val context = instrumentation.targetContext
        val preferences = context.getSharedPreferences("app-settings", 0)
        val previousTheme = preferences.getString("theme.id", null)
        val previousAuto = preferences.all["common.isAutoTheme"] as? Boolean
        preferences.edit().putString("theme.id", "green").putBoolean("common.isAutoTheme", false).commit()
        val activity = ForegroundTestActivities.start(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            instrumentation.runOnMainSync { activity.navigationController().navigate(R.id.listening_stats_page) }
            for (themeId in listOf("green", "blue", "black")) {
                instrumentation.runOnMainSync { preferences.edit().putString("theme.id", themeId).commit() }
                val expected = NativeThemes(context).all().first { it.id == themeId }
                await {
                    val view = activity.supportFragmentManager.findFragmentById(R.id.main_nav_host)
                        ?.childFragmentManager?.primaryNavigationFragment?.view ?: return@await false
                    val month = arrayListOf<View>()
                    view.findViewsWithText(month, activity.getString(R.string.listening_stats_month), View.FIND_VIEWS_WITH_TEXT)
                    val selected = month.filterIsInstance<TextView>().firstOrNull { it.isSelected }
                    val fill = (selected?.background as? RippleDrawable)?.getDrawable(0) as? GradientDrawable
                    val palette = UiPalette(activity, expected)
                    activity.listeningStatsAppearance().first.theme.id == themeId &&
                        (view.background as? ColorDrawable)?.color == palette.surface &&
                        fill?.color?.defaultColor == palette.primary
                }
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            preferences.edit().apply {
                if (previousTheme == null) remove("theme.id") else putString("theme.id", previousTheme)
                if (previousAuto == null) remove("common.isAutoTheme") else putBoolean("common.isAutoTheme", previousAuto)
            }.commit()
        }
    }

    private fun await(predicate: () -> Boolean) {
        repeat(100) {
            var ready = false
            instrumentation.runOnMainSync { ready = predicate() }
            if (ready) return
            SystemClock.sleep(50)
        }
        error("Listening stats did not apply the selected theme")
    }
}
