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
import okhttp3.Request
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

class DiscoveryEngine(
    private val context: Context,
    private val db: DynamoDbHelper,
    private val lastFmClient: LastFmClient = LastFmClient(),
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build(),
) {

    suspend fun generatePicks(
        lbUsername: String,
        lbToken: String,
        lastFmApiKey: String,
    ): List<DiscoveryPick> {
        val picks = mutableListOf<DiscoveryPick>()
        val seenKeys = mutableSetOf<String>()
        val now = System.currentTimeMillis() / 1000L
        val sixtyDaysAgo = now - 60L * 24L * 3600L

        fun addIfNew(pick: DiscoveryPick) {
            val k = TrackNormalizer.buildKey(pick.artist, pick.title)
            if (k !in seenKeys && pick.artist.isNotBlank() && pick.title.isNotBlank()) {
                seenKeys.add(k)
                picks.add(pick)
            }
        }

        // 0. Compute 30d Trends once so every recommendation maps back to an explicit listening trend
        val thirtyDaysAgo = now - 30L * 24L * 3600L
        val recentRows = db.queryHistorySince(thirtyDaysAgo, limit = 5_000)
        val trends30d = TrendsCalculator.compute(recentRows, db.getAllArtistTagsMap(), db.getUserPillars())
        val topPillarHint = trends30d.pillars.firstOrNull()?.let { "${it.name} (${it.percent}%)" }
        val recentPlayedKeys = recentRows.map { "${it.normArtist}|${it.normTitle}" }.toHashSet()

        // 1. Local Rediscover (high historical plays, untouched for 90+ days)
        val ninetyDaysAgo = now - 90L * 24L * 3600L
        val allHistory = db.queryHistorySince(0L, limit = 30_000)
        val byTrack = allHistory.groupBy { "${it.normArtist}|${it.normTitle}" }
        byTrack.values
            .filter { list -> list.size >= 3 && list.maxOf { it.listenedAt } < ninetyDaysAgo }
            .sortedByDescending { it.size }
            .take(6)
            .forEach { list ->
                val sample = list.first()
                addIfNew(
                    DiscoveryPick(
                        artist = sample.artist,
                        title = sample.title,
                        album = sample.album,
                        lane = "Rediscover",
                        reason = "Played ${list.size}x before - untouched 90+ days",
                        recordingMbid = sample.recordingMbid,
                        spotifyUri = sample.spotifyUri,
                    )
                )
            }

        // 2. TuneIn Radio Catch-List (heard on TuneIn, not played in Poweramp/YTM/Spotify)
        val nonRadioPlayed = allHistory
            .filter { !it.source.contains("TuneIn", ignoreCase = true) }
            .map { "${it.normArtist}|${it.normTitle}" }
            .toHashSet()
        allHistory
            .filter { it.source.contains("TuneIn", ignoreCase = true) }
            .filter { "${it.normArtist}|${it.normTitle}" !in nonRadioPlayed }
            .take(6)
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

        // 3. ListenBrainz Weekly Exploration / Jams (`createdfor` + JSPF fetch)
        if (lbUsername.isNotBlank()) {
            fetchCreatedForPicks(lbUsername, lbToken).forEach { addIfNew(it) }
        }

        // 4. Lateral Neighbors (Surging 30d top artists -> moderate-similarity Last.fm neighbors 0.20..0.68)
        if (lastFmApiKey.isNotBlank()) {
            val recentTopArtists = recentRows
                .groupBy { it.normArtist }
                .entries
                .sortedByDescending { it.value.size }
                .take(3)
                .map { it.value.first().artist }

            for (seedArtist in recentTopArtists) {
                val similars = lastFmClient.getSimilarArtists(lastFmApiKey, TrackNormalizer.primaryArtist(seedArtist), limit = 15)
                val lateralArtists = similars
                    .filter { it.matchScore in 0.20..0.68 }
                    .take(2)
                for (sim in lateralArtists) {
                    delay(250L)
                    val topTracks = lastFmClient.getArtistTopTracks(lastFmApiKey, sim.name, limit = 6)
                    val pickTrack = topTracks.firstOrNull { TrackNormalizer.buildKey(it.artist, it.title) !in recentPlayedKeys }
                    if (pickTrack != null) {
                        addIfNew(
                            DiscoveryPick(
                                artist = pickTrack.artist,
                                title = pickTrack.title,
                                album = "",
                                lane = "Lateral",
                                reason = buildString {
                                    if (!topPillarHint.isNullOrBlank()) append("Trend: $topPillarHint • ")
                                    append("Adjacent to $seedArtist (${(sim.matchScore * 100).toInt()}%)")
                                },
                                recordingMbid = pickTrack.mbid,
                            )
                        )
                    } else {
                        // Fallback: use LB Radio prompt for that lateral neighbor if LB token present
                        if (lbToken.isNotBlank()) {
                            fetchLbRadioArtist(sim.name, seedArtist, lbToken)?.let { addIfNew(it) }
                        }
                    }
                }
            }
        } else if (lbUsername.isNotBlank() && lbToken.isNotBlank()) {
            // Free Lateral path: seed LB Radio across top 30d artists + Fresh Releases
            val topSeeds = recentRows
                .groupBy { it.normArtist }
                .entries.sortedByDescending { it.value.size }
                .take(2)
                .mapNotNull { it.value.firstOrNull()?.artist }
            for (seedArtist in topSeeds) {
                delay(350L)
                fetchLbRadioArtist(seedArtist, topPillarHint ?: seedArtist, lbToken)?.let { addIfNew(it) }
            }
            fetchFreshReleasesPicks(lbUsername, lbToken).forEach { addIfNew(it) }
        }

        val (verifiedPicks, _) = DynamoQaGate.verifyRecommendations(picks, recentPlayedKeys)
        return verifiedPicks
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
                            lane = "For You",
                            reason = shortLabel,
                            recordingMbid = recMbid,
                        )
                    )
                }
            }
        }
        return out
    }

    private suspend fun fetchLbRadioArtist(artistName: String, seedLabel: String, token: String): DiscoveryPick? {
        val encoded = URLEncoder.encode("artist:(${TrackNormalizer.primaryArtist(artistName)})", "UTF-8")
        val url = "https://api.listenbrainz.org/1/explore/lb-radio?prompt=$encoded&mode=medium"
        val req = Request.Builder().url(url)
            .header("Authorization", "Token $token")
            .header("User-Agent", "DynamoScrobble/3.0")
            .get().build()
        val body = runCatching {
            executeCancellable(req) { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
        }.getOrDefault("")
        if (body.isBlank()) return null

        val payload = runCatching { JSONObject(body).optJSONObject("payload")?.optJSONObject("jspf")?.optJSONObject("playlist") }.getOrNull()
            ?: return null
        val tracks = payload.optJSONArray("track") ?: return null
        val first = tracks.optJSONObject(0) ?: return null
        val a = first.optString("creator", "").trim()
        val t = first.optString("title", "").trim()
        if (a.isBlank() || t.isBlank()) return null
        return DiscoveryPick(
            artist = a,
            title = t,
            album = first.optString("album", "").trim(),
            lane = "Lateral",
            reason = "LB Radio from $seedLabel",
        )
    }

    private suspend fun fetchFreshReleasesPicks(username: String, token: String): List<DiscoveryPick> {
        val url = "https://api.listenbrainz.org/1/user/$username/fresh_releases"
        val req = Request.Builder().url(url).apply {
            if (token.isNotBlank()) header("Authorization", "Token $token")
            header("User-Agent", "DynamoScrobble/3.1")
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
                        lane = "For You",
                        reason = "Fresh Release ($date)",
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
        fun openInDefaultStreamer(
            context: Context,
            artist: String,
            title: String,
            album: String = "",
            spotifyUri: String = "",
        ): Boolean {
            if (spotifyUri.startsWith("spotify:track:")) {
                val direct = Intent(Intent.ACTION_VIEW, Uri.parse(spotifyUri))
                if (direct.resolveActivity(context.packageManager) != null) {
                    runCatching { context.startActivity(direct); return true }
                }
            }
            val query = listOf(artist, title).filter { it.isNotBlank() }.joinToString(" ")
            val searchIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                putExtra(android.app.SearchManager.QUERY, query)
                putExtra(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Media.ENTRY_CONTENT_TYPE)
                putExtra(MediaStore.EXTRA_MEDIA_ARTIST, artist)
                putExtra(MediaStore.EXTRA_MEDIA_TITLE, title)
                if (album.isNotBlank()) putExtra(MediaStore.EXTRA_MEDIA_ALBUM, album)
            }
            if (searchIntent.resolveActivity(context.packageManager) != null) {
                val chooser = Intent.createChooser(searchIntent, "Open \"$title\" in music app")
                if (runCatching { context.startActivity(chooser); true }.getOrDefault(false)) return true
            }

            val webUrl = if (spotifyUri.startsWith("spotify:track:")) {
                "https://open.spotify.com/track/${spotifyUri.removePrefix("spotify:track:")}"
            } else {
                "https://music.youtube.com/search?q=${URLEncoder.encode(query, "UTF-8")}"
            }
            return runCatching {
                context.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW, Uri.parse(webUrl)), "Open in streamer"))
                true
            }.getOrElse {
                Toast.makeText(context, "No music app found", Toast.LENGTH_SHORT).show()
                false
            }
        }

        fun openInYouTubeMusic(context: Context, artist: String, title: String) {
            val q = URLEncoder.encode("$artist $title", "UTF-8")
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://music.youtube.com/search?q=$q"))
            runCatching { context.startActivity(intent) }.onFailure {
                Toast.makeText(context, "Could not open YouTube Music", Toast.LENGTH_SHORT).show()
            }
        }

        fun hasLocalAudioMatch(context: Context, artist: String, title: String): Uri? {
            val normA = TrackNormalizer.normalizeArtist(artist)
            val normT = TrackNormalizer.normalizeTitle(title)
            val proj = arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.TITLE)
            val sel = "${MediaStore.Audio.Media.TITLE} LIKE ?"
            val args = arrayOf("%${title.take(24)}%")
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
