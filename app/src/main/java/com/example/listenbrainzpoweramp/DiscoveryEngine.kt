package com.example.listenbrainzpoweramp

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class DiscoveryPick(
    val artist: String,
    val title: String,
    val album: String,
    val lane: String, // "Today History", "Recommended Artists", "Albums Worth Hearing", "Builds On", "Fresh", "Pathbreaking", "Weekly Gems", "Listeners Like You", "Deep Cuts"
    val reason: String,
    val recordingMbid: String = "",
    val spotifyUri: String = "",
    val entityType: String = "track", // "artist", "album", "track", "history"
    val imageUrl: String = "",
    val year: String = "",
    val genres: List<String> = emptyList(),
    val styles: List<String> = emptyList(),
    val formatInfo: String = "",
    val editorialDetail: String = "",
    /** Discogs master id when the pick came from Discogs; lets liner notes and community stats be added later. */
    val discogsMasterId: Long = 0L,
)

/** Standard primary genres mapped to search/radio tags (never blended umbrellas). */
private val GENRE_GROUP_TAGS = mapOf(
    "Rock" to "rock",
    "Alternative" to "alternative rock",
    "Jazz" to "jazz",
    "Blues" to "blues",
    "Soul" to "soul",
    "Funk" to "funk",
    "Folk" to "folk",
    "Electronic" to "electronic",
    "Ambient" to "ambient",
    "Pop" to "indie pop",
    "Hip-Hop" to "hip-hop",
    "Metal" to "progressive metal",
    "Classical" to "classical",
    "Reggae" to "dub",
    "Indian" to "hindustani",
    "World" to "world",
)

