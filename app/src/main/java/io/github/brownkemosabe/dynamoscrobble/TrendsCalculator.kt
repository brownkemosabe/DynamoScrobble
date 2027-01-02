package io.github.brownkemosabe.dynamoscrobble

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
    val album: String = "",
)

data class TopAlbumSummary(
    val artist: String,
    val album: String,
    val count: Int,
    val spotifyUri: String = "",
    val recordingMbid: String = "",
    val releaseMbid: String = "",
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
    /** The most played songs. Each then gets the record it is usually played from, which is the one its cover should show. */
    var topTracks: List<TopTrackSummary>,
    val peakHour: Int?,
    val hourlyCounts: List<Int> = List(24) { 0 },
    val avgEnaoX: Double? = null,
    val avgEnaoY: Double? = null,
    /** Plays per local day: (local midnight written as epoch seconds, count), sorted by day. Drives the activity strip. */
    val dailyCounts: List<Pair<Long, Int>> = emptyList(),
    val taggedListens: Int = 0,
    val artistsByPlays: List<String> = emptyList(),
    val topAlbums: List<TopAlbumSummary> = emptyList(),
) {
    /** For "Records you return to"; worked out after the report is on screen. */
    var returns: ReturnsLedger? = null
        internal set
    /** How many genres in all; [genres] holds only the first ten. */
    var genreCount: Int = 0
        internal set
    /** Plays that name their player; [players] holds only the first six. */
    var playerPlays: Int = 0
        internal set
    var evolution: ArtistEvolution? = null
        internal set
    /** When each of the first five artists was played. */
    var topTimes: Map<String, List<Long>> = emptyMap()
        internal set
    /** Every genre group and genre with its plays; [pillars] and [genres] hold only the first ten. */
    var allPillars: List<CountShare> = emptyList()
        internal set
    var allGenres: List<CountShare> = emptyList()
        internal set
    /** The newest play these figures know of. */
    var lastPlayAt: Long = 0L
        internal set
}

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

    /** What an artist's tags stand for. */
    private class ArtistFacts(val tags: List<String>, val enao: EnaoCoord?, val genres: List<String>, val styles: List<String>) {
        /** Pillar and theme by the player heard on. */
        val groups = HashMap<String, Pair<String, String>>(2)
    }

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
        val artistTimes = HashMap<String, ArrayList<Long>>()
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
        val plainArtists = HashMap<String, ArtistFacts>(256)
        val taggedArtists = HashMap<List<String>, HashMap<String, ArtistFacts>>()
        val playerOf = HashMap<String, String>()
        val playerOfSpotify = HashMap<String, String>()
        var tagged = 0
        val albumPlays = HashMap<String, HashMap<String, AlbumPlays>>()
        var lastAlbum: AlbumPlays? = null
        val songIds = HashMap<String, Int>()
        val songs = LinkedHashMap<String, ReturnsLedger.SongDays>()
        val sittings = SittingFinder()
        var withoutAlbum = 0

        for (r in rows) {
            total += 1
            var today = Long.MIN_VALUE
            var hour = 0
            if (r.listenedAt > 0L) { val local = r.listenedAt + tz.getOffset(r.listenedAt * 1000L) / 1000L; val day = local - Math.floorMod(local, 86_400L); today = Math.floorDiv(local, 86_400L); hour = (Math.floorMod(local, 86_400L) / 3_600L).toInt(); dayCounts[day] = (dayCounts[day] ?: 0) + 1 }
            totalMs += if (r.durationMs > 0L) r.durationMs else 210_000L
            artistCounts[r.normArtist] = (artistCounts[r.normArtist] ?: 0) + 1
            artistDisplay.putIfAbsent(r.normArtist, r.artist)
            artistTimes.getOrPut(r.normArtist) { ArrayList(2) }.add(r.listenedAt)

            val tKey = "${r.normArtist}|${r.normTitle}"
            songs.getOrPut(tKey) { ReturnsLedger.SongDays(r) }.add(r, today)

            if (r.album.isNotBlank()) {
                val same = lastAlbum?.takeIf { it.sample.album == r.album && it.sample.releaseMbid == r.releaseMbid && it.sample.normArtist == r.normArtist }
                    ?: albumPlays.getOrPut(r.normArtist) { HashMap(4) }.getOrPut(r.album + "\u0000" + r.releaseMbid) { AlbumPlays(r) }
                same.add(today, songIds.getOrPut(r.normTitle) { songIds.size }, r.listenedAt)
                lastAlbum = same
            } else withoutAlbum++
            sittings.add(r)

            val fromSpotify = r.spotifyUri.isNotEmpty() && "spotify" in r.spotifyUri.lowercase(Locale.US)
            val names = if (fromSpotify) playerOfSpotify else playerOf
            val attributedPlayer = names.getOrPut(r.source) { normalizeAttributedPlayer(r).orEmpty() }.ifEmpty { null }
            if (attributedPlayer != null) {
                playerCounts[attributedPlayer] = (playerCounts[attributedPlayer] ?: 0) + 1
            }
            val src = attributedPlayer ?: r.source

            // Tags belong to the artist, so they are worked out once per artist (and per set of tags stored with the play).
            val artist = (if (r.genres.isEmpty()) plainArtists else taggedArtists.getOrPut(r.genres) { HashMap() }).getOrPut(r.normArtist) {
                val cached = artistTags[r.normArtist]
                val tags = ((cached?.tags ?: emptyList()) + r.genres).distinct()
                val (broad, specific) = TagEnrichmentEngine.splitGenresAndStyles(tags)
                ArtistFacts(tags, if (cached?.enaoX != null && cached.enaoY != null) EnaoCoord(cached.enaoX, cached.enaoY, cached.enaoCluster.removeSuffix("|dg")) else enaoLookup(tags), broad.take(3), specific.take(4))
            }
            artist.enao?.let { sumEnaoX += it.x; sumEnaoY += it.y; enaoSamples += 1 }
            val (pillar, theme) = artist.groups.getOrPut(src) {
                TagEnrichmentEngine.derivePillar(artist.tags, r.genres, artist.enao, pillars, src) to TagEnrichmentEngine.deriveTheme(artist.tags, artist.enao, src)
            }
            pillarCounts[pillar] = (pillarCounts[pillar] ?: 0) + 1
            themeCounts[theme] = (themeCounts[theme] ?: 0) + 1
            if (artist.genres.isNotEmpty()) tagged += 1
            for (g in artist.genres) genreCounts[g] = (genreCounts[g] ?: 0) + 1
            for (st in artist.styles) styleCounts[st] = (styleCounts[st] ?: 0) + 1

            hourCounts[hour] += 1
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

        val topTracks = songs.values.filter { TrendsQa.realTrack(it.best.artist, it.best.title) }.sortedByDescending { it.plays }.take(10).map { t ->
            val b = t.best
            TopTrackSummary(b.artist, b.title, t.plays, b.spotifyUri, b.recordingMbid, TextFix.line(b.album))
        }

        val groups = lazy { AlbumGroups(albumPlays.values.flatMap { it.values }) }
        val topAlbums = groups.value.top(6).map { a -> a.sample.let { TopAlbumSummary(TextFix.line(it.artist), TextFix.line(it.album), a.plays, it.spotifyUri, it.recordingMbid, it.releaseMbid) } }

        val attributedTotal = playerCounts.values.sum().coerceAtLeast(1)
        val playersList = playerCounts.entries.sortedByDescending { it.value }.take(6).map { (k, v) ->
            CountShare(k, v, pctOf(v, attributedTotal))
        }

        return TrendsReport(
            totalListens = total,
            totalHours = totalMs / 3_600_000.0,
            uniqueArtists = artistCounts.keys.count { TrendsQa.realNormalized(it) },
            uniqueTracks = songs.size,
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
            topAlbums = topAlbums,
            artistsByPlays = artistCounts.entries.filter { TrendsQa.realName(artistDisplay[it.key] ?: it.key) }.sortedByDescending { it.value }.take(60).mapNotNull { artistDisplay[it.key] },
        ).also { it.topTimes = artistCounts.entries.filter { e -> TrendsQa.realName(artistDisplay[e.key] ?: e.key) }.sortedByDescending { e -> e.value }.take(5).associate { e -> (artistDisplay[e.key] ?: e.key) to artistTimes[e.key].orEmpty() }; it.allPillars = toShares(pillarCounts, Int.MAX_VALUE); it.allGenres = toShares(genreCounts, Int.MAX_VALUE); it.genreCount = genreCounts.size; it.playerPlays = playerCounts.values.sum(); it.returns = ReturnsLedger(groups, songs, withoutAlbum, sittings.result()) }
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

        // Shares, so the line moves with the listening. Of plays whose genre is known, as on the Genres card.
        if (enoughThisWeek && recent7d.taggedListens >= 10) genreShift(everyGenre(recent7d, genreGroups), recent7d.taggedListens, everyGenre(baseline30d, genreGroups), baseline30d.taggedListens)?.let { parts.add(it) }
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

    /** As [headlineGenres], but none is cut off: a genre missing from a top ten was not played zero times. */
    private fun everyGenre(rep: TrendsReport, genreGroups: Set<String>?): List<CountShare> {
        fun CountShare.usable() = !name.equals("Unclassified", true) && !name.equals("Other", true)
        return rep.allPillars.filter { it.usable() && (genreGroups == null || it.name in genreGroups) }.ifEmpty { rep.allGenres.filter { it.usable() } }
    }

    /** "This week, against your last 30 days: more Rock (50%, was 41%), less Jazz (4%, was 15%)." Null when there is nothing to compare. */
    internal fun genreShift(week: List<CountShare>, weekKnown: Int, month: List<CountShare>, monthKnown: Int): String? {
        if (weekKnown <= 0 || monthKnown <= 0) return null
        fun shares(l: List<CountShare>, known: Int) = l.associate { it.name to Math.round(it.count * 100.0 / known).toInt() }
        val now = shares(week, weekKnown); val before = shares(month, monthKnown)
        val moved = (now.keys + before.keys).map { Triple(it, now[it] ?: 0, before[it] ?: 0) }
        fun say(l: List<Triple<String, Int, Int>>) = l.joinToString(" and ") { (g, n, b) -> "$g ($n%, was $b%)" }
        val up = moved.filter { it.second - it.third >= 2 }.sortedByDescending { it.second - it.third }.take(2)
        val down = moved.filter { it.third - it.second >= 2 }.sortedByDescending { it.third - it.second }.take(1)
        return when {
            up.isEmpty() && down.isEmpty() -> "This week: the same genres as your last 30 days, led by ${now.maxByOrNull { it.value }?.let { "${it.key} (${it.value}%)" } ?: return null}."
            down.isEmpty() -> "This week, against your last 30 days: more ${say(up)}."
            up.isEmpty() -> "This week, against your last 30 days: less ${say(down)}."
            else -> "This week, against your last 30 days: more ${say(up)}, less ${say(down)}."
        }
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
            "bandcamp" in low -> "Bandcamp"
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
            "bandcamp" in low -> "Bandcamp"
            "apple" in low -> "Apple Music"
            "netflix" in low -> "Other Media"
            "import" in low -> null
            // ListenBrainz and Last.fm are scrobble stores/caches, not playback apps.
            low.isBlank() || "listenbrainz" in low || "last.fm" in low || "lastfm" in low -> null
            else -> row.source.trim()
        }
    }
}
