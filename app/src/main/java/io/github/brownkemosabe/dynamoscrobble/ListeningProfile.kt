package io.github.brownkemosabe.dynamoscrobble

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** One play of one song. */
data class SongPlay(val listenedAt: Long, val source: String, val spotifyUri: String = "")

/** Everything the phone knows about one song, from local history only. */
data class SongStats(val plays: List<SongPlay>, val bySource: List<Pair<String, Int>>) {
    val count get() = plays.size
    val lastAt get() = plays.firstOrNull()?.listenedAt ?: 0L
    val firstAt get() = plays.lastOrNull()?.listenedAt ?: 0L
}

data class Streaks(val current: Int, val longest: Int)

data class Obsession(val artist: String, val title: String, val album: String, val plays: Int)

data class ListeningProfile(val streaks: Streaks, val songs: Int, val artists: Int, val albums: Int, val obsession: Obsession?)

/** Whole-history figures. Pure rules live here so they can be tested without a phone. */
object ProfileCalc {
    /** 1 Jan 2000: anything earlier is a broken timestamp, not a play. */
    const val MIN_TS = 946_684_800L
    const val DAY_SEC = 86_400L
    const val OBSESSION_MIN_PLAYS = 3

    /** Distinct local calendar days. Each time uses the offset in force on that date, so summer time cannot split or join days. */
    fun localDays(timestamps: Sequence<Long>, zone: ZoneId): List<Long> =
        timestamps.map { Instant.ofEpochSecond(it).atZone(zone).toLocalDate().toEpochDay() }.toSortedSet().toList()

    /** A streak is still current when the last play was today or yesterday: today is not over yet. */
    fun streaks(sortedDays: List<Long>, today: Long): Streaks {
        val days = sortedDays.filter { it <= today }
        if (days.isEmpty()) return Streaks(0, 0)
        var run = 1
        var longest = 1
        for (i in 1 until days.size) {
            run = if (days[i] == days[i - 1] + 1) run + 1 else 1
            if (run > longest) longest = run
        }
        return Streaks(if (days.last() >= today - 1) run else 0, longest)
    }

    /** Newest first. The same play reported twice counts once, by the same windows the rest of the app uses. */
    fun songStats(newestFirst: List<SongPlay>): SongStats {
        val kept = ArrayList<SongPlay>(newestFirst.size)
        for (p in newestFirst) {
            val prev = kept.lastOrNull()
            if (prev == null || !ListenDedup.samePlay(prev.listenedAt, prev.source, p.listenedAt, p.source)) kept.add(p)
        }
        val bySource = kept.groupingBy { TrendsCalculator.formatPlayerDisplay(it.source, it.spotifyUri) }.eachCount()
            .toList().sortedByDescending { it.second }
        return SongStats(kept, bySource)
    }
}

internal fun DynamoDbHelper.songStats(normArtist: String, normTitle: String): SongStats {
    val out = ArrayList<SongPlay>()
    readableDatabase.rawQuery(
        "SELECT listened_at, source, spotify_uri FROM scrobble_history WHERE norm_artist = ? AND norm_title = ? ORDER BY listened_at DESC",
        arrayOf(normArtist, normTitle),
    ).use { c -> while (c.moveToNext()) out.add(SongPlay(c.getLong(0), c.getString(1), c.getString(2))) }
    return ProfileCalc.songStats(out)
}

/** What a saved set of figures was worked out from: the plays held, and the clock. */
data class FiguresStamp(val plays: String, val hour: Long, val day: String, val zone: String) {
    /** How far saved figures can still be trusted. Streaks and week figures belong to one day; the size of the library does not. */
    enum class Match { SAME, SAME_DAY, OLDER }

    fun match(now: FiguresStamp): Match = when {
        this == now -> Match.SAME
        day == now.day && zone == now.zone -> Match.SAME_DAY
        else -> Match.OLDER
    }

    companion object {
        fun of(plays: String, nowSec: Long, zone: ZoneId) =
            FiguresStamp(plays, nowSec / 3600L, HistoryDays.dayOf(nowSec, zone).toString(), zone.id)
    }
}

