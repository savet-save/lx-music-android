package cn.toside.music.nativeapp.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

internal enum class ListeningPeriod {
    DAY, MONTH, YEAR;

    fun start(date: LocalDate): LocalDate = when (this) {
        DAY -> date
        MONTH -> date.withDayOfMonth(1)
        YEAR -> date.withDayOfYear(1)
    }

    fun shift(date: LocalDate, amount: Long): LocalDate = when (this) {
        DAY -> date.plusDays(amount)
        MONTH -> date.plusMonths(amount)
        YEAR -> date.plusYears(amount)
    }
}

internal data class ListeningBucket(val start: ZonedDateTime, val end: ZonedDateTime, val millis: Long = 0)
internal data class RankedTrack(val title: String, val artist: String, val plays: Int)
internal data class RankedArtist(val name: String, val millis: Long)
internal data class ListeningSummary(
    val totalMillis: Long,
    val averageMillis: Long,
    val trend: List<ListeningBucket>,
    val tracks: List<RankedTrack>,
    val artists: List<RankedArtist>,
)

/** Slice timestamps let queries split playback across calendar boundaries in the viewing time zone. */
internal class ListeningStats(context: Context, databaseName: String? = "listening-stats.db") {
    private class Database(context: Context, name: String?) : SQLiteOpenHelper(context, name, null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE listening (
                    started INTEGER NOT NULL, ended INTEGER NOT NULL, counted INTEGER,
                    round TEXT NOT NULL, source TEXT NOT NULL, song_id INTEGER NOT NULL,
                    title TEXT NOT NULL, artist TEXT NOT NULL
                )
            """.trimIndent())
            db.execSQL("CREATE INDEX listening_by_end ON listening(ended)")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    private val database = Database(context, databaseName).apply { setWriteAheadLoggingEnabled(databaseName != null) }
    private val writes = Channel<() -> Unit>(Channel.UNLIMITED)
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()
    @Volatile var generation = 0L
        private set

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            for (write in writes) {
                runCatching(write).onSuccess { revision.update { it + 1 } }
                    .onFailure { Log.w("ListeningStats", "Could not write listening statistics", it) }
            }
        }
    }

    fun record(round: String, song: Song, start: Long, end: Long, counted: Long?) {
        writes.trySend {
            database.writableDatabase.insertOrThrow("listening", null, ContentValues().apply {
                put("started", start)
                put("ended", end)
                put("counted", counted)
                put("round", round)
                put("source", song.source)
                put("song_id", song.id)
                put("title", song.title)
                put("artist", song.artist)
            })
        }
    }

    suspend fun clear() {
        val result = CompletableDeferred<Unit>()
        generation++
        writes.trySend {
            try {
                database.writableDatabase.delete("listening", null, null)
                result.complete(Unit)
            } catch (error: Exception) {
                result.completeExceptionally(error)
                throw error
            }
        }
        result.await()
    }

    suspend fun summary(period: ListeningPeriod, date: LocalDate, zone: ZoneId): ListeningSummary =
        withContext(Dispatchers.IO) {
            val today = LocalDate.now(zone)
            val firstDay = period.start(date)
            val endDay = minOf(period.shift(firstDay, 1), today.plusDays(1))
            val end = endDay.atStartOfDay(zone)
            val buckets = buildList {
                var begin = firstDay.atStartOfDay(zone)
                while (begin < end) {
                    val next = when (period) {
                        ListeningPeriod.DAY -> begin.plusHours(1)
                        ListeningPeriod.MONTH -> begin.toLocalDate().plusDays(1).atStartOfDay(zone)
                        ListeningPeriod.YEAR -> begin.toLocalDate().plusMonths(1).atStartOfDay(zone)
                    }
                    val boundary = minOf(next, end)
                    add(ListeningBucket(begin, boundary))
                    begin = boundary
                }
            }
            val startMillis = firstDay.atStartOfDay(zone).toInstant().toEpochMilli()
            val endMillis = end.toInstant().toEpochMilli()
            val boundaries = buckets.map { it.end.toInstant().toEpochMilli() }.toLongArray()
            val times = LongArray(buckets.size)
            val tracks = mutableMapOf<Pair<String, Long>, RankedTrack>()
            val artists = mutableMapOf<String, Long>()
            val rounds = mutableSetOf<String>()
            database.readableDatabase.rawQuery(
                "SELECT started, ended, counted, round, source, song_id, title, artist FROM listening " +
                    "WHERE ended >= ? AND started < ? ORDER BY ended",
                arrayOf(startMillis.toString(), endMillis.toString())
            ).use { rows ->
                while (rows.moveToNext()) {
                    val start = maxOf(startMillis, rows.getLong(0))
                    val finish = minOf(endMillis, rows.getLong(1))
                    val artist = rows.getString(7)
                    if (!rows.isNull(2) && rows.getLong(2) in startMillis until endMillis) {
                        val key = rows.getString(4) to rows.getLong(5)
                        tracks[key] = RankedTrack(rows.getString(6), artist, (tracks[key]?.plays ?: 0) + 1)
                    }
                    if (finish <= start) continue
                    rounds.add(rows.getString(3))
                    var position = boundaries.binarySearch(start + 1).let { if (it < 0) -it - 1 else it }
                    var point = start
                    while (point < finish && position < times.size) {
                        val next = minOf(finish, boundaries[position])
                        times[position++] += next - point
                        point = next
                    }
                    val names = artist.split('、', '；', ';').map(String::trim).filter(String::isNotEmpty).distinct()
                    names.forEachIndexed { index, name ->
                        val duration = finish - start
                        val share = duration / names.size + if (index < duration % names.size) 1 else 0
                        artists[name] = (artists[name] ?: 0) + share
                    }
                }
            }
            val total = times.sum()
            val averageDivisor = if (period == ListeningPeriod.DAY) rounds.size.toLong() else endDay.toEpochDay() - firstDay.toEpochDay()
            ListeningSummary(total, total / averageDivisor.coerceAtLeast(1),
                buckets.mapIndexed { index, bucket -> bucket.copy(millis = times[index]) },
                tracks.values.sortedWith(compareByDescending<RankedTrack> { it.plays }.thenBy { it.title }).take(5),
                artists.map { (name, millis) -> RankedArtist(name, millis) }
                    .sortedWith(compareByDescending<RankedArtist> { it.millis }.thenBy { it.name }).take(5))
        }

    companion object {
        private var instance: ListeningStats? = null

        @Synchronized
        fun get(context: Context): ListeningStats =
            instance ?: ListeningStats(context.applicationContext).also { instance = it }
    }
}
