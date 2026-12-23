package io.github.brownkemosabe.dynamoscrobble

/** One source's opinion that [name] is similar to a seed artist. [rank] is 0 for that source's closest match. */
data class SimilarCandidate(val name: String, val source: String, val rank: Int, val listSize: Int)

/** An artist several sources agree on. [sources] is the evidence shown to the user. */
data class ConsensusArtist(val name: String, val sources: List<String>, val score: Double)

/**
 * Cross-references independent similar-artist sources into one ranked list.
 * An artist that two or three independent sources name outranks one that a single source ranks first,
 * because agreement between unrelated methods (listening data, tags, editorial maps) is the strongest signal we have.
 */
object SimilarArtistConsensus {
    /** Trust per source. ListenBrainz is real listening behaviour; Deezer's related list is the loosest. */
    val WEIGHTS: Map<String, Double> get() = SourcePolicy.weights()
    private const val AGREEMENT_BONUS = 0.35

    fun merge(candidates: List<SimilarCandidate>, seed: String, exclude: Set<String> = emptySet()): List<ConsensusArtist> {
        val seedKey = TrackNormalizer.normalizeArtist(seed)
        val byArtist = linkedMapOf<String, MutableList<SimilarCandidate>>()
        val display = mutableMapOf<String, String>()
        for (c in candidates) {
            if (!SourcePolicy.allowed(c.source)) continue
            val key = TrackNormalizer.normalizeArtist(c.name)
            if (key.isBlank() || key == seedKey || key in exclude) continue
            byArtist.getOrPut(key) { mutableListOf() }.add(c)
            display.putIfAbsent(key, c.name.trim())
        }
        return byArtist.map { (key, list) ->
            // One vote per source, using its best rank for this artist.
            val perSource = list.groupBy { it.source }.mapValues { (_, v) -> v.minBy { it.rank } }
            val base = perSource.values.sumOf { c ->
                val closeness = 1.0 - (c.rank.toDouble() / c.listSize.coerceAtLeast(1))
                (WEIGHTS[c.source] ?: 0.5) * closeness
            }
            val score = base * (1.0 + AGREEMENT_BONUS * (perSource.size - 1))
            ConsensusArtist(display.getValue(key), perSource.keys.sorted(), score)
        }.sortedByDescending { it.score }
    }
}

/** Sonic-distance vet on the app's own genre map: drops candidates that sit far from the seed (e.g. fusion vs. acoustic trio). */
object RecommendationVet {
    const val MAX_SONIC_DISTANCE = 0.25

    /** True when the pair is plausible. Unknown coordinates are not evidence against a candidate. */
    fun sonicOk(seed: EnaoCoord?, cand: EnaoCoord?, max: Double = MAX_SONIC_DISTANCE): Boolean {
        if (seed == null || cand == null) return true
        return kotlin.math.hypot(seed.x - cand.x, seed.y - cand.y) <= max
    }
}

/** Parses a Music Map page (music-map.com/<artist>). The first anchor is the searched artist itself; the rest run closest-first. */
object MusicMapParser {
    private val ANCHOR = Regex("""<a[^>]*\sid=["']?s(\d+)["']?[^>]*>([^<]+)</a>""", RegexOption.IGNORE_CASE)

    /** Returns names closest-first, or empty if the page is not about [seed] (Music Map answers unknown names with a generic page). */
    fun parse(html: String, seed: String, limit: Int = 20): List<String> {
        val names = ANCHOR.findAll(html).sortedBy { it.groupValues[1].toInt() }
            .map { decode(it.groupValues[2]).trim() }.filter { it.isNotBlank() }.toList()
        if (names.isEmpty()) return emptyList()
        if (TrackNormalizer.normalizeArtist(names.first()) != TrackNormalizer.normalizeArtist(seed)) return emptyList()
        return names.drop(1).take(limit)
    }

    private fun decode(s: String) = s.replace("&amp;", "&").replace("&#39;", "'").replace("&quot;", "\"")
        .replace("&apos;", "'").replace("&nbsp;", " ")
}

/** Ordering for "Find Similar": artists the listener does not play yet come first, known ones after, each in rank order. */
object DeepDiveOrder {
    fun newFirst(list: List<ConsensusArtist>, knownArtistKeys: Set<String>): List<ConsensusArtist> {
        val (known, fresh) = list.partition { TrackNormalizer.normalizeArtist(it.name) in knownArtistKeys }
        return fresh + known
    }
}
