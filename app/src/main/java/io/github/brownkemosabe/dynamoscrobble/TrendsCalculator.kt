package io.github.brownkemosabe.dynamoscrobble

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
    /** Plays per local day: (local midnight written as epoch seconds, count), sorted by day. Drives the activity strip. */
    val dailyCounts: List<Pair<Long, Int>> = emptyList(),
    val taggedListens: Int = 0,
    val artistsByPlays: List<String> = emptyList(),
)

data class EvolutionSnapshot(
    val deltaElectricX: Double,
    val deltaEnergyY: Double,
    val risingGenres: List<String>,
    val surgingArtists: List<String>,
    val summaryLine: String,
)

object TrendsCalculator {

    /**
     * Folds per-day counts into at most [maxBuckets] equal spans of days (the last bucket may be shorter), so a year or a whole
     * history draws as a fixed, small number of bars. Empty days between the first and last day count as zero. Sums are preserved.
     */
    fun bucketDays(days: List<Pair<Long, Int>>, maxBuckets: Int): List<Pair<Long, Int>> {
        if (days.isEmpty() || maxBuckets <= 0) return emptyList()
        val first = days.first().first; val last = days.last().first
        val spanDays = (last - first) / 86_400L + 1
        if (spanDays > 200_000L) return emptyList() // not a real listening range; never size an array from it
        val per = ((spanDays + maxBuckets - 1) / maxBuckets).coerceAtLeast(1L)
        val n = ((spanDays + per - 1) / per).toInt()
        val sums = IntArray(n)
        for ((d, c) in days) sums[((d - first) / 86_400L / per).toInt().coerceIn(0, n - 1)] += c
        return List(n) { i -> (first + i.toLong() * per * 86_400L) to sums[i] }
    }

    fun compute(
        rows: List<HistoryListenRow>,
        artistTags: Map<String, ArtistTagsEntry>,
        pillars: List<UserPillar>,
        enaoLookup: (List<String>) -> EnaoCoord? = { null },
    ): TrendsReport = computeStream(rows.asSequence(), artistTags, pillars, enaoLookup)

    /**
     * Same report from a stream of rows, read once. Lets Trends cover a whole history of any size straight from the
     * database cursor, with no row cap (a cap silently drops the oldest listens from "All time").
     */
    fun computeStream(
        rows: Sequence<HistoryListenRow>,
        artistTags: Map<String, ArtistTagsEntry>,
        pillars: List<UserPillar>,
        enaoLookup: (List<String>) -> EnaoCoord? = { null },
    ): TrendsReport {
        var total = 0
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
        val dayCounts = java.util.TreeMap<Long, Int>() // key: local midnight, expressed as if UTC
        val tz = java.util.TimeZone.getDefault()
        var sumEnaoX = 0.0
        var sumEnaoY = 0.0
        var enaoSamples = 0
        val cal = Calendar.getInstance()
        val artistEnaoMemo = HashMap<String, EnaoCoord?>(256)
        val artistPillarMemo = HashMap<String, String>(256)
        val artistThemeMemo = HashMap<String, String>(256)
        val splitMemo = HashMap<String, Pair<List<String>, List<String>>>(256)
        var tagged = 0

        for (r in rows) {
            total += 1
            if (r.listenedAt > 0L) { val local = r.listenedAt + tz.getOffset(r.listenedAt * 1000L) / 1000L; val day = local - Math.floorMod(local, 86_400L); dayCounts[day] = (dayCounts[day] ?: 0) + 1 }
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
            // containsKey, not getOrPut: "no coordinate" is an answer worth remembering too.
            if (!artistEnaoMemo.containsKey(enaoMemoKey)) {
                artistEnaoMemo[enaoMemoKey] = if (cached?.enaoX != null && cached.enaoY != null) {
                    EnaoCoord(cached.enaoX, cached.enaoY, cached.enaoCluster.removeSuffix("|dg"))
                } else {
                    enaoLookup(combinedTags)
                }
            }
            val enao = artistEnaoMemo[enaoMemoKey]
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

            val (broadGenres, specificStyles) = splitMemo.getOrPut(enaoMemoKey) { TagEnrichmentEngine.splitGenresAndStyles(combinedTags) }
            if (broadGenres.isNotEmpty()) tagged += 1
            for (g in broadGenres.take(3)) {
                genreCounts[g] = (genreCounts[g] ?: 0) + 1
            }
            for (st in specificStyles.take(4)) {
                styleCounts[st] = (styleCounts[st] ?: 0) + 1
            }

            cal.timeInMillis = r.listenedAt * 1000L
            hourCounts[cal.get(Calendar.HOUR_OF_DAY)] += 1
        }

        if (total == 0) {
            return TrendsReport(0, 0.0, 0, 0, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), null)
        }
        val peakHour = hourCounts.indices.maxByOrNull { hourCounts[it] }

