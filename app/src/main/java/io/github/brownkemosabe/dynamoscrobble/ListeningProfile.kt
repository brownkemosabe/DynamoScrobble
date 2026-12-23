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
    /**
     * Rows are (artist, album title, release id). Tracks sharing a release id are one album whoever performs them, so a
     * compilation counts once; without an id, artist and title decide.
     */
    fun countAlbums(rows: List<Triple<String, String, String>>): Int {
        val parent = HashMap<String, String>()
        fun root(x: String): String {
            var r = x
            while (true) { val p = parent.getOrPut(r) { r }; if (p == r) break; r = p }
            parent[x] = r
            return r
        }
        val names = HashSet<String>()
        for ((artist, title, id) in rows) {
            val name = "n|$artist|$title"
            names.add(name)
            val a = root(name)
            if (id.isNotBlank()) { val b = root("i|$id"); if (a != b) parent[b] = a }
        }
        return names.mapTo(HashSet()) { root(it) }.size
    }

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

internal fun DynamoDbHelper.listeningProfile(nowSec: Long, zone: ZoneId): ListeningProfile {
    val from = ProfileCalc.MIN_TS
    val to = nowSec + ProfileCalc.DAY_SEC
    // Quarter hours are fine enough for every time zone in use and far fewer rows than single plays.
    val buckets = ArrayList<Long>()
    readableDatabase.rawQuery(
        "SELECT DISTINCT listened_at / 900 FROM scrobble_history WHERE listened_at BETWEEN $from AND $to", null,
    ).use { c -> while (c.moveToNext()) buckets.add(c.getLong(0) * 900L) }
    val today = Instant.ofEpochSecond(nowSec).atZone(zone).toLocalDate().toEpochDay()

    // Placeholder names are left out here, exactly as on the other Trends figures.
    var songs = 0
    val artists = HashSet<String>()
    readableDatabase.rawQuery("SELECT DISTINCT norm_artist, norm_title FROM scrobble_history WHERE listened_at BETWEEN $from AND $to", null).use { c ->
        while (c.moveToNext()) {
            val a = c.getString(0)
            if (!TrendsQa.realNormalized(a)) continue
            artists.add(a)
            if (TrendsQa.realNormalized(c.getString(1))) songs++
        }
    }
    val albumRows = ArrayList<Triple<String, String, String>>()
    readableDatabase.rawQuery("SELECT DISTINCT norm_artist, album, release_mbid FROM scrobble_history WHERE album <> '' AND listened_at BETWEEN $from AND $to", null).use { c ->
        while (c.moveToNext()) {
            val a = c.getString(0)
            val b = TrackNormalizer.normalizeTitle(c.getString(1))
            if (TrendsQa.realNormalized(a) && TrendsQa.realName(b)) albumRows.add(Triple(a, b, c.getString(2).orEmpty()))
        }
    }

    val weekAgo = nowSec - 7 * ProfileCalc.DAY_SEC
    var obsession: Obsession? = null
    readableDatabase.rawQuery(
        "SELECT norm_artist, norm_title, artist, title, album, COUNT(*) FROM scrobble_history WHERE listened_at BETWEEN $weekAgo AND $to " +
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
    return ListeningProfile(ProfileCalc.streaks(ProfileCalc.localDays(buckets.asSequence(), zone), today), songs, artists.size, ProfileCalc.countAlbums(albumRows), obsession)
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
    withHistorySince(weekStart - week) { rows ->
        for (r in rows) {
            if (!YoutubeMusicGate.countsAsMusic(r.source, r.artist, r.title, r.recordingMbid)) continue
            if (r.listenedAt < weekStart) { if (r.listenedAt < nowSec - week) before++; continue }
            plays++
            if (!TrendsQa.realNormalized(r.normArtist)) continue
            artists.getOrPut(r.normArtist) { Seen(r.artist) }.let { it.plays++; if (provenMusic(r)) it.proven = true }
            if (TrendsQa.realNormalized(r.normTitle)) songs.add(r.normArtist to r.normTitle)
        }
    }
    val new = artists.filter { (k, v) -> v.proven && !exists("SELECT 1 FROM scrobble_history WHERE norm_artist = ? AND listened_at < ?", k, weekStart.toString()) }
    val newSongs = songs.count { (a, t) -> !exists("SELECT 1 FROM scrobble_history WHERE norm_artist = ? AND norm_title = ? AND listened_at < ?", a, t, weekStart.toString()) }
    val top = new.values.filter { it.plays >= 2 }.maxByOrNull { it.plays }?.let { TextFix.line(it.name) to it.plays }
    return WeekRecap(plays, before, new.size, newSongs, top, exists("SELECT 1 FROM scrobble_history WHERE listened_at < ?", weekStart.toString()))
}

/** Certain enough to be called a find: matched on MusicBrainz, or played by a music player rather than a video site. */
private fun provenMusic(r: HistoryListenRow) = r.recordingMbid.isNotBlank() || !r.source.contains("youtube", ignoreCase = true)

/** Artists first heard between two moments, or -1 when nothing was played before [since] (then every artist would count). */
internal fun DynamoDbHelper.newArtistsBetween(since: Long, until: Long): Int {
    val r = readableDatabase
    if (since <= 0L || r.rawQuery("SELECT 1 FROM scrobble_history WHERE listened_at < $since LIMIT 1", null).use { !it.moveToFirst() }) return -1
    var n = 0
    r.rawQuery("SELECT DISTINCT w.norm_artist FROM scrobble_history w WHERE w.listened_at >= $since AND w.listened_at < $until " +
        "AND (w.recording_mbid <> '' OR w.source NOT LIKE '%youtube%') AND NOT EXISTS " +
        "(SELECT 1 FROM scrobble_history o WHERE o.norm_artist = w.norm_artist AND o.listened_at < $since)", null).use { c ->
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
