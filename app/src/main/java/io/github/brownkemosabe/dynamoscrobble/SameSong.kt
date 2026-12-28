package io.github.brownkemosabe.dynamoscrobble

/**
 * When two entries are one song, for playlists and lists of songs. One recording is one song. Otherwise the titles must agree once notes
 * such as "2011 Remaster" or "(CSN)" are gone, and one credit must hold every artist of the other: "Crosby, Stills & Nash" and "Crosby,
 * Stills, Nash & Young" do, "Bing Crosby" does not. A live take, a remix or a new recording is another song. When unsure, both stay.
 */
object SameSong {
    /** Words that make it another performance, wherever they stand in the title's notes. */
    private val OTHER_TAKE = Regex("\\b(live|unplugged|acoustic|remix|mix|demo|instrumental|karaoke|cover|re-?recorded|version|session|alternate|take|outtake|rough|edit|reprise|orchestral|a cappella|dub)\\b", RegexOption.IGNORE_CASE)
    private val NOTE = Regex("\\s+[-\u2013\u2014]\\s+(.+)$|[(\\[]([^)\\]]*)[)\\]]")

    fun titleKey(title: String, artist: String): String =
        // Notes stand in brackets or after a dash; most titles have neither and need no search for them.
        if (title.none { it in "([-\u2013\u2014" }) TrackNormalizer.albumKey(title.trim()) else FastCovers.songKey(MbidMatcher.cleanTitle(title, artist))

    /** What the notes in the title say about the performance: "live", "acoustic", or nothing. */
    fun take(title: String): Set<String> {
        fun words(t: String) = NOTE.findAll(t).flatMap { n -> OTHER_TAKE.findAll(n.groupValues[1] + " " + n.groupValues[2]).map { it.value.lowercase() } }.toSet()
        if (title.none { it in "([-\u2013\u2014" }) return emptySet()
        // "(Live with the Orchestra)" goes as a whole when notes are taken off, yet it is a live take. "Album version" and "mono mix" are not.
        return words(FastCovers.withoutSameSongNotes(title)) + (words(title) - setOf("version", "mix"))
    }

    /** Every artist of the shorter credit is named in the longer one. */
    fun sharesArtists(a: String, b: String): Boolean {
        if (TrackNormalizer.normalizeArtist(a) == TrackNormalizer.normalizeArtist(b)) return true
        val x = MbidMatcher.artistParts(a).toSet(); val y = MbidMatcher.artistParts(b).toSet()
        if (x.isEmpty() || y.isEmpty()) return false
        return x.containsAll(y) || y.containsAll(x)
    }

    /** Both have an id and the ids differ: then only equal names make them one song. */
    private fun idsDiffer(a: PlaylistTrack, b: PlaylistTrack) = a.recordingMbid.isNotBlank() && b.recordingMbid.isNotBlank() && a.recordingMbid != b.recordingMbid
    private fun names(t: PlaylistTrack) = MbidMatcher.artistParts(t.artist).toSet()

    fun same(a: PlaylistTrack, b: PlaylistTrack): Boolean {
        if (a.recordingMbid.isNotBlank() && a.recordingMbid == b.recordingMbid) return true
        if (a.key == b.key && TrackNormalizer.normalizeTitle(a.title).isNotEmpty()) return true
        val k = titleKey(a.title, a.artist)
        return k.isNotBlank() && k == titleKey(b.title, b.artist) && take(a.title) == take(b.title) && sharesArtists(a.artist, b.artist) &&
            (!idsDiffer(a, b) || TrackNormalizer.normalizeArtist(a.artist) == TrackNormalizer.normalizeArtist(b.artist) || names(a) == names(b))
    }

