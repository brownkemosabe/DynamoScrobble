package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.preference.PreferenceManager

/**
 * The one rule for what counts as music, for every source and every figure. It never deletes a play: what it leaves out stays in the
 * history. Not being on MusicBrainz is never a reason to leave something out, or small and local bands would vanish.
 */
object MusicRule {
    /** What is known about one artist or channel across the whole history. */
    data class Channel(val artist: String, val name: String, val plays: Int, val videoPlays: Int, val matched: Boolean, val spokenTitles: Int,
        /** Plays left out one by one because of their own title or name. */ val leftOutSingly: Int = 0) {
        /** The answer without the listener: the channel is spoken, or not one of its plays counts. */
        val music get() = !isSpokenChannel(this) && leftOutSingly < plays
    }

    private val PODCAST = Regex("\\bpodcasts?\\b", RegexOption.IGNORE_CASE)
    private val SPOKEN_APPS = listOf("podcast", "audible", "castbox", "pocketcasts", "antennapod", "audiobook")
    private val VIDEO_APPS = listOf("netflix", "primevideo", "amazon.avod", "hotstar", "disney", "hbomax", "hulu")

    fun isVideoSite(source: String) = source.contains("youtube", ignoreCase = true)

    /** An app for talk or films. Its plays count only with a MusicBrainz id. */
    fun spokenApp(source: String) = source.lowercase(java.util.Locale.US).let { s -> SPOKEN_APPS.any { it in s } || VIDEO_APPS.any { it in s } }

    fun episodeLink(uri: String) = uri.contains("episode", ignoreCase = true) || uri.contains("spotify:show", ignoreCase = true) || uri.contains("/show/", ignoreCase = true)

    /**
     * A video channel is left out whole when none of its plays was ever matched to a recording and it either calls itself a podcast or
     * has at least two different titles that are clearly spoken. One such title proves nothing.
     */
    fun isSpokenChannel(c: Channel) = c.videoPlays > 0 && !c.matched && (PODCAST.containsMatchIn(c.name) || c.spokenTitles >= 2)

    fun spokenTitle(title: String) = YoutubeMusicGate.isSpokenTitle(title)

    /** Whether a MusicBrainz id can change if a play, or its whole channel, counts. Everywhere else a play counts with or without one. */
    fun idDecides(source: String, uri: String) = isVideoSite(source) || spokenApp(source) || episodeLink(uri)
}

/** Adds plays up into channels. They may come in any order; a channel goes by the name on its newest play. */
internal class ChannelTally {
    private class C { var name = ""; var newest = Long.MIN_VALUE; var plays = 0; var video = 0; var matched = false; var single = 0; val spoken = HashSet<String>() }
    private val all = HashMap<String, C>()
    // Plays of one song usually follow each other, so its title is judged once and not for every play.
    private var title: String? = null
    private var name = ""
    private var spoken = false
    private var counts = true

    fun add(artist: String, playName: String, playTitle: String, normTitle: String, source: String, matched: Boolean, at: Long) {
        val e = all.getOrPut(artist) { C() }
        if (e.plays++ == 0 || at > e.newest) { e.newest = at; e.name = playName }
        if (matched) e.matched = true
        if (!MusicRule.isVideoSite(source)) return
        e.video++
        if (playTitle != title || playName != name) {
            title = playTitle; name = playName
            spoken = MusicRule.spokenTitle(playTitle)
            counts = YoutubeMusicGate.countsAsMusic(source, playName, playTitle, "")
        }
        if (spoken) e.spoken.add(normTitle)
        if (!matched && !counts) e.single++
    }

    fun channels(): List<MusicRule.Channel> = all.map { (a, e) -> MusicRule.Channel(a, e.name, e.plays, e.video, e.matched, e.spoken.size, e.single) }
}

/** The listener's own word on a channel or artist, which beats every rule. Kept in the settings backup. */
object MusicMarks {
    const val NOT_MUSIC = "not_music_artists"
    const val IS_MUSIC = "is_music_artists"

    enum class Mark { NONE, MUSIC, NOT_MUSIC }