/** The last All time and Last 7 days figures, kept so both cards are there when Trends opens. Change the keys when a rule changes. */
object SavedFigures {
    const val PROFILE_KEY = "trends.profile.v1"
    const val WEEK_KEY = "trends.week.v1"

    private fun head(s: FiguresStamp) = org.json.JSONObject().put("plays", s.plays).put("hour", s.hour).put("day", s.day).put("zone", s.zone)
    private fun stamp(o: org.json.JSONObject) = FiguresStamp(o.getString("plays"), o.getLong("hour"), o.getString("day"), o.getString("zone"))

    fun encode(s: FiguresStamp, p: ListeningProfile): String = head(s)
        .put("current", p.streaks.current).put("longest", p.streaks.longest)
        .put("songs", p.songs).put("artists", p.artists).put("albums", p.albums)
        .apply { p.obsession?.let { put("top", org.json.JSONObject().put("artist", it.artist).put("title", it.title).put("album", it.album).put("plays", it.plays)) } }
        .toString()

    fun encode(s: FiguresStamp, w: WeekRecap): String = head(s)
        .put("count", w.plays).put("before", w.playsBefore).put("artists", w.newArtists).put("songs", w.newSongs).put("past", w.hasPast)
        .apply { w.topNew?.let { put("top", it.first).put("topPlays", it.second) } }
        .toString()

    /** Null for anything missing or unreadable: the figures are then simply worked out again. */
    fun profile(raw: String?): Pair<FiguresStamp, ListeningProfile>? = runCatching {
        val o = org.json.JSONObject(raw!!)
        val top = o.optJSONObject("top")?.let { Obsession(it.getString("artist"), it.getString("title"), it.getString("album"), it.getInt("plays")) }
        stamp(o) to ListeningProfile(Streaks(o.getInt("current"), o.getInt("longest")), o.getInt("songs"), o.getInt("artists"), o.getInt("albums"), top)
    }.getOrNull()

    fun week(raw: String?): Pair<FiguresStamp, WeekRecap>? = runCatching {
        val o = org.json.JSONObject(raw!!)
        val top = if (o.has("top")) o.getString("top") to o.getInt("topPlays") else null
        stamp(o) to WeekRecap(o.getInt("count"), o.getInt("before"), o.getInt("artists"), o.getInt("songs"), top, o.getBoolean("past"))
    }.getOrNull()
}

