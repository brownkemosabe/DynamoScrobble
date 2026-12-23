package io.github.brownkemosabe.dynamoscrobble

/**
 * Keeps "Recommended Artists" about artists the listener does not already know well. Familiarity is judged on the whole
 * history (this phone, ListenBrainz and imports), not just the last month, so a favourite of ten years ago is still a favourite.
 */
object ArtistNovelty {
    enum class Level { NEW, BARELY, DORMANT, FAMILIAR }

    private const val DAY = 86_400L
    const val BARELY_MAX_PLAYS = 4
    /** Heard a little, long ago: worth a second look. More plays than this and the artist is simply known. */
    const val DORMANT_MAX_PLAYS = 25
    const val DORMANT_DAYS = 365L

    fun key(name: String): String = TrackNormalizer.normalizeArtist(TrackNormalizer.primaryArtist(name))

    /** Plays per artist, with "X feat. Y" also counted for X. */
    fun index(stats: List<ArtistStat>): Map<String, ArtistStat> {
        val out = HashMap<String, ArtistStat>()
        fun add(k: String, s: ArtistStat) {
            if (k.isBlank()) return
            val o = out[k]
            out[k] = if (o == null) s.copy(normArtist = k, displayArtist = TrackNormalizer.primaryArtist(s.displayArtist)) else o.copy(
                plays = o.plays + s.plays, plays90 = o.plays90 + s.plays90, plays30 = o.plays30 + s.plays30,
                durationMs = o.durationMs + s.durationMs, lastPlayed = maxOf(o.lastPlayed, s.lastPlayed),
            )
        }
        for (s in stats) add(key(s.displayArtist), s)
        return out
    }

    fun level(s: ArtistStat?, nowSec: Long): Level = when {
        s == null || s.plays <= 0 -> Level.NEW
        s.plays <= BARELY_MAX_PLAYS -> Level.BARELY
        s.plays <= DORMANT_MAX_PLAYS && nowSec - s.lastPlayed >= DORMANT_DAYS * DAY -> Level.DORMANT
        else -> Level.FAMILIAR
    }

    fun familiarKeys(index: Map<String, ArtistStat>, nowSec: Long): Set<String> =
        index.filterValues { level(it, nowSec) == Level.FAMILIAR }.keys

    /**
     * Who to start from: current favourites, long-time favourites that are quiet now, artists from the listener's own music
     * folder, and collection or follow lists. The groups are interleaved, so no single period decides the row.
     */
    fun seeds(index: Map<String, ArtistStat>, library: List<Pair<String, Int>>, followed: List<String>, rnd: java.util.Random, limit: Int = 10): List<String> {
        val real = index.values.filter { YoutubeMusicGate.plausibleArtist(it.displayArtist) }
        val current = real.filter { it.plays30 > 0 }.sortedByDescending { it.plays30 }.take(8)
        val currentKeys = current.map { it.normArtist }.toSet()
        val longTime = real.filter { it.plays >= 20 && it.normArtist !in currentKeys && it.plays30 * 20 < it.plays }
            .sortedByDescending { it.plays }.take(40).shuffled(rnd)
        val owned = library.filter { !TrackNormalizer.isPlaceholderArtist(it.first) }.sortedByDescending { it.second }.take(60).map { it.first }.shuffled(rnd)
        val groups = listOf(
            current.take(1).map { it.displayArtist } + current.drop(1).shuffled(rnd).map { it.displayArtist },
            longTime.map { it.displayArtist },
            owned,
            followed.filter { !TrackNormalizer.isPlaceholderArtist(it) }.shuffled(rnd),
        ).map { ArrayDeque(it) }
        val out = LinkedHashMap<String, String>()
        while (out.size < limit && groups.any { it.isNotEmpty() }) {
            for (g in groups) {
                if (out.size >= limit) break
                while (g.isNotEmpty()) { val n = g.removeFirst(); val k = key(n); if (k.isNotBlank() && k !in out) { out[k] = n; break } }
            }
        }
        return out.values.toList()
    }

    data class Candidate(val name: String, val seed: String, val score: Double, val level: Level, val shownRecently: Boolean = false)

    /**
     * The row: unheard artists first, best matches first. At most a quarter may be barely heard or long unheard, and one seed gives
     * at most [perSeed] names while others still have some. Neighbours come from different seeds where possible.
     */
    fun arrange(cands: List<Candidate>, limit: Int = 20, perSeed: Int = 3): List<Candidate> {
        // Several seeds pointing at one artist is stronger evidence, so their scores add up; the closest seed gives the reason.
        val merged = cands.filter { it.level != Level.FAMILIAR }.groupBy { key(it.name) }.filterKeys { it.isNotBlank() }
            .map { (_, l) -> l.maxBy { it.score }.copy(score = l.sumOf { it.score }) }
            .sortedWith(compareBy<Candidate> { it.shownRecently }.thenByDescending { it.score })
        val chosen = ArrayList<Candidate>()
        val bySeed = HashMap<String, Int>()
        val heardMax = limit / 4
        for (cap in listOf(perSeed, perSeed * 2)) for (c in merged) {
            if (chosen.size >= limit) break
            if (c in chosen || (bySeed[c.seed] ?: 0) >= cap) continue
            if (c.level != Level.NEW && chosen.count { it.level != Level.NEW } >= heardMax) continue
            chosen.add(c); bySeed[c.seed] = (bySeed[c.seed] ?: 0) + 1
        }
        val rest = chosen.sortedBy { it.level != Level.NEW }.toMutableList()
        val out = ArrayList<Candidate>(rest.size)
        while (rest.isNotEmpty()) {
            val i = rest.indexOfFirst { it.seed != out.lastOrNull()?.seed }.coerceAtLeast(0)
            out.add(rest.removeAt(i))
        }
        return out
    }
}