    private fun prefs(c: Context) = PreferenceManager.getDefaultSharedPreferences(c)
    fun notMusic(c: Context): Set<String> = prefs(c).getStringSet(NOT_MUSIC, null).orEmpty().toSet()
    fun music(c: Context): Set<String> = prefs(c).getStringSet(IS_MUSIC, null).orEmpty().toSet()
    fun of(c: Context, normArtist: String) = when (normArtist) { in notMusic(c) -> Mark.NOT_MUSIC; in music(c) -> Mark.MUSIC; else -> Mark.NONE }

    fun set(c: Context, normArtist: String, mark: Mark) {
        if (normArtist.isBlank()) return
        prefs(c).edit()
            .putStringSet(NOT_MUSIC, if (mark == Mark.NOT_MUSIC) notMusic(c) + normArtist else notMusic(c) - normArtist)
            .putStringSet(IS_MUSIC, if (mark == Mark.MUSIC) music(c) + normArtist else music(c) - normArtist).apply()
        DynamoDbHelper.get(c).marksChanged()
    }
}

/**
 * The plays left out of the figures, by row id, in a small table of their own so every query can ask the same question. The history
 * itself is never changed.
 */
internal class LeftOutPlays(private val context: Context, private val load: (String) -> String?, private val save: (String, String) -> Unit, private val changed: () -> Unit) {
    /** Second copies of a play (see [PlayCopies]), among the ids left out. */
    @Volatile var copies: Set<Long> = emptySet()
        private set
    private var settledKey = ""
    private var settled: Set<Long> = emptySet()

    /** Going over the whole history takes seconds, so what is older than a few days is kept until it changes. */
    private fun findCopies(db: SQLiteDatabase): Set<Long> {
        val cut = (System.currentTimeMillis() / 1000L / 86_400L - 3L) / 7L * 7L * 86_400L // moves once a week
        val key = db.rawQuery("SELECT COUNT(*), COALESCE(SUM(id), 0) FROM scrobble_history WHERE listened_at < $cut", null).use { c -> c.moveToFirst(); "2|$cut|${c.getLong(0)}|${c.getLong(1)}" }
        if (key != settledKey) {
            val kept = load(COPIES_KEY)?.split("\n")?.takeIf { it.size == 2 && it[0] == key }
            settled = if (kept != null) kept[1].split(",").mapNotNullTo(HashSet()) { it.toLongOrNull() } else {
                val all = PlayCopies.read(db, 0L)
                val old = all.filter { it.at < cut }.mapTo(HashSet()) { it.id }
                PlayCopies.find(all).filterTo(HashSet()) { it in old }.also { save(COPIES_KEY, key + "\n" + it.joinToString(",")) }
            }
            settledKey = key
        }
        val recent = PlayCopies.read(db, cut - 7_200L)
        val young = recent.filter { it.at >= cut }.mapTo(HashSet()) { it.id }
        return settled + PlayCopies.find(recent).filter { it in young }
    }

    @Volatile private var ids: Set<Long> = emptySet()
    @Volatile private var madeFor: String = ""

    fun ids(db: SQLiteDatabase, version: Long): Set<Long> {
        val want = "$version|${MusicMarks.notMusic(context).hashCode()}|${MusicMarks.music(context).hashCode()}"
        if (want == madeFor) return ids
        synchronized(this) {
            if (want == madeFor) return ids
            // On a fresh start last time's list serves at once, so no screen waits for it. It is checked meanwhile, off the lock.
            if (madeFor.isEmpty()) lastTime(db)?.let { old ->
                ids = old
                madeFor = want
                Thread {
                    runCatching { compute(db) }.onSuccess { new ->
                        val differs = synchronized(this) { (madeFor == want && new != old).also { if (it) ids = new } }
                        if (differs) changed()
                    }
                }.apply { isDaemon = true; priority = Thread.NORM_PRIORITY }.start()
                return old
            }
            return compute(db).also { ids = it; if (stored) madeFor = want }
        }
    }

    /** False when the phone could not keep the list: it is then worked out again next time. */
    @Volatile private var stored = true

    private val working = Any()