/** [check] runs between rows, so work nobody is waiting for can stop. */
internal fun DynamoDbHelper.listeningProfile(nowSec: Long, zone: ZoneId, check: () -> Unit = {}): ListeningProfile {
    val times = ArrayList<String>()
    var mark = System.nanoTime()
    fun lap(name: String) { val t = System.nanoTime(); times.add("$name ${(t - mark) / 1_000_000L}"); mark = t; check() }
    leftOutIds()
    val from = ProfileCalc.MIN_TS
    val to = nowSec + ProfileCalc.DAY_SEC
    // Quarter hours are fine enough for every time zone in use and far fewer rows than single plays.
    val buckets = ArrayList<Long>()
    readableDatabase.rawQuery(
        "SELECT DISTINCT listened_at / 900 FROM scrobble_history WHERE listened_at BETWEEN $from AND $to AND ${LeftOutPlays.COUNTS}", null,
    ).use { c -> while (c.moveToNext()) buckets.add(c.getLong(0) * 900L) }
    lap("days")
    val today = Instant.ofEpochSecond(nowSec).atZone(zone).toLocalDate().toEpochDay()

    // Placeholder names are left out here, exactly as on the other Trends figures.
    var songs = 0
    val artists = HashSet<String>()
    readableDatabase.rawQuery("SELECT DISTINCT norm_artist, norm_title FROM scrobble_history WHERE listened_at BETWEEN $from AND $to AND ${LeftOutPlays.COUNTS}", null).use { c ->
        while (c.moveToNext()) {
            val a = c.getString(0)
            if (!TrendsQa.realNormalized(a)) continue
            artists.add(a)
            if (TrendsQa.realNormalized(c.getString(1))) songs++
        }
    }
    lap("songs")
    // The same grouping as Top albums, so the two can never disagree on what one album is.
    val parts = ArrayList<AlbumPlays>()
    readableDatabase.rawQuery("SELECT norm_artist, album, release_mbid, COUNT(*), MAX(listened_at) FROM scrobble_history WHERE album <> '' AND listened_at BETWEEN $from AND $to AND ${LeftOutPlays.COUNTS} GROUP BY norm_artist, album, release_mbid", null).use { c ->
        while (c.moveToNext()) {
            check()
            if (c.getString(1).isNotBlank()) parts.add(AlbumPlays.of(c.getString(0), c.getString(1), c.getString(2).orEmpty(), c.getInt(3), c.getLong(4)))
        }
    }
    lap("album rows ${parts.size}")
    val albums = AlbumGroups(parts).count()
    lap("albums")

    // The same seven calendar days as the 7 Days range and the Last 7 days card.
    val weekAgo = Instant.ofEpochSecond(nowSec).atZone(zone).toLocalDate().minusDays(6).atStartOfDay(zone).toEpochSecond()
    var obsession: Obsession? = null
    readableDatabase.rawQuery(
        "SELECT norm_artist, norm_title, artist, title, album, COUNT(*) FROM scrobble_history WHERE listened_at BETWEEN $weekAgo AND $to AND ${LeftOutPlays.COUNTS} " +
            "GROUP BY norm_artist, norm_title HAVING COUNT(*) >= ${ProfileCalc.OBSESSION_MIN_PLAYS} ORDER BY COUNT(*) DESC, MAX(listened_at) DESC", null,
    ).use { c ->
        // Rows can hold one play twice (two sources), so go on until no later song could still have more real plays.
        while (c.moveToNext() && c.getInt(5) > (obsession?.plays ?: 0)) {
            if (!TrendsQa.realTrack(c.getString(2), c.getString(3)) || !YoutubeMusicGate.plausibleArtist(c.getString(2))) continue
            val n = songStats(c.getString(0), c.getString(1)).plays.count { it.listenedAt in weekAgo..to }
            if (n >= ProfileCalc.OBSESSION_MIN_PLAYS && n > (obsession?.plays ?: 0)) {
                obsession = Obsession(c.getString(2), c.getString(3), c.getString(4), n)
            }
        }
    }
    lap("top song")
    val streaks = ProfileCalc.streaks(ProfileCalc.localDays(buckets.asSequence(), zone), today)
    lap("streaks")
    android.util.Log.i("Trends", "all time parts, ms: ${times.joinToString()}")
    return ListeningProfile(streaks, songs, artists.size, albums, obsession)
}

/** Day headings for the history list. */
object HistoryDays {
    fun dayOf(ts: Long, zone: ZoneId): LocalDate = Instant.ofEpochSecond(ts).atZone(zone).toLocalDate()

    fun label(day: LocalDate, today: LocalDate, todayText: String, yesterdayText: String): String = when {
        day == today -> todayText
        day == today.minusDays(1) -> yesterdayText
        day.year == today.year -> day.format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM", java.util.Locale.US))
        else -> day.format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM yyyy", java.util.Locale.US))
    }
}

/** The last seven days against the same stretch of the seven before, and what was heard for the first time. */
data class WeekRecap(val plays: Int, val playsBefore: Int, val newArtists: Int, val newSongs: Int, val topNew: Pair<String, Int>?,
    /** False for a new listener: with nothing earlier, "new this week" would mean everything. */
    val hasPast: Boolean = true) {
    /** Percent change, or null when the week before is too thin to compare with. */
    val change: Int? get() = if (playsBefore < 20) null else Math.round((plays - playsBefore) * 100.0 / playsBefore).toInt()
}

