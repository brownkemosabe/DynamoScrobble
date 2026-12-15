package com.example.listenbrainzpoweramp

import java.util.Calendar
import java.util.Locale

data class CountShare(
    val name: String,
    val count: Int,
    val percent: Int,
)

data class TopTrackSummary(
    val artist: String,
    val title: String,
    val count: Int,
    val spotifyUri: String,
    val recordingMbid: String,
)

data class TrendsReport(
    val totalListens: Int,
    val totalHours: Double,
    val uniqueArtists: Int,
    val uniqueTracks: Int,
    val pillars: List<CountShare>,
    val themes: List<CountShare>,
    val genres: List<CountShare>,
    val styles: List<CountShare> = emptyList(),
    val players: List<CountShare>,
    val topArtists: List<CountShare>,
    val topTracks: List<TopTrackSummary>,
    val peakHour: Int?,
    val hourlyCounts: List<Int> = List(24) { 0 },
    val avgEnaoX: Double? = null,
    val avgEnaoY: Double? = null,
)

data class EvolutionSnapshot(
    val deltaElectricX: Double,
    val deltaEnergyY: Double,
    val risingGenres: List<String>,
    val surgingArtists: List<String>,
    val summaryLine: String,
)

object TrendsCalculator {

    fun compute(
        rows: List<HistoryListenRow>,
        artistTags: Map<String, ArtistTagsEntry>,
        pillars: List<UserPillar>,
        enaoLookup: (List<String>) -> EnaoCoord? = { null },
    ): TrendsReport {
        if (rows.isEmpty()) {
            return TrendsReport(0, 0.0, 0, 0, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), null)
        }

        val total = rows.size
        var totalMs = 0L
        val artistCounts = mutableMapOf<String, Int>()
        val artistDisplay = mutableMapOf<String, String>()
        val trackCounts = mutableMapOf<String, Int>()
        val trackSample = mutableMapOf<String, HistoryListenRow>()
        val playerCounts = mutableMapOf<String, Int>()
        val pillarCounts = mutableMapOf<String, Int>()
        val themeCounts = mutableMapOf<String, Int>()
        val genreCounts = mutableMapOf<String, Int>()
        val styleCounts = mutableMapOf<String, Int>()
        val hourCounts = IntArray(24)
        var sumEnaoX = 0.0
        var sumEnaoY = 0.0
        var enaoSamples = 0
        val cal = Calendar.getInstance()
        val artistEnaoMemo = HashMap<String, EnaoCoord?>(256)
        val artistPillarMemo = HashMap<String, String>(256)
        val artistThemeMemo = HashMap<String, String>(256)

        for (r in rows) {
            totalMs += if (r.durationMs > 0L) r.durationMs else 210_000L
            artistCounts[r.normArtist] = (artistCounts[r.normArtist] ?: 0) + 1
            artistDisplay.putIfAbsent(r.normArtist, r.artist)

            val tKey = "${r.normArtist}|${r.normTitle}"
            trackCounts[tKey] = (trackCounts[tKey] ?: 0) + 1
            val prev = trackSample[tKey]
            if (prev == null || (prev.spotifyUri.isEmpty() && r.spotifyUri.isNotEmpty()) ||
                (prev.recordingMbid.isEmpty() && r.recordingMbid.isNotEmpty())
            ) {
                trackSample[tKey] = r
            }

            val attributedPlayer = normalizeAttributedPlayer(r)
            if (attributedPlayer != null) {
                playerCounts[attributedPlayer] = (playerCounts[attributedPlayer] ?: 0) + 1
            }
            val src = attributedPlayer ?: r.source

            val cached = artistTags[r.normArtist]
            val combinedTags = ((cached?.tags ?: emptyList()) + r.genres).distinct()
            val memoKey = "${r.normArtist}|$src|${r.genres.joinToString(",")}"
            val enaoMemoKey = "${r.normArtist}|${r.genres.joinToString(",")}"
            val enao = artistEnaoMemo.getOrPut(enaoMemoKey) {
                if (cached?.enaoX != null && cached.enaoY != null) {
                    EnaoCoord(cached.enaoX, cached.enaoY, cached.enaoCluster.removeSuffix("|dg"))
                } else {
                    enaoLookup(combinedTags)
                }
            }
            if (enao != null) {
                sumEnaoX += enao.x
                sumEnaoY += enao.y
                enaoSamples += 1
            }

            val pillar = artistPillarMemo.getOrPut(memoKey) {
                TagEnrichmentEngine.derivePillar(combinedTags, r.genres, enao, pillars, src)
            }
            pillarCounts[pillar] = (pillarCounts[pillar] ?: 0) + 1

            val theme = artistThemeMemo.getOrPut(memoKey) {
                TagEnrichmentEngine.deriveTheme(combinedTags, enao, src)
            }
            themeCounts[theme] = (themeCounts[theme] ?: 0) + 1

            val (broadGenres, specificStyles) = TagEnrichmentEngine.splitGenresAndStyles(combinedTags)
            for (g in broadGenres.take(3)) {
                genreCounts[g] = (genreCounts[g] ?: 0) + 1
            }
            for (st in specificStyles.take(4)) {
                styleCounts[st] = (styleCounts[st] ?: 0) + 1
            }

            cal.timeInMillis = r.listenedAt * 1000L
            hourCounts[cal.get(Calendar.HOUR_OF_DAY)] += 1
        }

