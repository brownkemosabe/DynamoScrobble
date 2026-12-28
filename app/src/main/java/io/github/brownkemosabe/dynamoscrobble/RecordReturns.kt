package io.github.brownkemosabe.dynamoscrobble

/** An album (or song) and the number of different days it was played on. */
data class ReturnItem(
    val artist: String,
    /** The album, or the song when [RecordReturns.songs]. */
    val name: String,
    val days: Int,
    val lastPlayed: Long,
    val sample: HistoryListenRow,
    /** Stored artist names and the album key this item stands for, to look up its first play ever. */
    val artists: Set<String>,
    val key: String,
    val isNew: Boolean = false,
)

/** The longest stretch of different songs played in a row from one album. [plays] oldest first; [minutes] null when a length is missing. */
data class AlbumSitting(val plays: List<HistoryListenRow>, val songs: Int, val minutes: Int?)

/**
 * "Records you return to" for one range.
 * A day counts for an album when at least two different songs from it were played on that local calendar day. An album appears from
 * [minDays] such days. When no album does, songs are listed instead: one play makes a day. Plays without an album name are left out of
 * the albums and counted in [withoutAlbum].
 */
data class RecordReturns(val items: List<ReturnItem>, val songs: Boolean, val minDays: Int, val withoutAlbum: Int, val sitting: AlbumSitting?) {
    companion object {
        const val SHOWN = 4
        const val SITTING_SONGS = 4
        const val SITTING_GAP_SEC = 30 * 60L

        /** Two days for up to 30 days, three for longer ranges and the whole history. */
        fun minDays(rangeDays: Int): Int {
            val length = if (TrendsRange.isCustom(rangeDays)) TrendsRange.days(rangeDays).let { (a, b) -> (b.toEpochDay() - a.toEpochDay()).toInt() + 1 } else rangeDays
            return if (length in 1..30) 2 else 3
        }
    }
}

/** The plays of one album title by one artist under one release id. [days] holds (local day, song) pairs, packed. */
internal class AlbumPlays(val sample: HistoryListenRow) {
    var plays = 0
    var latest = 0L
    private var marks = LongArray(4)
    private var used = 0

    /** Plays arrive in time order, so the same song again on the same day usually follows itself. */
    fun add(day: Long, song: Int, at: Long) {
        plays++
        if (at > latest) latest = at
        val mark = (day shl 32) or song.toLong()
        if (used > 0 && marks[used - 1] == mark) return
        if (used == marks.size) marks = marks.copyOf(used * 2)
        marks[used++] = mark
    }

    companion object {
        /** For counting albums from totals, where the days do not matter. */
        fun of(normArtist: String, album: String, release: String, plays: Int, latest: Long) =
            AlbumPlays(HistoryListenRow(0L, "", normArtist, "", album, normArtist, "", 0L, latest, "", release, "", emptyList(), "", "", false)).also { it.plays = plays; it.latest = latest }
    }

    fun marksInto(out: MutableSet<Long>) { for (i in 0 until used) out.add(marks[i]) }
}

/** Groups albums for every figure about them, so Top albums and Records you return to can never disagree on what one album is. */
internal class AlbumGroups(private val buckets: List<AlbumPlays>) {
    private fun List<AlbumPlays>.shared() = any { it.sample.normArtist != this[0].sample.normArtist }
    private fun record(b: AlbumPlays) = b.sample.releaseMbid + "\u0000" + TrackNormalizer.albumKey(b.sample.album)

    // A release shared by several artists (a compilation, a soundtrack, a guest credit) is one album, kept under the artist with
    // most plays on it. The title must agree as well: a stored release id can come from another release that holds the same song.
    private val sharedIds = buckets.filter { it.sample.releaseMbid.isNotBlank() }.groupBy { it.sample.releaseMbid }.filterValues { it.shared() }
        .mapValues { (_, same) -> same.filter { TrendsQa.realNormalized(it.sample.normArtist) } }.filterValues { it.isNotEmpty() && it.shared() }
    private val owners = sharedIds.values.flatten().groupBy { record(it) }.filterValues { it.shared() }.mapValues { (_, same) ->
        same.groupBy { it.sample.normArtist }.entries.sortedWith(compareByDescending<Map.Entry<String, List<AlbumPlays>>> { e -> e.value.sumOf { it.plays } }.thenBy { it.key }).first().key
    }

    private fun ownerOf(b: AlbumPlays) = (if (b.sample.releaseMbid in sharedIds) owners[record(b)] else null) ?: b.sample.normArtist

    private val byOwner = buckets.groupBy { ownerOf(it) }