/** [weekStart] is the first second of the 7-day window Trends uses, so both show the same number of plays. */
internal fun DynamoDbHelper.weekRecap(weekStart: Long, nowSec: Long): WeekRecap {
    val week = 7 * ProfileCalc.DAY_SEC
    val db = readableDatabase
    fun exists(sql: String, vararg a: String) = db.rawQuery("$sql LIMIT 1", a).use { it.moveToFirst() }
    var before = 0; var plays = 0
    class Seen(var name: String, var plays: Int = 0, var proven: Boolean = false)
    val artists = HashMap<String, Seen>(); val songs = HashSet<Pair<String, String>>()
    withMusicSince(weekStart - week) { rows ->
        for (r in rows) {
            if (r.listenedAt < weekStart) { if (r.listenedAt < nowSec - week) before++; continue }
            plays++
            if (!TrendsQa.realNormalized(r.normArtist)) continue
            artists.getOrPut(r.normArtist) { Seen(r.artist) }.let { it.plays++; if (provenMusic(r)) it.proven = true }
            if (TrendsQa.realNormalized(r.normTitle)) songs.add(r.normArtist to r.normTitle)
        }
    }
    val new = artists.filter { (k, v) -> v.proven && !exists("SELECT 1 FROM scrobble_history WHERE norm_artist = ? AND listened_at < ? AND ${LeftOutPlays.COUNTS}", k, weekStart.toString()) }
    val newSongs = songs.count { (a, t) -> !exists("SELECT 1 FROM scrobble_history WHERE norm_artist = ? AND norm_title = ? AND listened_at < ? AND ${LeftOutPlays.COUNTS}", a, t, weekStart.toString()) }
    val top = new.values.filter { it.plays >= 2 }.maxByOrNull { it.plays }?.let { TextFix.line(it.name) to it.plays }
    return WeekRecap(plays, before, new.size, newSongs, top, exists("SELECT 1 FROM scrobble_history WHERE listened_at < ?", weekStart.toString()))
}

/** Certain enough to be called a find: matched on MusicBrainz, or played by a music player rather than a video site. */
private fun provenMusic(r: HistoryListenRow) = r.recordingMbid.isNotBlank() || !r.source.contains("youtube", ignoreCase = true)

/** Artists first heard between two moments, or -1 when nothing was played before [since] (then every artist would count). */
internal fun DynamoDbHelper.newArtistsBetween(since: Long, until: Long): Int {
    leftOutIds()
    val r = readableDatabase
    if (since <= 0L || r.rawQuery("SELECT 1 FROM scrobble_history WHERE listened_at < $since LIMIT 1", null).use { !it.moveToFirst() }) return -1
    var n = 0
    r.rawQuery("SELECT DISTINCT w.norm_artist FROM scrobble_history w WHERE w.listened_at >= $since AND w.listened_at < $until AND w.id NOT IN (SELECT id FROM left_out_plays) " +
        "AND (w.recording_mbid <> '' OR w.source NOT LIKE '%youtube%') AND NOT EXISTS " +
        "(SELECT 1 FROM scrobble_history o WHERE o.norm_artist = w.norm_artist AND o.listened_at < $since AND o.id NOT IN (SELECT id FROM left_out_plays))", null).use { c ->
        while (c.moveToNext()) if (TrendsQa.realNormalized(c.getString(0))) n++
    }
    return n
}

/** MusicBrainz recording id stored with any play of the song, and whether it is loved. */
internal fun DynamoDbHelper.songMarks(normArtist: String, normTitle: String): Pair<String, Boolean> =
    readableDatabase.rawQuery(
        "SELECT MAX(recording_mbid), MAX(loved) FROM scrobble_history WHERE norm_artist = ? AND norm_title = ?", arrayOf(normArtist, normTitle),
    ).use { if (it.moveToFirst()) it.getString(0).orEmpty() to (it.getInt(1) == 1) else "" to false }

internal fun DynamoDbHelper.setLoved(normArtist: String, normTitle: String, loved: Boolean) {
    writableDatabase.execSQL("UPDATE scrobble_history SET loved = ? WHERE norm_artist = ? AND norm_title = ?", arrayOf<Any>(if (loved) 1 else 0, normArtist, normTitle))
}
