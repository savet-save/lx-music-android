package cn.toside.music.nativeapp.ui

import android.animation.ValueAnimator
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.Switch
import androidx.activity.BackEventCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.navigation.fragment.NavHostFragment
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import cn.toside.music.nativeapp.R
import cn.toside.music.nativeapp.data.AppPreferences
import cn.toside.music.nativeapp.data.Song
import cn.toside.music.nativeapp.online.OnlinePlaylist
import cn.toside.music.nativeapp.online.OnlineTagGroup
import cn.toside.music.nativeapp.online.PlaylistBrowseQuery
import cn.toside.music.nativeapp.online.PlaylistBrowserRepository
import cn.toside.music.nativeapp.online.SearchCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class PageMotionSystemBackTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun searchGridSystemBack() = verifyGrid(search = true)
    @Test fun browserGridSystemBack() = verifyGrid(search = false)

    private fun verifyGrid(search: Boolean) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("pageMotionSystemBack") == "true")
        val prefs = context.getSharedPreferences("app-settings", 0)
        val key = AppPreferences.PREDICTIVE_BACK
        val saved = prefs.all[key] as? Boolean
        check(prefs.edit().remove(key).commit())
        instrumentation.uiAutomation.adoptShellPermissionIdentity()
        var launched: MainActivity? = null
        try {
            val activity = ForegroundTestActivities.start(
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as MainActivity
            launched = activity
            val root = activity.window.decorView
            val source = if (search) R.id.music_page else R.id.playlist_browser
            val gridTag = if (search) "search-playlist-grid" else "playlist-grid"
            onMain {
                assertTrue("The emulator must enable Animator durations", ValueAnimator.areAnimatorsEnabled())
                assertTrue("Predictive back defaults to enabled", AppPreferences(activity).predictiveBack)
                configureFixture(activity, search)
                val host = activity.supportFragmentManager.findFragmentById(R.id.main_nav_host) as NavHostFragment
                host.childFragmentManager.addOnBackStackChangedListener(object : FragmentManager.OnBackStackChangedListener {
                    override fun onBackStackChanged() = Unit
                    override fun onBackStackChangeStarted(fragment: Fragment, pop: Boolean) {
                        if (pop) Log.i(TAG, "Fragment back started: ${fragment.javaClass.simpleName}")
                    }
                    override fun onBackStackChangeProgressed(backEvent: BackEventCompat) {
                        Log.i(TAG, "Fragment back progress=${backEvent.progress}, x=${backEvent.touchX}, edge=${backEvent.swipeEdge}")
                    }
                    override fun onBackStackChangeCancelled() { Log.i(TAG, "Fragment back cancelled") }
                })
            }
            waitFor("the source grid") { (root.findViewWithTag<PlaylistGrid>(gridTag)?.childCount ?: 0) >= 2 }

            var detail = openDetail(activity, source, gridTag)
            try {
                edgeGesture(activity, fromRight = !search) {
                    val early = movingFrame(activity, detail)
                    Log.i(TAG, "Enabled drag, first frame: $early")
                    moveTo(.68f)
                    hold()
                    waitFor("the detail to shrink further") {
                        frame(detail).scale < early.scale - .01f
                    }
                    val later = onMain { frame(detail) }
                    assertTrue("The clip must shrink as the gesture progresses", later.clipWidth < early.clipWidth)
                    Log.i(TAG, "Enabled drag, further progress: $later")
                    SystemClock.sleep(270)
                    finish(commit = false)
                }
            } catch (failure: AssertionError) {
                diagnoseSystemSwipe(activity)
                throw failure
            }
            waitFor("the same detail to recover after cancellation") { isRestored(activity, detail) }
            Log.i(TAG, "Cancelled gesture restored the detail: ${onMain { frame(detail) }}")
            SystemClock.sleep(400)

            edgeGesture(activity, fromRight = search) {
                Log.i(TAG, "Enabled confirmed drag: ${movingFrame(activity, detail)}")
                moveTo(.76f)
                SystemClock.sleep(250)
                finish(commit = true)
            }
            waitFor("the matching grid after confirmation") { onGrid(activity, source, gridTag) }
            Log.i(TAG, "Confirmed gesture returned to the matching grid")
            SystemClock.sleep(480)

            setPredictiveBack(activity, enabled = false)
            detail = openDetail(activity, source, gridTag)
            edgeGesture(activity, fromRight = !search) {
                moveTo(.66f)
                SystemClock.sleep(350)
                assertTrue("Turning off the switch must prevent the drag preview", onMain { isRestored(activity, detail) })
                Log.i(TAG, "Disabled drag left the detail unchanged: ${onMain { frame(detail) }}")
                finish(commit = false)
            }
            waitFor("the detail after cancelling with the switch off") { isRestored(activity, detail) }
            edgeGesture(activity, fromRight = search) {
                moveTo(.76f)
                SystemClock.sleep(300)
                assertTrue("The disabled gesture must wait for release", onMain { isRestored(activity, detail) })
                finish(commit = true)
            }
            waitFor("the original grid after confirming with the switch off") { onGrid(activity, source, gridTag) }

            setPredictiveBack(activity, enabled = true)
            detail = openDetail(activity, source, gridTag)
            edgeGesture(activity, fromRight = !search) {
                Log.i(TAG, "Re-enabled drag moved the detail again: ${movingFrame(activity, detail)}")
                moveTo(.76f)
                SystemClock.sleep(270)
                finish(commit = true)
            }
            waitFor("the original grid after re-enabling") { onGrid(activity, source, gridTag) }
            SystemClock.sleep(650)
        } finally {
            launched?.let { activity -> onMain { activity.finish() } }
            check(prefs.edit().apply { if (saved == null) remove(key) else putBoolean(key, saved) }.commit())
            instrumentation.uiAutomation.dropShellPermissionIdentity()
        }
    }

    private fun configureFixture(activity: MainActivity, search: Boolean) {
        fun playlists(source: String) = List(12) { index ->
            OnlinePlaylist("motion-$index", "", "歌单 ${index + 1}", "动画测试", source)
        }
        activity.onlinePlaylistSongs = { playlist, _ ->
            List(12) { index ->
                Song(index.toLong() + 1, Uri.EMPTY, "${playlist.name} · 歌曲 ${index + 1}", "动画测试", 180_000, playlist.source, "{}")
            }
        }
        if (search) {
            MainActivity::class.java.getDeclaredField("searchCatalog").apply { isAccessible = true }.set(
                activity, SearchCatalog(songSearch = { _, _, _ -> emptyList() }, playlistSearch = { source, _, _ -> playlists(source) }),
            )
            MainActivity::class.java.getDeclaredMethod("openSearchPage", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(activity, false)
            val input = MainActivity::class.java.getDeclaredField("search").apply { isAccessible = true }.get(activity) as EditText
            input.setText("歌单动画")
            activity.window.decorView.findViewWithTag<View>("search-tab-playlists").performClick()
        } else {
            activity.playlistBrowserRepository = object : PlaylistBrowserRepository {
                override suspend fun categories(source: String) = emptyList<OnlineTagGroup>()
                override suspend fun page(query: PlaylistBrowseQuery, page: Int) = if (page == 1) playlists(query.source) else emptyList()
            }
            MainActivity::class.java.getDeclaredMethod("showOnlinePlaylists").apply { isAccessible = true }.invoke(activity)
        }
    }

    private fun openDetail(activity: MainActivity, source: Int, gridTag: String): View {
        waitFor("the grid to be ready for the next tap") { onGrid(activity, source, gridTag) }
        SystemClock.sleep(270)
        val (x, y) = onMain {
            val card = activity.window.decorView.findViewWithTag<PlaylistGrid>(gridTag).getChildAt(1)
            val position = IntArray(2).also(card::getLocationOnScreen)
            (position[0] + card.width * .24f) to (position[1] + card.height * .38f)
        }
        val down = SystemClock.uptimeMillis()
        inject(down, MotionEvent.ACTION_DOWN, x, y)
        SystemClock.sleep(75)
        inject(down, MotionEvent.ACTION_UP, x, y)
        waitFor("the tapped playlist detail") {
            activity.navigationController().currentDestination?.id == R.id.playlist_songs &&
                activity.musicPageContent().isShown
        }
        val detail = onMain {
            val arguments = activity.navigationController().currentBackStackEntry?.arguments
            val anchor = requireNotNull(GridAnchor.from(arguments)) { "The grid must supply a transition anchor" }
            assertEquals(source, anchor.source)
            assertEquals(.24f, anchor.touchX, .08f)
            Log.i(TAG, "Tap at ($x, $y) with anchor $anchor")
            activity.musicPageContent().parent as View
        }
        waitFor("the opened detail to finish its transition") { isRestored(activity, detail) }
        SystemClock.sleep(450)
        return detail
    }

    private fun setPredictiveBack(activity: MainActivity, enabled: Boolean) {
        onMain { activity.openSettings() }
        waitFor("the settings page") { activity.settingsFragment()?.isResumed == true }
        onMain {
            val preference = activity.settingsFragment()!!.requireView()
                .findViewWithTag<Switch>("settings-${AppPreferences.PREDICTIVE_BACK}")
            assertEquals(!enabled, preference.isChecked)
            preference.requestRectangleOnScreen(android.graphics.Rect(0, 0, preference.width, preference.height))
        }
        SystemClock.sleep(360)
        onMain {
            val preference = activity.settingsFragment()!!.requireView()
                .findViewWithTag<Switch>("settings-${AppPreferences.PREDICTIVE_BACK}")
            preference.performClick()
            assertEquals(enabled, AppPreferences(activity).predictiveBack)
        }
        Log.i(TAG, "Set predictive back to $enabled without Activity recreation")
        SystemClock.sleep(600)
        onMain { activity.closeSettings() }
    }

    private data class Frame(val scale: Float, val alpha: Float, val clipWidth: Float)

    private fun frame(view: View) = Frame(view.scaleX, view.alpha, (view.clipBounds?.width() ?: view.width) * view.scaleX)

    private fun isRestored(activity: MainActivity, detail: View) =
        activity.navigationController().currentDestination?.id == R.id.playlist_songs &&
            detail.isShown && detail.scaleX == 1f && detail.scaleY == 1f && detail.alpha == 1f && detail.clipBounds == null

    private fun onGrid(activity: MainActivity, source: Int, tag: String) =
        activity.navigationController().currentDestination?.id == source &&
            activity.window.decorView.findViewWithTag<PlaylistGrid>(tag)?.let { it.isShown && it.childCount >= 2 } == true

    private fun movingFrame(activity: MainActivity, detail: View): Frame {
        try {
            waitFor("the live detail to respond to the system edge gesture") {
                val frame = frame(detail)
                activity.navigationController().currentDestination?.id == R.id.playlist_songs &&
                    detail.isAttachedToWindow && frame.scale < .99f && frame.alpha < .99f && detail.clipBounds != null
            }
        } catch (failure: AssertionError) {
            Log.i(TAG, "Timed-out frame: ${onMain { frame(detail) }}")
            val dump = instrumentation.uiAutomation.executeShellCommand(
                "dumpsys activity service com.android.systemui/.SystemUIService EdgeBackGestureHandler",
            )
            ParcelFileDescriptor.AutoCloseInputStream(dump).bufferedReader().useLines { lines ->
                lines.forEach { Log.i(TAG, it) }
            }
            throw failure
        }
        return onMain { frame(detail) }
    }

    private fun diagnoseSystemSwipe(activity: MainActivity) {
        val (width, height) = onMain { activity.window.decorView.let { it.width to it.height } }
        val output = instrumentation.uiAutomation.executeShellCommand("input touchscreen swipe 4 ${height / 2} ${width * 3 / 4} ${height / 2} 340")
        ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
        SystemClock.sleep(650)
        Log.i(TAG, "Shell swipe ended at destination ${onMain { activity.navigationController().currentDestination?.id }}")
    }

    private fun edgeGesture(activity: MainActivity, fromRight: Boolean, check: EdgeGesture.() -> Unit) {
        val (width, y) = onMain { activity.window.decorView.let { it.width.toFloat() to it.height * .51f } }
        val gesture = EdgeGesture(width, y, fromRight)
        try {
            gesture.moveTo(.43f)
            gesture.hold()
            gesture.check()
        } finally {
            if (!gesture.finished) gesture.finish(commit = false)
        }
    }

    private inner class EdgeGesture(private val width: Float, private val y: Float, fromRight: Boolean) {
        private val down = SystemClock.uptimeMillis()
        private val edge = if (fromRight) width - 12f else 12f
        private val direction = if (fromRight) -1 else 1
        private var distance = 0f
        var finished = false
            private set

        init {
            inject(down, MotionEvent.ACTION_DOWN, edge, y, sync = false)
            SystemClock.sleep(14)
            distance = width * .045f
            inject(down, MotionEvent.ACTION_MOVE, edge + distance * direction, y, sync = false)
        }

        fun moveTo(fraction: Float) {
            val end = width * fraction
            val start = distance
            for (step in 1..12) {
                SystemClock.sleep(20)
                distance = start + (end - start) * step / 12
                inject(down, MotionEvent.ACTION_MOVE, edge + distance * direction, y, sync = false)
            }
        }

        fun hold() {
            // Send a few updates at the plateau so a slow emulator renders its last position.
            repeat(4) {
                SystemClock.sleep(65)
                distance += 1f
                inject(down, MotionEvent.ACTION_MOVE, edge + distance * direction, y, sync = false)
            }
        }

        fun finish(commit: Boolean) {
            inject(down, if (commit) MotionEvent.ACTION_UP else MotionEvent.ACTION_CANCEL, edge + distance * direction, y)
            finished = true
        }
    }

    private fun inject(down: Long, action: Int, x: Float, y: Float, sync: Boolean = true) {
        val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
        val position = MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) 0f else 1f
            size = 1f
        }
        val event = requireNotNull(MotionEvent.obtain(
            down, SystemClock.uptimeMillis(), action, 1, arrayOf(pointer), arrayOf(position),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, Display.DEFAULT_DISPLAY, 0, MotionEvent.CLASSIFICATION_NONE,
        ))
        try {
            assertTrue("Android did not accept touch input $action at ($x, $y)", instrumentation.uiAutomation.injectInputEvent(event, sync))
        } finally { event.recycle() }
    }

    private fun waitFor(description: String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 4500
        do {
            if (onMain(predicate)) return
            SystemClock.sleep(35)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Timed out waiting for $description")
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }

    private companion object { const val TAG = "PageMotionVerification" }
}