    class Album(val owner: String, val key: String, val parts: List<AlbumPlays>) {
        val plays = parts.sumOf { it.plays }
        val latest = parts.maxOf { it.latest }
        /** Named after the owner's own most played edition. */
        val sample = (parts.filter { it.sample.normArtist == owner }.ifEmpty { parts }).maxWithOrNull(compareBy<AlbumPlays> { it.plays }.thenBy { it.latest })!!.sample
    }

    private fun realAlbum(raw: String) = TrackNormalizer.normalizeTitle(raw).let { if (it.isEmpty()) !TrackNormalizer.isPlaceholderArtist(raw) else TrendsQa.realName(it) }

    private fun albumsOf(owner: String, own: List<AlbumPlays>) =
        own.filter { realAlbum(it.sample.album) }.groupBy { TrackNormalizer.albumKey(it.sample.album) }.map { (k, parts) -> Album(owner, k, parts) }

    fun count(): Int = byOwner.entries.sumOf { (owner, own) -> if (TrendsQa.realNormalized(owner)) own.filter { realAlbum(it.sample.album) }.distinctBy { TrackNormalizer.albumKey(it.sample.album) }.size else 0 }

    /** Most played first; of two with as many plays, the one played last. */
    fun top(n: Int): List<Album> {
        val best = ArrayList<Album>()
        for ((owner, own) in byOwner.entries.sortedByDescending { e -> e.value.sumOf { it.plays } }) {
            // No album of this artist, or of any after, can still reach the list.
            if (best.size >= n && own.sumOf { it.plays } < best[n - 1].plays) break
            if (!TrendsQa.realNormalized(owner)) continue
            best.addAll(albumsOf(owner, own))
            best.sortWith(ORDER)
            while (best.size > n) best.removeAt(best.lastIndex)
        }
        return best
    }

    /** Albums played on at least [minDays] days with two or more different songs: most days first, then different songs, then the latest play. */
    fun returnedTo(minDays: Int, n: Int): List<Pair<Album, Int>> {
        val found = ArrayList<Triple<Album, Int, Int>>()
        for ((owner, own) in byOwner) {
            if (own.sumOf { it.plays } < 2 * minDays || !TrendsQa.realNormalized(owner)) continue
            for (a in albumsOf(owner, own)) {
                if (a.plays < 2 * minDays) continue
                val marks = HashSet<Long>()
                a.parts.forEach { it.marksInto(marks) }
                val days = marks.groupingBy { it shr 32 }.eachCount().values.count { it >= 2 }
                if (days >= minDays) found.add(Triple(a, days, marks.mapTo(HashSet()) { it and 0xFFFFFFFFL }.size))
            }
        }
        return found.sortedWith(compareByDescending<Triple<Album, Int, Int>> { it.second }.thenByDescending { it.third }.thenByDescending { it.first.latest }.thenBy { it.first.owner }.thenBy { it.first.key })
            .take(n).map { it.first to it.second }
    }

    private companion object {
        val ORDER = compareByDescending<Album> { it.plays }.thenByDescending { it.latest }.thenBy { it.owner }.thenBy { it.key }
    }
}

/** Finds the longest album sitting while plays go by, newest first. */
internal class SittingFinder {
    private var run = ArrayList<HistoryListenRow>()
    private var best: AlbumSitting? = null
    private val recent = ArrayDeque<HistoryListenRow>()
    private var blank: HistoryListenRow? = null

    fun add(r: HistoryListenRow) {
        // One play reported by two sources is one play, also when only one of them knows the album.
        blank?.let { b -> blank = null; if (!ListenDedup.isDuplicate(b, r)) close() }
        if (recent.any { it.album.isNotBlank() && ListenDedup.isDuplicate(it, r) }) return
        recent.addLast(r); if (recent.size > 8) recent.removeFirst()
        if (r.album.isBlank()) { blank = r; return }
        val after = run.lastOrNull()
        if (after != null && !(sameAlbum(after, r) && follows(r, after))) close()
        run.add(r)
    }

    private fun sameAlbum(a: HistoryListenRow, b: HistoryListenRow): Boolean {
        val related = a.normArtist == b.normArtist || (a.releaseMbid.isNotBlank() && a.releaseMbid == b.releaseMbid)
        return related && (a.album == b.album || TrackNormalizer.albumKey(a.album) == TrackNormalizer.albumKey(b.album))
    }

    /** Without a length, the two starts alone are judged. */
    private fun follows(earlier: HistoryListenRow, later: HistoryListenRow) =
        later.listenedAt - (earlier.listenedAt + earlier.durationMs.coerceAtLeast(0L) / 1000L) <= RecordReturns.SITTING_GAP_SEC

