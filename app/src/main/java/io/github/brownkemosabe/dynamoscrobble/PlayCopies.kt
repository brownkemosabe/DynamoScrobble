package io.github.brownkemosabe.dynamoscrobble

import android.database.sqlite.SQLiteDatabase

/**
 * One play that reached the history twice. An account can hold a song once from its streaming link, dated when it ended, and once more
 * from an import without a player's name, dated when it began. The copy is left out of the figures; the history keeps both.
 */
internal object PlayCopies {
    data class Play(val id: Long, val at: Long, val seconds: Long, val artist: String, val title: String, val source: String)

    private const val SAME_MOMENT = 120L
    private const val END_SLACK = 90L
    private const val REACH = 3_600L
    /** A song may end this long after it began when it was paused on the way. Longer than that is a second play. */
    private const val PAUSED = 1_800L
    /** Names given to plays that arrived without saying which app played them. */
    private val NAMELESS = setOf("listenbrainz", "last.fm", "lastfm", "import", "")
    fun nameless(source: String) = source.trim().lowercase(java.util.Locale.US) in NAMELESS

    /** Ids of the copies in [plays], which are in order of time. A play stands for one copy only, so a song heard twice stays two. */
    fun find(plays: List<Play>): Set<Long> = pairs(plays).keys

    /** Each copy, with the play it is a copy of. */
    fun pairs(plays: List<Play>): Map<Long, Long> {
        val out = HashMap<Long, Long>()
        val taken = HashMap<Long, HashSet<String>>() // by the play that is kept: the sources it already stands for
        fun free(keep: Play, copy: Play) = keep.id !in out && copy.source !in (taken[keep.id] ?: emptySet<String>())
        fun leave(copy: Play, keep: Play) { out[copy.id] = keep.id; taken.getOrPut(keep.id) { HashSet() }.add(copy.source) }
        for (i in plays.indices) {
            val u = plays[i]
            if (u.id in out || !nameless(u.source)) continue
            var from = i
            while (from > 0 && u.at - plays[from - 1].at <= SAME_MOMENT) from--
            var best: Play? = null; var rank = Int.MAX_VALUE; var otherSince = false
            var k = from
            while (k < plays.size && plays[k].at - u.at <= REACH) {
                val n = plays[k++]
                if (n.id == u.id || n.artist != u.artist) { if (n.artist != u.artist && n.at > u.at + 5) otherSince = true; continue }
                val gap = n.at - u.at
                if (n.source != u.source && !nameless(n.source) && free(n, u)) {
                    val fits = n.seconds > 0 && kotlin.math.abs(gap - n.seconds) <= END_SLACK
                    val r = when {
                        n.title == u.title && fits -> 0
                        n.title == u.title && kotlin.math.abs(gap) <= SAME_MOMENT -> 1
                        // Paused on the way: it ended much later, but nothing else was played in between.
                        n.title == u.title && gap in 1..PAUSED && !otherSince -> 2
                        // The two services spell the title differently, but one ends exactly when the other says.
                        n.title != u.title && n.seconds > 0 && kotlin.math.abs(gap - n.seconds) <= 15 -> 3
                        else -> Int.MAX_VALUE
                    }
                    if (r < rank) { rank = r; best = n }
                }
                if (n.title != u.title && n.at > u.at + 5) otherSince = true
            }
            best?.let { leave(u, it) }
        }
        // Two services that both name themselves: the same moment, or one at the start and one at the end.
        for (i in plays.indices) {
            val a = plays[i]
            if (a.id in out || nameless(a.source)) continue
            var k = i + 1
            while (k < plays.size && plays[k].at - a.at <= REACH) {
                val b = plays[k++]
                if (b.id in out || nameless(b.source) || b.source.equals(a.source, true) || b.artist != a.artist || b.title != a.title || !free(a, b)) continue
                val gap = b.at - a.at; val length = maxOf(a.seconds, b.seconds)
                if (gap <= SAME_MOMENT || (length > 0 && kotlin.math.abs(gap - length) <= END_SLACK)) leave(b, a)
            }
        }
        return out
    }

    /** Every row that is the same play as [id], itself included: the play that is kept and all its copies. */
    fun together(db: SQLiteDatabase, id: Long, at: Long): Set<Long> {
        val pairs = pairs(read(db, at - 3 * REACH, at + 3 * REACH))
        val kept = pairs[id] ?: id
        return pairs.filterValues { it == kept }.keys + kept + id
    }

    /** Read in pages: one long cursor starts over for every window it fills. */
    fun read(db: SQLiteDatabase, since: Long, until: Long = Long.MAX_VALUE): List<Play> {
        val out = ArrayList<Play>()
        var at = since; var id = Long.MIN_VALUE
        while (true) {
            val before = out.size
            db.rawQuery("SELECT id, listened_at, duration_ms / 1000, norm_artist, norm_title, source FROM scrobble_history " +
                "WHERE listened_at >= $at AND listened_at <= $until AND (listened_at > $at OR id > $id) ORDER BY listened_at, id LIMIT 5000", null).use { c ->
                while (c.moveToNext()) out.add(Play(c.getLong(0), c.getLong(1), c.getLong(2), c.getString(3), c.getString(4), c.getString(5)))
            }
            if (out.size - before < 5000) return out
            at = out.last().at; id = out.last().id
        }
    }
}
