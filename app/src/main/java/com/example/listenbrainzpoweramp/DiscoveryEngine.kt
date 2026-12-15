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
    val lane: String, // "For You", "Lateral", "Rediscover", "Radio Catch"
    val reason: String,
    val recordingMbid: String = "",
    val spotifyUri: String = "",
)

/** Plain genre groups (the Trends "Music Mix" names) and the tag used to find more of them. */
private val GENRE_GROUP_TAGS = mapOf(
    "Rock & Alt" to "alternative rock",
    "Acoustic & Singer-Songwriter" to "indie folk",
    "Electronic & Ambient" to "electronic",
    "Jazz" to "jazz",
    "Soul" to "soul",
    "Blues" to "blues",
    "Indian & World" to "world",
    "Pop & Hip-Hop" to "indie pop",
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

    fun generateLocalPicks(): List<DiscoveryPick> {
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
            .take(5)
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
            .take(5)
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

        // 1. Dig into the user's own 1-3 play long-tail archive not heard in the past 14 days
        val longTailArtists = db.queryLongTailArtists(excludeAfterTs = now - 14L * 86_400L, limit = 6)
        val tagsMap = db.getAllArtistTagsMap()
        if (lbToken.isNotBlank()) {
            for (archiveArtist in longTailArtists.take(2)) {
                val primary = TrackNormalizer.primaryArtist(archiveArtist)
                if (primary.isBlank()) continue
                delay(200L)
                picks.addAll(
                    fetchLbRadioPrompt(
                        prompt = "artist:($primary)",
                        reason = "Deeper cut from an artist you played 1-3 times: $archiveArtist",
                        lane = "Deep Cuts",
                        mode = "hard",
                        token = lbToken,
                        excludeKeys = allPlayedKeys,
                        limit = 3,
                    )
                )
            }
        }

        // 2. Pair with landmark catalog & iconic label releases in matching or classic deep-cut styles
        val userLongTailStyle = longTailArtists.firstNotNullOfOrNull { a ->
            tagsMap[TrackNormalizer.normalizeArtist(a)]?.tags?.firstOrNull { it.length in 3..26 }
        }
        val crateStyles = listOf(
            "Spiritual Jazz", "Modal Jazz", "Soul-Jazz", "Post-Bop", "Afrobeat",
            "Krautrock", "Dub", "Bossa Nova", "Shoegaze", "Trip Hop", "Desert Blues",
        )
        val iconicLabels = listOf(
            "Blue Note", "Impulse!", "ECM Records", "Prestige", "Warp Records", "4AD", "Strut",
        )
        val chosenStyle = userLongTailStyle ?: crateStyles.random()
        val chosenLabel = iconicLabels.random()

        if (discogsToken.isNotBlank()) {
            discogsClient.searchLandmarkReleasesByStyle(discogsToken, chosenStyle, limit = 3).forEach { rel ->
                val meta = listOf(rel.year, rel.label).filter { it.isNotBlank() }.joinToString(" • ")
                picks.add(
                    DiscoveryPick(
                        artist = rel.artist,
                        title = rel.album,
                        album = rel.album,
                        lane = "Deep Cuts",
                        reason = "Deep cut in $chosenStyle" + if (meta.isNotBlank()) " • $meta" else "",
                    )
                )
            }
            discogsClient.searchLandmarkReleasesByLabel(discogsToken, chosenLabel, limit = 3).forEach { rel ->
                val styleHint = rel.styles.take(2).joinToString(", ")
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
                    limit = 5,
                )
            )
        }
        val (verified, _) = DynamoQaGate.verifyRecommendations(picks, allPlayedKeys)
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
            limit = 8,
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
            discogsClient.searchLandmarkReleasesByStyle(discogsToken, tag, limit = 4).forEach { rel ->
                val meta = listOf(rel.year, rel.label).filter { it.isNotBlank() }.joinToString(" • ")
                picks.add(
                    DiscoveryPick(
                        artist = rel.artist,
                        title = rel.album,
                        album = rel.album,
                        lane = "Pathbreaking",
                        reason = if (meta.isNotBlank()) "Landmark $tag album ($meta)" else "Landmark $tag album",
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
                    limit = 6,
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
        val seedRows = if (recentRows.isNotEmpty()) recentRows else allHistory.take(500)
        val artistTagsMap = db.getAllArtistTagsMap()
        val enaoLookup: (List<String>) -> EnaoCoord? = { tags -> tagEngine.findEnaoCoord(tags) }
        val trends30d = TrendsCalculator.compute(seedRows, artistTagsMap, db.getUserPillars(), enaoLookup)
        val trends7d = TrendsCalculator.compute(recent7dRows, artistTagsMap, db.getUserPillars(), enaoLookup)
        val topGenreHint = trends30d.genres.firstOrNull { !it.name.equals("Unclassified", true) }?.name

        fun addIfNew(pick: DiscoveryPick) {
            val k = TrackNormalizer.buildKey(pick.artist, pick.title)
            if (k !in seenKeys && k !in allPlayedKeys && pick.artist.isNotBlank() && pick.title.isNotBlank()) {
                seenKeys.add(k)
                picks.add(pick)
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
            discogsClient.searchLandmarkReleasesByStyle(discogsToken, frontierTag, limit = 2).forEach { rel ->
                val meta = listOf(rel.year, rel.label).filter { it.isNotBlank() }.joinToString(" • ")
                addIfNew(
                    DiscoveryPick(
                        artist = rel.artist,
                        title = rel.album,
                        album = rel.album,
                        lane = "Pathbreaking",
                        reason = "Landmark $frontierTag album" + if (meta.isNotBlank()) " ($meta)" else "",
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
                limit = 4,
            ).forEach { addIfNew(it) }
        }

        // 2. FRESH: What's brand new (user's Fresh Releases or global ListenBrainz Fresh Releases)
        fetchFreshReleasesPicks(lbUsername, lbToken).forEach { addIfNew(it) }

        // 3. BUILDS ON: Evolutionary picks building on your top Theme, Discogs Styles, and Top Artists
        if (lastFmApiKey.isNotBlank()) {
            val recentTopArtists = seedRows
                .groupBy { it.normArtist }
                .entries.sortedByDescending { it.value.size }
                .take(3)
                .map { it.value.first().artist }

            for (seedArtist in recentTopArtists) {
                val seedGenres = artistTagsMap[TrackNormalizer.normalizeArtist(seedArtist)]?.tags?.take(2)?.joinToString(", ").orEmpty()
                val similars = lastFmClient.getSimilarArtists(lastFmApiKey, TrackNormalizer.primaryArtist(seedArtist), limit = 15)
                val lateralArtists = similars.filter { it.matchScore in 0.20..0.58 }.take(2)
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
        } else if (lbToken.isNotBlank()) {
            // Base the radio prompt on the top genre group (plain names), never on mood labels.
            val topTheme = trends30d.pillars.firstOrNull { it.name != "Unclassified" && it.name in GENRE_GROUP_TAGS }
            val themeTag = when (topTheme?.name) {
                null -> topGenreHint?.lowercase(java.util.Locale.US) ?: "electronic"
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
                mode = "medium",
                token = lbToken,
                excludeKeys = allPlayedKeys,
                limit = 4,
            ).forEach { addIfNew(it) }

            val metricTopArtist = trends30d.topArtists.firstOrNull()
            if (metricTopArtist != null) {
                delay(250L)
                fetchLbRadioPrompt(
                    prompt = "artist:(${TrackNormalizer.primaryArtist(metricTopArtist.name)})",
                    reason = "Because ${metricTopArtist.name} is your most played (${metricTopArtist.count} plays)",
                    lane = "Builds On",
                    mode = "hard",
                    token = lbToken,
                    excludeKeys = allPlayedKeys,
                    limit = 3,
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
                        limit = 3,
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
        generateDeepCutPicks(lbToken, discogsToken).take(8).forEach { addIfNew(it) }

        val (verifiedPicks, _) = DynamoQaGate.verifyRecommendations(picks, allPlayedKeys)
        return verifiedPicks
    }

    /**
     * ListenBrainz collaborative-filtering recommendations (tracks that listeners with a similar history play),
     * resolved to names through the MetaBrainz metadata API. Only tracks you have never played are kept.
     */
    private suspend fun fetchCollaborativePicks(username: String, playedKeys: Set<String>, limit: Int = 8): List<DiscoveryPick> {
        val enc = URLEncoder.encode(username.trim(), "UTF-8").replace("+", "%20")
        val recReq = Request.Builder()
            .url("https://api.listenbrainz.org/1/cf/recommendation/user/$enc/recording?count=100")
            .header("User-Agent", "DynamoScrobble/3.8")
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
            .header("User-Agent", "DynamoScrobble/3.8")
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
            header("User-Agent", "DynamoScrobble/3.0")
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
                header("User-Agent", "DynamoScrobble/3.0")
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
            .header("User-Agent", "DynamoScrobble/3.3")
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
            header("User-Agent", "DynamoScrobble/3.3")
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
                    )
                )
            }
        }
        return out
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
        data class StreamerOption(
            val label: String,
            val packageName: String?,
            val accentColor: Int,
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
            listOf("com.poweramp.v3.proxima", "com.maxmpz.audioplayer").firstOrNull { isInstalled(it) }?.let {
                out.add(StreamerOption("Poweramp", it, 0xFFF0834B.toInt()))
            }
            out.add(StreamerOption("Web Search (Browser)", null, 0xFF5B9BD5.toInt()))
            return out
        }

        fun openInStreamerPackage(
            context: Context,
            packageName: String?,
            artist: String,
            title: String,
            album: String = "",
            spotifyUri: String = "",
        ): Boolean {
            val isAlbumOnly = album.isNotBlank() && title.equals(album, ignoreCase = true)
            val query = listOf(artist, title).filter { it.isNotBlank() }.joinToString(" ").trim()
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
