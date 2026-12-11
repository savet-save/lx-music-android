package cn.toside.music.nativeapp.ui

import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.SystemClock
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import android.widget.EditText
import android.widget.ListView
import android.widget.GridView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.Switch
import android.graphics.drawable.BitmapDrawable
import android.widget.TextView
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
import cn.toside.music.nativeapp.data.Playlists
import cn.toside.music.nativeapp.online.OnlinePlaylist
import cn.toside.music.nativeapp.online.OnlineTagGroup
import cn.toside.music.nativeapp.online.PlaylistBrowseQuery
import cn.toside.music.nativeapp.online.PlaylistBrowserRepository
import cn.toside.music.nativeapp.online.SearchCatalog
import cn.toside.music.nativeapp.online.SearchHistory
import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class SearchPageTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun field(activity: MainActivity, name: String): Any? = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)
    private fun set(activity: MainActivity, name: String, value: Any?) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
    private fun invoke(activity: MainActivity, name: String) = MainActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(activity)
    private fun open(activity: MainActivity) = MainActivity::class.java.getDeclaredMethod("openSearchPage", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(activity, false)
    private fun submit(activity: MainActivity, more: Boolean = false) = MainActivity::class.java.getDeclaredMethod("searchOnline", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(activity, more)
    private fun root(activity: MainActivity) = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
    private fun song(source: String, query: String) = Song(1, Uri.EMPTY, "$query · $source", "Artist", 60_000, source,
        JSONObject().put("source", source).put("songmid", "$source-song").put("types", org.json.JSONArray()).toString())
    private fun fixtureCatalog() = SearchCatalog(
        songSearch = { source, query, _ -> delay(10); listOf(song(source, query)) },
        playlistSearch = { source, query, _ -> delay(10); listOf(OnlinePlaylist("1", "", "$query · $source", "Author", source)) }
    )
    private inner class Fixture(catalog: SearchCatalog = fixtureCatalog(), overrides: Map<String, String> = emptyMap()) : AutoCloseable {
        private val preferences = instrumentation.targetContext.getSharedPreferences("app-settings", 0)
        private val keys = listOf("search.isShowHotSearch", "search.isShowHistorySearch", "theme.dynamicBg") + overrides.keys
        private val saved = keys.associateWith { preferences.all[it] }
        var activity: MainActivity
        init {
            preferences.edit().putBoolean("search.isShowHotSearch", false).putBoolean("search.isShowHistorySearch", false).putBoolean("theme.dynamicBg", false)
                .apply { overrides.forEach { (key, value) -> putString(key, value) } }.commit()
            activity = ForegroundTestActivities.start(Intent(instrumentation.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync { set(activity, "searchCatalog", catalog); open(activity) }
        }
        override fun close() {
            instrumentation.runOnMainSync { activity.finish() }
            preferences.edit().apply { saved.forEach { (key, value) -> when (value) {
                is Boolean -> putBoolean(key, value); is String -> putString(key, value); else -> remove(key)
            } } }.commit()
        }
    }
    private fun waitForSearch(activity: MainActivity) {
        repeat(100) {
            instrumentation.waitForIdleSync()
            if ((field(activity, "loadJob") as? Job)?.isActive != true) return
            SystemClock.sleep(50)
        }
        fail("Fixture search did not complete")
    }
    @Test
    fun playerDetailsTakeFocusFromRetainedSearch() = Fixture().use { fixture ->
        val activity = fixture.activity
        awaitUi("Playback service did not bind") { activity.settingsPlayer() != null }
        instrumentation.runOnMainSync {
            val search = field(activity, "search") as View
            assertTrue(search.requestFocus())
            invoke(activity, "showPlayerDetails")
        }
        awaitUi("Player details did not take focus from search") {
            val search = field(activity, "search") as View
            search.hasFocus() == false && activity.playerFragment()?.view?.hasFocus() == true
        }
        instrumentation.runOnMainSync {
            activity.closePlayerDetails()
            assertTrue((field(activity, "search") as View).requestFocus())
        }
    }
    private fun awaitUi(message: String = "Timed out waiting for search layout", check: () -> Boolean) {
        repeat(200) {
            var ready = false
            instrumentation.runOnMainSync { ready = check() }
            if (ready) return
            SystemClock.sleep(50)
        }
        fail(message)
    }

    @Test fun playingSearchResultsPromotesTheTrialQueueAndUpdatesTheFavoriteIcon() = runBlocking {
        val context = instrumentation.targetContext
        val base = System.nanoTime()
        val songs = (1..3).map { offset ->
            val id = base + offset
            Song(id, Uri.EMPTY, "Trial song $offset", "Artist", 60_000, "kw", """{"songmid":"$id"}""")
        }
        val catalog = SearchCatalog(songSearch = { _, _, _ -> songs })
        Playlists(context).use { lists ->
            val trial = lists.trialList()
            val favorites = lists.loveList()
            val existing = lists.songs(trial)
            try {
                Fixture(catalog, overrides = mapOf("list.addMusicLocationType" to "bottom")).use { fixture ->
                    val activity = fixture.activity
                    instrumentation.runOnMainSync {
                        (field(activity, "search") as EditText).setText("trial queue fixture")
                        submit(activity)
                    }
                    waitForSearch(activity)
                    awaitUi { (field(activity, "list") as ListView).count == songs.size && activity.settingsPlayer() != null }
                    fun play(position: Int, order: List<Song>) {
                        instrumentation.runOnMainSync {
                            val list = field(activity, "list") as ListView
                            assertTrue(list.performItemClick(list.getChildAt(position), position, list.adapter.getItemId(position)))
                        }
                        awaitUi("Playback queue must match the trial list") {
                            activity.settingsPlayer()?.queueState?.value?.songs == order + existing
                        }
                    }
                    play(0, listOf(songs[0]))
                    play(1, listOf(songs[1], songs[0]))
                    play(0, listOf(songs[0], songs[1]))
                    assertEquals(listOf(songs[0], songs[1]) + existing, lists.songs(trial))

                    instrumentation.runOnMainSync { invoke(activity, "showPlayerDetails") }
                    fun heart() = activity.playerFragment()?.view?.findViewWithTag<ImageButton>("player-collect")
                    awaitUi { heart()?.isEnabled == true }
                    instrumentation.runOnMainSync {
                        val karaoke = activity.playerFragment()!!.requireView().findViewWithTag<ImageButton>("player-karaoke")
                        assertNotNull(karaoke.drawable)
                        assertEquals(activity.getString(R.string.karaoke_title), karaoke.contentDescription)
                        assertFalse(heart()!!.isSelected)
                    }
                    assertTrue(lists.add(favorites, songs[0]))
                    awaitUi { heart()?.isSelected == true }
                    instrumentation.runOnMainSync {
                        assertEquals(NativeThemes(activity).active().primary, heart()!!.imageTintList!!.defaultColor)
                    }
                    lists.remove(favorites, songs[0])
                    awaitUi { heart()?.isSelected == false }
                    instrumentation.runOnMainSync { activity.closePlayerDetails() }
                    instrumentation.runOnMainSync {
                        val list = field(activity, "list") as ListView
                        for (position in listOf(2, 1)) {
                            assertTrue(list.performItemClick(list.getChildAt(position), position, list.adapter.getItemId(position)))
                        }
                    }
                    val latest = listOf(songs[1], songs[2], songs[0]) + existing
                    awaitUi { activity.settingsPlayer()?.queueState?.value?.songs == latest }
                    assertEquals(latest, lists.songs(trial))
                }
            } finally {
                songs.forEach { lists.remove(trial, it) }
                lists.remove(favorites, songs[0])
            }
        }
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun onlinePlaylistPlaysDirectlyAndThePopupSavesAllPagesAsALocalPlaylist() = runBlocking {
        val context = instrumentation.targetContext
        val base = System.nanoTime()
        val name = "Online playlist $base"
        val online = OnlinePlaylist("1", "8", name, "Artist")
        val songs = (1..3).map { offset ->
            val id = base + offset
            Song(id, Uri.EMPTY, "Playlist song $offset", "Artist", 60_000, "kw", """{"songmid":"$id"}""")
        }
        Playlists(context).use { lists ->
            try {
                Fixture().use { fixture ->
                    val activity = fixture.activity
                    instrumentation.runOnMainSync {
                        activity.onlinePlaylistSongs = { _, page -> when (page) {
                            1 -> songs.take(2)
                            2 -> songs.drop(1)
                            else -> emptyList()
                        } }
                        activity.openBrowserPlaylist(online)
                    }
                    awaitUi { (field(activity, "list") as ListView).count == 2 && activity.settingsPlayer() != null }
                    instrumentation.runOnMainSync {
                        val list = field(activity, "list") as ListView
                        assertTrue(list.performItemClick(list.getChildAt(1), 1, list.adapter.getItemId(1)))
                    }
                    awaitUi {
                        activity.settingsPlayer()?.queueState?.value?.let { it.songs == songs.take(2) && it.index == 1 } == true
                    }
                    assertTrue(lists.songs(lists.trialList()).none { it in songs })
                    instrumentation.runOnMainSync { root(activity).findViewWithTag<View>("music-list-actions").performClick() }
                    fun popup() = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull {
                        it.findViewWithTag<ListView>("playlist-actions-menu")?.takeIf(View::isShown)
                    }
                    awaitUi { popup()?.findViewWithTag<View>("playlist-actions-save-local")?.isShown == true }
                    instrumentation.runOnMainSync {
                        val menu = popup()!!
                        val option = menu.findViewWithTag<TextView>("playlist-actions-save-local")
                        assertEquals(activity.getString(R.string.playlist_save_local), option.text)
                        val position = menu.getPositionForView(option)
                        assertTrue(menu.performItemClick(option, position, menu.adapter.getItemId(position)))
                    }
                    fun confirm() = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull {
                        it.findViewById<View>(android.R.id.button1)?.takeIf(View::isShown)
                    }
                    awaitUi { confirm() != null }
                    instrumentation.runOnMainSync { confirm()!!.performClick() }
                    val saved = kotlinx.coroutines.withTimeout(10_000) {
                        var copy = lists.list().firstOrNull { it.name == name }
                        while (copy == null) { delay(50); copy = lists.list().firstOrNull { it.name == name } }
                        copy
                    }
                    assertNull(saved.source)
                    assertNull(saved.sourceListId)
                    assertEquals(songs, lists.songs(saved.id))
                }
            } finally { lists.list().filter { it.name == name }.forEach { lists.delete(it.id) } }
        }
    }

    private fun measure(activity: MainActivity, widthDp: Int, heightDp: Int): ViewGroup {
        val root = root(activity); val density = activity.resources.displayMetrics.density
        repeat(2) {
            root.measure(View.MeasureSpec.makeMeasureSpec((widthDp * density).toInt(), View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec((heightDp * density).toInt(), View.MeasureSpec.EXACTLY))
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        }
        return root
    }
    private fun snapshot(name: String, view: View) {
        if (InstrumentationRegistry.getArguments().getString("searchScreenshots") != "true") return
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
        val directory = File(output?.let(::File) ?: instrumentation.targetContext.getExternalFilesDir(null), "search-validation").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
    private fun chooseSource(activity: MainActivity, label: String) {
        instrumentation.runOnMainSync { invoke(activity, "showSearchSources") }
        instrumentation.waitForIdleSync()
        if (Build.VERSION.SDK_INT >= 29) {
            awaitUi("Provider menu must be visible") {
                WindowInspector.getGlobalWindowViews().any { it.findViewWithTag<ListView>("platform-menu")?.isShown == true }
            }
            instrumentation.runOnMainSync {
                val list = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull { root ->
                    root.findViewWithTag<ListView>("platform-menu")?.takeIf(View::isShown)
                } ?: error("Provider menu must be visible")
                val position = (0 until list.count).firstOrNull { list.getItemAtPosition(it) == label }
                    ?: error("Provider choice must be present: $label")
                list.performItemClick(list.getChildAt(position - list.firstVisiblePosition), position, list.adapter.getItemId(position))
            }
            instrumentation.waitForIdleSync()
            return
        }
        fun choiceNode(): AccessibilityNodeInfo? {
            val candidates = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label).orEmpty()
            return candidates.firstOrNull { node ->
                if (node.text?.toString() != label) return@firstOrNull false
                var parent = node.parent
                while (parent != null) {
                    if (parent.className?.toString() == ListView::class.java.name) return@firstOrNull true
                    parent = parent.parent
                }
                false
            }
        }
        val deadline = SystemClock.uptimeMillis() + 10_000
        var node = choiceNode()
        while (node == null && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50)
            node = choiceNode()
        }
        assertNotNull("Provider choice must be visible: $label", node)
        var target = node
        while (target != null && !target.isClickable) target = target.parent
        assertTrue(target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
        instrumentation.waitForIdleSync()
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun searchRowAndMenuPlaybackPromoteOnlyChosenSongsAndUseTrialQueue() = runBlocking {
        val identity = System.nanoTime()
        val catalog = SearchCatalog(songSearch = { source, query, _ ->
            listOf(song(source, query).copy(id = identity, sourceInfo = """{"songmid":"$identity"}"""))
        })
        Playlists(instrumentation.targetContext).use { lists ->
            val trialId = lists.trialList()
            val original = lists.songs(trialId)
            Fixture(catalog, mapOf("list.addMusicLocationType" to "bottom")).use { fixture ->
                val activity = fixture.activity
                awaitUi { activity.settingsPlayer() != null }
                val player = field(activity, "service")
                try {
                    // Capture the playback handoff without contacting online audio providers.
                    instrumentation.runOnMainSync {
                        set(activity, "service", null)
                        (field(activity, "search") as EditText).setText("trial fixture")
                        submit(activity)
                    }
                    waitForSearch(activity)
                    awaitUi { (field(activity, "list") as ListView).childCount > 1 }
                    val results = (field(activity, "allSongs") as List<*>).filterIsInstance<Song>()
                    assertEquals(SearchCatalog.sources.size, results.size)
                    assertEquals(original, lists.songs(trialId))
                    fun request() = field(activity, "waitingForServicePlayback")
                    fun clickRow() {
                        val previous = request()
                        instrumentation.runOnMainSync {
                            val list = field(activity, "list") as ListView
                            list.performItemClick(list.getChildAt(0), 0, list.adapter.getItemId(0))
                        }
                        awaitUi { request() != null && request() !== previous }
                    }
                    clickRow()
                    assertEquals(listOf(results[0]) + original, lists.songs(trialId))
                    clickRow()
                    assertEquals(listOf(results[0]) + original, lists.songs(trialId))
                    val previous = request()
                    instrumentation.runOnMainSync {
                        val row = (field(activity, "list") as ListView).getChildAt(1) as ViewGroup
                        row.getChildAt(row.childCount - 1).performClick()
                    }
                    fun menu() = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull {
                        it.findViewWithTag<ListView>("song-actions-menu")?.takeIf(View::isShown)
                    }
                    awaitUi { menu()?.childCount?.let { it > 0 } == true }
                    instrumentation.runOnMainSync {
                        val menu = requireNotNull(menu())
                        assertEquals(activity.getString(R.string.ui_c3396195e91c), menu.adapter.getItem(0))
                        menu.performItemClick(menu.getChildAt(0), 0, menu.adapter.getItemId(0))
                    }
                    awaitUi { request() !== previous }
                    val queue = listOf(results[1], results[0]) + original
                    assertEquals(queue, lists.songs(trialId))
                    val action = requireNotNull(request())
                    assertEquals(queue, action.javaClass.getDeclaredField("songs").apply { isAccessible = true }.get(action))
                    assertEquals(0, action.javaClass.getDeclaredField("position").apply { isAccessible = true }.get(action))
                } finally {
                    instrumentation.runOnMainSync {
                        set(activity, "waitingForServicePlayback", null)
                        set(activity, "service", player)
                    }
                    lists.songs(trialId).filter { it.id == identity }.forEach { lists.remove(trialId, it) }
                }
            }
        }
    }

    @Test fun themeChangesKeepThePendingSearchWithoutRestartingRequests() {
        val requests = AtomicInteger()
        val response = CompletableDeferred<Unit>()
        val catalog = SearchCatalog(songSearch = { source, query, _ ->
            requests.incrementAndGet(); response.await(); listOf(song(source, query))
        })
        val preferences = instrumentation.targetContext.getSharedPreferences("app-settings", 0)
        val saved = listOf("theme.id", "theme.lightId", "theme.darkId", "common.isAutoTheme").associateWith { preferences.all[it] }
        try {
            Fixture(catalog).use { fixture ->
                val activity = fixture.activity
                instrumentation.runOnMainSync { (field(activity, "search") as EditText).setText("pending theme"); submit(activity) }
                repeat(100) { if (requests.get() < SearchCatalog.sources.size) SystemClock.sleep(20) }
                assertEquals(SearchCatalog.sources.size, requests.get())
                val originalJob = field(activity, "loadJob") as Job
                instrumentation.runOnMainSync { invoke(activity, "showSettings") }
                instrumentation.waitForIdleSync()
                val fragment = activity.settingsFragment() as SettingsFragment
                val target = if ((field(activity, "palette") as UiPalette).theme.id == "blue") "green" else "blue"
                instrumentation.runOnMainSync {
                    fragment.requireView().findViewWithTag<View>("settings-category-theme").performClick()
                    fragment.requireView().findViewWithTag<View>("settings-theme-$target").performClick()
                }
                instrumentation.waitForIdleSync()
                assertEquals(target, (field(activity, "palette") as UiPalette).theme.id)
                assertSame(originalJob, field(activity, "loadJob")); assertTrue(originalJob.isActive)
                assertEquals(SearchCatalog.sources.size, requests.get())
                assertTrue(field(activity, "catalogLoading") as Boolean)
                response.complete(Unit); waitForSearch(activity)
                assertEquals(SearchCatalog.sources.size, (field(activity, "allSongs") as List<*>).size)
                instrumentation.runOnMainSync { activity.closeSettings() }
                instrumentation.waitForIdleSync()
                assertEquals("pending theme", (field(activity, "search") as EditText).text.toString())
                assertEquals(SearchCatalog.sources.size, requests.get())
                assertEquals(SearchCatalog.sources.size, (field(activity, "list") as ListView).adapter.count)
            }
        } finally {
            response.complete(Unit)
            preferences.edit().apply { saved.forEach { (key, value) -> when (value) {
                is String -> putString(key, value); is Boolean -> putBoolean(key, value); else -> remove(key)
            } } }.commit()
        }
    }

    @Test fun phoneSearchStartsAggregatedAndProviderPickerAndBothLayoutsFit() {
        Fixture().use { fixture ->
            val activity = fixture.activity
            assertEquals(SearchCatalog.ALL, field(activity, "searchSource"))
            chooseSource(activity, UiPreferences.sourceName(activity, "wy"))
            assertEquals("wy", field(activity, "searchSource"))
            chooseSource(activity, activity.getString(R.string.search_all_sources))
            assertEquals(SearchCatalog.ALL, field(activity, "searchSource"))
            listOf(AdaptiveLayout(360, 800), AdaptiveLayout(600, 800), AdaptiveLayout(1024, 768)).forEach { layout ->
                instrumentation.runOnMainSync {
                    set(activity, "uiLayout", layout); invoke(activity, "buildUi"); open(activity)
                    val root = measure(activity, layout.widthDp, layout.heightDp)
                    val search = field(activity, "search") as EditText
                    val source = field(activity, "searchSourceButton") as View
                    val clear = field(activity, "searchClearButton") as View
                    assertTrue((field(activity, "searchTabs") as View).isShown)
                    val resultArea = (field(activity, "list") as View).parent as View
                    assertTrue("The empty/results area must retain usable height", resultArea.height > 200 * activity.resources.displayMetrics.density)
                    assertTrue((field(activity, "miniBar") as View).bottom <= root.height)
                    if (!layout.expanded) {
                        assertEquals(View.GONE, (field(activity, "listHeaderView") as View).visibility)
                        assertEquals(View.GONE, (field(activity, "status") as View).visibility)
                        assertEquals(activity.getString(R.string.search_placeholder), search.hint.toString())
                        assertTrue(source.right <= search.left); assertTrue(search.right <= clear.left)
                        assertTrue(search.width > 100 * activity.resources.displayMetrics.density)
                    }
                    assertEquals(activity.getString(R.string.search_empty), (field(activity, "emptyHint") as TextView).text.toString())
                    snapshot("search-${layout.widthDp}-idle", root)
                }
            }
        }
    }

    @Test fun partialResultsRetryTheMissingPageAndClearDiscardsLateResponses() {
        val attempts = AtomicInteger()
        val requests = ConcurrentLinkedQueue<Pair<String, Int>>()
        val catalog = SearchCatalog(songSearch = { source, query, page ->
            requests += source to page
            if (query == "slow") withContext(NonCancellable) { delay(250) }
            if (source == "kg" && attempts.incrementAndGet() == 1) throw IOException("fixture unavailable")
            listOf(song(source, query))
        })
        Fixture(catalog).use { fixture ->
            val activity = fixture.activity
            instrumentation.runOnMainSync { (field(activity, "search") as EditText).setText("probe"); submit(activity) }
            waitForSearch(activity)
            @Suppress("UNCHECKED_CAST") val first = field(activity, "visibleSongs") as List<Song>
            assertEquals(4, first.size); assertFalse(first.any { it.source == SearchCatalog.ALL })
            first.forEach { assertEquals(it.source, JSONObject(it.sourceInfo!!).getString("source")) }
            assertEquals(View.VISIBLE, (field(activity, "loadMore") as View).visibility)
            instrumentation.runOnMainSync { submit(activity, true) }
            waitForSearch(activity)
            assertEquals(5, (field(activity, "list") as ListView).adapter.count)
            assertEquals(2, requests.count { it == ("kg" to 1) })
            assertEquals(1, requests.count { it == ("kw" to 1) })
            instrumentation.runOnMainSync {
                (field(activity, "search") as EditText).setText("slow"); submit(activity)
                (field(activity, "searchClearButton") as View).performClick()
            }
            SystemClock.sleep(400); instrumentation.waitForIdleSync()
            assertTrue((field(activity, "search") as EditText).text.isEmpty())
            assertEquals(0, (field(activity, "list") as ListView).adapter?.count ?: 0)
            assertEquals(View.GONE, (field(activity, "loadMore") as View).visibility)
            assertEquals(false, field(activity, "catalogLoading"))
        }
    }

    @Test fun playlistTabRejectsOldSongResultsAndRestoresItsResultsAndCursor() {
        val catalog = SearchCatalog(
            songSearch = { source, query, _ -> withContext(NonCancellable) { delay(200) }; listOf(song(source, query)) },
            playlistSearch = { source, query, _ ->
                delay(10)
                (1..if (source == "kg") 20 else 1).map { OnlinePlaylist("$it", "", "$query · $source $it", "Author", source) }
            }
        )
        Fixture(catalog).use { fixture ->
            var activity = fixture.activity
            instrumentation.runOnMainSync {
                (field(activity, "search") as EditText).setText("same"); submit(activity)
                root(activity).findViewWithTag<View>("search-tab-playlists").performClick()
            }
            waitForSearch(activity); SystemClock.sleep(250)
            assertEquals(true, field(activity, "playlistSearchMode"))
            assertEquals(24, (field(activity, "playlistSearchGrid") as GridView).adapter.count)
            assertTrue((field(activity, "playlistSearchGrid") as GridView).adapter.getItem(0) is OnlinePlaylist)
            assertEquals(mapOf("kg" to 2), field(activity, "searchNextPages"))
            instrumentation.runOnMainSync { snapshot("search-playlists", root(activity)) }
            val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
            instrumentation.runOnMainSync { activity.recreate() }
            val restored = instrumentation.waitForMonitorWithTimeout(monitor, 5000)
            instrumentation.removeMonitor(monitor); assertNotNull(restored)
            activity = restored as MainActivity; fixture.activity = activity
            instrumentation.waitForIdleSync()
            assertEquals(SearchCatalog.ALL, field(activity, "searchSource"))
            assertEquals(true, field(activity, "playlistSearchMode"))
            assertEquals("same", (field(activity, "search") as EditText).text.toString())
            assertEquals(24, (field(activity, "playlistSearchGrid") as GridView).adapter.count)
            assertEquals(mapOf("kg" to 2), field(activity, "searchNextPages"))
        }
    }

    @Test fun englishLargeFontSearchFitsACompactDarkWindow() {
        Fixture(overrides = mapOf("common.langId" to "en", "common.fontScale" to "1.3", "theme.id" to "black")).use { fixture ->
            val activity = fixture.activity
            instrumentation.runOnMainSync {
                set(activity, "uiLayout", AdaptiveLayout(360, 800)); invoke(activity, "buildUi"); open(activity)
                val root = measure(activity, 360, 800)
                val search = field(activity, "search") as View
                assertTrue(search.width > 80 * activity.resources.displayMetrics.density)
                val tabs = field(activity, "searchTabs") as View
                assertTrue(tabs.width > 0); assertTrue(tabs.right <= (tabs.parent as View).width)
                snapshot("search-english-large", root)
            }
        }
    }

    @Test fun searchHistoryKeepsItsSourcePageAndAppliesTheActiveTheme() {
        val context = instrumentation.targetContext
        val preferences = context.getSharedPreferences("search-history", 0)
        val stored = preferences.getString("terms", null)
        val history = SearchHistory(context)
        try {
            Fixture(overrides = mapOf("theme.id" to "black")).use { fixture ->
                val activity = fixture.activity
                val manager = activity.supportFragmentManager
                fun page() = (manager.primaryNavigationFragment as? SearchHistoryFragment)?.view
                fun rows() = requireNotNull(page()).findViewWithTag<ListView>("search-history-list")
                val previous = manager.primaryNavigationFragment
                val search = field(activity, "search") as EditText
                instrumentation.runOnMainSync {
                    search.setText("original search")
                    submit(activity)
                }
                waitForSearch(activity)
                val results = field(activity, "allSongs")
                instrumentation.runOnMainSync {
                    history.clear()
                    history.add("delete this")
                    history.add("another search")
                    assertTrue(search.performLongClick())
                    invoke(activity, "showSearchTools")
                }
                awaitUi { page()?.isShown == true && rows().childCount == 2 }
                instrumentation.runOnMainSync {
                    val view = requireNotNull(page())
                    val palette = UiPalette(activity, NativeThemes(activity).active())
                    assertTrue(palette.theme.dark)
                    assertEquals(palette.surface, (view.background as android.graphics.drawable.ColorDrawable).color)
                    assertEquals(palette.primary, view.findViewWithTag<TextView>("search-history-clear").currentTextColor)
                    assertEquals(activity.window.decorView.windowToken, view.windowToken)
                    assertEquals(1, manager.backStackEntryCount)
                    assertTrue(view.findViewWithTag<View>("page-back").performClick())
                    assertSame(previous, manager.primaryNavigationFragment)
                    assertEquals("original search", search.text.toString())
                    assertSame(results, field(activity, "allSongs"))
                    assertTrue(search.performLongClick())
                }
                awaitUi { page()?.isShown == true && rows().childCount == 2 }
                instrumentation.runOnMainSync {
                    val list = rows()
                    assertTrue(list.onItemLongClickListener.onItemLongClick(list, list.getChildAt(1), 1, list.adapter.getItemId(1)))
                    assertEquals(listOf("another search"), history.list())
                    assertTrue(list.performItemClick(list.getChildAt(0), 0, list.adapter.getItemId(0)))
                }
                waitForSearch(activity)
                instrumentation.runOnMainSync {
                    assertSame(previous, manager.primaryNavigationFragment)
                    assertEquals(0, manager.backStackEntryCount)
                    assertEquals("another search", search.text.toString())
                    assertTrue(search.performLongClick())
                    assertTrue(requireNotNull(page()).findViewWithTag<View>("search-history-clear").performClick())
                    assertTrue(history.list().isEmpty())
                }
                awaitUi { page()?.findViewWithTag<TextView>("search-history-empty")?.isShown == true }
            }
        } finally {
            preferences.edit().putString("terms", stored).commit()
        }
    }

    @Test fun trendingResultsStayInTheSearchHistoryFragment() {
        Fixture().use { fixture ->
            val activity = fixture.activity
            val manager = activity.supportFragmentManager
            lateinit var historyPage: View
            instrumentation.runOnMainSync {
                // This provider has no trending endpoint, so the empty result is deterministic.
                set(activity, "searchSource", "bili")
                invoke(activity, "showSearchTools")
                historyPage = requireNotNull(manager.primaryNavigationFragment?.view)
                assertTrue(historyPage.findViewWithTag<View>("search-trending-tab").performClick())
            }
            awaitUi {
                val message = historyPage.findViewWithTag<TextView>("search-history-empty")
                message.isShown && message.text == activity.getString(R.string.ui_50933f24c7aa)
            }
            instrumentation.runOnMainSync {
                assertEquals(1, manager.backStackEntryCount)
                assertSame(historyPage, manager.primaryNavigationFragment?.view)
                assertTrue(historyPage.findViewWithTag<View>("search-history-tab").performClick())
                assertTrue(historyPage.findViewWithTag<View>("search-history-tab").isSelected)
                activity.onBackPressedDispatcher.onBackPressed()
                assertEquals(0, manager.backStackEntryCount)
            }
        }
    }

    @Test fun playlistCoversUseThreePhoneColumnsAndMoreTabletColumnsAndKeepPagingAndBackPosition() {
        CoverHttpFixture().use { server ->
            val catalog = SearchCatalog(
                songSearch = { source, query, _ -> listOf(song(source, query)) },
                playlistSearch = { source, query, page -> (1..20).map { index ->
                    val id = (page - 1) * 20 + index
                    OnlinePlaylist("$id", "8", "$query · $source $id · 适合在海边听的音乐", "Author", source,
                        if (source == "kg" && id == 3) "" else "${server.address}/$source-$id.png")
                } }
            )
            Fixture(catalog).use { fixture ->
                val activity = fixture.activity
                fun grid() = field(activity, "playlistSearchGrid") as GridView
                instrumentation.runOnMainSync {
                    (field(activity, "search") as EditText).setText("大海")
                    root(activity).findViewWithTag<View>("search-tab-playlists").performClick()
                }
                waitForSearch(activity)
                assertEquals(100, grid().count)
                for (layout in listOf(AdaptiveLayout(360, 800), AdaptiveLayout(600, 800), AdaptiveLayout(1024, 768))) {
                    instrumentation.runOnMainSync {
                        set(activity, "uiLayout", layout)
                        val density = activity.resources.displayMetrics.density
                        activity.window.setLayout((layout.widthDp * density).toInt(), (layout.heightDp * density).toInt())
                        invoke(activity, "applyThemeInPlace")
                    }
                    awaitUi("Covers did not settle at ${layout.widthDp} dp") {
                        val target = grid()
                        target.isShown && target.childCount > 0 && !target.isLayoutRequested &&
                            (0 until target.childCount).all { index ->
                                val cover = ((target.getChildAt(index) as ViewGroup).getChildAt(0) as ViewGroup).getChildAt(1) as ImageView
                                cover.tag == "" || cover.drawable is BitmapDrawable
                            }
                    }
                    instrumentation.runOnMainSync {
                        val target = grid()
                        if (!layout.expanded) assertEquals(3, target.numColumns) else assertTrue(target.numColumns > 3)
                        assertEquals(View.GONE, (field(activity, "list") as View).visibility)
                        for (index in 0 until target.childCount) {
                            val card = target.getChildAt(index) as ViewGroup
                            val square = card.getChildAt(0)
                            val item = target.adapter.getItem(target.firstVisiblePosition + index) as OnlinePlaylist
                            assertEquals(square.width, square.height)
                            assertTrue(card.left >= target.paddingLeft && card.right <= target.width - target.paddingRight)
                            assertEquals(item.name, card.findViewWithTag<TextView>("playlist-card-title").text.toString())
                            assertEquals(item.source, card.findViewWithTag<TextView>("playlist-card-source").text.toString())
                        }
                        snapshot("search-cover-grid-${layout.widthDp}", root(activity))
                        target.smoothScrollBy((450 * activity.resources.displayMetrics.density).toInt(), 1)
                    }
                    awaitUi { grid().firstVisiblePosition > 0 }
                    instrumentation.waitForIdleSync(); SystemClock.sleep(100)
                }
                awaitUi { (0 until grid().childCount).all { index ->
                    val cover = ((grid().getChildAt(index) as ViewGroup).getChildAt(0) as ViewGroup).getChildAt(1) as ImageView
                    cover.tag == "" || cover.drawable is BitmapDrawable
                } }
                val bitmaps = mutableMapOf<Any, Bitmap>()
                instrumentation.runOnMainSync {
                    for (index in 0 until grid().childCount) {
                        val cover = ((grid().getChildAt(index) as ViewGroup).getChildAt(0) as ViewGroup).getChildAt(1) as ImageView
                        (cover.drawable as? BitmapDrawable)?.let { bitmaps[cover.tag] = it.bitmap }
                    }
                }
                repeat(8) {
                    instrumentation.runOnMainSync { root(activity).requestLayout() }; SystemClock.sleep(60)
                    instrumentation.runOnMainSync {
                        for (index in 0 until grid().childCount) {
                            val cover = ((grid().getChildAt(index) as ViewGroup).getChildAt(0) as ViewGroup).getChildAt(1) as ImageView
                            bitmaps[cover.tag]?.let { assertSame("An unchanged visible cover must stay loaded", it, (cover.drawable as? BitmapDrawable)?.bitmap) }
                        }
                    }
                }
                val first = grid().firstVisiblePosition
                instrumentation.runOnMainSync { (field(activity, "loadMore") as View).performClick() }
                waitForSearch(activity)
                assertEquals(200, grid().count)
                awaitUi("Paging did not restore row $first") { grid().firstVisiblePosition == first }
                var opened: OnlinePlaylist? = null
                val selected = grid().adapter.getItem(first + 1) as OnlinePlaylist
                instrumentation.runOnMainSync {
                    activity.onlinePlaylistSongs = { playlist, _ -> opened = playlist; listOf(song(playlist.source, "Fixture track")) }
                    grid().performItemClick(grid().getChildAt(1), first + 1, (first + 1).toLong())
                }
                awaitUi { activity.navigationController().currentDestination?.id == R.id.playlist_songs && (field(activity, "list") as ListView).count == 1 }
                assertEquals(selected, opened)
                instrumentation.runOnMainSync { activity.onBackPressedDispatcher.onBackPressed() }
                awaitUi("Returning from a playlist did not restore row $first") { activity.navigationController().currentDestination?.id == R.id.music_page && grid().isShown && grid().firstVisiblePosition == first }
                assertEquals(200, grid().count)
                instrumentation.runOnMainSync { root(activity).findViewWithTag<View>("search-tab-songs").performClick() }
                waitForSearch(activity)
                assertEquals(View.GONE, grid().visibility)
                assertTrue((field(activity, "list") as ListView).isShown)
                assertEquals(5, (field(activity, "list") as ListView).count)
                instrumentation.runOnMainSync { (field(activity, "search") as EditText).text.clear() }
                assertEquals(0, grid().adapter?.count ?: 0)
            }
        }
    }

    @Test fun playlistSkeletonFollowsFirstLoadAndKeepsRowsWhilePaging() {
        val searchResult = CompletableDeferred<Unit>()
        val firstPage = CompletableDeferred<List<Song>>()
        val nextPage = CompletableDeferred<List<Song>>()
        var playlistRequests = 0
        val catalog = SearchCatalog(playlistSearch = { source, query, _ ->
            searchResult.await()
            listOf(OnlinePlaylist("1", "", "$query · $source", "Author", source))
        })
        Fixture(catalog).use { fixture ->
            val activity = fixture.activity
            fun skeleton() = field(activity, "resultsSkeleton") as LoadingSkeleton
            fun list() = field(activity, "list") as ListView
            fun grid() = field(activity, "playlistSearchGrid") as GridView
            fun openCard() {
                val first = grid().firstVisiblePosition
                grid().performItemClick(grid().getChildAt(0), first, grid().adapter.getItemId(first))
            }
            instrumentation.runOnMainSync {
                val layout = AdaptiveLayout(390, 782)
                set(activity, "uiLayout", layout)
                val density = activity.resources.displayMetrics.density
                activity.window.setLayout((layout.widthDp * density).toInt(), (layout.heightDp * density).toInt())
                invoke(activity, "applyThemeInPlace")
                activity.onlinePlaylistSongs = { _, page ->
                    when {
                        page > 1 -> nextPage.await()
                        ++playlistRequests == 1 -> firstPage.await()
                        else -> throw IOException("Fixture playlist unavailable")
                    }
                }
                (field(activity, "search") as EditText).setText("热度爆表！华语流行歌曲收录机")
                root(activity).findViewWithTag<View>("search-tab-playlists").performClick()
            }
            awaitUi { skeleton().isShown && skeleton().kind == LoadingSkeleton.Kind.PLAYLIST_SEARCH }
            searchResult.complete(Unit)
            awaitUi { grid().isShown && grid().childCount > 0 }
            val origin = grid()
            instrumentation.runOnMainSync { openCard() }
            awaitUi {
                !origin.isShown && skeleton().isShown && skeleton().kind == LoadingSkeleton.Kind.SONGS && skeleton().height > 0
            }
            instrumentation.runOnMainSync {
                assertFalse((field(activity, "emptyHint") as View).isShown)
                assertFalse((field(activity, "status") as View).isShown)
                assertFalse(list().isShown)
                snapshot("playlist-skeleton", root(activity))
            }
            val titles = listOf("离别开出花（弹唱版）", "我想念", "小美满", "句号", "孤城狼子", "指纹")
            firstPage.complete(List(100) { index ->
                song("kw", titles[index % titles.size]).copy(id = index.toLong(), artist = "小蜗音乐")
            })
            awaitUi { list().isShown && list().childCount > 0 && !skeleton().isShown }
            instrumentation.runOnMainSync {
                snapshot("playlist-loaded", root(activity))
                assertTrue((field(activity, "loadMore") as View).performClick())
                assertTrue(list().isShown)
                assertEquals(100, list().count)
                assertFalse(skeleton().isShown)
            }
            nextPage.complete(listOf(song("kw", "加载更多").copy(id = 100)))
            awaitUi { list().count == 101 }
            instrumentation.runOnMainSync { activity.onBackPressedDispatcher.onBackPressed() }
            awaitUi { grid().isShown && grid().childCount > 0 }
            instrumentation.runOnMainSync { openCard() }
            awaitUi {
                !skeleton().isShown && (field(activity, "status") as TextView).text.contains("Fixture playlist unavailable")
            }
        }
    }

    @Test fun reopeningPlaylistFromBrowserReturnsToThatBrowserThenSearch() = Fixture().use { fixture ->
        val activity = fixture.activity
        val query = "same playlist from search and browse"
        instrumentation.runOnMainSync {
            activity.onlinePlaylistSongs = { playlist, _ -> listOf(song(playlist.source, "Playlist track")) }
            (field(activity, "search") as EditText).setText(query)
            root(activity).findViewWithTag<View>("search-tab-playlists").performClick()
        }
        val searchGrid = field(activity, "playlistSearchGrid") as GridView
        awaitUi { searchGrid.isShown && searchGrid.childCount > 0 }
        lateinit var playlist: OnlinePlaylist
        val nav = activity.navigationController()
        val manager = (activity.supportFragmentManager.findFragmentById(R.id.main_nav_host) as NavHostFragment).childFragmentManager
        instrumentation.runOnMainSync {
            val first = searchGrid.firstVisiblePosition
            playlist = searchGrid.adapter.getItem(first) as OnlinePlaylist
            activity.playlistBrowserRepository = object : PlaylistBrowserRepository {
                override suspend fun categories(source: String) = emptyList<OnlineTagGroup>()
                override suspend fun page(query: PlaylistBrowseQuery, page: Int) = listOf(playlist)
            }
            searchGrid.performItemClick(searchGrid.getChildAt(0), first, searchGrid.adapter.getItemId(first))
        }
        awaitUi { nav.currentDestination?.id == R.id.playlist_songs && activity.musicPageContent().isShown }
        instrumentation.runOnMainSync { invoke(activity, "showOnlinePlaylists") }
        fun browser() = manager.primaryNavigationFragment as? PlaylistBrowserFragment
        awaitUi { browser()?.view?.findViewWithTag<GridView>("playlist-grid")?.childCount == 1 }
        lateinit var sourceEntryId: String
        lateinit var sourceModel: PlaylistBrowserViewModel
        instrumentation.runOnMainSync {
            val origin = requireNotNull(browser())
            sourceEntryId = requireNotNull(nav.currentBackStackEntry).id
            sourceModel = origin.model
            origin.requireView().findViewWithTag<View>("playlist-order-hot").performClick()
        }
        awaitUi { sourceModel.state.value.query.order == "hot" && !sourceModel.state.value.loading }
        instrumentation.runOnMainSync {
            val grid = requireNotNull(browser()).requireView().findViewWithTag<GridView>("playlist-grid")
            grid.performItemClick(grid.getChildAt(0), 0, grid.adapter.getItemId(0))
            assertEquals(R.id.playlist_songs, nav.currentDestination?.id)
            assertEquals(sourceEntryId, nav.previousBackStackEntry?.id)
        }
        awaitUi { nav.currentDestination?.id == R.id.playlist_songs && (field(activity, "list") as ListView).count == 1 }
        instrumentation.runOnMainSync { activity.onBackPressedDispatcher.onBackPressed() }
        awaitUi { browser()?.isResumed == true }
        instrumentation.runOnMainSync {
            assertEquals(sourceEntryId, nav.currentBackStackEntry?.id)
            assertSame(sourceModel, browser()?.model)
            assertEquals("hot", browser()?.model?.state?.value?.query?.order)
            activity.onBackPressedDispatcher.onBackPressed()
        }
        awaitUi("Returning from the browser should reveal search without an old playlist detail") {
            nav.currentDestination?.id == R.id.music_page && searchGrid.isShown && searchGrid.childCount > 0
        }
        assertEquals(query, (field(activity, "search") as EditText).text.toString())
    }

    @Test fun reopeningPlaylistRemovesMultipleOldDetailsAndKeepsTheirOtherPages() = Fixture().use { fixture ->
        val activity = fixture.activity
        val nav = activity.navigationController()
        val playlist = OnlinePlaylist("1", "", "Fixture playlist", "Author", "kw")
        instrumentation.runOnMainSync {
            activity.onlinePlaylistSongs = { _, _ -> listOf(song("kw", "Playlist track")) }
            activity.openBrowserPlaylist(playlist)
        }
        awaitUi { nav.currentDestination?.id == R.id.playlist_songs && activity.musicPageContent().isShown }
        instrumentation.runOnMainSync { invoke(activity, "showDownloads") }
        awaitUi { root(activity).findViewWithTag<View>("downloads-page")?.isShown == true }
        instrumentation.runOnMainSync { nav.navigate(R.id.playlist_songs) }
        awaitUi { nav.currentDestination?.id == R.id.playlist_songs && activity.musicPageContent().isShown }
        instrumentation.runOnMainSync { activity.openSettings("about") }
        awaitUi { activity.settingsFragment()?.isResumed == true }
        val sourceEntryId = nav.currentBackStackEntry?.id
        instrumentation.runOnMainSync { activity.openBrowserPlaylist(playlist) }
        awaitUi { nav.currentDestination?.id == R.id.playlist_songs && activity.musicPageContent().isShown }
        instrumentation.runOnMainSync { activity.onBackPressedDispatcher.onBackPressed() }
        awaitUi { activity.settingsFragment()?.isResumed == true }
        assertEquals(sourceEntryId, nav.currentBackStackEntry?.id)
        instrumentation.runOnMainSync { activity.onBackPressedDispatcher.onBackPressed() }
        awaitUi { root(activity).findViewWithTag<View>("downloads-page")?.isShown == true }
        instrumentation.runOnMainSync { activity.onBackPressedDispatcher.onBackPressed() }
        awaitUi { nav.currentDestination?.id == R.id.music_page && activity.musicPageContent().isShown }
    }

    @Test fun predictiveBackSwitchAppliesToTheNextGestureWithoutRecreating() {
        val preferences = instrumentation.targetContext.getSharedPreferences("app-settings", 0)
        val key = AppPreferences.PREDICTIVE_BACK
        val previous = preferences.all[key] as? Boolean
        preferences.edit().remove(key).commit()
        try {
            Fixture().use { fixture ->
                val activity = fixture.activity
                val host = activity.supportFragmentManager.findFragmentById(R.id.main_nav_host) as NavHostFragment
                val manager = host.childFragmentManager
                val dispatcher = activity.onBackPressedDispatcher
                val start = BackEventCompat(0f, 400f, 0f, BackEventCompat.EDGE_LEFT)
                val progress = BackEventCompat(100f, 400f, .4f, BackEventCompat.EDGE_LEFT)
                instrumentation.runOnMainSync { activity.openSettings() }
                awaitUi { activity.settingsFragment()?.isResumed == true }
                val settings = activity.settingsFragment()!!
                instrumentation.runOnMainSync {
                    val toggle = settings.requireView().findViewWithTag<Switch>("settings-$key")
                    assertTrue(toggle.isChecked)
                    toggle.isChecked = false
                    dispatcher.dispatchOnBackStarted(start)
                    dispatcher.dispatchOnBackProgressed(progress)
                }
                instrumentation.waitForIdleSync()
                instrumentation.runOnMainSync {
                    assertSame(settings, manager.primaryNavigationFragment)
                    assertFalse(manager.fragments.any { it is MusicPageFragment && it.view != null })
                    dispatcher.dispatchOnBackCancelled()
                    dispatcher.onBackPressed()
                }
                awaitUi { activity.navigationController().currentDestination?.id == R.id.music_page && activity.musicPageContent().isShown }
                instrumentation.runOnMainSync { activity.openSettings() }
                awaitUi { activity.settingsFragment()?.isResumed == true }
                instrumentation.runOnMainSync {
                    val toggle = activity.settingsFragment()!!.requireView().findViewWithTag<Switch>("settings-$key")
                    assertFalse(toggle.isChecked)
                    toggle.isChecked = true
                    dispatcher.dispatchOnBackStarted(start)
                }
                awaitUi { manager.fragments.any { it is MusicPageFragment && it.view != null } }
                instrumentation.runOnMainSync {
                    dispatcher.dispatchOnBackProgressed(progress)
                    dispatcher.dispatchOnBackCancelled()
                }
                awaitUi { activity.settingsFragment()?.isResumed == true }
            }
        } finally {
            preferences.edit().apply { if (previous == null) remove(key) else putBoolean(key, previous) }.commit()
        }
    }

    @Test fun searchGridAnimationExpandsFromTheTapAndReturnsAlongTheSamePath() = Fixture().use { fixture ->
        val activity = fixture.activity
        instrumentation.runOnMainSync {
            activity.onlinePlaylistSongs = { _, _ -> listOf(song("kw", "Playlist track")) }
            (field(activity, "search") as EditText).setText("tap origin")
            root(activity).findViewWithTag<View>("search-tab-playlists").performClick()
        }
        val grid = field(activity, "playlistSearchGrid") as PlaylistGrid
        awaitUi { grid.isShown && grid.childCount > 0 }
        instrumentation.runOnMainSync {
            val card = grid.getChildAt(0)
            val cardLocation = IntArray(2).also(card::getLocationOnScreen)
            val gridLocation = IntArray(2).also(grid::getLocationOnScreen)
            val x = cardLocation[0] + .25f * card.width
            val y = cardLocation[1] + .35f * card.height
            val downTime = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
                event.offsetLocation(-gridLocation[0].toFloat(), -gridLocation[1].toFloat())
                try { grid.dispatchTouchEvent(event) } finally { event.recycle() }
            }
        }
        awaitUi { activity.navigationController().currentDestination?.id == R.id.playlist_songs }
        instrumentation.runOnMainSync {
            val anchor = requireNotNull(GridAnchor.from(activity.navigationController().currentBackStackEntry?.arguments))
            assertEquals(.25f, anchor.touchX, .06f)
            assertEquals(.35f, anchor.touchY, .06f)
            val viewport = requireNotNull(activity.gridMotionViewport())
            val entering = View(activity)
            val leaving = View(activity)
            val enter = anchor.animator(entering, viewport, null, true) as ValueAnimator
            val exit = anchor.animator(leaving, viewport, PlaylistGrid(activity), false) as ValueAnimator
            enter.setCurrentFraction(.25f)
            exit.setCurrentFraction(.75f)
            assertTrue(entering.scaleX < 1f)
            assertEquals(entering.scaleX, leaving.scaleX, .001f)
            assertEquals(entering.scaleY, leaving.scaleY, .001f)
            assertEquals(entering.alpha, leaving.alpha, .001f)
            assertEquals(entering.clipBounds, leaving.clipBounds)
            assertEquals(entering.pivotX, leaving.pivotX, .001f)
            assertEquals(entering.pivotY, leaving.pivotY, .001f)
        }
        awaitUi { (field(activity, "list") as ListView).count == 1 }
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        val restored = try {
            instrumentation.runOnMainSync { activity.recreate() }
            instrumentation.waitForMonitorWithTimeout(monitor, 6000) as MainActivity
        } finally { instrumentation.removeMonitor(monitor) }
        fixture.activity = restored
        val host = restored.supportFragmentManager.findFragmentById(R.id.main_nav_host) as NavHostFragment
        val manager = host.childFragmentManager
        awaitUi { manager.primaryNavigationFragment is PlaylistSongsFragment && restored.musicPageContent().isShown }
        instrumentation.runOnMainSync {
            restored.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 400f, 0f, BackEventCompat.EDGE_LEFT))
        }
        awaitUi {
            manager.fragments.filterIsInstance<MusicPageFragment>().any {
                it !is PlaylistSongsFragment && (it.view?.findViewWithTag<GridView>("search-playlist-grid")?.count ?: 0) > 0
            }
        }
        instrumentation.runOnMainSync { restored.onBackPressedDispatcher.dispatchOnBackCancelled() }
        awaitUi { manager.primaryNavigationFragment is PlaylistSongsFragment && restored.musicPageContent().isShown }
    }

    @Test fun cancellingPlaylistBackKeepsContentAndCommittedBackRestoresSearch() {
        val context = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName,
            cn.toside.music.nativeapp.utils.PermissionPolicy.audio(Build.VERSION.SDK_INT))
        val songRequests = AtomicInteger()
        Fixture().use { fixture ->
            val activity = fixture.activity
            instrumentation.runOnMainSync {
                activity.onlinePlaylistSongs = { _, _ -> songRequests.incrementAndGet(); listOf(song("kw", "Playlist track")) }
                (field(activity, "search") as EditText).setText("saved playlists")
                root(activity).findViewWithTag<View>("search-tab-playlists").performClick()
            }
            waitForSearch(activity)
            val results = (field(activity, "playlistSearchGrid") as GridView).adapter
            val count = results.count
            assertTrue(count > 0)
            val query = (field(activity, "search") as EditText).text.toString()
            val cursors = (field(activity, "searchNextPages") as Map<*, *>).toMap()
            instrumentation.runOnMainSync {
                val list = field(activity, "playlistSearchGrid") as GridView
                list.performItemClick(list.getChildAt(0), 0, list.adapter.getItemId(0))
            }
            waitForSearch(activity); instrumentation.waitForIdleSync()
            val host = activity.supportFragmentManager.findFragmentById(R.id.main_nav_host) as NavHostFragment
            val manager = host.childFragmentManager
            val details = manager.primaryNavigationFragment as MusicPageFragment
            assertEquals(R.id.music_page, GridAnchor.from(details.arguments)?.source)
            val content = activity.musicPageContent()
            val list = field(activity, "list") as ListView
            val detailAdapter = list.adapter
            val miniPlayer = field(activity, "miniBar") as View
            var previewsCreated = 0
            val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
                override fun onFragmentViewCreated(fm: FragmentManager, fragment: Fragment, view: View, savedInstanceState: android.os.Bundle?) {
                    if (fragment is MusicPageFragment && fragment !== details) previewsCreated++
                }
            }
            instrumentation.runOnMainSync { manager.registerFragmentLifecycleCallbacks(callbacks, false) }
            try {
                repeat(3) {
                    instrumentation.runOnMainSync {
                        activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 400f, 0f, BackEventCompat.EDGE_LEFT))
                    }
                    instrumentation.waitForIdleSync()
                    instrumentation.runOnMainSync {
                        activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(100f, 400f, .4f, BackEventCompat.EDGE_LEFT))
                        activity.onBackPressedDispatcher.dispatchOnBackCancelled()
                    }
                    instrumentation.waitForIdleSync()
                    instrumentation.runOnMainSync {
                        assertEquals(R.id.playlist_songs, activity.navigationController().currentDestination?.id)
                        assertSame(details, manager.primaryNavigationFragment)
                        assertSame("Cancelled back must leave the live content in the current page", details.requireView(), content.parent)
                        assertTrue(content.isShown); assertTrue(list.isShown)
                        assertSame(detailAdapter, list.adapter); assertEquals(1, list.count)
                        assertSame(miniPlayer, field(activity, "miniBar"))
                    }
                }
                assertTrue("The real Fragment back preview must have created the previous music page", previewsCreated > 0)
                assertEquals(1, songRequests.get())
                instrumentation.runOnMainSync {
                    activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 400f, 0f, BackEventCompat.EDGE_LEFT))
                }
                instrumentation.waitForIdleSync()
                instrumentation.runOnMainSync {
                    activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(200f, 400f, .8f, BackEventCompat.EDGE_LEFT))
                    activity.onBackPressedDispatcher.onBackPressed()
                }
                instrumentation.waitForIdleSync()
                instrumentation.runOnMainSync {
                    assertEquals(R.id.music_page, activity.navigationController().currentDestination?.id)
                    assertTrue(activity.musicPageContent().isShown)
                    assertEquals(query, (field(activity, "search") as EditText).text.toString())
                    assertEquals(true, field(activity, "playlistSearchMode"))
                    assertEquals(cursors, field(activity, "searchNextPages"))
                    val restored = field(activity, "playlistSearchGrid") as GridView
                    assertTrue(restored.isShown); assertEquals(count, restored.count)
                    assertTrue(restored.adapter.getItem(0) is OnlinePlaylist)
                }
            } finally {
                instrumentation.runOnMainSync { manager.unregisterFragmentLifecycleCallbacks(callbacks) }
            }
        }
    }
}