    private fun compute(db: SQLiteDatabase): Set<Long> = synchronized(working) {
        val twice = findCopies(db)
        copies = twice
        save(ALL_COPIES_KEY, twice.joinToString(","))
        val found = find(db, MusicMarks.notMusic(context), MusicMarks.music(context)) + twice
        // Written only when something changed. Storage that is full must not take the figures down: it is tried again next time.
        try {
            db.execSQL(DDL)
            val kept = HashSet<Long>().also { s -> db.rawQuery("SELECT id FROM left_out_plays", null).use { c -> while (c.moveToNext()) s.add(c.getLong(0)) } }
            if (found != kept) {
                db.beginTransaction()
                try {
                    db.execSQL("DELETE FROM left_out_plays")
                    db.compileStatement("INSERT OR IGNORE INTO left_out_plays(id) VALUES (?)").use { st -> for (id in found) { st.bindLong(1, id); st.executeInsert() } }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            stored = true
        } catch (e: android.database.sqlite.SQLiteException) {
            android.util.Log.w("Trends", "left-out plays not stored: ${e.javaClass.simpleName}")
            stored = false
        }
        found
    }

    /** Null on a first run, or before copies were known. */
    private fun lastTime(db: SQLiteDatabase): Set<Long>? = runCatching {
        copies = (load(ALL_COPIES_KEY) ?: return null).split(",").mapNotNullTo(HashSet()) { it.toLongOrNull() }
        HashSet<Long>().also { s -> db.rawQuery("SELECT id FROM left_out_plays", null).use { c -> while (c.moveToNext()) s.add(c.getLong(0)) } }
    }.getOrNull()

    companion object {
        private const val ALL_COPIES_KEY = "copies.all"
        private const val COPIES_KEY = "copies.v1"
        const val DDL = "CREATE TABLE IF NOT EXISTS left_out_plays (id INTEGER PRIMARY KEY)"
        /** Goes into the WHERE of every query behind a figure. */
        const val COUNTS = "scrobble_history.id NOT IN (SELECT id FROM left_out_plays)"

        /** Every channel heard on a video site, with what its plays say about it. */
        fun channels(db: SQLiteDatabase): List<MusicRule.Channel> {
            // The plus keeps SQLite on the index that holds the source, so no row has to be opened to find the names.
            val artists = db.rawQuery("SELECT norm_artist FROM scrobble_history WHERE source LIKE '%youtube%' GROUP BY +norm_artist", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            val tally = ChannelTally()
            // A few artists at a time and unsorted: one long sorted cursor starts over for every window it fills.
            for (some in artists.chunked(50)) db.rawQuery("SELECT norm_artist, artist, title, norm_title, source, recording_mbid, listened_at FROM scrobble_history " +
                "WHERE norm_artist IN (${some.joinToString(",") { "?" }})", some.toTypedArray()).use { c ->
                while (c.moveToNext()) tally.add(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5).isNotBlank(), c.getLong(6))
            }
            return tally.channels()
        }

        fun find(db: SQLiteDatabase, notMusic: Set<String>, music: Set<String>): Set<Long> {
            val out = HashSet<Long>()
            val whole = notMusic + channels(db).filter { MusicRule.isSpokenChannel(it) }.map { it.artist }.filter { it !in music }
            for (a in whole) db.rawQuery("SELECT id FROM scrobble_history WHERE norm_artist = ?", arrayOf(a)).use { c -> while (c.moveToNext()) out.add(c.getLong(0)) }
            // Single plays with a sign of their own: a video that is not music, an episode link, an app for talk or films.
            val sources = db.rawQuery("SELECT DISTINCT source FROM scrobble_history", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
                .filter { MusicRule.isVideoSite(it) || MusicRule.spokenApp(it) }
            val inList = sources.joinToString(",") { SQLiteDatabaseText.quote(it) }.ifEmpty { "''" }
            db.rawQuery("SELECT id, source, artist, title, spotify_uri, norm_artist FROM scrobble_history WHERE recording_mbid = '' AND (source IN ($inList) OR spotify_uri LIKE '%episode%' OR spotify_uri LIKE '%show%')", null).use { c ->
                while (c.moveToNext()) {
                    if (c.getLong(0) in out || c.getString(5) in music) continue
                    val s = c.getString(1)
                    if (MusicRule.spokenApp(s) || MusicRule.episodeLink(c.getString(4)) || !YoutubeMusicGate.countsAsMusic(s, c.getString(2), c.getString(3), "")) out.add(c.getLong(0))
                }
            }
            return out
        }
    }
}

private object SQLiteDatabaseText { fun quote(s: String): String = android.database.DatabaseUtils.sqlEscapeString(s) }
