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
    val players: List<CountShare>,
    val topArtists: List<CountShare>,
    val topTracks: List<TopTrackSummary>,
    val peakHour: Int?,
    val hourlyCounts: List<Int> = List(24) { 0 },
)

object TrendsCalculator {

    fun compute(
        rows: List<HistoryListenRow>,
        artistTags: Map<String, ArtistTagsEntry>,
        pillars: List<UserPillar>,
        enaoLookup: (List<String>) -> EnaoCoord? = { null },
    ): TrendsReport {
        if (rows.isEmpty()) {
            return TrendsReport(0, 0.0, 0, 0, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), null)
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
        val hourCounts = IntArray(24)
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

            val src = normalizePlayerLabel(r.source)
            playerCounts[src] = (playerCounts[src] ?: 0) + 1

            val cached = artistTags[r.normArtist]
            val combinedTags = ((cached?.tags ?: emptyList()) + r.genres).distinct()
            val memoKey = "${r.normArtist}|$src|${r.genres.joinToString(",")}"
            val enao = artistEnaoMemo.getOrPut(r.normArtist) {
                if (cached?.enaoX != null && cached.enaoY != null) {
                    EnaoCoord(cached.enaoX, cached.enaoY, cached.enaoCluster.removeSuffix("|dg"))
                } else {
                    enaoLookup(combinedTags)
                }
            }

            val pillar = artistPillarMemo.getOrPut(memoKey) {
                TagEnrichmentEngine.derivePillar(combinedTags, r.genres, enao, pillars, src)
            }
            pillarCounts[pillar] = (pillarCounts[pillar] ?: 0) + 1

            val theme = artistThemeMemo.getOrPut(memoKey) {
                TagEnrichmentEngine.deriveTheme(combinedTags, enao, src)
            }
            themeCounts[theme] = (themeCounts[theme] ?: 0) + 1

            for (g in combinedTags.take(3)) {
                val cap = g.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
                genreCounts[cap] = (genreCounts[cap] ?: 0) + 1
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

        return TrendsReport(
            totalListens = total,
            totalHours = totalMs / 3_600_000.0,
            uniqueArtists = artistCounts.size,
            uniqueTracks = trackCounts.size,
            pillars = toShares(pillarCounts, 7),
            themes = toShares(themeCounts, 6),
            genres = toShares(genreCounts, 10),
            players = toShares(playerCounts, 6),
            topArtists = topArtists,
            topTracks = topTracks,
            peakHour = peakHour,
            hourlyCounts = hourCounts.toList(),
        )
    }

    private fun normalizePlayerLabel(raw: String): String {
        val low = raw.trim().lowercase(Locale.US)
        return when {
            low.isBlank() -> "ListenBrainz"
            "poweramp" in low -> "Poweramp"
            "youtube" in low || "yt music" in low -> "YouTube Music"
            "spotify" in low -> "Spotify"
            "tunein" in low -> "TuneIn Radio"
            "apple" in low -> "Apple Music"
            "netflix" in low -> "Other Media"
            else -> raw.trim()
        }
    }
}