    private fun close() {
        val plays = run
        if (plays.isEmpty()) return
        run = ArrayList()
        if (plays.size < RecordReturns.SITTING_SONGS || plays.size < (best?.songs ?: 0)) return
        val songs = plays.mapTo(HashSet()) { it.normTitle }.size
        if (songs < RecordReturns.SITTING_SONGS || !TrendsQa.realNormalized(plays[0].normArtist) || !TrendsQa.realName(TrackNormalizer.albumKey(plays[0].album)) && TrackNormalizer.normalizeTitle(plays[0].album).isNotEmpty()) return
        val minutes = if (plays.all { it.durationMs > 0L }) Math.round(plays.sumOf { it.durationMs } / 60_000.0).toInt() else null
        val b = best
        if (b == null || songs > b.songs || (songs == b.songs && (minutes ?: 0) > (b.minutes ?: 0))) best = AlbumSitting(plays.asReversed().toList(), songs, minutes)
    }

    fun result(): AlbumSitting? { blank = null; close(); return best }
}

/** What the report's pass over the plays leaves behind for the panel, which is worked out afterwards so the report never waits for it. */
class ReturnsLedger internal constructor(private var groups: Lazy<AlbumGroups>?, private var songDays: Map<String, SongDays>?, private val withoutAlbum: Int, private val sitting: AlbumSitting?) {
    private var done: RecordReturns? = null

    /** Plays arrive in time order, so counting changes of day counts different days. */
    internal class SongDays(val sample: HistoryListenRow) {
        val latest = sample.listenedAt
        /** The play that says most about the song: with a link or an id, when one has it. */
        var best = sample
        var plays = 0
        var days = 0
        private var last = Long.MIN_VALUE

        fun add(r: HistoryListenRow, day: Long) {
            plays++
            if (day != last) { last = day; days++ }
            if ((best.spotifyUri.isEmpty() && r.spotifyUri.isNotEmpty()) || (best.recordingMbid.isEmpty() && r.recordingMbid.isNotEmpty())) best = r
        }
    }

    /** Worked out once. The tallies behind it are let go: a whole history of them is far too much to keep beside a report. */
    @Synchronized
    fun work(minDays: Int): RecordReturns {
        done?.takeIf { it.minDays == minDays }?.let { return it }
        return count(minDays, groups ?: error("already worked out for other days"), songDays.orEmpty()).also { done = it; groups = null; songDays = null }
    }

    private fun count(minDays: Int, groups: Lazy<AlbumGroups>, songDays: Map<String, SongDays>): RecordReturns {
        val albums = groups.value.returnedTo(minDays, RecordReturns.SHOWN).map { (a, days) ->
            ReturnItem(TextFix.line(a.sample.artist), TextFix.line(a.sample.album), days, a.latest, a.sample, a.parts.mapTo(HashSet()) { it.sample.normArtist }, a.key)
        }
        if (albums.isNotEmpty()) return RecordReturns(albums, false, minDays, withoutAlbum, sitting)
        val songs = songDays.values.asSequence().filter { it.days >= minDays && TrendsQa.realNormalized(it.sample.normArtist) && TrendsQa.realTrack(it.sample.artist, it.sample.title) }
            .sortedWith(compareByDescending<SongDays> { it.days }.thenByDescending { it.latest }.thenBy { it.sample.normArtist }.thenBy { it.sample.normTitle })
            .take(RecordReturns.SHOWN).map { ReturnItem(TextFix.line(it.sample.artist), TextFix.line(it.sample.title), it.days, it.latest, it.sample, setOf(it.sample.normArtist), it.sample.normTitle) }.toList()
        return RecordReturns(songs, true, minDays, withoutAlbum, sitting)
    }
}

/**
 * Marks what was heard for the first time ever inside the range. Never for the whole history, and never when nothing was played before
 * the range began: then everything would be new.
 */
internal fun DynamoDbHelper.markNew(r: RecordReturns, since: Long): RecordReturns {
    val db = readableDatabase
    if (since <= 0L || !db.rawQuery("SELECT 1 FROM scrobble_history WHERE listened_at < ? LIMIT 1", arrayOf(since.toString())).use { it.moveToFirst() }) return r
    return r.copy(items = r.items.map { item ->
        val heardBefore = item.artists.any { artist ->
            if (r.songs) db.rawQuery("SELECT 1 FROM scrobble_history WHERE norm_artist = ? AND norm_title = ? AND listened_at < ? AND ${LeftOutPlays.COUNTS} LIMIT 1", arrayOf(artist, item.key, since.toString())).use { it.moveToFirst() }
            else db.rawQuery("SELECT DISTINCT album FROM scrobble_history WHERE norm_artist = ? AND listened_at < ? AND album <> '' AND ${LeftOutPlays.COUNTS}", arrayOf(artist, since.toString())).use { c ->
                var hit = false
                while (!hit && c.moveToNext()) hit = TrackNormalizer.albumKey(c.getString(0)) == item.key
                hit
            }
        }
        item.copy(isNew = !heardBefore)
    })
}
