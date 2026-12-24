package cn.toside.music.nativeapp.online

import android.util.Log
import cn.toside.music.nativeapp.data.Song
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in public metadata check; no audio is resolved or downloaded. */
@RunWith(AndroidJUnit4::class)
class AggregatedSearchLiveTest {
    @Test fun neteaseSongsReturnNewResultsOnSingleProviderAndAggregatedPages() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveProviders") == "true")
        val catalog = SearchCatalog()
        val query = "周杰伦"

        fun neteaseIds(page: SearchPage<Song>): Set<Long> {
            assertFalse("NetEase must respond", "wy" in page.failedSources)
            val songs = page.items.filter { it.source == "wy" }
            assertTrue("NetEase must return songs", songs.isNotEmpty())
            songs.forEach { song ->
                assertTrue(song.title.isNotBlank())
                assertEquals(song.id, JSONObject(song.sourceInfo!!).getLong("songmid"))
            }
            return songs.map { it.id }.toSet()
        }

        val singleFirst = catalog.songs(query, source = "wy")
        val singleFirstIds = neteaseIds(singleFirst)
        assertEquals(2, singleFirst.nextPages["wy"])
        val singleSecondIds = neteaseIds(catalog.songs(query, source = "wy", cursor = singleFirst.nextPages))
        assertTrue("NetEase page two must include new songs", (singleSecondIds - singleFirstIds).isNotEmpty())

        val aggregateFirst = catalog.songs(query)
        val aggregateFirstIds = neteaseIds(aggregateFirst)
        assertTrue("Aggregated search must include another provider", aggregateFirst.items.any { it.source != "wy" })
        assertEquals(2, aggregateFirst.nextPages["wy"])
        val aggregateSecondIds = neteaseIds(catalog.songs(query, cursor = aggregateFirst.nextPages))
        assertTrue("Aggregated NetEase page two must include new songs", (aggregateSecondIds - aggregateFirstIds).isNotEmpty())
        Log.i("AggregatedSearch", "wy single pages=${singleFirstIds.size},${singleSecondIds.size}; " +
            "aggregate pages=${aggregateFirstIds.size},${aggregateSecondIds.size}; " +
            "aggregate sources=${aggregateFirst.items.map { it.source }.toSet()}")
    }

    @Test fun defaultSongAndPlaylistSearchReturnsRealProviderMetadata() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveProviders") == "true")
        val songs = SearchCatalog().songs("周杰伦")
        assertTrue(songs.items.isNotEmpty())
        songs.items.forEach { song ->
            assertTrue(song.source in SearchCatalog.sources)
            assertEquals(song.source, JSONObject(song.sourceInfo!!).getString("source"))
        }
        Log.i("AggregatedSearch", "songs=${songs.items.size}, sources=${songs.items.map { it.source }.toSet()}, unavailable=${songs.failedSources}")
        val playlists = SearchCatalog().playlists("周杰伦")
        assertTrue(playlists.items.isNotEmpty()); assertTrue(playlists.items.all { it.source in SearchCatalog.sources })
        Log.i("AggregatedSearch", "playlists=${playlists.items.size}, sources=${playlists.items.map { it.source }.toSet()}, unavailable=${playlists.failedSources}")
    }
}