        val peakHour = hourCounts.indices.maxByOrNull { hourCounts[it] }

        fun toShares(map: Map<String, Int>, limit: Int): List<CountShare> =
            map.entries.sortedByDescending { it.value }.take(limit).map { (k, v) ->
                CountShare(k, v, ((v * 100.0) / total).toInt().coerceIn(0, 100))
            }

        val topArtists = artistCounts.entries.sortedByDescending { it.value }.take(8).map { (k, v) ->
            CountShare(artistDisplay[k] ?: k, v, ((v * 100.0) / total).toInt())
        }

        val topTracks = trackCounts.entries.sortedByDescending { it.value }.take(10).mapNotNull { (k, v) ->
            val s = trackSample[k] ?: return@mapNotNull null
            TopTrackSummary(s.artist, s.title, v, s.spotifyUri, s.recordingMbid)
        }

        val attributedTotal = playerCounts.values.sum().coerceAtLeast(1)
        val playersList = playerCounts.entries.sortedByDescending { it.value }.take(6).map { (k, v) ->
            CountShare(k, v, ((v * 100.0) / attributedTotal).toInt().coerceIn(0, 100))
        }

        return TrendsReport(
            totalListens = total,
            totalHours = totalMs / 3_600_000.0,
            uniqueArtists = artistCounts.size,
            uniqueTracks = trackCounts.size,
            pillars = toShares(pillarCounts, 10),
            themes = toShares(themeCounts, 6),
            genres = toShares(genreCounts, 10),
            styles = toShares(styleCounts, 12),
            players = playersList,
            topArtists = topArtists,
            topTracks = topTracks,
            peakHour = peakHour,
            hourlyCounts = hourCounts.toList(),
            avgEnaoX = if (enaoSamples > 0) sumEnaoX / enaoSamples else null,
            avgEnaoY = if (enaoSamples > 0) sumEnaoY / enaoSamples else null,
        )
    }

    fun computeEvolution(recent7d: TrendsReport, baseline30d: TrendsReport): EvolutionSnapshot {
        val hasCoords = recent7d.avgEnaoX != null && baseline30d.avgEnaoX != null &&
            recent7d.avgEnaoY != null && baseline30d.avgEnaoY != null
        val dx = if (hasCoords) recent7d.avgEnaoX!! - baseline30d.avgEnaoX!! else 0.0
        val dy = if (hasCoords) recent7d.avgEnaoY!! - baseline30d.avgEnaoY!! else 0.0
        val baseGenrePct = baseline30d.genres.associate { it.name to it.percent }
        val risingGenres = recent7d.genres
            .filter { !it.name.equals("Unclassified", true) && it.percent > (baseGenrePct[it.name] ?: 0) }
            .take(3)
            .map { it.name }
        val baseArtistMap = baseline30d.topArtists.associate { it.name to it.count }
        val surgingArtists = recent7d.topArtists
            .filter { a ->
                val b = baseArtistMap[a.name]
                (b == null && a.count >= 3) || (b != null && b > 0 && a.count >= (b * 0.4))
            }
            .take(3)
            .map { it.name }

        val parts = mutableListOf<String>()
        val lean = mutableListOf<String>()
        if (hasCoords && kotlin.math.abs(dx) >= 0.02) lean.add(if (dx > 0) "more electronic" else "more acoustic")
        if (hasCoords && kotlin.math.abs(dy) >= 0.02) lean.add(if (dy > 0) "more upbeat" else "more mellow")
        if (lean.isNotEmpty()) parts.add("Lately you're leaning ${lean.joinToString(" and ")}")
        if (risingGenres.isNotEmpty()) parts.add("Rising genres: ${risingGenres.joinToString(", ")}")
        if (surgingArtists.isNotEmpty()) parts.add("On repeat this week: ${surgingArtists.joinToString(", ")}")
        if (hasCoords) {
            val spread = kotlin.math.hypot(dx, dy)
            val label = when {
                spread >= 0.15 -> "a big change from your usual"
                spread >= 0.05 -> "branching out"
                else -> "sticking to what you know"
            }
            parts.add("Overall: $label")
        }
        val summary = if (parts.isNotEmpty()) parts.joinToString("\n") else "Your taste is steady. Tap Deep Cuts in Discover to find something new."
        return EvolutionSnapshot(dx, dy, risingGenres, surgingArtists, summary)
    }

    private fun normalizeAttributedPlayer(row: HistoryListenRow): String? {
        val low = row.source.trim().lowercase(Locale.US)
        val uriLow = row.spotifyUri.trim().lowercase(Locale.US)
        return when {
            "poweramp" in low -> "Poweramp"
            "youtube" in low || "yt music" in low || "ytmusic" in low -> "YouTube Music"
            "spotify" in low || "spotify" in uriLow -> "Spotify"
            "tunein" in low -> "TuneIn Radio"
            "apple" in low -> "Apple Music"
            "netflix" in low -> "Other Media"
            // ListenBrainz and Last.fm are scrobble stores/caches, not playback apps.
            low.isBlank() || "listenbrainz" in low || "last.fm" in low || "lastfm" in low -> null
            else -> row.source.trim()
        }
    }
}
