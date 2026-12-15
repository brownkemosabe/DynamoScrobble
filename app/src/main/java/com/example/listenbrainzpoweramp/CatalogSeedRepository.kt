package com.example.listenbrainzpoweramp

import android.content.Context
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.util.Locale

data class SeedTasteProfile(
    val entries: List<SeedArtistEntry>,
    val ownedAlbumKeys: Set<String>, // "${normArtist}|${normTitle}"
    val topGenres: List<String>,
    val topStyles: List<String>,
    val driveArtistCount: Int,
    val localArtistCount: Int,
    val spotifyFollowedCount: Int,
)

class CatalogSeedRepository(
    private val context: Context,
    private val db: DynamoDbHelper,
) {

    fun syncAndBuildProfile(forceMediaScan: Boolean = false): SeedTasteProfile {
        val now = System.currentTimeMillis() / 1000L
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)

        // 1. One-time / version-safe seed from bundled Kemosabe Drive artist_catalog.json (162 artists / 538 albums)
        val seededDrive = prefs.getBoolean("kemosabe_drive_seeded_v1", false)
        if (!seededDrive) {
            val driveEntries = runCatching {
                val raw = context.assets.open("kemosabe_catalog_seed.json").bufferedReader().use { it.readText() }
                parseKemosabeDriveSeedJson(raw, now)
            }.getOrDefault(emptyList())
            if (driveEntries.isNotEmpty()) {
                db.upsertSeedArtistsBatch(driveEntries)
                prefs.edit().putBoolean("kemosabe_drive_seeded_v1", true).apply()
            }
        }

        // 2. Scan on-device MediaStore Audio library (if storage permission is granted), at most every 6h unless forced
        val lastLocalScan = prefs.getLong("local_music_seed_at", 0L)
        if (forceMediaScan || (now - lastLocalScan) > 6L * 3600L) {
            val localEntries = scanLocalMediaStoreArtists(now)
            if (localEntries.isNotEmpty()) {
                db.upsertSeedArtistsBatch(localEntries)
                prefs.edit().putLong("local_music_seed_at", now).apply()
            }
        }

        val allEntries = db.getAllSeedArtists()
        val ownedKeys = HashSet<String>(1024)
        val genreWeights = HashMap<String, Int>()
        val styleWeights = HashMap<String, Int>()
        var driveCount = 0
        var localCount = 0
        var spotifyCount = 0

        for (e in allEntries) {
            if ("DRIVE" in e.sourceMask) driveCount += 1
            if ("LOCAL" in e.sourceMask) localCount += 1
            if ("SPOTIFY" in e.sourceMask) spotifyCount += 1
            val weight = (e.ownedAlbums.size.coerceAtLeast(1) + if ("SPOTIFY" in e.sourceMask) 2 else 0)
            for (g in e.genres) genreWeights[g] = (genreWeights[g] ?: 0) + weight
            for (s in e.styles) styleWeights[s] = (styleWeights[s] ?: 0) + weight
            for (alb in e.ownedAlbums) {
                val cleanTitle = cleanCatalogAlbumName(alb)
                val k = "${e.normArtist}|${TrackNormalizer.normalizeTitle(cleanTitle)}"
                ownedKeys.add(k)
            }
        }

        return SeedTasteProfile(
            entries = allEntries,
            ownedAlbumKeys = ownedKeys,
            topGenres = genreWeights.entries.sortedByDescending { it.value }.map { it.key },
            topStyles = styleWeights.entries.sortedByDescending { it.value }.map { it.key },
            driveArtistCount = driveCount,
            localArtistCount = localCount,
            spotifyFollowedCount = spotifyCount,
        )
    }

    private fun scanLocalMediaStoreArtists(nowSec: Long): List<SeedArtistEntry> {
        val byArtist = LinkedHashMap<String, MutablePair>()
        runCatching {
            val proj = arrayOf(
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ALBUM_ARTIST,
                MediaStore.Audio.Media.ALBUM,
            )
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                proj,
                "${MediaStore.Audio.Media.IS_MUSIC} != 0",
                null,
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val artist = c.getString(1)?.takeIf { it.isNotBlank() && !it.equals("<unknown>", true) }
                        ?: c.getString(0)?.takeIf { it.isNotBlank() && !it.equals("<unknown>", true) }
                        ?: continue
                    val album = c.getString(2).orEmpty().trim()
                    val norm = TrackNormalizer.normalizeArtist(artist)
                    if (norm.isBlank()) continue
                    val bucket = byArtist.getOrPut(norm) { MutablePair(artist.trim(), LinkedHashSet()) }
                    if (album.isNotBlank() && !album.equals("<unknown>", true)) {
                        bucket.albums.add(album)
                    }
                }
            }
        }
        return byArtist.map { (norm, pair) ->
            SeedArtistEntry(
                normArtist = norm,
                displayArtist = pair.displayName,
                sourceMask = "LOCAL",
                ownedAlbums = pair.albums.toList(),
                updatedAt = nowSec,
            )
        }
    }

    private data class MutablePair(
        val displayName: String,
        val albums: LinkedHashSet<String>,
    )

    companion object {
        fun cleanCatalogAlbumName(raw: String): String =
            raw.replace(Regex("^\\d{4}\\s*-\\s*"), "").trim()

        fun parseKemosabeDriveSeedJson(rawJson: String, nowSec: Long): List<SeedArtistEntry> {
            val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
            val pillars = root.optJSONObject("pillars") ?: return emptyList()
            val merged = LinkedHashMap<String, SeedArtistEntry>()
            val pillarKeys = pillars.keys()
            while (pillarKeys.hasNext()) {
                val rawLabel = pillarKeys.next().trim()
                val (genres, styles) = mapCatalogLabelToGenreAndStyle(rawLabel)
                val artistsObj = pillars.optJSONObject(rawLabel) ?: continue
                val artistKeys = artistsObj.keys()
                while (artistKeys.hasNext()) {
                    val artist = artistKeys.next().trim()
                    val norm = TrackNormalizer.normalizeArtist(artist)
                    if (norm.isBlank()) continue
                    val arr = artistsObj.optJSONArray(artist) ?: JSONArray()
                    val albums = (0 until arr.length()).mapNotNull { i ->
                        arr.optString(i).trim().takeIf { it.isNotBlank() }
                    }
                    val prev = merged[norm]
                    merged[norm] = if (prev == null) {
                        SeedArtistEntry(
                            normArtist = norm,
                            displayArtist = artist,
                            sourceMask = "DRIVE",
                            genres = genres,
                            styles = styles,
                            ownedAlbums = albums,
                            updatedAt = nowSec,
                        )
                    } else {
                        prev.copy(
                            genres = (prev.genres + genres).distinct(),
                            styles = (prev.styles + styles).distinct(),
                            ownedAlbums = (prev.ownedAlbums + albums).distinct(),
                        )
                    }
                }
            }
            return merged.values.toList()
        }

        private fun mapCatalogLabelToGenreAndStyle(rawLabel: String): Pair<List<String>, List<String>> =
            when (rawLabel.lowercase(Locale.US)) {
                "progressive rock" -> listOf("Rock") to listOf("Progressive Rock")
                "post-rock" -> listOf("Alternative") to listOf("Post-Rock")
                else -> TagEnrichmentEngine.splitGenresAndStyles(listOf(rawLabel))
            }

        /**
         * Parses Spotify Follow.json (`following` / `artists`), YourLibrary.json (`artists` / `albums` / `tracks`),
         * or a plain JSON/newline artist list so followed artists seed Discover & New Releases without Chrome scraping.
         */
        fun parseSpotifyFollowOrLibraryJson(rawText: String, nowSec: Long): List<SeedArtistEntry> {
            val trimmed = rawText.trim()
            if (trimmed.isBlank()) return emptyList()
            val namesAndAlbums = LinkedHashMap<String, Pair<String, LinkedHashSet<String>>>()

            fun addArtist(artist: String, album: String = "") {
                val clean = artist.trim()
                val norm = TrackNormalizer.normalizeArtist(clean)
                if (norm.isBlank()) return
                val entry = namesAndAlbums.getOrPut(norm) { clean to LinkedHashSet() }
                if (album.isNotBlank()) entry.second.add(album.trim())
            }

            if (trimmed.startsWith("{")) {
                val obj = runCatching { JSONObject(trimmed) }.getOrNull()
                if (obj != null) {
                    val arrKeys = listOf("following", "artists", "followedArtists")
                    for (k in arrKeys) {
                        val arr = obj.optJSONArray(k) ?: continue
                        for (i in 0 until arr.length()) {
                            val item = arr.opt(i)
                            when (item) {
                                is String -> addArtist(item)
                                is JSONObject -> addArtist(item.optString("name", item.optString("artist", "")))
                            }
                        }
                    }
                    obj.optJSONArray("albums")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            addArtist(o.optString("artist", ""), o.optString("album", ""))
                        }
                    }
                    obj.optJSONArray("tracks")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            addArtist(o.optString("artist", ""), o.optString("album", ""))
                        }
                    }
                }
            } else if (trimmed.startsWith("[")) {
                val arr = runCatching { JSONArray(trimmed) }.getOrNull()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.opt(i)
                        when (item) {
                            is String -> addArtist(item)
                            is JSONObject -> addArtist(
                                item.optString("name", item.optString("artist", item.optString("artistName", ""))),
                                item.optString("album", ""),
                            )
                        }
                    }
                }
            } else {
                trimmed.lineSequence().forEach { line ->
                    val cleaned = line.trim().removePrefix("- ").removePrefix("* ")
                    if (cleaned.length in 2..80) addArtist(cleaned)
                }
            }

            return namesAndAlbums.map { (norm, pair) ->
                SeedArtistEntry(
                    normArtist = norm,
                    displayArtist = pair.first,
                    sourceMask = "SPOTIFY",
                    ownedAlbums = pair.second.toList(),
                    updatedAt = nowSec,
                )
            }
        }

        fun importSpotifyFollowStream(input: InputStream, db: DynamoDbHelper): Int {
            val text = input.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val entries = parseSpotifyFollowOrLibraryJson(text, System.currentTimeMillis() / 1000L)
            if (entries.isNotEmpty()) db.upsertSeedArtistsBatch(entries)
            return entries.size
        }
    }
}