    /**
     * Groups of equal songs, in the order of their first entry. Entries with the same names or recording belong together. A shorter credit
     * joins a longer one only when everything around it agrees: "Hank Mobley & Al Cohn" must not make Hank Mobley and Al Cohn one artist.
     * [byId]: different recording ids keep a shorter and a longer credit apart. Mixes made by the app pass false, so a song never comes up twice.
     */
    fun <T> groups(items: List<T>, byId: Boolean = true, track: (T) -> PlaylistTrack): List<List<T>> {
        val parent = IntArray(items.size) { it }
        fun root(i: Int): Int { var r = i; while (parent[r] != r) r = parent[r]; parent[i] = r; return r }
        fun join(i: Int, j: Int) { val a = root(i); val b = root(j); if (a != b) parent[maxOf(a, b)] = minOf(a, b) }
        val tracks = items.map(track)
        val byTitle = HashMap<String, MutableList<Int>>(); val ids = HashMap<String, Int>(); val byKey = HashMap<String, Int>()
        for ((i, t) in tracks.withIndex()) {
            if (t.recordingMbid.isNotBlank()) ids.putIfAbsent(t.recordingMbid, i)?.let { join(it, i) }
            if (t.title.any { it.isLetterOrDigit() }) byKey.putIfAbsent(t.key, i)?.let { join(it, i) }
            titleKey(t.title, t.artist).takeIf { it.isNotBlank() }?.let { byTitle.getOrPut(it) { ArrayList(1) }.add(i) }
        }
        for (l in byTitle.values) if (l.size > 1) for (takes in l.groupBy { take(tracks[it].title) }.values) if (takes.size > 1) {
            val names = takes.associateWith { MbidMatcher.artistParts(tracks[it].artist).toSet() }
            // The same names, in any order.
            names.entries.filter { it.value.isNotEmpty() }.groupBy({ it.value }, { it.key }).values.forEach { g -> g.forEach { join(g[0], it) } }
            // Then shorter and longer credits, a whole circle at a time or not at all.
            fun nested(x: Int, y: Int): Boolean { val a = names.getValue(x); val b = names.getValue(y); return a.isNotEmpty() && b.isNotEmpty() && (a.containsAll(b) || b.containsAll(a)) }
            val left = names.entries.distinctBy { it.value }.map { it.key }.toMutableList()
            while (left.isNotEmpty()) {
                val circle = arrayListOf(left.removeAt(0)); var at = 0
                while (at < circle.size) { val x = circle[at++]; left.filter { nested(x, it) }.also { circle.addAll(it); left.removeAll(it.toSet()) } }
                val apart = byId && circle.indices.any { a -> (a + 1 until circle.size).any { b ->
                    val x = takes.filter { names[it] == names[circle[a]] }; val y = takes.filter { names[it] == names[circle[b]] }
                    x.any { m -> y.any { n -> idsDiffer(tracks[m], tracks[n]) } }
                } }
                if (circle.size > 1 && !apart && circle.indices.all { a -> (a + 1 until circle.size).all { b -> nested(circle[a], circle[b]) } }) circle.forEach { join(circle[0], it) }
            }
        }
        val out = LinkedHashMap<Int, MutableList<T>>()
        for (i in items.indices) out.getOrPut(root(i)) { ArrayList(1) }.add(items[i])
        return out.values.toList()
    }

    /** One entry per song with all its plays, named by the entry that knows most: an id, then an album, then the most plays. */
    fun merge(songs: List<SongTotals>): List<SongTotals> = groups(songs, byId = false) { it.track }.map { g ->
        if (g.size == 1) g[0] else {
            val best = g.maxWithOrNull(compareBy<SongTotals> { it.track.recordingMbid.isNotBlank() }.thenBy { it.track.album.isNotBlank() }.thenBy { it.plays }.thenBy { it.last })!!
            best.copy(artistKey = g.maxByOrNull { it.plays }!!.artistKey, plays = g.sumOf { it.plays }, first = g.minOf { it.first }, last = g.maxOf { it.last })
        }
    }

    /** Places of the repeats: every entry after the first of its kind. */
    fun repeats(tracks: List<PlaylistTrack>): List<Int> = groups(tracks.indices.toList()) { tracks[it] }.flatMap { it.drop(1) }.sorted()
}

/** The songs of one playlist, looked up by id and title, so asking about many songs stays quick in a long list. */
internal class SongIndex(tracks: List<PlaylistTrack>) {
    private val ids = HashSet<String>(); private val byTitle = HashMap<String, MutableList<PlaylistTrack>>(); private val keys = HashSet<String>()

    init { tracks.forEach { add(it) } }

    @Synchronized fun add(t: PlaylistTrack) {
        if (t.recordingMbid.isNotBlank()) ids.add(t.recordingMbid)
        if (TrackNormalizer.normalizeTitle(t.title).isNotEmpty()) keys.add(t.key)
        byTitle.getOrPut(SameSong.titleKey(t.title, t.artist)) { ArrayList(1) }.add(t)
    }

    @Synchronized fun has(t: PlaylistTrack): Boolean = (t.recordingMbid.isNotBlank() && t.recordingMbid in ids) || (TrackNormalizer.normalizeTitle(t.title).isNotEmpty() && t.key in keys) ||
        byTitle[SameSong.titleKey(t.title, t.artist)].orEmpty().any { SameSong.same(it, t) }
}
