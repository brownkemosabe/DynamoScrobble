package io.github.brownkemosabe.dynamoscrobble

/** One artist's totals from the whole scrobble history (one SQL GROUP BY row). [lastPlayed] is epoch seconds. */
data class ArtistStat(
    val normArtist: String,
    val displayArtist: String,
    val plays: Int,
    val plays90: Int,
    val plays30: Int,
    val durationMs: Long = 0L,
    val lastPlayed: Long = 0L,
)

/** An artist with its recency weight: 2 x plays in the last 90 days + all-time plays. */
data class WeightedArtist(
    val normArtist: String,
    val name: String,
    val plays: Int,
    val plays90: Int,
    val plays30: Int,
    val score: Int,
)

/**
 * What the user's own listening says about genres and styles. Genre = GenreVocab universal genre of the artist's stored tags;
 * style = a finer tag such as "hard bop", filed under the genre of the artist it came from. Weights are recency-weighted plays.
 * [topArtists] is kept only to rank Today in Music History by name; the daily picks never use it.
 */
data class DailyTasteProfile(
    val taggedPlays: Int = 0,
    val genreWeights: Map<String, Long> = emptyMap(),
    val styleWeights: Map<String, Long> = emptyMap(),
    /** style -> its genre */
    val styleGenre: Map<String, String> = emptyMap(),
    val topArtists: List<WeightedArtist> = emptyList(),
) {
    val isEmpty: Boolean get() = genreWeights.isEmpty()
    val topGenres: List<String> get() = genreWeights.entries.sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key }).map { it.key }
    val topStyles: List<String> get() = styleWeights.entries.sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key }).take(12).map { it.key }
    fun stylesOf(genre: String): List<String> =
        styleWeights.entries.filter { styleGenre[it.key] == genre }.sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key }).map { it.key }

    companion object { val EMPTY = DailyTasteProfile() }
}

object DailyTaste {
    const val TOP_N = 100
    /** Fewer tagged plays than this is not enough to say what the user likes: the picks come from the general list. */
    const val MIN_TAGGED_PLAYS = 50
    private const val TAG_LIMIT_PER_ARTIST = 5

    fun score(plays: Int, plays90: Int): Int = plays90 * 2 + plays

    /** Pure function over aggregated per-artist stats; cost is linear in artists, not scrobbles. */
    fun build(stats: List<ArtistStat>, topN: Int = TOP_N, tagsOf: (String) -> List<String>): DailyTasteProfile {
        val weighted = stats.filter { it.plays > 0 && it.normArtist.isNotBlank() }.map {
            WeightedArtist(it.normArtist, it.displayArtist, it.plays, it.plays90, it.plays30, score(it.plays, it.plays90))
        }.sortedWith(compareByDescending<WeightedArtist> { it.score }.thenByDescending { it.plays }.thenBy { it.normArtist })
        val genreW = HashMap<String, Long>()
        val styleW = HashMap<String, Long>()
        val styleG = HashMap<String, MutableMap<String, Long>>()
        var tagged = 0
        for (a in weighted) {
            val tags = tagsOf(a.normArtist)
            val g = GenreVocab.fromTags(tags)
            if (g.isBlank()) continue
            tagged += a.plays
            genreW.merge(g, a.score.toLong(), Long::plus)
            for (t in tags.take(TAG_LIMIT_PER_ARTIST)) {
                val low = t.trim().lowercase(java.util.Locale.US)
                if (low.length < 3 || GenreVocab.UNIVERSAL.any { it.equals(low, ignoreCase = true) }) continue
                styleW.merge(low, a.score.toLong(), Long::plus)
                styleG.getOrPut(low) { HashMap() }.merge(g, a.score.toLong(), Long::plus)
            }
        }
        if (tagged < MIN_TAGGED_PLAYS) return DailyTasteProfile(taggedPlays = tagged, topArtists = weighted.take(topN))
        return DailyTasteProfile(
            taggedPlays = tagged,
            genreWeights = genreW,
            styleWeights = styleW,
            styleGenre = styleG.mapValues { (_, m) -> m.entries.maxWith(compareBy<Map.Entry<String, Long>> { it.value }.thenByDescending { it.key }).key },
            topArtists = weighted.take(topN),
        )
    }
}
