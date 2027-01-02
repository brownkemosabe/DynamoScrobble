package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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
    /** History picks only: the entry's own "MM-DD" date, so the sheet never shows today's date for an old entry. */
    val eventDate: String = "",
    /** History picks only: what kind of entry this is (Birthday, Death, Anniversary, Premiere, Concert, Award, Event). Shown on the card. */
    val kind: String = "",
    /** External source page opened from the sheet ("Read the source" for history picks, "Open on Bandcamp" for Bandcamp picks). */
    val sourceUrl: String = "",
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
    private val discogsClient: DiscogsClient = DiscogsClient(),
    private val tagEngine: TagEnrichmentEngine = TagEnrichmentEngine(context, db),
    private val httpClient: OkHttpClient = AppHttp.builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS) // a server that trickles bytes can no longer hold a lane open past this
        .build(),
) {

    fun generateLocalPicks(shuffleSeed: Long = 0L): List<DiscoveryPick> {
        val picks = mutableListOf<DiscoveryPick>()
        val seenKeys = mutableSetOf<String>()
        val now = System.currentTimeMillis() / 1000L
        fun addIfNew(pick: DiscoveryPick) {
            val k = TrackNormalizer.buildKey(pick.artist, pick.title)
            if (k !in seenKeys && TrendsQa.realTrack(pick.artist, pick.title)) {
                seenKeys.add(k)
                picks.add(pick)
            }
        }

        val ninetyDaysAgo = now - 90L * 24L * 3600L
        // Whole library, not just recent rows: an old favourite from years ago is exactly what this lane is for.
        // A different set each day (and on Shuffle) from the 600 most played, one song per artist.
        val daySeed = now / 86_400L + shuffleSeed * 31L
        val old = db.queryThrowbacks(ninetyDaysAgo, limit = 600).shuffled(kotlin.random.Random(daySeed))
        Diversify.byBucket(old, { TrackNormalizer.normalizeArtist(it.sample.artist) }, limit = 5, maxPerBucket = 1)
            .forEach { tb ->
                val sample = tb.sample
                val year = java.util.Calendar.getInstance().apply { timeInMillis = sample.listenedAt * 1000L }.get(java.util.Calendar.YEAR)
                addIfNew(
                    DiscoveryPick(
                        artist = sample.artist,
                        title = sample.title,
                        album = sample.album,
                        lane = "Rediscover",
                        reason = "Played ${tb.plays}x • last in $year",
                        recordingMbid = sample.recordingMbid,
                        spotifyUri = sample.spotifyUri,
                    )
                )
            }

        // Whole library, decided in SQL: a track heard on radio and also played from any other source is not a "radio catch",
        // however old that other play is (a 30,000-row cap used to hide older plays and mislabel them).
        db.queryRadioOnlyCatches()
            .let { ThrowbackPicker.pick(it, daySeed) }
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

    suspend fun generateDeepCutPicks(
        lbToken: String,
        discogsToken: String,
        /** Told of each part as it arrives, already checked, so a slow service does not cost the others their results. */
        onFound: (List<DiscoveryPick>) -> Unit = {},
    ): List<DiscoveryPick> = kotlinx.coroutines.coroutineScope {
        val picks = mutableListOf<DiscoveryPick>()
        val now = System.currentTimeMillis() / 1000L
        val recentRows = db.queryMusicSince(now - 30L * 86_400L, limit = 5_000)
        // Whole library: a track heard years ago is still "already heard".
        val (allPlayedKeys, scrobbledAlbumKeys) = db.playedKeys()

        // 1. Dig into the user's taste palette (top 30d artists + 1-3 play long-tail archive)
        val thirtyDaysAgo = now - 30L * 86_400L
        val recentTopArtists = db.queryMusicSince(thirtyDaysAgo, limit = 3_000)
            .groupBy { it.normArtist }
            .entries.sortedByDescending { it.value.size }
            .take(5)
            .map { it.value.first().artist }
        val longTailArtists = db.queryLongTailArtists(excludeAfterTs = now - 14L * 86_400L, limit = 6)
        val paletteArtists = (recentTopArtists + longTailArtists).distinct()
        val tagsMap = db.getAllArtistTagsMap()
        val dismissedKeys = db.getDismissedPickKeys()
        fun checked(l: List<DiscoveryPick>): List<DiscoveryPick> = DynamoQaGate.verifyRecommendations(l.filter { p ->
            val key = TrackNormalizer.buildKey(p.artist, p.title)
            val normAlb = "${TrackNormalizer.normalizeArtist(p.artist)}|${TrackNormalizer.normalizeTitle(p.album.ifBlank { p.title })}"
            val alreadyHeardTrack = p.entityType == "track" && key in allPlayedKeys
            key !in dismissedKeys && !alreadyHeardTrack && normAlb !in scrobbledAlbumKeys
        }, allPlayedKeys).first
        // The radio prompts and the Discogs calls are independent, so they all run side by side.
        val perArtistJob: kotlinx.coroutines.Deferred<List<List<DiscoveryPick>>>? = if (lbToken.isNotBlank()) async {
            kotlinx.coroutines.coroutineScope {
                paletteArtists.take(4).mapNotNull<String, kotlinx.coroutines.Deferred<List<DiscoveryPick>>> { archiveArtist ->
                    val primary = TrackNormalizer.primaryArtist(archiveArtist)
                    if (primary.isBlank()) null else async {
                        runCatching {
                            val similar = async { runCatching { similarFromListenBrainz(primary) }.getOrDefault(emptyList()).take(12).map { ArtistNovelty.key(it.name) }.toSet() }
                            val seedGenre = genreFromTags(tagsMap, primary)
                            fetchLbRadioPrompt(
                                prompt = "artist:($primary)",
                                reason = ReasonCheck.NEUTRAL,
                                lane = "Deep Cuts",
                                mode = "hard",
                                token = lbToken,
                                excludeKeys = allPlayedKeys,
                                limit = 12,
                            ).mapNotNull { p ->
                                val genre = genreFromTags(tagsMap, p.artist)
                                val fit = ReasonCheck.fit(ArtistNovelty.key(primary), ArtistNovelty.key(p.artist), similar.await(), seedGenre, genre)
                                ReasonCheck.deepCutReason(fit, primary, genre)?.let { p.copy(reason = it) }
                            }.take(6)
                        }.getOrDefault(emptyList()).also { onFound(checked(it)) }
                    }
                }.awaitAll()
            }
        } else null

        // 2. Pair with landmark catalog & iconic label releases matching the user's taste palette
        val userPaletteStyle = paletteArtists.firstNotNullOfOrNull { a ->
            tagsMap[TrackNormalizer.normalizeArtist(a)]?.tags?.firstOrNull { it.length in 3..26 }
        }
        val paletteGenres = paletteArtists.map { genreFromTags(tagsMap, it) }.filter { it.isNotBlank() }
        val chosenStyle = userPaletteStyle ?: StarterTaste.STYLES.random()
        val chosenLabel = StarterTaste.labels(paletteGenres).random()

        val tagJob: kotlinx.coroutines.Deferred<List<DiscoveryPick>>? = if (lbToken.isNotBlank()) async {
            runCatching {
                fetchLbRadioPrompt(
                    prompt = "tag:(${chosenStyle.lowercase(java.util.Locale.US)})",
                    reason = "From a $chosenStyle selection",
                    lane = "Deep Cuts",
                    mode = "hard",
                    token = lbToken,
                    excludeKeys = allPlayedKeys + recentRows.map { "${it.normArtist}|${it.normTitle}" }.toSet(),
                    limit = 20,
                ).withoutGenreClash(chosenStyle, tagsMap)
            }.getOrDefault(emptyList())
        } else null
        if (discogsToken.isNotBlank()) {
            discogsClient.searchLandmarkReleasesByStyle(discogsToken, chosenStyle, limit = 10).forEach { rel ->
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
                        editorialDetail = PickText.sleeveLine(rel.label, rel.year),
                    )
                )
            }
            discogsClient.searchLandmarkReleasesByLabel(discogsToken, chosenLabel, limit = 14).forEach { rel ->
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
                        editorialDetail = PickText.sleeveLine(chosenLabel, rel.year),
                    )
                )
            }
        }
        onFound(checked(picks))
        val ordered = (perArtistJob?.await()?.flatten() ?: emptyList()) + picks + (tagJob?.await() ?: emptyList())
        checked(ordered)
    }

    /**
     * "Find Similar" for one artist. Never depends on a single source: similar artists come from the cross-referenced
     * consensus (listening data, editorial map, related-artist lists), and tracks from ListenBrainz Radio when a token
     * exists (easy, then medium, then hard, since a niche or very famous artist can come back empty in one mode).
     * Artists the listener already plays are kept, ranked after new ones, so a well-explored artist still gets results.
     */
    suspend fun generateArtistDeepDivePicks(
        artist: String,
        lbToken: String,
        knownArtistKeys: Set<String> = emptySet(),
    ): List<DiscoveryPick> = coroutineScope {
        val primary = TrackNormalizer.primaryArtist(artist).ifBlank { artist.trim() }
        if (primary.isBlank()) return@coroutineScope emptyList()
        val similar = async {
            runCatching { consensusSimilarArtists(primary, emptySet(), limit = 16) }.getOrDefault(emptyList())
        }
        val radio = async {
            if (lbToken.isBlank()) emptyList()
            else kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                var got = emptyList<DiscoveryPick>()
                for (mode in listOf("easy", "medium", "hard")) {
                    got = runCatching {
                        fetchLbRadioPrompt(
                            prompt = "artist:($primary)", reason = PickText.similarTo(primary), lane = "Builds On",
                            mode = mode, token = lbToken, excludeKeys = emptySet(), limit = 12,
                            budgetMs = 9_000L, tapped = true,
                        )
                    }.getOrDefault(emptyList())
                    if (got.isNotEmpty()) break
                }
                got
            }.orEmpty()
        }
        val simList = similar.await()
        val simKeys = simList.map { ArtistNovelty.key(it.name) }.toSet()
        val tags = db.getAllArtistTagsMap()
        val radioList = radio.await().mapNotNull { p ->
            val genre = genreFromTags(tags, p.artist)
            val fit = ReasonCheck.fit(ArtistNovelty.key(primary), ArtistNovelty.key(p.artist), simKeys, genreFromTags(tags, primary), genre)
            ReasonCheck.radioReason(fit, primary, genre)?.let { p.copy(reason = it) }
        }
        android.util.Log.i("DiscoveryEngine", "find-similar '$primary': similar=${simList.size} radio=${radioList.size}")
        val artists = DeepDiveOrder.newFirst(simList, knownArtistKeys).take(10).map { sim ->
            DiscoveryPick(
                artist = sim.name, title = sim.name, album = "", lane = "Builds On",
                reason = PickText.similarTo(primary), entityType = "artist",
            )
        }
        val (verified, _) = DynamoQaGate.verifyRecommendations(artists + radioList, emptySet())
        verified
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
                        editorialDetail = PickText.sleeveLine(rel.label, rel.year),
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
        discogsToken: String = "",
    ): List<DiscoveryPick> = kotlinx.coroutines.coroutineScope {
        val picks = mutableListOf<DiscoveryPick>()
        val seenKeys = mutableSetOf<String>()
        val now = System.currentTimeMillis() / 1000L

        val thirtyDaysAgo = now - 30L * 24L * 3600L
        val sevenDaysAgo = now - 7L * 24L * 3600L
        val recentRows = db.queryMusicSince(thirtyDaysAgo, limit = 5_000)
        val recent7dRows = recentRows.filter { it.listenedAt >= sevenDaysAgo }
        // Whole library: a track heard years ago is still "already heard".
        val (allPlayedKeys, scrobbledAlbumKeys) = db.playedKeys()
        val dismissedKeys = db.getDismissedPickKeys()
        val seedProfile = CatalogSeedRepository(context, db).syncAndBuildProfile()
        val seedRows = if (recentRows.isNotEmpty()) recentRows else db.queryMusicSince(0L, limit = 500)
        val artistTagsMap = db.getAllArtistTagsMap()
        val enaoLookup: (List<String>) -> EnaoCoord? = { tags -> tagEngine.findEnaoCoord(tags) }
        val trends30d = TrendsCalculator.compute(seedRows, artistTagsMap, db.getUserPillars(), enaoLookup)
        val trends7d = TrendsCalculator.compute(recent7dRows, artistTagsMap, db.getUserPillars(), enaoLookup)
        val topGenreHint = trends30d.genres.firstOrNull { !it.name.equals("Unclassified", true) }?.name
            ?: seedProfile.topGenres.firstOrNull()

        val perArtistCount = mutableMapOf<String, Int>()
        val perReasonCount = mutableMapOf<String, Int>()
        val shelf = Marks.shelfKeys(context)
        fun addIfNew(pick: DiscoveryPick) {
            val k = TrackNormalizer.buildKey(pick.artist, pick.title)
            if (k in dismissedKeys) return
            if (Marks.onShelf(shelf, pick.artist, pick.title, pick.album, pick.entityType)) return
            if (pick.lane == "Fresh" && PickText.isNoiseRelease(pick.title)) return
            if (pick.entityType == "album" && pick.reason != "On your wantlist" && PickText.isCompilationRelease(pick.album.ifBlank { pick.title })) return
            // One seed must not fill a row: at most 5 picks per identical reason ("Fans of X") within Recommended Artists, 6 in Builds On.
            if (pick.lane == "Recommended Artists" || pick.lane == "Builds On") {
                val cap = if (pick.lane == "Builds On") 6 else 5
                if ((perReasonCount["${pick.lane}|${pick.reason}"] ?: 0) >= cap) return
            }
            // One favourite's circle must not fill every row: at most 3 album or track picks per artist across the whole feed.
            if (pick.entityType != "artist") {
                val ak = TrackNormalizer.normalizeArtist(pick.artist)
                if ((perArtistCount[ak] ?: 0) >= 3) return
            }
            if (pick.lane == "Albums Worth Hearing" && pick.entityType == "album") {
                val albKey = "${TrackNormalizer.normalizeArtist(pick.artist)}|${TrackNormalizer.normalizeTitle(pick.album.ifBlank { pick.title })}"
                if (albKey in scrobbledAlbumKeys) return
            }
            val alreadyHeardTrack = pick.entityType == "track" && k in allPlayedKeys
            if (k !in seenKeys && !alreadyHeardTrack && pick.artist.isNotBlank() && pick.title.isNotBlank()) {
                seenKeys.add(k)
                if (pick.lane == "Recommended Artists" || pick.lane == "Builds On") {
                    val rk = "${pick.lane}|${pick.reason}"; perReasonCount[rk] = (perReasonCount[rk] ?: 0) + 1
                }
                if (pick.entityType != "artist") {
                    val ak = TrackNormalizer.normalizeArtist(pick.artist)
                    perArtistCount[ak] = (perArtistCount[ak] ?: 0) + 1
                }
                picks.add(pick)
            }
        }

        val discogsUser = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).getString("discogs_username", "").orEmpty()
        // Known = played enough at any time, on this phone, ListenBrainz or an import. The last month alone would recommend old favourites.
        val allArtistStats = db.getArtistTasteStats(now)
        val artistIndex = ArtistNovelty.index(allArtistStats)
        val knownArtistKeys = ArtistNovelty.familiarKeys(artistIndex, now) + Marks.all(context, Marks.SHELF).map { ArtistNovelty.key(it.artist) }
        // New-artist recommendations also exclude every artist in local/drive folders and every artist ever played (even 1 play).
        val localLibraryArtistKeys = seedProfile.entries
            .filter { "LOCAL" in it.sourceMask || "DRIVE" in it.sourceMask }
            .map { ArtistNovelty.key(it.displayArtist) }
            .filter { it.isNotBlank() }
            .toSet()
        val allHistoryArtistKeys = artistIndex.filterValues { it.plays > 0 }.keys
        val excludedNewArtistKeys = knownArtistKeys + localLibraryArtistKeys + allHistoryArtistKeys
        fun genreOfArtist(name: String): String {
            val tags = artistTagsMap[TrackNormalizer.normalizeArtist(name)]?.tags
                ?: artistTagsMap[ArtistNovelty.key(name)]?.tags.orEmpty()
            return GenreVocab.fromTags(tags)
        }

        // Lane order below is the final order. Lanes run concurrently (at most LANE_CONCURRENCY at once); results are then
        // merged strictly in this order through addIfNew, so the output and the dedupe rules match a sequential run.
        val lanePermits = Semaphore(LANE_CONCURRENCY)
        // One slow service must not cost the others their results: at the deadline a lane hands over what it has.
        val deadline = android.os.SystemClock.elapsedRealtime() + LANES_MS
        fun <T> lane(name: String, soFar: () -> List<T> = { emptyList() }, block: suspend () -> List<T>): kotlinx.coroutines.Deferred<List<T>> = async(Dispatchers.IO) {
            lanePermits.withPermit {
                val t0 = android.os.SystemClock.elapsedRealtime()
                try {
                    (kotlinx.coroutines.withTimeoutOrNull(deadline - t0) { block() } ?: soFar().also { android.util.Log.w("DiscoveryEngine", "lane '$name' ran out of time") }).also { android.util.Log.i("DiscoveryEngine", "lane '$name' ${it.size} items in ${android.os.SystemClock.elapsedRealtime() - t0} ms") }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A failed lane gives an empty list so the others still show, but the failure is on record.
                    android.util.Log.w("DiscoveryEngine", "lane '$name' failed: ${e.javaClass.simpleName}: ${e.message}", e)
                    emptyList()
                }
            }
        }

        // 0. TODAY IN MUSIC HISTORY
        val historyLane = lane("history") { fetchOrBuildMusicHistoryPicks(seedProfile, trends30d, discogsToken) }

        // Seed artists for recommendations and new releases: your top artists, your Discogs collection, your followed/local artists.
        // Hearts and the shelf: two extra artists to look around, and a small lift for their genres.
        val marked = Taste.weigh(Marks.all(context, Marks.HEARTS), Marks.all(context, Marks.SHELF), now)
        val markedSeeds = Taste.seeds(marked)
        // Only the artists a mark added, not ones that would have been looked at anyway, get the mark's reason.
        val brought = java.util.concurrent.ConcurrentHashMap<String, Taste.Weighted>()
        val recSeeds = async(Dispatchers.IO) {
            val discogsCollection = if (discogsToken.isNotBlank() && discogsUser.isNotBlank()) {
                runCatching { discogsClient.fetchOwned(discogsToken, discogsUser, wantlist = false, maxPages = 1) }.getOrDefault(emptyList())
            } else emptyList()
            val library = seedProfile.entries.filter { "LOCAL" in it.sourceMask || "DRIVE" in it.sourceMask }.map { it.displayArtist to it.ownedAlbums.size }
            val followed = discogsCollection.map { it.artist }.distinct() + seedProfile.entries.filter { "SPOTIFY" in it.sourceMask }.map { it.displayArtist }
            val usual = ArtistNovelty.seeds(artistIndex, library, followed, java.util.Random(), limit = 12)
            val already = usual.map { ArtistNovelty.key(it) }.toSet()
            brought.putAll(markedSeeds.filterKeys { it !in already })
            Taste.withSeeds(usual, brought.values.map { it.mark.artist })
        }

        // 0b. RECOMMENDED ARTISTS (similar-artist consensus) + collaborators of your top artist
        val recFound = java.util.concurrent.CopyOnWriteArrayList<DiscoveryPick>()
        val recLane = lane("recommended", { recFound.toList() }) {
            val out = recFound
            val seedArtistsForRecs = recSeeds.await()
            kotlinx.coroutines.coroutineScope {
                val collab = async {
                    seedArtistsForRecs.firstOrNull()?.let { topA ->
                        runCatching { fetchMusicBrainzCollaborators(TrackNormalizer.primaryArtist(topA), limit = 5) }.getOrDefault(emptyList())
                    }.orEmpty()
                }
                val today = java.time.LocalDate.now().toEpochDay().toInt()
                val shown = AlbumRotation.decode(runCatching { db.getAppState(ARTISTS_SHOWN_KEY) }.getOrNull())
                val cands = ArrayList<ArtistNovelty.Candidate>()
                prepareSimilar(seedArtistsForRecs, excludedNewArtistKeys)
                for (chunk in seedArtistsForRecs.chunked(3)) {
                    val perSeed = chunk.map { seedArt ->
                        async { runCatching { consensusSimilarArtists(seedArt, excludedNewArtistKeys, limit = 20, prepared = true) }.getOrDefault(emptyList()) }
                    }.awaitAll()
                    for ((i, seedArt) in chunk.withIndex()) perSeed[i].forEachIndexed { rank, rel ->
                        val k = ArtistNovelty.key(rel.name)
                        if (k in excludedNewArtistKeys) return@forEachIndexed
                        val seen = shown[k]
                        cands.add(ArtistNovelty.Candidate(rel.name, seedArt, 1.0 - rank / 20.0, ArtistNovelty.Level.NEW,
                            shownRecently = seen != null && seen != today && seen >= today - AlbumRotation.QUIET_DAYS))
                    }
                }
                val row = ArtistNovelty.arrange(cands, limit = 24)
                android.util.Log.i("DiscoveryEngine", "recommended: ${cands.size} candidates, ${row.groupingBy { it.level }.eachCount()}")
                runCatching {
                    db.putAppState(ARTISTS_SHOWN_KEY, AlbumRotation.encode(AlbumRotation.remember(shown, row.map { ArtistNovelty.key(it.name) }, today)), now)
                }
                for (rel in row) {
                    val relKey = ArtistNovelty.key(rel.name)
                    if (relKey in excludedNewArtistKeys) continue
                    // Tags belong to the recommended artist only if we hold them; the seed's tags are context, not a label.
                    val relTags = artistTagsMap[relKey]?.tags.orEmpty()
                    val (relGenres, relStyles) = TagEnrichmentEngine.splitGenresAndStyles(relTags)
                    val uni = GenreVocab.fromTags(relGenres + relStyles + relTags)
                    out.add(
                        DiscoveryPick(
                            artist = rel.name,
                            title = rel.name,
                            album = "",
                            lane = "Recommended Artists",
                            reason = brought[ArtistNovelty.key(rel.seed)]?.let { Taste.reason(it) } ?: PickText.fansOf(rel.seed),
                            entityType = "artist",
                            genres = if (uni.isNotBlank()) listOf(uni) else emptyList(),
                            styles = relStyles,
                            formatInfo = "",
                        )
                    )
                }
                out.addAll(collab.await().filter { ArtistNovelty.key(it.artist) !in excludedNewArtistKeys }.take(4))
            }
            out
        }

        // 1. PATHBREAKING: Every Noise frontier + landmark albums + era crate
        // Plays per genre. The last week counts double, so a turn in the listening shows here first.
        val playsByGenre = HashMap<String, Double>()
        for ((t, w) in listOf(trends30d to 1.0, trends7d to 2.0)) for (g in t.genres + t.styles) playsByGenre.merge(g.name.lowercase(java.util.Locale.US), g.count * w, Double::plus)
        val exploredGenres = GenreDrift.explored(db.getArtistPlayCounts()) { artistTagsMap[it]?.tags }
        // The first three genres make up Genre Drift, the next one leads this row, and another is kept for "Because You Listen".
        val drift = GenreDrift.suggest(playsByGenre, exploredGenres, max = 5)
        val frontier = drift.getOrNull(3)
        val frontierTag = frontier?.genre ?: StarterTaste.STYLES.filter { s -> GenreRoots.key(s).let { k -> k !in exploredGenres && playsByGenre.keys.none { GenreRoots.key(it) == k } } }
            .ifEmpty { StarterTaste.STYLES }.random().lowercase(java.util.Locale.US)
        val frontierReason = frontier?.reason() ?: "Something different: $frontierTag"
        val pathFound = java.util.concurrent.CopyOnWriteArrayList<DiscoveryPick>()
        val albumsReady = java.util.concurrent.atomic.AtomicReference<List<DiscoveryPick>>(emptyList())
        val pathLane = lane("pathbreaking", { pathFound.toList() + albumsReady.get() }) {
            val out = pathFound
            kotlinx.coroutines.coroutineScope {
                val radio = async {
                    if (lbToken.isNotBlank()) {
                        fetchLbRadioPrompt(
                            prompt = "tag:($frontierTag)",
                            reason = frontierReason,
                            lane = "Pathbreaking",
                            mode = "medium",
                            token = lbToken,
                            excludeKeys = allPlayedKeys,
                            limit = 14,
                        ).withoutGenreClash(frontierTag, artistTagsMap)
                    } else emptyList<DiscoveryPick>()
                }
                launch { out.addAll(radio.await()) } // kept as soon as it is in, so a slow catalogue does not cost it
                if (discogsToken.isNotBlank()) {
                    // The last week's style leads, so new listening reaches this row quickly; each style reads a different page each day.
                    val albumStyles = (trends7d.styles.take(1).map { it.name } + trends30d.styles.take(2).map { it.name } + seedProfile.topStyles.take(2) + listOf(frontierTag))
                        .distinct().take(3)
                    val albums = mutableListOf<DiscoveryPick>()
                    val todayEpoch = java.time.LocalDate.now().toEpochDay().toInt()
                    val dayOfYear = java.time.LocalDate.now().dayOfYear
                    for ((styleIdx, st) in albumStyles.withIndex()) {
                        // A style with few albums has no deep pages: an empty page falls back to the first, so the row is never left short.
                        val rotatedPage = AlbumRotation.page(dayOfYear, styleIdx)
                        val found = discogsClient.searchLandmarkReleasesByStyle(discogsToken, st, limit = 10, page = rotatedPage)
                            .ifEmpty { if (rotatedPage > 1) discogsClient.searchLandmarkReleasesByStyle(discogsToken, st, limit = 10, page = 1) else emptyList() }
                        found.forEach { rel ->
                            val (gList, sList) = TagEnrichmentEngine.splitGenresAndStyles(rel.genres + rel.styles)
                            val meta = listOf(rel.year, rel.label).filter { it.isNotBlank() }.joinToString(" • ")
                            albums.add(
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
                                    editorialDetail = PickText.sleeveLine(rel.label, rel.year),
                                )
                            )
                        }
                    }
                    val shownAlbums = AlbumRotation.decode(runCatching { db.getAppState(AlbumRotation.STATE_KEY) }.getOrNull())
                    val ordered = AlbumRotation.preferUnseen(albums.distinctBy { TrackNormalizer.buildKey(it.artist, it.title) }, shownAlbums, todayEpoch) { TrackNormalizer.buildKey(it.artist, it.title) }
                    albumsReady.set(ordered)
                    runCatching {
                        db.putAppState(
                            AlbumRotation.STATE_KEY,
                            AlbumRotation.encode(AlbumRotation.remember(shownAlbums, ordered.take(10).map { TrackNormalizer.buildKey(it.artist, it.title) }, todayEpoch)),
                            System.currentTimeMillis() / 1000L,
                        )
                    }
                    // Era & Scene crate (e.g. 1958-1968 or 1970-1979)
                    val eraStyle = trends30d.styles.firstOrNull()?.name ?: topGenreHint ?: StarterTaste.genre(now / 86_400L)
                    val eraWindow = StarterTaste.era(eraStyle)
                    discogsClient.searchLandmarkReleasesByEraAndStyle(discogsToken, eraStyle, eraWindow, limit = 14).forEach { rel ->
                        val (gList, sList) = TagEnrichmentEngine.splitGenresAndStyles(rel.genres + rel.styles)
                        out.add(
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
                                editorialDetail = PickText.sleeveLine(rel.label, rel.year),
                            )
                        )
                    }
                    // Notes are decoration: they come last and never hold the row open.
                    out.addAll(kotlinx.coroutines.withTimeoutOrNull(NOTES_BUDGET_MS) { enrichWithAlbumNotes(ordered, discogsToken, max = 3) } ?: ordered)
                }
            }
            out
        }

        // 2. FRESH: brand-new releases
        val freshLane = lane("fresh") {
            kotlinx.coroutines.coroutineScope {
                val fresh = async { fetchFreshReleasesPicks(lbUsername, lbToken) }
                val itunes = async { fetchItunesRecentReleases(recSeeds.await().take(5)) }
                fresh.await() + itunes.await()
            }
        }

        // 3 + 3b. BUILDS ON (similar artists / tracks) and the SONIC BRIDGE
        val buildsFound = java.util.concurrent.CopyOnWriteArrayList<DiscoveryPick>()
        val buildsLane = lane("builds-on", { buildsFound.toList() }) {
            val out = buildsFound
            // Zero-key lateral discovery: prefer recent top artists not already leading Recommended Artists,
            // so "Because You Listen" adds fresh variety instead of repeating the same seeds and losing picks to dedupe.
            val recLeadKeys = runCatching { recSeeds.await().take(3).map { ArtistNovelty.key(it) }.toSet() }.getOrDefault(emptySet())
            val topRecent = trends30d.topArtists.take(8).map { it.name }
            val distinctSeeds = topRecent.filter { ArtistNovelty.key(it) !in recLeadKeys }
            val seeds = (distinctSeeds + topRecent).distinctBy { ArtistNovelty.key(it) }.take(4)
            runCatching { prepareSimilar(seeds, excludedNewArtistKeys) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            val perSeed = kotlinx.coroutines.coroutineScope {
                seeds.map { seedArtist ->
                    async { runCatching { consensusSimilarArtists(seedArtist, excludedNewArtistKeys, limit = 8, prepared = true) }.getOrDefault(emptyList()) }
                }.awaitAll()
            }
            // Interleave round-robin across seeds so the first screenful balances all seeds rather than dumping one first.
            val maxPerSeed = perSeed.maxOfOrNull { it.size } ?: 0
            for (rank in 0 until maxPerSeed) {
                for ((i, seedArtist) in seeds.withIndex()) {
                    val sim = perSeed[i].getOrNull(rank) ?: continue
                    if (ArtistNovelty.key(sim.name) in excludedNewArtistKeys) continue
                    val g = genreOfArtist(sim.name)
                    out.add(
                        DiscoveryPick(
                            artist = sim.name,
                            title = sim.name,
                            album = "",
                            lane = "Builds On",
                            reason = PickText.similarTo(seedArtist),
                            entityType = "artist",
                            genres = if (g.isNotBlank()) listOf(g) else emptyList(),
                        )
                    )
                }
            }
            var usedThemeTag = ""
            if (lbToken.isNotBlank()) {
                // Prefer the listener's top specific style (e.g. "folk rock") over a blunt umbrella like "rock".
                val specificStyle = trends30d.styles.firstOrNull { it.name.length in 3..28 }?.name?.lowercase(java.util.Locale.US)
                val topTheme = trends30d.pillars.firstOrNull { it.name != "Unclassified" && it.name in GENRE_GROUP_TAGS }
                val themeTag = specificStyle ?: when (topTheme?.name) {
                    null -> (topGenreHint ?: StarterTaste.genre(now / 86_400L)).lowercase(java.util.Locale.US)
                    else -> GENRE_GROUP_TAGS.getValue(topTheme.name)
                }
                val wantGenre = GenreVocab.fromTags(listOf(themeTag)).ifBlank { GenreVocab.infer(themeTag) }
                usedThemeTag = themeTag.lowercase(java.util.Locale.US)
                out.addAll(
                    fetchLbRadioPrompt(
                        prompt = "tag:($themeTag)",
                        reason = "From a $themeTag mix",
                        lane = "Builds On",
                        mode = "easy",
                        token = lbToken,
                        excludeKeys = allPlayedKeys,
                        limit = 14,
                    ).withoutGenreClash(themeTag, artistTagsMap).map { p ->
                        val g = genreOfArtist(p.artist)
                        val verifiedReason = if (g.isNotBlank() && wantGenre.isNotBlank() && g.equals(wantGenre, ignoreCase = true)) {
                            // The style may belong to another group than the one played most; then only the style is named.
                            PickText.becauseYouLove(topTheme?.name?.takeIf { it == TagEnrichmentEngine.derivePillar(listOf(themeTag), emptyList(), null, db.getUserPillars(), "") }, themeTag)
                        } else "From a $themeTag mix"
                        p.copy(
                            reason = verifiedReason,
                            genres = if (p.genres.isEmpty() && g.isNotBlank()) listOf(g) else p.genres,
                        )
                    }
                )
            }

            // 3b. BRIDGE: a genre that grew out of two the listener plays.
            val bridge = drift.drop(4).firstOrNull { it.anchors.size >= 2 && GenreRoots.key(it.genre) != GenreRoots.key(usedThemeTag) }
            if (lbToken.isNotBlank() && bridge != null) {
                out.addAll(
                    provenFor(bridge.genre, fetchLbRadioPrompt(
                        prompt = "tag:(${bridge.genre})",
                        reason = bridge.reason(),
                        lane = "Builds On",
                        mode = "medium",
                        token = lbToken,
                        excludeKeys = allPlayedKeys,
                        limit = 20,
                    ).withoutGenreClash(bridge.genre, artistTagsMap)).take(10).map { p ->
                        if (p.genres.isEmpty()) genreOfArtist(p.artist).takeIf { it.isNotBlank() }?.let { g -> p.copy(genres = listOf(g)) } ?: p else p
                    }
                )
            }
            out
        }

        // 3c. GENRE DRIFT: genres with a documented tie to the ones played, not explored yet, with a few records each.
        val driftFound = java.util.concurrent.ConcurrentHashMap<Int, List<DiscoveryPick>>()
        val driftLane = lane("genre-drift", { driftFound.toSortedMap().values.flatten() }) {
            if (lbToken.isBlank() && discogsToken.isBlank()) return@lane emptyList<DiscoveryPick>()
            coroutineScope {
                drift.take(3).mapIndexed { i, sg ->
                    async {
                        val picks = generateIndependentGenrePicks(sg.genre, lbToken, discogsToken)
                        val (albums, tracks) = picks.partition { it.entityType == "album" }
                        // Records filed under the style are what they say; radio tracks have to prove it.
                        Diversify.byBucket(albums + provenFor(sg.genre, tracks), { TrackNormalizer.normalizeArtist(it.artist) }, limit = 8, maxPerBucket = 1)
                            .map { it.copy(lane = "Genre Drift", reason = sg.reason()) } // the reason names the genre; the card shows the artist's own
                            .also { driftFound[i] = it }
                    }
                }.awaitAll().let { rows -> (0 until (rows.maxOfOrNull { it.size } ?: 0)).flatMap { n -> rows.mapNotNull { it.getOrNull(n) } } } // the genres take turns
            }
        }

        // 4. WEEKLY GEMS, 5. LISTENERS LIKE YOU (never-played tracks only)
        val gemsLane = lane("weekly-gems") { if (lbUsername.isNotBlank()) withSleeves(fetchCreatedForPicks(lbUsername, lbToken), 20) else emptyList() }
        val collabLane = lane("listeners-like-you") { if (lbUsername.isNotBlank()) fetchCollaborativePicks(lbUsername, allPlayedKeys) else emptyList() }

        // 6. DEEP CUTS (own lane, never replaces main picks)
        val deepFound = java.util.concurrent.CopyOnWriteArrayList<DiscoveryPick>()
        val deepLane = lane("deep-cuts", { deepFound.take(20) }) {
            val base = generateDeepCutPicks(lbToken, discogsToken) { deepFound.addAll(it) }.take(20)
            // Album notes are decoration and each costs two requests on the shared Discogs gate; never let them hold the lane open.
            kotlinx.coroutines.withTimeoutOrNull(NOTES_BUDGET_MS) { enrichWithAlbumNotes(base, discogsToken, max = 3) } ?: base
        }

        // 7. Your Discogs wantlist
        val wantLane = lane("wantlist") {
            if (discogsToken.isNotBlank() && discogsUser.isNotBlank()) {
                runCatching { discogsClient.fetchOwned(discogsToken, discogsUser, wantlist = true, maxPages = 1) }.getOrDefault(emptyList())
                    .shuffled(java.util.Random(java.time.LocalDate.now().toEpochDay())).take(4).map { w ->
                        val (g, s) = TagEnrichmentEngine.splitGenresAndStyles(w.genres + w.styles)
                        DiscoveryPick(
                            artist = w.artist, title = w.album, album = w.album, lane = "Albums Worth Hearing",
                            reason = "On your wantlist", entityType = "album", year = w.year,
                            genres = g, styles = s, discogsMasterId = w.masterId,
                            editorialDetail = "You added this to your wantlist.",
                        )
                    }
            } else emptyList()
        }

        // Merge in the final lane order.
        historyLane.await().forEach {
            val hk = TrackNormalizer.buildKey(it.artist, it.title)
            if (hk !in seenKeys && hk !in dismissedKeys) {
                seenKeys.add(hk)
                picks.add(it)
            }
        }
        recLane.await().forEach { addIfNew(it) }
        pathLane.await().forEach { addIfNew(it) }
        driftLane.await().forEach { addIfNew(it) }
        freshLane.await().forEach { addIfNew(it) }
        buildsLane.await().forEach { addIfNew(it) }
        gemsLane.await().forEach { addIfNew(it) }
        collabLane.await().forEach { addIfNew(it) }
        deepLane.await().forEach { addIfNew(it) }
        wantLane.await().forEach { addIfNew(it) }

        val (checked, _) = DynamoQaGate.verifyRecommendations(picks, allPlayedKeys)
        val likedGenres = Taste.genres(marked, ::genreOfArtist)
        // Lifted within its own row only; events keep their order.
        val verifiedPicks = if (likedGenres.isEmpty()) checked else checked.groupBy { it.lane }.flatMap { (lane, row) ->
            if (lane == "Today History") row else Taste.lift(row) { likedGenres[genreOfArtist(it.artist).ifBlank { it.genres.firstOrNull().orEmpty() }] ?: 0.0 }
        }
        // In the discovery rows, artists the listener already knows well come after the ones they do not.
        val rows = setOf("Pathbreaking", "Weekly Gems", "Listeners Like You", "Deep Cuts", "Genre Drift")
        val (known, other) = verifiedPicks.partition { it.lane in rows && ArtistNovelty.key(it.artist) in knownArtistKeys }
        val byLane = known.groupBy { it.lane }
        val lastOfLane = other.withIndex().associate { (i, p) -> p.lane to i }
        other.flatMapIndexed { i, p -> if (lastOfLane[p.lane] == i) listOf(p) + byLane[p.lane].orEmpty() else listOf(p) } +
            byLane.filterKeys { it !in lastOfLane }.values.flatten()
    }

    /** Session note, personnel and rating for the first [max] Discogs albums in a lane (2 calls each, paced by the shared Discogs gate). */
    private suspend fun enrichWithAlbumNotes(list: List<DiscoveryPick>, discogsToken: String, max: Int): List<DiscoveryPick> {
        if (discogsToken.isBlank()) return list
        val out = list.toMutableList()
        val idx = out.indices.filter { out[it].discogsMasterId > 0L && out[it].lane in setOf("Albums Worth Hearing", "Deep Cuts") }.take(max)
        for (i in idx) {
            val notes = runCatching { discogsClient.fetchAlbumNotes(discogsToken, out[i].discogsMasterId) }.getOrNull() ?: continue
            val extra = notes.asDetail()
            if (extra.isNotBlank()) out[i] = out[i].copy(editorialDetail = (out[i].editorialDetail + "\n" + extra).trim())
        }
        return out
    }

    /**
     * ListenBrainz collaborative-filtering recommendations (tracks that listeners with a similar history play),
     * resolved to names through the MetaBrainz metadata API. Only tracks you have never played are kept.
     */
    private suspend fun fetchCollaborativePicks(username: String, playedKeys: Set<String>, limit: Int = 20): List<DiscoveryPick> {
        val enc = URLEncoder.encode(username.trim(), "UTF-8").replace("+", "%20")
        val recReq = Request.Builder()
            .url("https://api.listenbrainz.org/1/cf/recommendation/user/$enc/recording?count=100")
            .header("User-Agent", AppMeta.USER_AGENT)
            .get().build()
        val recBody = runCatching {
            lbText(recReq)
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
            lbText(metaReq)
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
                    imageUrl = PickSleeves.sleeve(m),
                )
            )
        }
        return out
    }

    private suspend fun fetchCreatedForPicks(username: String, token: String): List<DiscoveryPick> {
        val out = mutableListOf<DiscoveryPick>()
        val url = "https://api.listenbrainz.org/1/user/$username/playlists/createdfor"
        val req = Request.Builder().url(url).apply {
            if (token.isNotBlank()) header("Authorization", "Token $token")
            header("User-Agent", AppMeta.USER_AGENT)
        }.get().build()

        val body = runCatching {
            lbText(req)
        }.getOrDefault("")
        if (body.isBlank()) return emptyList()

        val playlists = runCatching { JSONObject(body).optJSONArray("playlists") }.getOrNull() ?: return emptyList()
        val made = (0 until playlists.length()).mapNotNull { playlists.optJSONObject(it)?.optJSONObject("playlist") }
        for (pl in WeeklyLists.first(made) { it.optString("title") }) {
            val title = pl.optString("title", "ListenBrainz Playlist")
            val identifier = pl.optString("identifier", "")
            val mbid = identifier.substringAfterLast('/').trim()
            if (mbid.isBlank()) continue

            val plUrl = "https://api.listenbrainz.org/1/playlist/$mbid"
            val plReq = Request.Builder().url(plUrl).apply {
                if (token.isNotBlank()) header("Authorization", "Token $token")
                header("User-Agent", AppMeta.USER_AGENT)
            }.get().build()
            val plBody = runCatching {
                lbText(plReq)
            }.getOrDefault("")
            if (plBody.isBlank()) continue

            val tracks = runCatching {
                JSONObject(plBody).getJSONObject("playlist").optJSONArray("track")
            }.getOrNull() ?: continue

            val shortLabel = WeeklyLists.label(title)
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

    /** The radios that fit what is being played now. Local data only; quick enough to ask again after every few plays. */
    fun radioChoices(now: Long = System.currentTimeMillis() / 1000L): List<RadioChoice> {
        // Asked every minute while Discover is open. Plays lose weight by the day, so an hour-old answer to the same history is still right.
        val stamp = Triple(db.historyVersion.value, db.tagsVersion.get(), now / 3_600L)
        lastRadios?.let { (at, was) -> if (at == stamp) return was }
        return workOutRadios(now).also { lastRadios = stamp to it }
    }

    @Volatile private var lastRadios: Pair<Triple<Long, Long, Long>, List<RadioChoice>>? = null

    private fun workOutRadios(now: Long): List<RadioChoice> {
        var rows = db.queryMusicSince(now - 30L * 86_400L, 3_000)
        if (rows.size < 20) rows = db.queryMusicSince(0L, 500)
        val tags = db.getAllArtistTagsMap()
        val played = db.getArtistPlayCounts()
        val known = GenreDrift.explored(played) { tags[it]?.tags }
        return RadioChoices.pick(rows.map { it.normArtist to now - it.listenedAt }, { tags[it]?.tags.orEmpty() }, known)
    }

    /**
     * Tracks for one genre from ListenBrainz Radio: songs the listener has not heard come first, no more than two per artist, and
     * nothing by an artist known for another genre. When the radio is down or has nothing, other open sources fill the list.
     */
    suspend fun generateTagRadio(name: String, token: String, discogsToken: String = "", near: Boolean = true): List<DiscoveryPick> {
        if (token.isBlank() || name.isBlank()) return emptyList()
        val tag = DriftSuggestion.tagOf(name)
        val label = "From ${DriftSuggestion.display(tag)} radio"
        // A new genre starts with its best-known songs; one already played goes a step further out.
        var got = fetchLbRadioPrompt("tag:($tag)", label, "Genre Drift", if (near) "easy" else "medium", token, emptySet(), limit = 60, budgetMs = 25_000L, tapped = true)
        if (got.isEmpty()) got = fetchLbRadioPrompt("tag:($tag)", label, "Genre Drift", if (near) "medium" else "easy", token, emptySet(), limit = 60, budgetMs = 15_000L, tapped = true)
        val fitting = got.withoutGenreClash(tag, db.getAllArtistTagsMap())
        // Artists known for the genre fill the list; the rest only stand in when there are too few of them.
        val proven = kotlinx.coroutines.withTimeoutOrNull(6_000L) { provenFor(tag, fitting) } ?: fitting
        val heard = db.playedKeys().first
        val out = shapeRadio(proven, heard).let { if (it.size >= 8) it else shapeRadio(proven + fitting, heard) }
        android.util.Log.i("DiscoveryEngine", "tag radio '$tag': ${got.size} answered, ${out.size} shown")
        return out.ifEmpty { generateIndependentGenrePicks(tag, token, discogsToken) }
    }

    internal fun shapeRadio(tracks: List<DiscoveryPick>, heard: Set<String>, size: Int = 20): List<DiscoveryPick> {
        val per = HashMap<String, Int>()
        return tracks.distinctBy { TrackNormalizer.buildKey(it.artist, it.title) }.sortedBy { TrackNormalizer.buildKey(it.artist, it.title) in heard }
            .filter { per.merge(TrackNormalizer.normalizeArtist(it.artist), 1, Int::plus)!! <= 2 }.take(size)
    }

    private fun genreFromTags(tags: Map<String, ArtistTagsEntry>, artist: String): String =
        GenreVocab.fromTags(tags[ArtistNovelty.key(artist)]?.tags.orEmpty())

    /** Radio strays. A track by an artist known to belong to another genre must not sit under a [style] label. */
    private fun List<DiscoveryPick>.withoutGenreClash(style: String, tags: Map<String, ArtistTagsEntry>): List<DiscoveryPick> {
        val want = GenreVocab.fromTags(listOf(style.lowercase(java.util.Locale.US))).ifBlank { GenreVocab.infer(style) }
        return filterNot { ReasonCheck.clashes(want, genreFromTags(tags, it.artist)) }
    }

    /** A read from ListenBrainz in its own turn. Refused for haste, it waits as long as it is told and asks once more. */
    private suspend fun lbText(req: Request): String {
        for (attempt in 1..2) {
            ServiceGates.LISTENBRAINZ.await()
            var waitMs = 0L
            val text = executeCancellable(req) { r ->
                if (!r.isSuccessful) android.util.Log.w("DiscoveryEngine", "request answered HTTP ${r.code} for ${r.request.url.encodedPath.substringAfterLast('/')}")
                if (r.code == 429) waitMs = retryAfterMs(r)
                HttpLimits.textOrEmpty(r, 6_000_000L)
            }
            if (waitMs == 0L) return text
            delay(waitMs)
        }
        return ""
    }

    private fun retryAfterMs(r: Response): Long = ((r.header("X-RateLimit-Reset-In")?.toLongOrNull() ?: 3L) * 1_000L).coerceIn(1_000L, 8_000L)

    private suspend fun fetchLbRadioPrompt(
        prompt: String,
        reason: String,
        lane: String,
        mode: String,
        token: String,
        excludeKeys: Set<String>,
        limit: Int = 3,
        budgetMs: Long = RADIO_BUDGET_MS,
        tapped: Boolean = false,
    ): List<DiscoveryPick> {
        // Brackets inside a name end the prompt early and the whole request is refused.
        val kind = prompt.substringBefore(":(")
        val value = prompt.substringAfter(":(").removeSuffix(")").replace(Regex("[():]"), " ").replace(Regex("\\s+"), " ").trim()
        if (value.isBlank()) return emptyList()
        val sent = if (kind == "tag") DriftSuggestion.tagOf(value) else value
        val encoded = URLEncoder.encode("$kind:($sent)", "UTF-8")
        val url = "https://api.listenbrainz.org/1/explore/lb-radio?prompt=$encoded&mode=$mode"
        val req = Request.Builder().url(url)
            .header("Authorization", "Token $token")
            .header("User-Agent", AppMeta.USER_AGENT)
            .get().build()
        // Radio is built on ListenBrainz's side and can take many seconds; one slow prompt must not hold a lane open.
        val body = runCatching {
            val call: suspend () -> String = {
                var text = ""
                for (attempt in 1..2) {
                    ServiceGates.LISTENBRAINZ.await()
                    var waitMs = 0L
                    text = kotlinx.coroutines.withTimeoutOrNull(budgetMs) {
                        executeCancellable(req) { r ->
                            if (!r.isSuccessful) android.util.Log.w("DiscoveryEngine", "radio answered HTTP ${r.code} for $kind:($sent)")
                            // ListenBrainz says in how many seconds it will answer again.
                            if (r.code == 429) waitMs = retryAfterMs(r)
                            HttpLimits.textOrEmpty(r, 4_000_000L)
                        }
                    }.orEmpty()
                    if (waitMs == 0L) break
                    delay(waitMs)
                }
                text
            }
            // Someone who tapped a button does not stand in line behind a refresh.
            if (tapped) call() else radioPermits.withPermit { call() }
        }.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it; "" }
        if (body.isBlank()) return emptyList()

        val payload = runCatching { JSONObject(body).optJSONObject("payload")?.optJSONObject("jspf")?.optJSONObject("playlist") }.getOrNull()
            ?: return emptyList()
        val tracks = payload.optJSONArray("track") ?: return emptyList()
        val out = mutableListOf<DiscoveryPick>()
        for (i in 0 until tracks.length()) {
            if (out.size >= limit * 2) break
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
                    recordingMbid = item.opt("identifier").let { if (it is org.json.JSONArray) it.optString(0) else it?.toString().orEmpty() }
                        .takeIf { "/recording/" in it }?.trimEnd('/')?.substringAfterLast('/').orEmpty(),
                )
            )
        }
        return withSleeves(out, limit)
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
            lbText(req)
        }.getOrDefault("")
        if (body.isBlank()) return emptyList()
        val releases = runCatching { JSONObject(body).getJSONObject("payload").optJSONArray("releases") }.getOrNull()
            ?: return emptyList()
        val out = mutableListOf<DiscoveryPick>()
        for (i in 0 until minOf(releases.length(), 24)) {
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
                        reason = PickText.longDate(date).let { if (it.isBlank()) "New release" else "Released $it" },
                        entityType = "album",
                        year = date.take(4),
                        editorialDetail = "",
                    )
                )
            }
        }
        return out
    }

    // ---- Similar-artist sources (each returns closest-first names; SimilarArtistConsensus cross-references them) ----

    /** One radio at a time, its start spaced like every look-up: two side by side were refused on a phone (HTTP 429). */
    private val radioPermits = Semaphore(1)
    private val mbidStore get() = MbidStore.artists(context)
    private val musicMapCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<String>>>()

    private suspend fun lookupArtistMbid(name: String): String = ArtistIds.find(context, name)

    /** ListenBrainz "similar artists" (labs): derived from what real listeners play together. No account needed. Closest first. */
    private suspend fun similarFromListenBrainz(seed: String): List<SimilarHit> {
        val mbid = lookupArtistMbid(TrackNormalizer.primaryArtist(seed))
        if (mbid.isBlank()) return emptyList()
        askSimilar(listOf(mbid))
        return SIMILAR[mbid]?.second.orEmpty()
    }

    /** What was learned about a seed when its row was prepared. */
    private fun similarKnown(seed: String): List<SimilarHit> =
        (mbidStore.get(TrackNormalizer.normalizeArtist(TrackNormalizer.primaryArtist(seed))) as? MbidStore.Hit.Found)?.let { SIMILAR[it.id]?.second }.orEmpty()

    /** Asks about every seed in one request. Answers are kept for a day, so rows that start from the same artists share them. */
    private suspend fun askSimilar(mbids: List<String>) = SIMILAR_LOCK.withLock {
        val now = System.currentTimeMillis()
        val ask = mbids.filter { it.isNotBlank() && (SIMILAR[it]?.first ?: 0L) < now - 24L * 3_600_000L }.distinct()
        for (some in ask.chunked(15)) {
            val algo = "session_based_days_9000_session_300_contribution_5_threshold_15_limit_50_skip_30"
            val json = org.json.JSONArray().put(JSONObject().put("artist_mbids", org.json.JSONArray(some)).put("algorithm", algo)).toString()
            val req = Request.Builder().url("https://labs.api.listenbrainz.org/similar-artists/json").header("User-Agent", AppMeta.USER_AGENT)
                .post(json.toRequestBody("application/json".toMediaType())).build()
            ServiceGates.LISTENBRAINZ_LABS.await()
            val body = try { executeCancellable(req) { r -> HttpLimits.textOrEmpty(r, 4_000_000L) } } catch (e: IOException) { "" }
            SimilarHits.parse(body, some)?.forEach { (id, hits) -> SIMILAR[id] = now to hits }
        }
    }

    /**
     * Gets ready everything a row of similar artists needs, in two or three requests however many seeds there are: who is close to
     * them, and the genres of the ones the listener has not played, so an odd match is caught before it is shown.
     */
    private suspend fun prepareSimilar(seeds: List<String>, exclude: Set<String>) {
        // One request settles most of them. The few left are searched for one a second, and not for longer than the row can wait.
        val names = seeds.map { TrackNormalizer.primaryArtist(it) }.distinct()
        val known = ArtistIds.findTogether(context, names)
        val ids = java.util.concurrent.CopyOnWriteArrayList(known.values)
        kotlinx.coroutines.withTimeoutOrNull(IDS_BUDGET_MS) { for (s in names) if (s !in known) lookupArtistMbid(s).takeIf { it.isNotBlank() }?.let(ids::add) }
        askSimilar(ids)
        val fresh = ids.flatMap { id -> SIMILAR[id]?.second.orEmpty().filter { ArtistNovelty.key(it.name) !in exclude }.take(SIMILAR_LOOK) }
        mbidStore.putAll(fresh.filter { ArtistFiles.isId(it.mbid) }.associate { ArtistNovelty.key(it.name) to it.mbid })
        learnGenres(fresh)
    }

    /** Genres for artists the phone knows nothing about yet, a hundred to a request. */
    private suspend fun learnGenres(hits: List<SimilarHit>) {
        val known = db.getAllArtistTagsMap()
        val need = hits.filter { ArtistFiles.isId(it.mbid) && ArtistNovelty.key(it.name) !in known }.distinctBy { it.mbid }
        for (some in need.chunked(100)) {
            val url = "https://api.listenbrainz.org/1/metadata/artist/?inc=artist%20tag&artist_mbids=" + some.joinToString(",") { it.mbid }
            ServiceGates.LISTENBRAINZ.await()
            val body = try { executeCancellable(Request.Builder().url(url).header("User-Agent", AppMeta.USER_AGENT).knownToListenBrainz(context).get().build()) { r -> HttpLimits.textOrEmpty(r, 4_000_000L) } } catch (e: IOException) { "" }
            val files = ArtistFiles.artists(body).associateBy { it.mbid }
            if (files.isEmpty()) return
            val now = System.currentTimeMillis() / 1000L
            db.addArtistGenres(some.mapNotNull { h -> files[h.mbid]?.let { f -> ArtistTagsEntry(ArtistNovelty.key(h.name), h.name, f.genres, f.genres.take(5), null, null, "", now) } })
        }
    }

    /** What ListenBrainz has on these recordings: credits, genres and the record each is on. Fifty to a request, each asked once. Null when nobody answered. */
    private suspend fun recordingFiles(tracks: List<DiscoveryPick>): Map<String, JSONObject>? {
        val ids = tracks.map { it.recordingMbid }.filter { ArtistFiles.isId(it) }.distinct()
        val out = HashMap<String, JSONObject>()
        for (id in ids) RECORDINGS.get(id)?.let { out[id] = it }
        for (some in ids.filter { it !in out }.chunked(50)) {
            val json = JSONObject().put("recording_mbids", org.json.JSONArray(some)).put("inc", "artist tag release").toString()
            val req = Request.Builder().url("https://api.listenbrainz.org/1/metadata/recording/").header("User-Agent", AppMeta.USER_AGENT).knownToListenBrainz(context)
                .post(json.toRequestBody("application/json".toMediaType())).build()
            ServiceGates.LISTENBRAINZ.await()
            val o = runCatching { JSONObject(executeCancellable(req) { r -> HttpLimits.textOrEmpty(r, 4_000_000L) }) }
                .getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it; return null }
            for (k in o.keys()) o.optJSONObject(k)?.let { out[k] = it; RECORDINGS.put(k, it) }
        }
        return out
    }

    /**
     * Tracks with the sleeve and the genre that belong to them, settled before they are shown. A recording whose record has no sleeve is
     * mostly a bootleg or a stray upload: it goes last, and out when there are enough others.
     */
    private suspend fun withSleeves(tracks: List<DiscoveryPick>, want: Int): List<DiscoveryPick> {
        val files = recordingFiles(tracks) ?: return tracks.take(want)
        return PickSleeves.settle(tracks, files).take(want)
    }

    /**
     * Radio tracks by artists who are really known for [genre]. A radio for a small genre fills up with passers-by: one guest spot
     * is enough for a tag. When nobody answers the question, the tracks are returned as they came.
     */
    private suspend fun provenFor(genre: String, tracks: List<DiscoveryPick>): List<DiscoveryPick> {
        val files = recordingFiles(tracks) ?: return tracks
        if (files.isEmpty()) return tracks
        return tracks.filter { p -> GenreDrift.belongs(genre, ArtistFiles.fromRecording(files[p.recordingMbid], p.artist)?.genres.orEmpty()) }
    }

    /**
     * Music Map has no API, so this reads its public page politely: generic app User-Agent, one request every 3 s,
     * 30-day cache, and the whole source can be switched off in Settings (use_music_map). It reads names only.
     */
    private suspend fun similarFromMusicMap(seed: String): List<String> {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        if (!SourcePolicy.allowed("Music Map") || !prefs.getBoolean("use_music_map", false)) return emptyList()
        val key = TrackNormalizer.normalizeArtist(seed)
        val now = System.currentTimeMillis()
        musicMapCache[key]?.let { (at, names) -> if (now - at < 30L * 86_400_000L) return names }
        MUSIC_MAP_GATE.await()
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
        exclude: Set<String>,
        limit: Int = 6,
        /** The whole row was prepared together, so nothing more is asked for one seed. */
        prepared: Boolean = false,
    ): List<ConsensusArtist> {
        val primary = TrackNormalizer.primaryArtist(seed)
        val cands = mutableListOf<SimilarCandidate>()
        fun add(source: String, names: List<String>) =
            names.forEachIndexed { i, n -> cands.add(SimilarCandidate(n, source, i, names.size)) }
        // The four sources are independent, so ask them at the same time; results are added in a fixed order.
        kotlinx.coroutines.coroutineScope {
            // Artists already played are taken out first and the closest of the rest kept. The other way round, a long history leaves nothing.
            val lb = async { runCatching { if (!prepared) prepareSimilar(listOf(primary), exclude); if (prepared) similarKnown(primary) else similarFromListenBrainz(primary) }.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it; emptyList() }
                .filter { ArtistNovelty.key(it.name) !in exclude }.take(SIMILAR_LOOK).map { it.name } }
            val mm = async { if (SourcePolicy.allowed("Music Map")) runCatching { similarFromMusicMap(primary) }.getOrDefault(emptyList()) else emptyList() }
            val dz = async { if (SourcePolicy.allowed("Deezer")) runCatching { fetchDeezerRelatedArtists(primary, limit = 8).map { it.artist } }.getOrDefault(emptyList()) else emptyList() }
            add("ListenBrainz", lb.await())
            add("Music Map", mm.await())
            add("Deezer", dz.await())
        }
        val tags = runCatching { db.getAllArtistTagsMap() }.getOrDefault(emptyMap())
        fun tagsOf(name: String) = tags[ArtistNovelty.key(name)]?.tags.orEmpty()
        return SimilarArtistConsensus.merge(cands, seed, exclude)
            .filterNot { ReasonCheck.unrelated(tagsOf(primary), tagsOf(it.name)) }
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
        val mbid = lookupArtistMbid(seedArtist) // cached, so a seed already looked up for ListenBrainz costs no second search
        if (mbid.isBlank()) return emptyList()

        MB_GATE.await() // MusicBrainz: 1 request per second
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
        if (!SourcePolicy.storeSearchAllowed) return emptyList()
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

    /**
     * Fast path for a new calendar day: only today's history lane (one feed call, no Discogs), so yesterday's
     * birthdays are replaced at once while the full refresh runs.
     */
    suspend fun generateTodayHistoryPicks(): List<DiscoveryPick> {
        val now = System.currentTimeMillis() / 1000L
        val rows = db.queryMusicSince(now - 30L * 86_400L, limit = 5_000)
        val trends = TrendsCalculator.compute(
            rows, db.getAllArtistTagsMap(), db.getUserPillars(),
        ) { tags -> tagEngine.findEnaoCoord(tags) }
        val emptySeed = SeedTasteProfile(emptyList(), emptySet(), emptyList(), emptyList(), 0, 0, 0)
        val dismissed = db.getDismissedPickKeys()
        return fetchOrBuildMusicHistoryPicks(emptySeed, trends, "")
            .filter { TrackNormalizer.buildKey(it.artist, it.title) !in dismissed }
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

        // Albums from your own history that came out on this day. Local data only, never cached: it follows your listening.
        val personal = runCatching { personalReleaseEvents(mmDd, curYear, nowSec) }.getOrDefault(emptyList())

        val cached = db.getMusicHistoryEvents(mmDd)
        // Entries saved under older rules (other prefixes, curated milestones, old labels) are rebuilt, never shown.
        val cacheUsable = cached.isNotEmpty() &&
            cached.all { HistoryKinds.isCurrent(it.cacheKey) } &&
            (nowSec - cached.maxOf { it.updatedAt }) < 24L * 3600L
        if (cacheUsable) {
            return mixTodayHistory(personal + cached).map { it.toPick() }
        }

        val events = mutableListOf<MusicHistoryEvent>()
        // The user's own listening decides the order: top 10 first, then the top 100, then genres.
        val taste = runCatching {
            val tags = db.getAllArtistTagsMap()
            DailyTaste.build(db.getArtistTasteStats(nowSec)) { tags[it]?.tags.orEmpty() }
        }.getOrDefault(DailyTasteProfile.EMPTY)
        val top10 = taste.topArtists.take(10).map { it.normArtist }.toSet()
        val plays100 = taste.topArtists.associate { it.normArtist to it.plays }
        val artistNamesLower = (seedProfile.entries.map { it.normArtist } +
            trends.topArtists.map { TrackNormalizer.normalizeArtist(it.name) } + plays100.keys).toSet()
        val genreHints = (trends.genres.map { it.name.lowercase(java.util.Locale.US) } +
            trends.styles.map { it.name.lowercase(java.util.Locale.US) } +
            seedProfile.topGenres.map { it.lowercase(java.util.Locale.US) } +
            taste.topGenres.map { it.lowercase(java.util.Locale.US) } + taste.topStyles).toSet()

        // Both day lists are fetched at the same time (Wikipedia: concerts, releases, anecdotes, births and deaths; the music-only
        // day list: every entry is music, so it fills the days Wikipedia leaves empty of music events).
        val (wikiBody, otdEvents) = kotlinx.coroutines.coroutineScope {
            val wiki = async {
                runCatching {
                    val req = Request.Builder().url("https://en.wikipedia.org/api/rest_v1/feed/onthisday/all/$mm/$dd")
                        .header("User-Agent", AppMeta.USER_AGENT).get().build()
                    executeCancellable(req) { r -> HttpLimits.textOrEmpty(r) }
                }.getOrDefault("")
            }
            val otd = async {
                runCatching {
                    val req = Request.Builder().url(OnThisDayMusic.url(mm, dd)).header("User-Agent", AppMeta.USER_AGENT).get().build()
                    val html = executeCancellable(req) { r -> HttpLimits.textOrEmpty(r) }
                    if (html.isBlank()) emptyList() else OnThisDayMusic.parse(html, mm, dd, curYear, nowSec, limit = 8)
                }.getOrDefault(emptyList())
            }
            wiki.await() to otd.await()
        }
        if (wikiBody.isNotBlank()) {
            events.addAll(filterWikipediaOnThisDayMusicJson(wikiBody, mmDd, artistNamesLower, genreHints, nowSec, curYear = curYear, limit = 10, topArtists = top10, userPlays = plays100))
        }

        // Nothing here is made up to fill the lane: entries not tied to today's date (curated "milestones", release years
        // without a day) are never shown under Today in Music History. A quiet day is a short lane.

        // Music-site events lead (they are music by construction); Wikipedia events and people follow.
        val dedupedRaw = (otdEvents + events).distinctBy { "${it.artist.lowercase(java.util.Locale.US)}|${it.title.lowercase(java.util.Locale.US)}" }.take(16)
        // If one day list failed, the entries are kept for about an hour, not a day, so the next refresh tries the missing one again.
        val bothSources = wikiBody.isNotBlank() && otdEvents.isNotEmpty()
        val deduped = if (bothSources) dedupedRaw else dedupedRaw.map { it.copy(updatedAt = nowSec - 23L * 3_600L) }
        if (deduped.isNotEmpty()) {
            db.replaceMusicHistoryEvents(mmDd, deduped)
        }
        val shown = mixTodayHistory(personal + deduped)
        // A musician with no genre yet gets one from their public tags. This runs in the background (one lookup a second, at most 8, one
        // run at a time) and updates only those saved rows, so the lane appears at once and genres show from the next draw.
        val savedKeys = deduped.map { it.cacheKey }.toSet()
        val missing = shown.filter { it.genre.isBlank() && it.cacheKey in savedKeys && (it.cacheKey.contains("births_") || it.cacheKey.contains("deaths_")) }.take(8)
        if (missing.isNotEmpty() && GENRE_JOB_RUNNING.compareAndSet(false, true)) {
            BG_SCOPE.launch {
                try {
                    for (ev in missing) {
                        val g = runCatching { musicBrainzGenre(HistoryKinds.personName(ev.artist)) }.getOrDefault("")
                        if (g.isNotBlank()) runCatching { db.updateMusicHistoryGenre(mmDd, ev.cacheKey, g) }
                    }
                } finally { GENRE_JOB_RUNNING.set(false) }
            }
        }
        return mixTodayHistory(personal + deduped).map { it.toPick() }
    }

    /** One universal genre for a musician, from their public tags. Blank when nothing matches with confidence. */
    private suspend fun musicBrainzGenre(name: String): String {
        if (name.isBlank()) return ""
        MB_GATE.await()
        val req = Request.Builder()
            .url("https://musicbrainz.org/ws/2/artist/?query=" + java.net.URLEncoder.encode("artist:\"$name\"", "UTF-8") + "&limit=1&fmt=json")
            .header("User-Agent", AppMeta.USER_AGENT).get().build()
        val body = executeCancellable(req) { r -> HttpLimits.textOrEmpty(r) }
        val top = JSONObject(body).optJSONArray("artists")?.optJSONObject(0) ?: return ""
        if (top.optInt("score", 0) < 95 || !top.optString("name").equals(name, ignoreCase = true)) return ""
        val tags = top.optJSONArray("tags") ?: return ""
        val names = (0 until tags.length()).mapNotNull { tags.optJSONObject(it) }.sortedByDescending { it.optInt("count", 0) }.map { it.optString("name") }
        return GenreVocab.fromTags(names)
    }

    /** "Released on this day" entries from the user's own albums (release dates come from earlier cover lookups). */
    private fun personalReleaseEvents(mmDd: String, curYear: Int, nowSec: Long): List<MusicHistoryEvent> {
        val releasesOn = db.getAlbumReleasesOn(mmDd)
        if (releasesOn.isEmpty()) return emptyList()
        // One SQL GROUP BY over the whole library (no row cap), merged by normalised album title.
        val played = db.getAlbumPlayCounts()
            .groupBy { "${it.normArtist}|${TrackNormalizer.normalizeTitle(it.album)}" }
            .values.map { rows -> Triple(rows.first().artist, rows.first().album, rows.sumOf { it.plays }) }
        val keyOf = { artist: String, album: String -> ArtworkRepository.albumCacheKey(artist, album) }
        return PersonalReleases.match(played, releasesOn, keyOf, curYear, limit = 2)
            .map { PersonalReleases.toEvent(it, mmDd, nowSec) }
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
        private const val ARTISTS_SHOWN_KEY = "artists_shown_v1"
        /** Similar artists by seed id, with the time they were asked for. Small: names and ids of at most a few dozen seeds a day. */
        private val SIMILAR = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<SimilarHit>>>()
        private val SIMILAR_LOCK = kotlinx.coroutines.sync.Mutex()
        /** How many of a seed's unheard neighbours are looked at. */
        private const val SIMILAR_LOOK = 30
        private const val IDS_BUDGET_MS = 6_000L
        private val RECORDINGS = android.util.LruCache<String, JSONObject>(400)
        /** Lanes of a full refresh that may run at the same time. */
        const val LANE_CONCURRENCY = 6
        /** All searches of one refresh end by then; the refresh itself gives up at 75 s. */
        const val LANES_MS = 45_000L
        const val NOTES_BUDGET_MS = 6_000L
        const val RADIO_BUDGET_MS = 15_000L

        /** Process-wide pacing, so concurrent lanes still respect each service's limit. */
        val MB_GATE = ServiceGates.MUSICBRAINZ

        /** For work that must outlive one refresh (saving genres found after the lane is drawn). */
        private val BG_SCOPE = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
        private val GENRE_JOB_RUNNING = java.util.concurrent.atomic.AtomicBoolean(false)
        val MUSIC_MAP_GATE = ServiceGates.MUSIC_MAP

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

        /** The kinds of tie that mean two artists made music together. */
        private val WORKED_TOGETHER = mapOf(
            "member of band" to "Shared a band with", "collaboration" to "Made records with", "supporting musician" to "Played with",
            "instrumental supporting musician" to "Played with", "vocal supporting musician" to "Sang with", "subgroup" to "Shared a band with",
        )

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
                val together = WORKED_TOGETHER[type.lowercase(java.util.Locale.US)] ?: continue // married, parent, named after: no reason to listen
                out.add(
                    DiscoveryPick(
                        artist = name,
                        title = name,
                        album = "",
                        lane = "Recommended Artists",
                        reason = "$together $seedArtist",
                        entityType = "artist",
                        editorialDetail = "$together $seedArtist.",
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
                        reason = PickText.longDate(relDate).let { if (it.isBlank()) "New release" else "Released $it" },
                        entityType = "album",
                        imageUrl = cover,
                        year = yr.toString(),
                        genres = gList,
                        styles = sList,
                        editorialDetail = "",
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
            /** Normalised names of the user's very top artists (matched first) and plays per normalised artist for the top 100. */
            topArtists: Set<String> = emptySet(),
            userPlays: Map<String, Int> = emptyMap(),
        ): List<MusicHistoryEvent> = runCatching {
            val root = JSONObject(json)
            val buckets = listOf("events" to "Event", "selected" to "Event", "births" to "Birthday", "deaths" to "Memorial")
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
                    val isMusic = if (isPersonBucket) MusicRelevance.isMusicPerson(pageDesc, text) else MusicRelevance.isMusicEvent(text, pageDesc, pageTitle)
                    if (!isMusic) continue
                    // Famous for something else first ("American actor and singer"): not a music-history entry.
                    if (isPersonBucket && MusicRelevance.isLowSignalPerson(pageDesc)) continue
                    val matchedArtist = artistNamesLower.any { a ->
                        a.length >= 4 && Regex("\\b${Regex.escape(a)}\\b").containsMatchIn(combined)
                    }
                    // Your own artist: the page itself is one of the user's top 100 (exact name, not a mention in the text).
                    val pageNorm = TrackNormalizer.normalizeArtist(pageTitle)
                    val myPlays = if (isPersonBucket) userPlays[pageNorm] ?: 0 else 0
                    val mine = myPlays > 0
                    val matchedTop = mine && pageNorm in topArtists
                    val matchedGenre = genreHintsLower.any { g ->
                        g.length >= 4 && Regex("\\b${Regex.escape(g)}\\b").containsMatchIn(combined)
                    }
                    val isConcertOrMilestone = MusicRelevance.has(combined, "concert", "festival", "album", "released", "grammy", "award", "recorded", "tour")
                    val yearsAgo = if (yr > 1900 && curYear > yr) curYear - yr else 0
                    // Only round numbers earn an anniversary bonus: 25, 50, 75... most, then 10s, then 5s within a century.
                    val anniversaryBonus = when {
                        yearsAgo <= 0 -> 0
                        yearsAgo % 25 == 0 -> 8
                        yearsAgo % 10 == 0 -> 5
                        yearsAgo % 5 == 0 && yearsAgo <= 100 -> 3
                        else -> 0
                    }
                    val isRelease = !isPersonBucket && yearsAgo > 0 && MusicRelevance.has(combined, "album", "albums", "released", "lp", "single")
                    val isPerformance = !isPersonBucket && MusicRelevance.has(combined, "concert", "festival", "live aid", "woodstock", "tour")
                    // Restrict Today in Music History to artist milestones (births/deaths), album releases, and concerts.
                    if (!isPersonBucket && !isRelease && !isPerformance) continue
                    val eventLabel = when {
                        isPerformance -> "Live Concert"
                        isRelease -> "Released ${PickText.yearsAgoText(yearsAgo)}"
                        else -> tagLabel
                    }
                    // Rank: your own artists first (births, deaths, releases), then performances and other events, then the rest.
                    val tier = when {
                        matchedTop -> 130
                        mine -> 120
                        matchedArtist -> 100
                        isPersonBucket -> if (matchedGenre) 20 else 0
                        isPerformance -> if (matchedGenre) 80 else 70
                        else -> if (matchedGenre) 60 else 50
                    }
                    val notability = (if (thumb.isNotBlank()) 2 else 0) + (if (pageDesc.length > 40) 1 else 0)
                    val score = tier + (if (isConcertOrMilestone) 5 else 0) + anniversaryBonus + notability
                    val prefix = if (yr > 0) "$yr \u2022 $eventLabel" else eventLabel
                    val mineNote = if (mine) " You've played ${pageTitle.take(60)} ${if (myPlays == 1) "1 time" else "$myPlays times"}." else ""
                    // Never cut mid-sentence or add an ellipsis: an entry too long for one line of text is skipped.
                    val body = if (text.length <= 400) text else TextFix.completeSentences(text, 400)
                    if (body.isBlank()) continue
                    candidates.add(
                        Triple(score, MusicHistoryEvent(
                            eventDate = mmDd,
                            cacheKey = "${HistoryKinds.CURRENT_PREFIX}${key}_$yr|${pageTitle.take(28)}" + if (mine) HistoryKinds.MINE_SUFFIX else "",
                            title = pageTitle.take(60),
                            subtitle = "$prefix: $body$mineNote",
                            entityType = "history",
                            artist = pageTitle.take(60),
                            album = "",
                            year = yr,
                            imageUrl = thumb,
                            sourceLabel = prefix,
                            updatedAt = nowSec,
                            genre = GenreVocab.infer(pageDesc, text, yr),
                        ), key)
                    )
                }
            }
            val ranked = candidates.sortedByDescending { it.first }.distinctBy { it.second.title.lowercase(java.util.Locale.US) }
            HistoryMix.select(
                ranked,
                isPerson = { (it.third == "births" || it.third == "deaths") && !HistoryKinds.isMine(it.second.cacheKey) },
                bucketOf = { if (HistoryKinds.isMine(it.second.cacheKey)) "mine" else it.third },
                limit = limit, maxPeople = 3,
            )
                .map { it.second }
        }.getOrDefault(emptyList())

        data class StreamerOption(
            val label: String,
            val packageName: String?,
            val accentColor: Int,
            val isInstalled: Boolean = true,
        )

        /** Asking Android about each app takes a moment, and every Play tap needs the answer. Installed apps rarely change. */
        @Volatile private var streamers: Pair<Long, List<StreamerOption>>? = null

        fun getInstalledStreamers(context: Context): List<StreamerOption> {
            val now = android.os.SystemClock.elapsedRealtime()
            streamers?.let { (at, list) -> if (now - at < 60_000L) return list }
            return readInstalledStreamers(context).also { streamers = now to it }
        }

        private fun readInstalledStreamers(context: Context): List<StreamerOption> {
            val pm = context.packageManager
            fun isInstalled(pkg: String): Boolean = runCatching {
                pm.getApplicationInfo(pkg, 0).enabled // an app that is switched off opens nothing
            }.getOrDefault(false)

            val out = mutableListOf<StreamerOption>()
            fun each(colour: Int, vararg apps: Pair<String, String>) = apps.filter { isInstalled(it.first) }.forEach { (pkg, label) -> out.add(StreamerOption(label, pkg, colour)) }
            each(0xFF1DB954.toInt(), "com.spotify.music" to "Spotify", "com.spotify.lite" to "Spotify (Lite)")
            each(0xFFFF2D2D.toInt(), "com.google.android.apps.youtube.music" to "YouTube Music", "app.morphe.android.apps.youtube.music" to "YouTube Music (Morphe)", "app.revanced.android.apps.youtube.music" to "YouTube Music (ReVanced)")
            each(0xFFFF0000.toInt(), "com.google.android.youtube" to "YouTube", "app.morphe.android.youtube" to "YouTube (Morphe)", "app.revanced.android.youtube" to "YouTube (ReVanced)")
            each(0xFFFA243C.toInt(), "com.apple.android.music" to "Apple Music")
            each(0xFF00FFFF.toInt(), "com.aspiro.tidal" to "Tidal")
            each(0xFF1DA0C3.toInt(), "com.bandcamp.android" to "Bandcamp")
            out.add(StreamerOption("Web search", null, 0xFF5B9BD5.toInt()))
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

            if (packageName != null && packageName.contains("android.youtube") && !packageName.contains("music")) {
                val intent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.youtube.com/results?search_query=$encodedQuery"),
                ).apply {
                    setPackage(packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) return true
            }

            if (packageName != null && packageName == "com.apple.android.music") {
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
                    Uri.parse("https://tidal.com/search?q=$encodedQuery"),
                ).apply {
                    setPackage(packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) return true
            }

            if (packageName != null && packageName == "com.bandcamp.android") {
                // Bandcamp Android (3.3.x) handles MEDIA_PLAY_FROM_SEARCH and ACTION_SEARCH, not bandcamp.com/search App Links.
                val mediaSearch = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                    setPackage(packageName)
                    putExtra(android.app.SearchManager.QUERY, query)
                    putExtra(
                        MediaStore.EXTRA_MEDIA_FOCUS,
                        when {
                            isArtistOnly -> MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE
                            isAlbumOnly -> MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE
                            else -> MediaStore.Audio.Media.ENTRY_CONTENT_TYPE
                        },
                    )
                    if (artist.isNotBlank()) putExtra(MediaStore.EXTRA_MEDIA_ARTIST, artist)
                    if (!isArtistOnly && !isAlbumOnly && title.isNotBlank()) putExtra(MediaStore.EXTRA_MEDIA_TITLE, title)
                    if (album.isNotBlank()) putExtra(MediaStore.EXTRA_MEDIA_ALBUM, album)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (runCatching { context.startActivity(mediaSearch); true }.getOrDefault(false)) return true
                val searchIntent = Intent(Intent.ACTION_SEARCH).apply {
                    setPackage(packageName)
                    putExtra(android.app.SearchManager.QUERY, query)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (runCatching { context.startActivity(searchIntent); true }.getOrDefault(false)) return true
            }

            if (packageName != null && LocalPlayers.isLocal(packageName)) {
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

            // The caller says that it did not open and offers the other places. Never another service in its stead.
            return false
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
