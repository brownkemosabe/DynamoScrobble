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

/** An artist ListenBrainz's listeners play alongside a seed. [closeness] is 1 for the seed's nearest. */
data class SimilarHit(val name: String, val mbid: String, val closeness: Double)

/** Reads the similar-artists answer. One request may ask about several seeds; each row says which seed it belongs to. */
object SimilarHits {
    /** Further out than this, two artists share listeners by chance. */
    const val MIN_CLOSENESS = 0.05

    /** By seed id, closest first, each artist once. Null when the answer is not a list, so a failure is never kept as "nobody". */
    fun parse(body: String, seeds: Collection<String>): Map<String, List<SimilarHit>>? = runCatching {
        val a = org.json.JSONArray(body)
        val rows = seeds.associateWith { ArrayList<Triple<String, String, Double>>() }
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val name = o.optString("name").trim(); val score = o.optDouble("score", 0.0)
            if (name.isBlank() || !(score > 0.0)) continue
            rows[o.optString("reference_mbid")]?.add(Triple(name, o.optString("artist_mbid"), score))
        }
        rows.mapValues { (_, l) ->
            val top = l.maxOfOrNull { it.third } ?: 1.0
            l.sortedByDescending { it.third }.distinctBy { ArtistNovelty.key(it.first) }
                .map { SimilarHit(it.first, it.second, it.third / top) }.filter { it.closeness >= MIN_CLOSENESS }
        }
    }.getOrNull()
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