        fun toShares(map: Map<String, Int>, limit: Int): List<CountShare> =
            map.entries.sortedByDescending { it.value }.take(limit).map { (k, v) ->
                CountShare(k, v, pctOf(v, total))
            }

        val topArtists = artistCounts.entries.filter { TrendsQa.realName(artistDisplay[it.key] ?: it.key) }.sortedByDescending { it.value }.take(8).map { (k, v) ->
            CountShare(artistDisplay[k] ?: k, v, pctOf(v, total))
        }

        val topTracks = trackCounts.entries.filter { e -> trackSample[e.key]?.let { TrendsQa.realTrack(it.artist, it.title) } == true }.sortedByDescending { it.value }.take(10).mapNotNull { (k, v) ->
            val s = trackSample[k] ?: return@mapNotNull null
            TopTrackSummary(s.artist, s.title, v, s.spotifyUri, s.recordingMbid)
        }

        val attributedTotal = playerCounts.values.sum().coerceAtLeast(1)
        val playersList = playerCounts.entries.sortedByDescending { it.value }.take(6).map { (k, v) ->
            CountShare(k, v, pctOf(v, attributedTotal))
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
            dailyCounts = dayCounts.entries.map { it.key to it.value },
            taggedListens = tagged,
            artistsByPlays = artistCounts.entries.filter { TrendsQa.realName(artistDisplay[it.key] ?: it.key) }.sortedByDescending { it.value }.take(60).mapNotNull { artistDisplay[it.key] },
        )
    }

    fun computeEvolution(
        recent7d: TrendsReport,
        baseline30d: TrendsReport,
        overall: TrendsReport = baseline30d,
        rangeLabel: String = "the last 30 days",
        genreGroups: Set<String>? = null,
    ): EvolutionSnapshot {
        val hasCoords = recent7d.avgEnaoX != null && baseline30d.avgEnaoX != null &&
            recent7d.avgEnaoY != null && baseline30d.avgEnaoY != null
        val dx = if (hasCoords) recent7d.avgEnaoX!! - baseline30d.avgEnaoX!! else 0.0
        val dy = if (hasCoords) recent7d.avgEnaoY!! - baseline30d.avgEnaoY!! else 0.0
        fun canonicalGenres(rep: TrendsReport): List<CountShare> = headlineGenres(rep, genreGroups)
        val baseGenrePct = canonicalGenres(baseline30d).associate { it.name to it.percent }
        val risingGenres = canonicalGenres(recent7d)
            .filter { it.count >= 3 && it.percent > (baseGenrePct[it.name] ?: 0) }
            .take(3)
            .map { it.name }
        val baseArtistMap = baseline30d.topArtists.associate { it.name to it.count }
        val surgingArtists = recent7d.topArtists
            .filter { a ->
                val b = baseArtistMap[a.name]
                a.count >= 3 && (b == null || a.count >= (b * 0.4))
            }
            .take(3)
            .map { it.name }

        val parts = mutableListOf<String>()

        // 1. The palette itself: dominant genres coloured by specific styles (aligned with Genres card).
        val topGenres = if (overall.totalListens < 10) emptyList() else canonicalGenres(overall).take(2).map { it.name }
        val topStyles = overall.styles.filter { !it.name.equals("Unclassified", true) }.take(2).map { it.name }
        if (topGenres.isNotEmpty()) {
            // With genres known for under half the plays, "mostly" would claim more than is known.
            val lead = if (overall.taggedListens * 2 < overall.totalListens) "of the plays with a known genre, mostly" else "mostly"
            val base = "Across $rangeLabel: $lead ${topGenres.joinToString(" and ")}"
            parts.add(if (topStyles.isNotEmpty()) "$base, with notes of ${topStyles.joinToString(" and ")}." else "$base.")
        }

        // 2. This week against your usual: texture and mood, in plain words.
        val enoughThisWeek = recent7d.totalListens >= 15
        if (hasCoords && enoughThisWeek && baseline30d.totalListens >= 40) {
            val texture = when {
                dx >= 0.02 -> "more electronic"
                dx <= -0.02 -> "more acoustic"
                else -> null
            }
            val mood = when {
                dy >= 0.02 -> "brighter"
                dy <= -0.02 -> "calmer"
                else -> null
            }
            val lean = listOfNotNull(texture, mood)
            val spread = kotlin.math.hypot(dx, dy)
            val scale = when {
                spread >= 0.15 -> "a clear change from your usual"
                spread >= 0.05 -> "a little outside your usual"
                else -> "right in your usual territory"
            }
            parts.add(
                if (lean.isNotEmpty()) "This week sounds ${lean.joinToString(" and ")} than usual: $scale."
                else "This week sounds much like your usual."
            )
        }

        if (enoughThisWeek && risingGenres.isNotEmpty()) parts.add("Gaining ground: ${risingGenres.joinToString(", ")}.")
        if (enoughThisWeek && surgingArtists.isNotEmpty()) parts.add("On repeat this week: ${surgingArtists.joinToString(", ")}.")

        // 4. When the palette gets used.
        // Hours are summed per part of the day: one busy hour does not make a part "most" of the listening.
        val byPart = linkedMapOf("mornings" to 5..11, "afternoons" to 12..16, "evenings" to 17..21)
            .mapValues { (_, hours) -> hours.sumOf { overall.hourlyCounts.getOrElse(it) { 0 } } }.toMutableMap()
        val dated = overall.hourlyCounts.sum()
        byPart["late nights"] = dated - byPart.values.sum()
        val busiest = byPart.maxByOrNull { it.value }
        if (dated >= 20 && busiest != null) {
            parts.add(
                if (busiest.value * 2 > dated) "Most of your listening happens in the ${busiest.key}."
                else "You listen more in the ${busiest.key} than at other times."
            )
        }
        val summary = if (parts.isNotEmpty()) parts.joinToString("\n\n") else "Not enough listening yet to describe your palette. Play a little more and check back."
        return EvolutionSnapshot(dx, dy, risingGenres, surgingArtists, summary)
    }

    /**
     * The one definition of "the genres this listener is into". The Genres card and the Listening Palette sentence
     * both call this, so they cannot disagree. Pillars (the user's genre groups) win; raw genre tags are the fallback.
     */
    fun headlineGenres(rep: TrendsReport, genreGroups: Set<String>? = null): List<CountShare> {
        fun CountShare.usable() = !name.equals("Unclassified", true) && !name.equals("Other", true)
        val pillars = rep.pillars.filter { it.usable() && (genreGroups == null || it.name in genreGroups) }
        return pillars.ifEmpty { rep.genres.filter { it.usable() } }
    }

    /** Rounded share, never 0% for a non-zero count. */
    internal fun pctOf(count: Int, total: Int): Int =
        if (count <= 0 || total <= 0) 0 else kotlin.math.round((count * 100.0) / total).toInt().coerceIn(1, 100)

    /** Human-readable share: distinguishes tiny non-zero shares (<1%) from 1%. */
    internal fun formatShare(count: Int, total: Int): String =
        when {
            count <= 0 || total <= 0 -> "0%"
            count.toLong() * 100L < total.toLong() -> "<1%"
            else -> "${pctOf(count, total)}%"
        }

    fun formatPlayerDisplay(rawSource: String, spotifyUri: String = ""): String {
        val low = rawSource.trim().lowercase(Locale.US)
        val uriLow = spotifyUri.trim().lowercase(Locale.US)
        return when {
            "poweramp" in low -> "Poweramp"
            "youtube" in low || "yt music" in low || "ytmusic" in low -> "YouTube Music"
            "spotify" in low || "spotify" in uriLow -> "Spotify"
            "tunein" in low -> "TuneIn Radio"
            "tidal" in low -> "Tidal"
            "apple" in low -> "Apple Music"
            "last.fm" in low || "lastfm" in low -> "Last.fm"
            low.isBlank() || "listenbrainz" in low -> "ListenBrainz"
            else -> rawSource.trim()
        }
    }

    private fun normalizeAttributedPlayer(row: HistoryListenRow): String? {
        val low = row.source.trim().lowercase(Locale.US)
        val uriLow = row.spotifyUri.trim().lowercase(Locale.US)
        return when {
            "poweramp" in low -> "Poweramp"
            "youtube" in low || "yt music" in low || "ytmusic" in low -> "YouTube Music"
            "spotify" in low || "spotify" in uriLow -> "Spotify"
            "tunein" in low -> "TuneIn Radio"
            "tidal" in low -> "Tidal"
            "apple" in low -> "Apple Music"
            "netflix" in low -> "Other Media"
            "import" in low -> null
            // ListenBrainz and Last.fm are scrobble stores/caches, not playback apps.
            low.isBlank() || "listenbrainz" in low || "last.fm" in low || "lastfm" in low -> null
            else -> row.source.trim()
        }
    }
}