class DiscoveryEngine(
    private val context: Context,
    private val db: DynamoDbHelper,
    private val lastFmClient: LastFmClient = LastFmClient(),
    private val discogsClient: DiscogsClient = DiscogsClient(),
    private val tagEngine: TagEnrichmentEngine = TagEnrichmentEngine(context, db),
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build(),
) {

    fun generateLocalPicks(shuffleSeed: Long = 0L): List<DiscoveryPick> {
        val picks = mutableListOf<DiscoveryPick>()
        val seenKeys = mutableSetOf<String>()
        val now = System.currentTimeMillis() / 1000L
        val allHistory = db.queryHistorySince(0L, limit = 30_000)

        fun addIfNew(pick: DiscoveryPick) {
            val k = TrackNormalizer.buildKey(pick.artist, pick.title)
            if (k !in seenKeys && pick.artist.isNotBlank() && pick.title.isNotBlank()) {
                seenKeys.add(k)
                picks.add(pick)
            }
        }

        val ninetyDaysAgo = now - 90L * 24L * 3600L
        allHistory.groupBy { "${it.normArtist}|${it.normTitle}" }.values
            .filter { list -> list.size >= 3 && list.maxOf { it.listenedAt } < ninetyDaysAgo }
            .sortedByDescending { it.size }
            .let { ThrowbackPicker.pick(it, shuffleSeed) }
            .forEach { list ->
                val sample = list.first()
                addIfNew(
                    DiscoveryPick(
                        artist = sample.artist,
                        title = sample.title,
                        album = sample.album,
                        lane = "Rediscover",
                        reason = "Played ${list.size}x before • untouched 90+ days",
                        recordingMbid = sample.recordingMbid,
                        spotifyUri = sample.spotifyUri,
                    )
                )
            }

        val nonRadioPlayed = allHistory
            .filter { !it.source.contains("TuneIn", ignoreCase = true) }
            .map { "${it.normArtist}|${it.normTitle}" }
            .toHashSet()
        allHistory
            .filter { it.source.contains("TuneIn", ignoreCase = true) }
            .filter { "${it.normArtist}|${it.normTitle}" !in nonRadioPlayed }
            .distinctBy { "${it.normArtist}|${it.normTitle}" }
            .let { ThrowbackPicker.pick(it, shuffleSeed) }
            .forEach { r ->
                addIfNew(
                    DiscoveryPick(
                        artist = r.artist,
                        title = r.title,
                        album = r.album,
                        lane = "Radio Catch",
                        reason = "Heard on TuneIn Radio",
                        recordingMbid = r.recordingMbid,
                    )
                )
            }

        return picks
    }

    suspend fun suggestAlbumGoalsFromTaste(
        discogsToken: String,
    ): List<DiscogsMasterRelease> {
        if (discogsToken.isBlank()) return emptyList()
        val now = System.currentTimeMillis() / 1000L
        val allHistory = db.queryHistorySince(now - 90L * 86_400L, limit = 5_000)
        val artistTagsMap = db.getAllArtistTagsMap()
        val trends = TrendsCalculator.compute(allHistory, artistTagsMap, db.getUserPillars()) { tags ->
            tagEngine.findEnaoCoord(tags)
        }
        val topGenre = trends.genres.firstOrNull { !it.name.equals("Unclassified", true) }?.name ?: "Jazz"
        val frontier = pickEnaoFrontierGenre(trends.genres.map { it.name.lowercase(java.util.Locale.US) })
        val first = discogsClient.searchLandmarkReleasesByStyle(discogsToken, topGenre, limit = 2)
        val second = discogsClient.searchLandmarkReleasesByStyle(discogsToken, frontier, limit = 2)
        return (first + second).distinctBy { "${it.artist.lowercase()}|${it.album.lowercase()}" }.take(3)
    }

    suspend fun generateDeepCutPicks(
        lbToken: String,
        discogsToken: String,
    ): List<DiscoveryPick> {
        val picks = mutableListOf<DiscoveryPick>()
        val now = System.currentTimeMillis() / 1000L
        val recentRows = db.queryHistorySince(now - 30L * 86_400L, limit = 5_000)
        val allHistory = db.queryHistorySince(0L, limit = 30_000)
        val allPlayedKeys = allHistory.map { "${it.normArtist}|${it.normTitle}" }.toHashSet()

        // 1. Dig into the user's taste palette (top 30d artists + 1-3 play long-tail archive)
        val thirtyDaysAgo = now - 30L * 86_400L
        val recentTopArtists = db.queryHistorySince(thirtyDaysAgo, limit = 3_000)
            .groupBy { it.normArtist }
            .entries.sortedByDescending { it.value.size }
            .take(5)
            .map { it.value.first().artist }
        val longTailArtists = db.queryLongTailArtists(excludeAfterTs = now - 14L * 86_400L, limit = 6)
        val paletteArtists = (recentTopArtists + longTailArtists).distinct()
        val tagsMap = db.getAllArtistTagsMap()
        if (lbToken.isNotBlank()) {
            for (archiveArtist in paletteArtists.take(4)) {
                val primary = TrackNormalizer.primaryArtist(archiveArtist)
                if (primary.isBlank()) continue
                delay(200L)
                picks.addAll(
                    fetchLbRadioPrompt(
                        prompt = "artist:($primary)",
                        reason = "Deep cut in the vein of $archiveArtist",
                        lane = "Deep Cuts",
                        mode = "hard",
                        token = lbToken,
                        excludeKeys = allPlayedKeys,
                        limit = 5,
                    )
                )
            }
        }

        // 2. Pair with landmark catalog & iconic label releases matching the user's taste palette
        val userPaletteStyle = paletteArtists.firstNotNullOfOrNull { a ->
            tagsMap[TrackNormalizer.normalizeArtist(a)]?.tags?.firstOrNull { it.length in 3..26 }
        }
        val crateStyles = listOf(
            "Spiritual Jazz", "Modal Jazz", "Soul-Jazz", "Post-Bop", "Afrobeat",
            "Krautrock", "Dub", "Bossa Nova", "Shoegaze", "Trip Hop", "Desert Blues",
        )
        val iconicLabels = listOf(
            "Blue Note", "Impulse!", "ECM Records", "Prestige", "Warp Records", "4AD", "Strut",
        )
        val chosenStyle = userPaletteStyle ?: crateStyles.random()
        val chosenLabel = iconicLabels.random()

        if (discogsToken.isNotBlank()) {
            discogsClient.searchLandmarkReleasesByStyle(discogsToken, chosenStyle, limit = 6).forEach { rel ->
                val meta = listOf(rel.year, rel.label).filter { it.isNotBlank() }.joinToString(" • ")
                val (gList, sList) = TagEnrichmentEngine.splitGenresAndStyles(rel.genres + rel.styles)
                picks.add(
                    DiscoveryPick(
                        artist = rel.artist,
                        title = rel.album,
                        album = rel.album,
                        lane = "Deep Cuts",
                        reason = "Deep cut in $chosenStyle" + if (meta.isNotBlank()) " • $meta" else "",
                        entityType = "album",
                        imageUrl = rel.coverUrl,
                        year = rel.year,
                        genres = gList,
                        styles = sList.ifEmpty { listOf(chosenStyle) },
                        formatInfo = rel.cardLine(),
                        discogsMasterId = rel.masterId,
                        editorialDetail = "From $chosenStyle archive${if (rel.label.isNotBlank()) " on ${rel.label}" else ""}. Surfaced because your rare-play shelf leans into $chosenStyle.",
                    )
                )
            }
            discogsClient.searchLandmarkReleasesByLabel(discogsToken, chosenLabel, limit = 6).forEach { rel ->
                val styleHint = rel.styles.take(2).joinToString(", ")
                val (gList, sList) = TagEnrichmentEngine.splitGenresAndStyles(rel.genres + rel.styles)
                picks.add(
                    DiscoveryPick(
                        artist = rel.artist,
                        title = rel.album,
                        album = rel.album,
                        lane = "Deep Cuts",
                        reason = buildString {
                            append("From the $chosenLabel label")
                            if (rel.year.isNotBlank()) append(" (${rel.year})")
                            if (styleHint.isNotBlank()) append(" • $styleHint")
                        },
                        entityType = "album",
                        imageUrl = rel.coverUrl,
                        year = rel.year,
                        genres = gList,
                        styles = sList,
                        formatInfo = rel.cardLine(),
                        discogsMasterId = rel.masterId,
                        editorialDetail = "Catalog pressing on iconic imprint $chosenLabel${if (rel.year.isNotBlank()) " (${rel.year})" else ""}.",
                    )
                )
            }
        }
        if (lbToken.isNotBlank()) {
            picks.addAll(
                fetchLbRadioPrompt(
                    prompt = "tag:(${chosenStyle.lowercase(java.util.Locale.US)})",
                    reason = "Rare $chosenStyle cuts most listeners miss",
                    lane = "Deep Cuts",
                    mode = "hard",
                    token = lbToken,
                    excludeKeys = allPlayedKeys + recentRows.map { "${it.normArtist}|${it.normTitle}" }.toSet(),
                    limit = 8,
                )
            )
        }
        val dismissedKeys = db.getDismissedPickKeys()
        val scrobbledAlbumKeys = allHistory
            .filter { it.album.isNotBlank() }
            .map { "${it.normArtist}|${TrackNormalizer.normalizeTitle(it.album)}" }
            .toHashSet()
        val filtered = picks.filter { p ->
            val key = TrackNormalizer.buildKey(p.artist, p.title)
            val normAlb = "${TrackNormalizer.normalizeArtist(p.artist)}|${TrackNormalizer.normalizeTitle(p.album.ifBlank { p.title })}"
            val alreadyHeardTrack = p.entityType == "track" && key in allPlayedKeys
            key !in dismissedKeys && !alreadyHeardTrack && normAlb !in scrobbledAlbumKeys
        }
        val (verified, _) = DynamoQaGate.verifyRecommendations(filtered, allPlayedKeys)
        return verified
    }

    suspend fun generateArtistDeepDivePicks(
        artist: String,
        lbToken: String,
    ): List<DiscoveryPick> {
        val primary = TrackNormalizer.primaryArtist(artist)
        if (primary.isBlank() || lbToken.isBlank()) return emptyList()
        val picks = fetchLbRadioPrompt(
            prompt = "artist:($primary)",
            reason = "Go deeper with $primary",
            lane = "Builds On",
            mode = "hard",
            token = lbToken,
            excludeKeys = emptySet(),
            limit = 12,
        )
        val (verified, _) = DynamoQaGate.verifyRecommendations(picks, emptySet())
        return verified
    }

    suspend fun generateIndependentGenrePicks(
        tag: String,
        lbToken: String,
        discogsToken: String = "",
    ): List<DiscoveryPick> {
        val cleanTag = tag.trim().lowercase(java.util.Locale.US)
        if (cleanTag.isBlank()) return emptyList()
        val picks = mutableListOf<DiscoveryPick>()
        if (discogsToken.isNotBlank()) {
            discogsClient.searchLandmarkReleasesByStyle(discogsToken, tag, limit = 8).forEach { rel ->
                val meta = listOf(rel.year, rel.label).filter { it.isNotBlank() }.joinToString(" • ")
                val (gList, sList) = TagEnrichmentEngine.splitGenresAndStyles(rel.genres + rel.styles)
                picks.add(
                    DiscoveryPick(
                        artist = rel.artist,
                        title = rel.album,
                        album = rel.album,
                        lane = "Albums Worth Hearing",
                        reason = if (meta.isNotBlank()) "Landmark $tag LP ($meta)" else "Landmark $tag LP",
                        entityType = "album",
                        imageUrl = rel.coverUrl,
                        year = rel.year,
                        genres = gList,
                        styles = sList,
                        formatInfo = rel.cardLine(),
                        discogsMasterId = rel.masterId,
                        editorialDetail = "Essential $tag release${if (rel.label.isNotBlank()) " via ${rel.label}" else ""}.",
                    )
                )
            }
        }
        if (lbToken.isNotBlank()) {
            picks.addAll(
                fetchLbRadioPrompt(
                    prompt = "tag:($cleanTag)",
                    reason = "Independent $tag artists to explore",
                    lane = "Pathbreaking",
                    mode = "hard",
                    token = lbToken,
                    excludeKeys = emptySet(),
                    limit = 9,
                )
            )
        }
        val (verified, _) = DynamoQaGate.verifyRecommendations(picks, emptySet())
        return verified
    }

    suspend fun generatePicks(
        lbUsername: String,
        lbToken: String,
        lastFmApiKey: String,
        discogsToken: String = "",
    ): List<DiscoveryPick> {
        val picks = mutableListOf<DiscoveryPick>()
        val seenKeys = mutableSetOf<String>()
        val now = System.currentTimeMillis() / 1000L

        val thirtyDaysAgo = now - 30L * 24L * 3600L
        val sevenDaysAgo = now - 7L * 24L * 3600L
        val recentRows = db.queryHistorySince(thirtyDaysAgo, limit = 5_000)
        val recent7dRows = recentRows.filter { it.listenedAt >= sevenDaysAgo }
        val allHistory = db.queryHistorySince(0L, limit = 30_000)
        val allPlayedKeys = allHistory.map { "${it.normArtist}|${it.normTitle}" }.toHashSet()
        val scrobbledAlbumKeys = allHistory
            .filter { it.album.isNotBlank() }
            .map { "${it.normArtist}|${TrackNormalizer.normalizeTitle(it.album)}" }
            .toHashSet()
        val dismissedKeys = db.getDismissedPickKeys()
        val seedProfile = CatalogSeedRepository(context, db).syncAndBuildProfile()
        val seedRows = if (recentRows.isNotEmpty()) recentRows else allHistory.take(500)
        val artistTagsMap = db.getAllArtistTagsMap()
        val enaoLookup: (List<String>) -> EnaoCoord? = { tags -> tagEngine.findEnaoCoord(tags) }
        val trends30d = TrendsCalculator.compute(seedRows, artistTagsMap, db.getUserPillars(), enaoLookup)
        val trends7d = TrendsCalculator.compute(recent7dRows, artistTagsMap, db.getUserPillars(), enaoLookup)
        val topGenreHint = trends30d.genres.firstOrNull { !it.name.equals("Unclassified", true) }?.name
            ?: seedProfile.topGenres.firstOrNull()

        fun addIfNew(pick: DiscoveryPick) {
            val k = TrackNormalizer.buildKey(pick.artist, pick.title)
            if (k in dismissedKeys) return
            if (pick.lane == "Albums Worth Hearing" && pick.entityType == "album") {
                val albKey = "${TrackNormalizer.normalizeArtist(pick.artist)}|${TrackNormalizer.normalizeTitle(pick.album.ifBlank { pick.title })}"
                if (albKey in scrobbledAlbumKeys) return
            }
            val alreadyHeardTrack = pick.entityType == "track" && k in allPlayedKeys
            if (k !in seenKeys && !alreadyHeardTrack && pick.artist.isNotBlank() && pick.title.isNotBlank()) {
                seenKeys.add(k)
                picks.add(pick)
            }
        }

        // 0. TODAY IN MUSIC HISTORY (concerts, release anniversaries, critical awards, date-stamped anecdotes)
        fetchOrBuildMusicHistoryPicks(seedProfile, trends30d, discogsToken).forEach {
            val hk = TrackNormalizer.buildKey(it.artist, it.title)
            if (hk !in seenKeys && hk !in dismissedKeys) {
                seenKeys.add(hk)
                picks.add(it)
            }
        }

        // 0b. RECOMMENDED ARTISTS (Deezer /related + artist pics + MusicBrainz sidemen + textured 4-layer story)
        // Your own Discogs collection is a taste signal too (first page, newest additions first).
        val discogsUser = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).getString("discogs_username", "").orEmpty()
        val discogsCollection = if (discogsToken.isNotBlank() && discogsUser.isNotBlank()) {
            runCatching { discogsClient.fetchOwned(discogsToken, discogsUser, wantlist = false, maxPages = 1) }.getOrDefault(emptyList())
        } else emptyList()
        val seedArtistsForRecs = (trends30d.topArtists.take(4).map { it.name } +
            discogsCollection.map { it.artist }.distinct().shuffled().take(2) +
            seedProfile.entries.filter { "SPOTIFY" in it.sourceMask || "LOCAL" in it.sourceMask || "DRIVE" in it.sourceMask }
                .shuffled().take(5).map { it.displayArtist }).distinct().take(7)
        val recArtistCount = mutableListOf<String>()
        // Artists you already play often are not recommendations.
        val knownArtistKeys = seedRows.groupBy { it.normArtist }.filter { it.value.size >= 3 }.keys
        for (seedArt in seedArtistsForRecs) {
            if (recArtistCount.size >= 12) break
            val primary = TrackNormalizer.primaryArtist(seedArt)
            val seedTagEntry = artistTagsMap[TrackNormalizer.normalizeArtist(seedArt)]
            val (sGenres, sStyles) = TagEnrichmentEngine.splitGenresAndStyles(
                (seedTagEntry?.tags ?: emptyList()) +
                    seedProfile.entries.firstOrNull { it.normArtist == TrackNormalizer.normalizeArtist(seedArt) }?.genres.orEmpty() +
                    seedProfile.entries.firstOrNull { it.normArtist == TrackNormalizer.normalizeArtist(seedArt) }?.styles.orEmpty()
            )
            delay(180L)
            val artistEnao: (String) -> EnaoCoord? = { n ->
                artistTagsMap[TrackNormalizer.normalizeArtist(n)]?.tags?.let { tagEngine.findEnaoCoord(it) }
            }
            consensusSimilarArtists(seedArt, lastFmApiKey, knownArtistKeys + recArtistCount, artistEnao, limit = 6).forEach { rel ->
                val relKey = TrackNormalizer.normalizeArtist(rel.name)
                if (relKey in recArtistCount) return@forEach
                recArtistCount.add(relKey)
                val genreLine = sGenres.take(2).joinToString(", ").ifBlank { topGenreHint ?: "Jazz & Groove" }
                val styleLine = sStyles.take(2).joinToString(", ").ifBlank { "Adjacent scene" }
                // Tags belong to the recommended artist only if we hold them; the seed's tags are context, not a label.
                val relTags = artistTagsMap[relKey]?.tags.orEmpty()
                val (relGenres, relStyles) = TagEnrichmentEngine.splitGenresAndStyles(relTags)
                val via = rel.sources.joinToString(", ")
                val detail = buildString {
                    append("Why: ${rel.sources.size} independent source(s) ($via) link this artist to $seedArt.\n")
                    append("Seed ($seedArt) genres: $genreLine • styles: $styleLine.\n")
                    append("Sound: Close to what you already play, with a different angle.\n")
                    append("Start here: Tap Play to open their essential LP or track in your default player.")
                }
                addIfNew(
                    DiscoveryPick(
                        artist = rel.name,
                        title = rel.name,
                        album = "",
                        lane = "Recommended Artists",
                        reason = "Fans of $seedArt • $via",
                        entityType = "artist",
                        genres = relGenres,
                        styles = relStyles,
                        editorialDetail = detail,
                    )
                )
            }
        }
        // MusicBrainz Sideman / Collaborator Bridge on top #1 artist
        seedArtistsForRecs.firstOrNull()?.let { topA ->
            delay(300L)
            fetchMusicBrainzCollaborators(TrackNormalizer.primaryArtist(topA), limit = 5).forEach { colPick ->
                addIfNew(colPick)
            }
        }

        // 1. PATHBREAKING: Sonic Vector Extrapolation (7d -> 30d shift) + Every Noise frontier + Discogs Landmark Album
        val knownGenreSet = trends30d.genres.map { it.name.lowercase(java.util.Locale.US) }.toSet()
        val extrapolatedTag = if (trends7d.avgEnaoX != null && trends30d.avgEnaoX != null &&
            trends7d.avgEnaoY != null && trends30d.avgEnaoY != null
        ) {
            val tx = trends7d.avgEnaoX + (trends7d.avgEnaoX - trends30d.avgEnaoX) * 1.5
            val ty = trends7d.avgEnaoY + (trends7d.avgEnaoY - trends30d.avgEnaoY) * 1.5
            tagEngine.findExtrapolatedGenre(tx, ty, knownGenreSet)
        } else null
        val frontierTag = extrapolatedTag ?: pickEnaoFrontierGenre(knownGenreSet.toList())
        val frontierReason = if (extrapolatedTag != null) {
            "Your recent listening is heading toward $frontierTag"
        } else if (topGenreHint != null) {
            "Frontier leap from $topGenreHint -> $frontierTag"
        } else {
            "Something different: $frontierTag"
        }
        if (discogsToken.isNotBlank()) {
            val albumStyles = (trends30d.styles.take(2).map { it.name } + seedProfile.topStyles.take(2) + listOf(frontierTag))
                .distinct().take(3)
            for (st in albumStyles) {
                discogsClient.searchLandmarkReleasesByStyle(discogsToken, st, limit = 6).forEach { rel ->
                    val (gList, sList) = TagEnrichmentEngine.splitGenresAndStyles(rel.genres + rel.styles)
                    val meta = listOf(rel.year, rel.label).filter { it.isNotBlank() }.joinToString(" • ")
                    addIfNew(
                        DiscoveryPick(
                            artist = rel.artist,
                            title = rel.album,
                            album = rel.album,
                            lane = "Albums Worth Hearing",
                            reason = if (meta.isNotBlank()) "$st • $meta" else "Essential $st LP",
                            entityType = "album",
                            imageUrl = rel.coverUrl,
                            year = rel.year,
                            genres = gList,
                            styles = sList.ifEmpty { listOf(st) },
                            formatInfo = rel.cardLine(),
                        discogsMasterId = rel.masterId,
                            editorialDetail = "Recommended $st pressing${if (rel.label.isNotBlank()) " on ${rel.label}" else ""}. Not yet in your scrobble history.",
                        )
                    )
                }
            }
            // Era & Scene crate from Discogs (e.g. 1958-1968 or 1970-1979)
            val eraStyle = trends30d.styles.firstOrNull()?.name ?: topGenreHint ?: "Modal"
            val eraWindow = if ("jazz" in eraStyle.lowercase() || "blues" in eraStyle.lowercase() || "soul" in eraStyle.lowercase()) {
                "1958-1974"
            } else {
                "1970-1998"
            }
            discogsClient.searchLandmarkReleasesByEraAndStyle(discogsToken, eraStyle, eraWindow, limit = 6).forEach { rel ->
                val (gList, sList) = TagEnrichmentEngine.splitGenresAndStyles(rel.genres + rel.styles)
                addIfNew(
                    DiscoveryPick(
                        artist = rel.artist,
                        title = rel.album,
                        album = rel.album,
                        lane = "Pathbreaking",
                        reason = "Era ($eraWindow) • $eraStyle",
                        entityType = "album",
                        imageUrl = rel.coverUrl,
                        year = rel.year,
                        genres = gList,
                        styles = sList.ifEmpty { listOf(eraStyle) },
                        formatInfo = rel.cardLine(),
                        discogsMasterId = rel.masterId,
                        editorialDetail = "Captured from the $eraWindow $eraStyle scene${if (rel.label.isNotBlank()) " (${rel.label})" else ""}.",
                    )
                )
            }
        }
        if (lbToken.isNotBlank()) {
            fetchLbRadioPrompt(
                prompt = "tag:($frontierTag)",
                reason = frontierReason,
                lane = "Pathbreaking",
                mode = "hard",
                token = lbToken,
                excludeKeys = allPlayedKeys,
                limit = 6,
            ).forEach { addIfNew(it) }
        }

        // 2. FRESH: What's brand new (ListenBrainz Fresh Releases + iTunes recent albums for followed/top artists)
        fetchFreshReleasesPicks(lbUsername, lbToken).forEach { addIfNew(it) }
        fetchItunesRecentReleases(seedArtistsForRecs.take(5)).forEach { addIfNew(it) }

        // 3. BUILDS ON: Evolutionary picks building on your top Theme, Discogs Styles, and Top Artists
        if (lastFmApiKey.isNotBlank()) {
            val recentTopArtists = seedRows
                .groupBy { it.normArtist }
                .entries.sortedByDescending { it.value.size }
                .take(5)
                .map { it.value.first().artist }

            for (seedArtist in recentTopArtists) {
                val seedGenres = artistTagsMap[TrackNormalizer.normalizeArtist(seedArtist)]?.tags?.take(2)?.joinToString(", ").orEmpty()
                val similars = lastFmClient.getSimilarArtists(lastFmApiKey, TrackNormalizer.primaryArtist(seedArtist), limit = 15)
                val lateralArtists = similars.filter { it.matchScore in 0.20..0.58 }.take(3)
                for (sim in lateralArtists) {
                    delay(250L)
                    val topTracks = lastFmClient.getArtistTopTracks(lastFmApiKey, sim.name, limit = 6)
                    val pickTrack = topTracks.firstOrNull { TrackNormalizer.buildKey(it.artist, it.title) !in allPlayedKeys }
                    if (pickTrack != null) {
                        addIfNew(
                            DiscoveryPick(
                                artist = pickTrack.artist,
                                title = pickTrack.title,
                                album = "",
                                lane = "Builds On",
                                reason = if (seedGenres.isNotBlank()) {
                                    "Because you listen to $seedArtist ($seedGenres)"
                                } else {
                                    "Because you listen to $seedArtist (${(sim.matchScore * 100).toInt()}% similar)"
                                },
                                recordingMbid = pickTrack.mbid,
                            )
                        )
                    }
                }
            }
        } else {
            // Zero-key lateral discovery: ListenBrainz + Music Map + Deezer (cross-referenced) and ListenBrainz Radio
            for (seedArtist in trends30d.topArtists.take(3).map { it.name }) {
                delay(150L)
                val artistEnao: (String) -> EnaoCoord? = { n ->
                    artistTagsMap[TrackNormalizer.normalizeArtist(n)]?.tags?.let { tagEngine.findEnaoCoord(it) }
                }
                val known = seedRows.groupBy { it.normArtist }.filter { it.value.size >= 3 }.keys
                consensusSimilarArtists(seedArtist, lastFmApiKey, known, artistEnao, limit = 5).forEach { sim ->
                    val via = sim.sources.joinToString(", ")
                    addIfNew(
                        DiscoveryPick(
                            artist = sim.name,
                            title = sim.name,
                            album = "",
                            lane = "Builds On",
                            reason = "Similar to $seedArtist • $via",
                            entityType = "artist",
                            editorialDetail = "An artist linked to $seedArtist by: $via.",
                        )
                    )
                }
            }
            if (lbToken.isNotBlank()) {
                val topTheme = trends30d.pillars.firstOrNull { it.name != "Unclassified" && it.name in GENRE_GROUP_TAGS }
                val themeTag = when (topTheme?.name) {
                    null -> topGenreHint?.lowercase(java.util.Locale.US) ?: "jazz"
                    else -> GENRE_GROUP_TAGS.getValue(topTheme.name)
                }
                delay(250L)
                fetchLbRadioPrompt(
                    prompt = "tag:($themeTag)",
                    reason = if (topTheme != null) {
                        "Because you love ${topTheme.name}: $themeTag"
                    } else {
                        "Because you love $themeTag"
                    },
                    lane = "Builds On",
                    mode = "easy",
                    token = lbToken,
                    excludeKeys = allPlayedKeys,
                    limit = 6,
                ).forEach { addIfNew(it) }
            }
        }

        // 3b. SONIC BRIDGE: Midpoint genre bridging your #1 & #2/#3 artists on Every Noise
        if (lbToken.isNotBlank() && trends30d.topArtists.size >= 2) {
            val a1 = trends30d.topArtists[0].name
            val c1 = artistTagsMap[TrackNormalizer.normalizeArtist(a1)]?.tags?.let { tagEngine.findEnaoCoord(it) }
            val pair2 = if (c1 != null) {
                trends30d.topArtists.drop(1).firstNotNullOfOrNull { art ->
                    val c2 = artistTagsMap[TrackNormalizer.normalizeArtist(art.name)]?.tags?.let { tagEngine.findEnaoCoord(it) }
                    if (c2 != null && kotlin.math.hypot(c1.x - c2.x, c1.y - c2.y) >= 0.12) {
                        art.name to c2
                    } else null
                }
            } else null
            if (c1 != null && pair2 != null) {
                val (a2, c2) = pair2
                val bridgeGenre = tagEngine.findExtrapolatedGenre((c1.x + c2.x) / 2.0, (c1.y + c2.y) / 2.0, knownGenreSet)
                if (!bridgeGenre.isNullOrBlank()) {
                    delay(250L)
                    fetchLbRadioPrompt(
                        prompt = "tag:($bridgeGenre)",
                        reason = "Sits between $a1 and $a2 ($bridgeGenre)",
                        lane = "Builds On",
                        mode = "medium",
                        token = lbToken,
                        excludeKeys = allPlayedKeys,
                        limit = 5,
                    ).forEach { addIfNew(it) }
                }
            }
        }

        // 4. WEEKLY GEMS: ListenBrainz Weekly Exploration / Jams (never-played tracks only)
        if (lbUsername.isNotBlank()) {
            fetchCreatedForPicks(lbUsername, lbToken).forEach { addIfNew(it) }
        }

        // 5. LISTENERS LIKE YOU: ListenBrainz collaborative filtering (open source, MetaBrainz). Never-played tracks only.
        if (lbUsername.isNotBlank()) {
            fetchCollaborativePicks(lbUsername, allPlayedKeys).forEach { addIfNew(it) }
        }

        // 6. DEEP CUTS: Long-tail 1-3 play artists + iconic label/style cuts (own lane, never replaces main picks)
        generateDeepCutPicks(lbToken, discogsToken).take(12).forEach { addIfNew(it) }

        // 7. DISCOGS with your own token: wantlist items, then community stats are already on the cards;
        //    add personnel, session notes and rating to the albums we are about to show (2 calls each, within Discogs' 60/min).
        if (discogsToken.isNotBlank()) {
            if (discogsUser.isNotBlank()) {
                runCatching { discogsClient.fetchOwned(discogsToken, discogsUser, wantlist = true, maxPages = 1) }.getOrDefault(emptyList())
                    .shuffled().take(4).forEach { w ->
                        val (g, s) = TagEnrichmentEngine.splitGenresAndStyles(w.genres + w.styles)
                        addIfNew(
                            DiscoveryPick(
                                artist = w.artist, title = w.album, album = w.album, lane = "Albums Worth Hearing",
                                reason = "On your Discogs wantlist", entityType = "album", year = w.year,
                                genres = g, styles = s, discogsMasterId = w.masterId,
                                editorialDetail = "You added this to your Discogs wantlist.",
                            )
                        )
                    }
            }
            val toEnrich = picks.indices.filter { picks[it].discogsMasterId > 0L && picks[it].lane in setOf("Albums Worth Hearing", "Deep Cuts") }.take(6)
            for (i in toEnrich) {
                delay(1_200L)
                val notes = runCatching { discogsClient.fetchAlbumNotes(discogsToken, picks[i].discogsMasterId) }.getOrNull() ?: continue
                val extra = notes.asDetail()
                if (extra.isNotBlank()) picks[i] = picks[i].copy(editorialDetail = (picks[i].editorialDetail + "\n" + extra).trim())
            }
        }

        val (verifiedPicks, _) = DynamoQaGate.verifyRecommendations(picks, allPlayedKeys)
        return verifiedPicks
    }

    /**
     * ListenBrainz collaborative-filtering recommendations (tracks that listeners with a similar history play),
     * resolved to names through the MetaBrainz metadata API. Only tracks you have never played are kept.
     */
    private suspend fun fetchCollaborativePicks(username: String, playedKeys: Set<String>, limit: Int = 12): List<DiscoveryPick> {
        val enc = URLEncoder.encode(username.trim(), "UTF-8").replace("+", "%20")
        val recReq = Request.Builder()
            .url("https://api.listenbrainz.org/1/cf/recommendation/user/$enc/recording?count=100")
            .header("User-Agent", AppMeta.USER_AGENT)
            .get().build()
        val recBody = runCatching {
            executeCancellable(recReq) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
        }.getOrDefault("")
        if (recBody.isBlank()) return emptyList()
        val unheard = runCatching {
            val arr = JSONObject(recBody).getJSONObject("payload").getJSONArray("mbids")
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val mbid = o.optString("recording_mbid", "")
                if (mbid.isNotBlank() && o.isNull("latest_listened_at")) mbid else null
            }
        }.getOrDefault(emptyList()).take(limit * 3)
        if (unheard.isEmpty()) return emptyList()

        val json = JSONObject().put("recording_mbids", org.json.JSONArray(unheard)).put("inc", "artist release").toString()
        val metaReq = Request.Builder()
            .url("https://api.listenbrainz.org/1/metadata/recording/")
            .header("User-Agent", AppMeta.USER_AGENT)
            .post(json.toRequestBody("application/json".toMediaType()))
            .build()
        val metaBody = runCatching {
            executeCancellable(metaReq) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
        }.getOrDefault("")
        if (metaBody.isBlank()) return emptyList()
        val meta = runCatching { JSONObject(metaBody) }.getOrNull() ?: return emptyList()

        val out = mutableListOf<DiscoveryPick>()
        for (mbid in unheard) {
            if (out.size >= limit) break
            val m = meta.optJSONObject(mbid) ?: continue
            val title = m.optJSONObject("recording")?.optString("name", "").orEmpty().trim()
            val artist = m.optJSONObject("artist")?.optString("name", "").orEmpty().trim()
            val album = m.optJSONObject("release")?.optString("name", "").orEmpty().trim()
            if (title.isBlank() || artist.isBlank()) continue
            if (TrackNormalizer.buildKey(artist, title) in playedKeys) continue
            out.add(
                DiscoveryPick(
                    artist = artist,
                    title = title,
                    album = album,
                    lane = "Listeners Like You",
                    reason = "Played by listeners with a taste like yours",
                    recordingMbid = mbid,
                )
            )
        }
        return out
    }

    private fun pickEnaoFrontierGenre(knownGenres: List<String>): String {
        val candidates = listOf(
            "spiritual jazz" to listOf("jazz", "free jazz", "post bop"),
            "jazz fusion" to listOf("jazz", "hard bop", "blues"),
            "afrobeat" to listOf("funk", "soul", "jazz"),
            "krautrock" to listOf("progressive rock", "electronic", "psychedelic"),
            "post-rock" to listOf("rock", "indie rock", "ambient"),
            "trip-hop" to listOf("electronic", "hip-hop", "downtempo"),
            "dub" to listOf("reggae", "electronic", "ambient"),
            "shoegaze" to listOf("alternative rock", "indie rock", "dream pop"),
            "idm" to listOf("electronic", "ambient", "techno"),
            "neo-soul" to listOf("soul", "funk", "r&b"),
            "bossa nova" to listOf("cool jazz", "jazz", "latin"),
        )
        val matches = candidates.filter { (frontier, triggers) ->
            knownGenres.any { g -> triggers.any { t -> t in g } } &&
                knownGenres.none { g -> frontier in g }
        }.map { it.first }
        return if (matches.isNotEmpty()) matches.random() else candidates.random().first
    }

    private suspend fun fetchCreatedForPicks(username: String, token: String): List<DiscoveryPick> {
        val out = mutableListOf<DiscoveryPick>()
        val url = "https://api.listenbrainz.org/1/user/$username/playlists/createdfor"
        val req = Request.Builder().url(url).apply {
            if (token.isNotBlank()) header("Authorization", "Token $token")
            header("User-Agent", AppMeta.USER_AGENT)
        }.get().build()

        val body = runCatching {
            executeCancellable(req) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
        }.getOrDefault("")
        if (body.isBlank()) return emptyList()

        val playlists = runCatching { JSONObject(body).optJSONArray("playlists") }.getOrNull() ?: return emptyList()
        for (i in 0 until minOf(playlists.length(), 2)) {
            val pl = playlists.optJSONObject(i)?.optJSONObject("playlist") ?: continue
            val title = pl.optString("title", "ListenBrainz Playlist")
            val identifier = pl.optString("identifier", "")
            val mbid = identifier.substringAfterLast('/').trim()
            if (mbid.isBlank()) continue

            delay(350L)
            val plUrl = "https://api.listenbrainz.org/1/playlist/$mbid"
            val plReq = Request.Builder().url(plUrl).apply {
                if (token.isNotBlank()) header("Authorization", "Token $token")
                header("User-Agent", AppMeta.USER_AGENT)
            }.get().build()
            val plBody = runCatching {
                executeCancellable(plReq) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
            }.getOrDefault("")
            if (plBody.isBlank()) continue

            val tracks = runCatching {
                JSONObject(plBody).getJSONObject("playlist").optJSONArray("track")
            }.getOrNull() ?: continue

            val shortLabel = if (title.contains("Exploration", ignoreCase = true)) "Weekly Exploration" else "Weekly Jams"
            for (j in 0 until minOf(tracks.length(), 5)) {
                val t = tracks.optJSONObject(j) ?: continue
                val artist = t.optString("creator", "").trim()
                val trackTitle = t.optString("title", "").trim()
                val album = t.optString("album", "").trim()
                val recMbid = t.optJSONArray("identifier")?.optString(0)?.substringAfterLast('/')?.trim().orEmpty()
                if (artist.isNotBlank() && trackTitle.isNotBlank()) {
                    out.add(
                        DiscoveryPick(
                            artist = artist,
                            title = trackTitle,
                            album = album,
                            lane = "Weekly Gems",
                            reason = shortLabel,
                            recordingMbid = recMbid,
                        )
                    )
                }
            }
        }
        return out
    }

    private suspend fun fetchLbRadioPrompt(
        prompt: String,
        reason: String,
        lane: String,
        mode: String,
        token: String,
        excludeKeys: Set<String>,
        limit: Int = 3,
    ): List<DiscoveryPick> {
        val encoded = URLEncoder.encode(prompt, "UTF-8")
        val url = "https://api.listenbrainz.org/1/explore/lb-radio?prompt=$encoded&mode=$mode"
        val req = Request.Builder().url(url)
            .header("Authorization", "Token $token")
            .header("User-Agent", AppMeta.USER_AGENT)
            .get().build()
        val body = runCatching {
            executeCancellable(req) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
        }.getOrDefault("")
        if (body.isBlank()) return emptyList()

        val payload = runCatching { JSONObject(body).optJSONObject("payload")?.optJSONObject("jspf")?.optJSONObject("playlist") }.getOrNull()
            ?: return emptyList()
        val tracks = payload.optJSONArray("track") ?: return emptyList()
        val out = mutableListOf<DiscoveryPick>()
        for (i in 0 until tracks.length()) {
            if (out.size >= limit) break
            val item = tracks.optJSONObject(i) ?: continue
            val a = item.optString("creator", "").trim()
            val t = item.optString("title", "").trim()
            if (a.isBlank() || t.isBlank()) continue
            val k = TrackNormalizer.buildKey(a, t)
            if (k in excludeKeys) continue
            out.add(
                DiscoveryPick(
                    artist = a,
                    title = t,
                    album = item.optString("album", "").trim(),
                    lane = lane,
                    reason = reason,
                )
            )
        }
        return out
    }

    private suspend fun fetchFreshReleasesPicks(username: String, token: String): List<DiscoveryPick> {
        val url = if (username.isNotBlank()) {
            "https://api.listenbrainz.org/1/user/$username/fresh_releases"
        } else {
            "https://api.listenbrainz.org/1/explore/fresh-releases/"
        }
        val req = Request.Builder().url(url).apply {
            if (token.isNotBlank()) header("Authorization", "Token $token")
            header("User-Agent", AppMeta.USER_AGENT)
        }.get().build()
        val body = runCatching {
            executeCancellable(req) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
        }.getOrDefault("")
        if (body.isBlank()) return emptyList()
        val releases = runCatching { JSONObject(body).getJSONObject("payload").optJSONArray("releases") }.getOrNull()
            ?: return emptyList()
        val out = mutableListOf<DiscoveryPick>()
        for (i in 0 until minOf(releases.length(), 4)) {
            val rel = releases.optJSONObject(i) ?: continue
            val artist = rel.optString("artist_credit_name", "").trim()
            val releaseName = rel.optString("release_name", "").trim()
            val date = rel.optString("release_date", "").trim()
            if (artist.isNotBlank() && releaseName.isNotBlank()) {
                out.add(
                    DiscoveryPick(
                        artist = artist,
                        title = releaseName,
                        album = releaseName,
                        lane = "Fresh",
                        reason = "New Release ($date)",
                        entityType = "album",
                        year = date.take(4),
                        editorialDetail = "New release ($date) from an artist you play, or from a close scene.",
                    )
                )
            }
        }
        return out
    }

    // ---- Similar-artist sources (each returns closest-first names; SimilarArtistConsensus cross-references them) ----

    private val artistMbidCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val musicMapCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<String>>>()
    private var musicMapLastMs = 0L

    /** MusicBrainz artist id by exact name match only; a fuzzy "first hit" would seed the wrong artist. */
    private suspend fun lookupArtistMbid(name: String): String {
        val key = TrackNormalizer.normalizeArtist(name)
        if (key.isBlank()) return ""
        artistMbidCache[key]?.let { return it }
        val enc = URLEncoder.encode("artist:\"$name\"", "UTF-8")
        val req = Request.Builder().url("https://musicbrainz.org/ws/2/artist?query=$enc&limit=5&fmt=json")
            .header("User-Agent", AppMeta.USER_AGENT).get().build()
        delay(1_100L) // MusicBrainz: at most one request per second
        val body = runCatching { executeCancellable(req) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" } }.getOrDefault("")
        val id = runCatching {
            val arr = JSONObject(body).optJSONArray("artists")
            (0 until (arr?.length() ?: 0)).map { arr!!.getJSONObject(it) }
                .firstOrNull { TrackNormalizer.normalizeArtist(it.optString("name", "")) == key && it.optInt("score", 0) >= 90 }
                ?.optString("id", "").orEmpty()
        }.getOrDefault("")
        if (id.isNotBlank()) artistMbidCache[key] = id
        return id
    }

    /** ListenBrainz "similar artists" (labs): derived from what real listeners play together. No account needed. */
    private suspend fun similarFromListenBrainz(seed: String): List<String> {
        val mbid = lookupArtistMbid(seed)
        if (mbid.isBlank()) return emptyList()
        val algo = "session_based_days_9000_session_300_contribution_5_threshold_15_limit_50_skip_30"
        val req = Request.Builder().url("https://labs.api.listenbrainz.org/similar-artists/json?artist_mbids=$mbid&algorithm=$algo")
            .header("User-Agent", AppMeta.USER_AGENT).get().build()
        val body = runCatching { executeCancellable(req) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" } }.getOrDefault("")
        return runCatching {
            val arr = org.json.JSONArray(body)
            (0 until arr.length()).map { arr.getJSONObject(it).optString("name", "") }.filter { it.isNotBlank() }.take(20)
        }.getOrDefault(emptyList())
    }

    /**
     * Music Map has no API, so this reads its public page politely: generic app User-Agent, one request every 3 s,
     * 30-day cache, and the whole source can be switched off in Settings (use_music_map). It reads names only.
     */
    private suspend fun similarFromMusicMap(seed: String): List<String> {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.getBoolean("use_music_map", true)) return emptyList()
        val key = TrackNormalizer.normalizeArtist(seed)
        val now = System.currentTimeMillis()
        musicMapCache[key]?.let { (at, names) -> if (now - at < 30L * 86_400_000L) return names }
        val wait = 3_000L - (now - musicMapLastMs)
        if (wait > 0) delay(wait)
        musicMapLastMs = System.currentTimeMillis()
        val slug = URLEncoder.encode(seed.trim().lowercase(java.util.Locale.US), "UTF-8")
        val req = Request.Builder().url("https://www.music-map.com/$slug")
            .header("User-Agent", AppMeta.USER_AGENT).get().build()
        val html = runCatching { executeCancellable(req) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" } }.getOrDefault("")
        val names = MusicMapParser.parse(html, seed)
        if (html.isNotBlank()) musicMapCache[key] = System.currentTimeMillis() to names
        return names
    }

    /**
     * All similar-artist sources for [seed], cross-referenced into one ranked, vetted list.
     * Every source is optional: a source that is off, offline or unkeyed simply contributes nothing.
     */
    suspend fun consensusSimilarArtists(
        seed: String,
        lastFmApiKey: String,
        exclude: Set<String>,
        enaoLookup: (String) -> EnaoCoord?,
        limit: Int = 6,
    ): List<ConsensusArtist> {
        val primary = TrackNormalizer.primaryArtist(seed)
        val cands = mutableListOf<SimilarCandidate>()
        fun add(source: String, names: List<String>) =
            names.forEachIndexed { i, n -> cands.add(SimilarCandidate(n, source, i, names.size)) }
        add("ListenBrainz", runCatching { similarFromListenBrainz(primary) }.getOrDefault(emptyList()))
        if (lastFmApiKey.isNotBlank()) {
            add("Last.fm", runCatching { lastFmClient.getSimilarArtists(lastFmApiKey, primary, limit = 20).map { it.name } }.getOrDefault(emptyList()))
        }
        add("Music Map", runCatching { similarFromMusicMap(primary) }.getOrDefault(emptyList()))
        add("Deezer", runCatching { fetchDeezerRelatedArtists(primary, limit = 8).map { it.artist } }.getOrDefault(emptyList()))
        val seedCoord = enaoLookup(seed)
        return SimilarArtistConsensus.merge(cands, seed, exclude)
            .filter { RecommendationVet.sonicOk(seedCoord, enaoLookup(it.name)) }
            .take(limit)
    }

    private suspend fun fetchDeezerRelatedArtists(seedArtist: String, limit: Int = 5): List<DiscoveryPick> {
        if (seedArtist.isBlank()) return emptyList()
        val enc = URLEncoder.encode(seedArtist.trim(), "UTF-8")
        val searchReq = Request.Builder()
            .url("https://api.deezer.com/search/artist?q=$enc&limit=2")
            .header("User-Agent", AppMeta.USER_AGENT)
            .get().build()
        val searchBody = runCatching {
            executeCancellable(searchReq) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
        }.getOrDefault("")
        val artistId = runCatching {
            JSONObject(searchBody).optJSONArray("data")?.optJSONObject(0)?.optLong("id", 0L) ?: 0L
        }.getOrDefault(0L)
        if (artistId <= 0L) return emptyList()

        val relReq = Request.Builder()
            .url("https://api.deezer.com/artist/$artistId/related?limit=${(limit * 2).coerceAtMost(12)}")
            .header("User-Agent", AppMeta.USER_AGENT)
            .get().build()
        val relBody = runCatching {
            executeCancellable(relReq) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
        }.getOrDefault("")
        if (relBody.isBlank()) return emptyList()
        return parseDeezerRelatedJson(relBody, seedArtist, limit)
    }

    private suspend fun fetchMusicBrainzCollaborators(seedArtist: String, limit: Int = 3): List<DiscoveryPick> {
        if (seedArtist.isBlank()) return emptyList()
        val enc = URLEncoder.encode("artist:\"$seedArtist\"", "UTF-8")
        val searchReq = Request.Builder()
            .url("https://musicbrainz.org/ws/2/artist?query=$enc&limit=1&fmt=json")
            .header("User-Agent", AppMeta.USER_AGENT)
            .get().build()
        val searchBody = runCatching {
            executeCancellable(searchReq) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
        }.getOrDefault("")
        val mbid = runCatching {
            JSONObject(searchBody).optJSONArray("artists")?.optJSONObject(0)?.optString("id", "").orEmpty()
        }.getOrDefault("")
        if (mbid.isBlank()) return emptyList()

        delay(1_100L) // Respect MusicBrainz 1 req/sec policy
        val relReq = Request.Builder()
            .url("https://musicbrainz.org/ws/2/artist/$mbid?inc=artist-rels+tags&fmt=json")
            .header("User-Agent", AppMeta.USER_AGENT)
            .get().build()
        val relBody = runCatching {
            executeCancellable(relReq) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
        }.getOrDefault("")
        if (relBody.isBlank()) return emptyList()
        return parseMusicBrainzArtistRelsJson(relBody, seedArtist, limit)
    }

    private suspend fun fetchItunesRecentReleases(artists: List<String>): List<DiscoveryPick> {
        val out = mutableListOf<DiscoveryPick>()
        val curYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        val minYear = (curYear - 2).coerceAtLeast(2024)
        for (artist in artists.take(3)) {
            val clean = TrackNormalizer.primaryArtist(artist)
            if (clean.isBlank()) continue
            delay(150L)
            val enc = URLEncoder.encode(clean, "UTF-8")
            val req = Request.Builder()
                .url("https://itunes.apple.com/search?term=$enc&entity=album&limit=4")
                .header("User-Agent", AppMeta.USER_AGENT)
                .get().build()
            val body = runCatching {
                executeCancellable(req) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
            }.getOrDefault("")
            if (body.isNotBlank()) {
                out.addAll(parseItunesRecentAlbumsJson(body, clean, minYear, limit = 2))
            }
        }
        return out
    }

    suspend fun fetchRelatedArtistsQuick(artist: String): List<DiscoveryPick> {
        val clean = TrackNormalizer.primaryArtist(artist).ifBlank { artist.trim() }
        if (clean.isBlank()) return emptyList()
        val out = mutableListOf<DiscoveryPick>()
        val seen = HashSet<String>().apply { add(TrackNormalizer.normalizeArtist(clean)) }
        runCatching {
            fetchDeezerRelatedArtists(clean, limit = 8).forEach { p ->
                if (seen.add(TrackNormalizer.normalizeArtist(p.artist))) out.add(p)
            }
        }
        if (out.size < 6) {
            runCatching {
                fetchMusicBrainzCollaborators(clean, limit = 4).forEach { p ->
                    if (seen.add(TrackNormalizer.normalizeArtist(p.artist))) out.add(p)
                }
            }
        }
        return out.take(10)
    }

    private suspend fun fetchOrBuildMusicHistoryPicks(
        seedProfile: SeedTasteProfile,
        trends: TrendsReport,
        discogsToken: String = "",
    ): List<DiscoveryPick> {
        val cal = java.util.Calendar.getInstance()
        val mm = cal.get(java.util.Calendar.MONTH) + 1
        val dd = cal.get(java.util.Calendar.DAY_OF_MONTH)
        val curYear = cal.get(java.util.Calendar.YEAR)
        val mmDd = String.format(java.util.Locale.US, "%02d-%02d", mm, dd)
        val nowSec = System.currentTimeMillis() / 1000L

        val cached = db.getMusicHistoryEvents(mmDd)
        // wiki2_: events saved under the older, looser music filter are rebuilt once.
        if (cached.isNotEmpty() && cached.size >= 5 && cached.none { it.cacheKey.startsWith("wiki_") } && (nowSec - cached.maxOf { it.updatedAt }) < 24L * 3600L) {
            return cached.map { ev ->
                DiscoveryPick(
                    artist = ev.artist,
                    title = ev.title,
                    album = ev.album.ifBlank { ev.title },
                    lane = "Today History",
                    reason = ev.subtitle,
                    entityType = "history",
                    imageUrl = ev.imageUrl,
                    year = if (ev.year > 0) ev.year.toString() else "",
                    editorialDetail = ev.subtitle,
                )
            }
        }

        val events = mutableListOf<MusicHistoryEvent>()
        val artistNamesLower = (seedProfile.entries.map { it.normArtist } +
            trends.topArtists.map { TrackNormalizer.normalizeArtist(it.name) }).toSet()
        val genreHints = (trends.genres.map { it.name.lowercase(java.util.Locale.US) } +
            trends.styles.map { it.name.lowercase(java.util.Locale.US) } +
            seedProfile.topGenres.map { it.lowercase(java.util.Locale.US) }).toSet()

        // Tier 1: Query Wikipedia OnThisDay REST feed (concerts, releases, awards, anecdotes, births/memorials)
        val wikiReq = Request.Builder()
            .url("https://en.wikipedia.org/api/rest_v1/feed/onthisday/all/$mm/$dd")
            .header("User-Agent", AppMeta.USER_AGENT)
            .get().build()
        val wikiBody = runCatching {
            executeCancellable(wikiReq) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
        }.getOrDefault("")
        if (wikiBody.isNotBlank()) {
            events.addAll(filterWikipediaOnThisDayMusicJson(wikiBody, mmDd, artistNamesLower, genreHints, nowSec, curYear = curYear, limit = 8))
        }

        // Tier 2: Cross-reference Discogs for 5/10/25/30/40/50+ year album release milestones in user's top styles
        if (discogsToken.isNotBlank() && events.size < 8) {
            val milestoneYears = listOf(5, 10, 15, 20, 25, 30, 40, 50, 60).map { curYear - it }
            val topStyle = trends.styles.firstOrNull()?.name ?: trends.genres.firstOrNull()?.name ?: "Jazz"
            val discogsReleases = runCatching {
                discogsClient.searchLandmarkReleasesByStyle(discogsToken, topStyle, limit = 10)
            }.getOrDefault(emptyList())
            for (rel in discogsReleases) {
                if (events.size >= 8) break
                val yrInt = rel.year.toIntOrNull() ?: continue
                if (yrInt in milestoneYears || (curYear - yrInt >= 25 && yrInt > 1940)) {
                    val yrsAgo = curYear - yrInt
                    val inHistory = TrackNormalizer.normalizeArtist(rel.artist) in artistNamesLower
                    val histNote = if (inHistory) " (in your ListenBrainz history)" else ""
                    events.add(
                        MusicHistoryEvent(
                            eventDate = mmDd,
                            cacheKey = "dg_anniv_${yrInt}_${rel.artist.take(16)}_${rel.album.take(16)}",
                            title = rel.album,
                            subtitle = "${yrsAgo}-year milestone ($yrInt) • ${rel.artist} released \"${rel.album}\"${if (rel.label.isNotBlank()) " on ${rel.label}" else ""}$histNote",
                            entityType = "history",
                            artist = rel.artist,
                            album = rel.album,
                            year = yrInt,
                            imageUrl = rel.coverUrl,
                            sourceLabel = "${yrsAgo}y Anniversary • Discogs",
                            updatedAt = nowSec,
                        )
                    )
                }
            }
        }

        // Tier 3: Guaranteed taste-matched concerts, release anniversaries & studio anecdotes if fewer than 5 items
        if (events.size < 5) {
            events.addAll(curatedMonthlyMilestones(mm, mmDd, genreHints, nowSec, limit = 8 - events.size))
        }

        val deduped = events.distinctBy { "${it.artist.lowercase(java.util.Locale.US)}|${it.title.lowercase(java.util.Locale.US)}" }.take(10)
        if (deduped.isNotEmpty()) {
            db.replaceMusicHistoryEvents(mmDd, deduped)
        }
        return deduped.map { ev ->
            DiscoveryPick(
                artist = ev.artist,
                title = ev.title,
                album = ev.album.ifBlank { ev.title },
                lane = "Today History",
                reason = ev.subtitle,
                entityType = "history",
                imageUrl = ev.imageUrl,
                year = if (ev.year > 0) ev.year.toString() else "",
                editorialDetail = ev.subtitle,
            )
        }
    }

    private fun curatedMonthlyMilestones(
        month: Int,
        mmDd: String,
        genreHints: Set<String>,
        nowSec: Long,
        limit: Int,
    ): List<MusicHistoryEvent> {
        val monthName = java.text.DateFormatSymbols(java.util.Locale.US).months[(month - 1).coerceIn(0, 11)]
        val milestones = listOf(
            MusicHistoryEvent(mmDd, "ms_miles_1959", "Kind of Blue Era", "Miles Davis, Bill Evans & John Coltrane reshaped modal jazz at 30th Street Studio (1959)", "history", "Miles Davis", "Kind of Blue", 1959, "", "Jazz Milestone", nowSec),
            MusicHistoryEvent(mmDd, "ms_sanders_1969", "Karma Sessions", "Pharoah Sanders & Leon Thomas pushed spiritual jazz into cosmic territory (1969)", "history", "Pharoah Sanders", "Karma", 1969, "", "Spiritual Jazz Archive", nowSec),
            MusicHistoryEvent(mmDd, "ms_withers_1971", "Just As I Am", "Bill Withers stepped from aircraft mechanic to soul icon with Booker T. producing (1971)", "history", "Bill Withers", "Just As I Am", 1971, "", "Soul History", nowSec),
            MusicHistoryEvent(mmDd, "ms_floyd_1973", "Dark Side Studio Craft", "Pink Floyd recorded breakthrough tape loops & synth textures at Abbey Road (1973)", "history", "Pink Floyd", "The Dark Side of the Moon", 1973, "", "Progressive Rock Milestone", nowSec),
            MusicHistoryEvent(mmDd, "ms_coltrane_1971", "Journey in Satchidananda", "Alice Coltrane, Pharoah Sanders & Rashid Ali fused harp and tanpura (1971)", "history", "Alice Coltrane", "Journey in Satchidananda", 1971, "", "Impulse! Records Archive", nowSec),
            MusicHistoryEvent(mmDd, "ms_king_1964", "Live at the Regal", "B.B. King captured one of electric blues' defining live documents in Chicago (1964)", "history", "B.B. King", "Live at the Regal", 1964, "", "Blues Heritage", nowSec),
        )
        return milestones.filter { ev ->
            genreHints.isEmpty() ||
                genreHints.any { g -> g in ev.subtitle.lowercase(java.util.Locale.US) || g in ev.sourceLabel.lowercase(java.util.Locale.US) }
        }.ifEmpty { milestones }.take(limit).map {
            it.copy(subtitle = "$monthName spotlight • ${it.subtitle}")
        }
    }

    private suspend fun <T> executeCancellable(req: Request, parser: (Response) -> T): T =
        suspendCancellableCoroutine { cont ->
            val call = httpClient.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { r ->
                        if (cont.isActive) {
                            runCatching { parser(r) }
                                .onSuccess { cont.resume(it) }
                                .onFailure { cont.resumeWith(Result.failure(it)) }
                        }
                    }
                }
            })
        }

    companion object {
        fun parseDeezerRelatedJson(json: String, seedArtist: String, limit: Int = 5): List<DiscoveryPick> = runCatching {
            val arr = JSONObject(json).optJSONArray("data") ?: return emptyList()
            val out = mutableListOf<DiscoveryPick>()
            for (i in 0 until arr.length()) {
                if (out.size >= limit) break
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "").trim()
                if (name.isBlank()) continue
                val pic = o.optString("picture_medium", "")
                    .ifBlank { o.optString("picture_big", "") }
                    .replace("\\/", "/")
                out.add(
                    DiscoveryPick(
                        artist = name,
                        title = name,
                        album = "",
                        lane = "Recommended Artists",
                        reason = "Fans of $seedArtist also explore $name",
                        entityType = "artist",
                        imageUrl = pic,
                    )
                )
            }
            out
        }.getOrDefault(emptyList())

        fun parseMusicBrainzArtistRelsJson(json: String, seedArtist: String, limit: Int = 3): List<DiscoveryPick> = runCatching {
            val root = JSONObject(json)
            val rels = root.optJSONArray("relations") ?: return emptyList()
            val out = mutableListOf<DiscoveryPick>()
            val seen = HashSet<String>()
            for (i in 0 until rels.length()) {
                if (out.size >= limit) break
                val rel = rels.optJSONObject(i) ?: continue
                val type = rel.optString("type", "").trim()
                val target = rel.optJSONObject("artist") ?: continue
                val name = target.optString("name", "").trim()
                val norm = TrackNormalizer.normalizeArtist(name)
                if (name.isBlank() || norm == TrackNormalizer.normalizeArtist(seedArtist) || !seen.add(norm)) continue
                val roleDesc = type.ifBlank { "collaborated" }
                out.add(
                    DiscoveryPick(
                        artist = name,
                        title = name,
                        album = "",
                        lane = "Recommended Artists",
                        reason = "Studio & band lineage with $seedArtist ($roleDesc)",
                        entityType = "artist",
                        editorialDetail = "Played on records with $seedArtist ($roleDesc).",
                    )
                )
            }
            out
        }.getOrDefault(emptyList())

        fun parseItunesRecentAlbumsJson(json: String, targetArtist: String, minYear: Int, limit: Int = 2): List<DiscoveryPick> = runCatching {
            val arr = JSONObject(json).optJSONArray("results") ?: return emptyList()
            val normA = TrackNormalizer.normalizeArtist(targetArtist)
            val out = mutableListOf<DiscoveryPick>()
            for (i in 0 until arr.length()) {
                if (out.size >= limit) break
                val o = arr.optJSONObject(i) ?: continue
                val aName = o.optString("artistName", "").trim()
                val albName = o.optString("collectionName", "").trim()
                val relDate = o.optString("releaseDate", "").take(10)
                val yr = relDate.take(4).toIntOrNull() ?: 0
                if (aName.isBlank() || albName.isBlank() || yr < minYear) continue
                val resNorm = TrackNormalizer.normalizeArtist(aName)
                if (normA.isNotBlank() && resNorm != normA && normA !in resNorm) continue
                val cover = o.optString("artworkUrl100", "").replace("100x100bb", "300x300bb")
                val genre = o.optString("primaryGenreName", "").trim()
                val (gList, sList) = TagEnrichmentEngine.splitGenresAndStyles(listOf(genre))
                out.add(
                    DiscoveryPick(
                        artist = aName,
                        title = albName,
                        album = albName,
                        lane = "Fresh",
                        reason = "Released $relDate • $genre",
                        entityType = "album",
                        imageUrl = cover,
                        year = yr.toString(),
                        genres = gList,
                        styles = sList,
                        editorialDetail = "Recent catalog release by $aName ($relDate).",
                    )
                )
            }
            out
        }.getOrDefault(emptyList())

        fun filterWikipediaOnThisDayMusicJson(
            json: String,
            mmDd: String,
            artistNamesLower: Set<String>,
            genreHintsLower: Set<String>,
            nowSec: Long,
            limit: Int = 5,
            curYear: Int = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR),
        ): List<MusicHistoryEvent> = runCatching {
            val root = JSONObject(json)
            val buckets = listOf("events" to "On This Day", "selected" to "Historic Moment", "births" to "Birthday", "deaths" to "Memorial")
            val candidates = mutableListOf<Triple<Int, MusicHistoryEvent, String>>()
            for ((key, tagLabel) in buckets) {
                val arr = root.optJSONArray(key) ?: continue
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val text = TextFix.line(o.optString("text", ""))
                    val yr = o.optInt("year", 0)
                    if (text.isBlank()) continue
                    val pages = o.optJSONArray("pages")
                    val pageDescs = (0 until (pages?.length() ?: 0)).map { pages!!.optJSONObject(it)?.optString("description", "").orEmpty() }
                    val firstPage = pages?.optJSONObject(MusicRelevance.pickPage(pageDescs))
                    val pageDesc = firstPage?.optString("description", "").orEmpty()
                    val pageTitle = firstPage?.optString("normalizedtitle", "").orEmpty().ifBlank { text.substringBefore(",").trim() }
                    val thumb = firstPage?.optJSONObject("thumbnail")?.optString("source", "").orEmpty()
                    val combined = "${text.lowercase(java.util.Locale.US)} ${pageDesc.lowercase(java.util.Locale.US)}"
                    val isPersonBucket = key == "births" || key == "deaths"
                    if (!(key == "births" || key == "deaths") && MusicRelevance.isSensitiveEvent(text)) continue
                    val isMusic = if (isPersonBucket) MusicRelevance.isMusicPerson(pageDesc, text) else MusicRelevance.isMusicEvent(text, pageDesc)
                    if (!isMusic) continue
                    val matchedArtist = artistNamesLower.any { a ->
                        a.length >= 4 && Regex("\\b${Regex.escape(a)}\\b").containsMatchIn(combined)
                    }
                    val matchedGenre = genreHintsLower.any { g ->
                        g.length >= 4 && Regex("\\b${Regex.escape(g)}\\b").containsMatchIn(combined)
                    }
                    val isConcertOrMilestone = MusicRelevance.has(combined, "concert", "festival", "album", "released", "grammy", "award", "recorded", "tour")
                    val yearsAgo = if (yr > 1900 && curYear > yr) curYear - yr else 0
                    val anniversaryBonus = if (yearsAgo > 0 && (yearsAgo % 5 == 0 || yearsAgo >= 25)) 4 else 0
                    val eventLabel = when {
                        MusicRelevance.has(combined, "concert", "festival", "live aid", "woodstock") -> "Live Concert"
                        MusicRelevance.has(combined, "grammy", "grammys", "award", "hall of fame", "mercury prize") -> "Critical Recognition"
                        MusicRelevance.has(combined, "album", "albums", "released") -> if (yearsAgo >= 5) "${yearsAgo}y Album Milestone" else "Release Milestone"
                        else -> tagLabel
                    }
                    val score = (if (matchedArtist) 10 else 0) + (if (matchedGenre) 4 else 0) +
                        (if (isConcertOrMilestone) 5 else 0) + anniversaryBonus + (if (thumb.isNotBlank()) 2 else 0)
                    val prefix = if (yr > 0) "$yr • $eventLabel" else eventLabel
                    candidates.add(
                        Triple(score, MusicHistoryEvent(
                            eventDate = mmDd,
                            cacheKey = "wiki2_${key}_$yr|${pageTitle.take(28)}",
                            title = pageTitle.take(60),
                            subtitle = TextFix.shorten("$prefix: $text", 200),
                            entityType = "history",
                            artist = pageTitle.take(60),
                            album = "",
                            year = yr,
                            imageUrl = thumb,
                            sourceLabel = prefix,
                            updatedAt = nowSec,
                        ), key)
                    )
                }
            }
            val ranked = candidates.sortedByDescending { it.first }.distinctBy { it.second.title.lowercase(java.util.Locale.US) }
            Diversify.byBucket(ranked, { it.third }, limit).map { it.second }
        }.getOrDefault(emptyList())

        data class StreamerOption(
            val label: String,
            val packageName: String?,
            val accentColor: Int,
            val isInstalled: Boolean = true,
        )

        fun getInstalledStreamers(context: Context): List<StreamerOption> {
            val pm = context.packageManager
            fun isInstalled(pkg: String): Boolean = runCatching {
                pm.getPackageInfo(pkg, 0)
                true
            }.getOrDefault(false)

            val out = mutableListOf<StreamerOption>()
            listOf("com.spotify.music", "com.spotify.lite").firstOrNull { isInstalled(it) }?.let {
                out.add(StreamerOption("Spotify", it, 0xFF1DB954.toInt()))
            }
            listOf(
                "com.google.android.apps.youtube.music",
                "app.morphe.android.apps.youtube.music",
                "com.revanced.android.apps.youtube.music",
            ).firstOrNull { isInstalled(it) }?.let {
                out.add(StreamerOption("YouTube Music", it, 0xFFFF2D2D.toInt()))
            }
            listOf("com.apple.android.music").firstOrNull { isInstalled(it) }?.let {
                out.add(StreamerOption("Apple Music", it, 0xFFFA243C.toInt()))
            }
            listOf("com.aspiro.tidal").firstOrNull { isInstalled(it) }?.let {
                out.add(StreamerOption("Tidal", it, 0xFF00FFFF.toInt()))
            }
            out.add(StreamerOption("Web Search (Browser)", null, 0xFF5B9BD5.toInt()))
            return out
        }

        fun getInstalledLocalPlayers(context: Context): List<StreamerOption> {
            val pm = context.packageManager
            val seenLabels = HashSet<String>()
            val out = mutableListOf<StreamerOption>()
            fun isPkgInstalled(pkg: String): Boolean = runCatching {
                pm.getPackageInfo(pkg, 0)
                true
            }.getOrDefault(false)

            for ((pkg, label) in ScrobbleSource.LOCAL_AUDIO_PLAYERS) {
                val key = label.lowercase(java.util.Locale.US)
                if (key !in seenLabels && isPkgInstalled(pkg)) {
                    seenLabels.add(key)
                    out.add(StreamerOption(label, pkg, 0xFFF0834B.toInt(), isInstalled = true))
                }
            }
            return out
        }

        fun buildPlaySearchQuery(
            artist: String,
            title: String,
            album: String = "",
            entityType: String = "",
        ): String {
            val cleanA = artist.trim()
            val cleanT = title.trim()
            val cleanAlb = album.trim()
            val isArtistOnly = entityType.equals("artist", ignoreCase = true) ||
                (cleanA.isNotBlank() && cleanT.equals(cleanA, ignoreCase = true))
            if (isArtistOnly) {
                return if (cleanAlb.isNotBlank() && !cleanAlb.equals(cleanA, ignoreCase = true)) {
                    "$cleanA - $cleanAlb"
                } else {
                    cleanA
                }
            }
            if (cleanA.isBlank()) return cleanT.ifBlank { cleanAlb }
            if (cleanT.isBlank()) {
                return if (cleanAlb.isNotBlank() && !cleanAlb.equals(cleanA, ignoreCase = true)) {
                    "$cleanA - $cleanAlb"
                } else {
                    cleanA
                }
            }
            if (cleanT.startsWith(cleanA, ignoreCase = true) && cleanT.length > cleanA.length + 2) {
                return cleanT
            }
            return "$cleanA $cleanT"
        }

        fun openInStreamerPackage(
            context: Context,
            packageName: String?,
            artist: String,
            title: String,
            album: String = "",
            spotifyUri: String = "",
            entityType: String = "",
        ): Boolean {
            val isArtistOnly = entityType.equals("artist", ignoreCase = true) ||
                (artist.isNotBlank() && title.equals(artist, ignoreCase = true))
            val isAlbumOnly = !isArtistOnly && album.isNotBlank() && title.equals(album, ignoreCase = true)
            val query = buildPlaySearchQuery(artist, title, album, entityType)
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val uriEncodedQuery = Uri.encode(query)

            if (packageName != null && packageName.contains("spotify")) {
                val uri = if (spotifyUri.startsWith("spotify:track:")) {
                    spotifyUri
                } else {
                    "spotify:search:$uriEncodedQuery"
                }
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
                    setPackage(packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) return true
            }

            if (packageName != null && packageName.contains("youtube.music")) {
                val intent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://music.youtube.com/search?q=$encodedQuery"),
                ).apply {
                    setPackage(packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) return true
            }

            if (packageName != null && packageName.contains("apple.android.music")) {
                val intent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://music.apple.com/search?term=$encodedQuery"),
                ).apply {
                    setPackage(packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) return true
            }

            if (packageName != null && packageName.contains("tidal")) {
                val intent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://listen.tidal.com/search?q=$encodedQuery"),
                ).apply {
                    setPackage(packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) return true
            }

            if (packageName != null && (packageName.contains("poweramp") || packageName.contains("maxmpz"))) {
                val localUri = hasLocalAudioMatch(context, artist, title)
                if (localUri != null) {
                    val playLocal = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(localUri, "audio/*")
                        setPackage(packageName)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (runCatching { context.startActivity(playLocal); true }.getOrDefault(false)) return true
                }
                val searchIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                    setPackage(packageName)
                    putExtra(android.app.SearchManager.QUERY, query)
                    putExtra(
                        MediaStore.EXTRA_MEDIA_FOCUS,
                        if (isAlbumOnly) MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE else MediaStore.Audio.Media.ENTRY_CONTENT_TYPE,
                    )
                    putExtra(MediaStore.EXTRA_MEDIA_ARTIST, artist)
                    if (!isAlbumOnly) putExtra(MediaStore.EXTRA_MEDIA_TITLE, title)
                    if (album.isNotBlank()) putExtra(MediaStore.EXTRA_MEDIA_ALBUM, album)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (runCatching { context.startActivity(searchIntent); true }.getOrDefault(false)) return true
            }

            val webUrl = when {
                spotifyUri.startsWith("spotify:track:") ->
                    "https://open.spotify.com/track/${spotifyUri.removePrefix("spotify:track:")}"
                packageName != null && packageName.contains("spotify") ->
                    "https://open.spotify.com/search/$uriEncodedQuery"
                packageName != null && packageName.contains("apple") ->
                    "https://music.apple.com/search?term=$encodedQuery"
                packageName != null && packageName.contains("tidal") ->
                    "https://listen.tidal.com/search?q=$encodedQuery"
                else -> "https://music.youtube.com/search?q=$encodedQuery"
            }
            return runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(webUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrElse {
                Toast.makeText(context, "Could not open music app", Toast.LENGTH_SHORT).show()
                false
            }
        }

        fun openInDefaultStreamer(
            context: Context,
            artist: String,
            title: String,
            album: String = "",
            spotifyUri: String = "",
        ): Boolean {
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
            val savedPkg = prefs.getString("preferred_streamer_pkg", "").orEmpty().trim()
            val installed = getInstalledStreamers(context)
            val targetPkg = when {
                savedPkg == "WEB" -> null
                savedPkg.isNotBlank() && installed.any { it.packageName == savedPkg } -> savedPkg
                else -> installed.firstOrNull { it.packageName != null }?.packageName
            }
            return openInStreamerPackage(context, targetPkg, artist, title, album, spotifyUri)
        }

        fun openInYouTubeMusic(context: Context, artist: String, title: String) {
            val installedYtm = getInstalledStreamers(context).firstOrNull {
                it.packageName?.contains("youtube.music") == true
            }?.packageName
            openInStreamerPackage(context, installedYtm, artist, title)
        }

        fun hasLocalAudioMatch(context: Context, artist: String, title: String): Uri? {
            val normA = TrackNormalizer.normalizeArtist(artist)
            val normT = TrackNormalizer.normalizeTitle(title)
            val token = normT.split(' ').firstOrNull { it.length >= 3 } ?: normT.take(12)
            val safeToken = token.replace("%", "").replace("_", "")
            if (safeToken.isBlank()) return null
            val proj = arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.TITLE)
            val sel = "${MediaStore.Audio.Media.TITLE} LIKE ?"
            val args = arrayOf("%$safeToken%")
            return runCatching {
                context.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, proj, sel, args, null)?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val a = TrackNormalizer.normalizeArtist(c.getString(1).orEmpty())
                        val t = TrackNormalizer.normalizeTitle(c.getString(2).orEmpty())
                        if (a == normA && t == normT) {
                            return@runCatching Uri.withAppendedPath(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id.toString())
                        }
                    }
                    null
                }
            }.getOrNull()
        }
    }
}
