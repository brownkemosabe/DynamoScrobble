package com.example.listenbrainzpoweramp

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.media.MediaMetadata
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class ResolvedArtworkMeta(
    val imageUrl: String,
    val releaseDate: String = "",
    val year: Int = 0,
    val genre: String = "",
)

class ArtworkRepository private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val db = DynamoDbHelper.get(appContext)

    private val memCache: LruCache<String, Bitmap>
    private val liveBitmaps = LruCache<String, Bitmap>(16)
    private val liveUris = LruCache<String, String>(16)
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Bitmap?>>()
    private val mediaStoreIndexLock = Any()

    @Volatile
    private var mediaStoreAlbumIds: Map<String, Long>? = null

    @Volatile
    private var mediaStoreIndexAt: Long = 0L

    // Image downloads and metadata lookups use separate gates so a slow lookup chain never blocks cached covers.
    private val downloadGate = Semaphore(8)
    private val lookupGate = Semaphore(5)
    private val thumbDir = File(appContext.cacheDir, "art_thumbs").apply { mkdirs() }
    private val httpCacheDir = File(appContext.cacheDir, "art_http")
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .cache(Cache(httpCacheDir, 256L * 1024L * 1024L))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    fun getCacheCeilingMb(): Int {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(appContext)
        return prefs.getInt("cache_ceiling_mb", 64).coerceIn(16, 512)
    }

    fun setCacheCeilingMb(mb: Int) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(appContext)
        prefs.edit().putInt("cache_ceiling_mb", mb.coerceIn(16, 512)).apply()
        Thread { runCatching { enforceCacheCeiling() } }.start()
    }

    fun getCacheSizeBytes(): Long = runCatching {
        (httpClient.cache?.size() ?: 0L) + thumbBytes()
    }.getOrDefault(0L)

    private fun thumbBytes(): Long = thumbDir.listFiles()?.sumOf { it.length() } ?: 0L

    private fun thumbFile(key: String): File {
        val digest = java.security.MessageDigest.getInstance("SHA-1").digest(key.toByteArray(Charsets.UTF_8))
        return File(thumbDir, digest.joinToString("") { "%02x".format(it) } + ".webp")
    }

    /** Decoded cover from the on-disk thumbnail cache: no network, no gate, no re-decode of a large image. */
    private fun readThumb(key: String): Bitmap? = runCatching {
        val f = thumbFile(key)
        if (!f.exists()) return null
        if (System.currentTimeMillis() - f.lastModified() > POSITIVE_TTL_SEC * 1000L) { f.delete(); return null }
        BitmapFactory.decodeFile(f.absolutePath)
    }.getOrNull()

    private fun writeThumb(key: String, bmp: Bitmap) {
        runCatching {
            val f = thumbFile(key)
            if (f.exists()) return
            val tmp = File(thumbDir, f.name + ".tmp")
            val ok = tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 88, it) }
            if (!ok || !tmp.renameTo(f)) tmp.delete()
        }
    }

    private fun pruneThumbs(maxBytes: Long) {
        val files = thumbDir.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= (maxBytes * 8L) / 10L) break
            total -= f.length()
            f.delete()
        }
    }

    fun clearAllCache() {
        memCache.evictAll()
        liveBitmaps.evictAll()
        runCatching { httpClient.cache?.evictAll() }
        runCatching { thumbDir.listFiles()?.forEach { it.delete() } }
        runCatching { db.clearAllArtworkCache() }
    }

    fun enforceCacheCeiling() {
        val maxBytes = getCacheCeilingMb().toLong() * 1024L * 1024L
        runCatching { pruneThumbs(maxBytes / 2L) }
        val cache = httpClient.cache
        if (cache != null) {
            runCatching {
                var curSize = cache.size()
                val httpBudget = (maxBytes - thumbBytes()).coerceAtLeast(maxBytes / 4L)
                if (curSize > httpBudget) {
                    val target = (httpBudget * 8L) / 10L
                    val urls = cache.urls()
                    while (urls.hasNext() && curSize > target) {
                        urls.next()
                        urls.remove()
                        curSize = cache.size()
                    }
                }
            }
        }
        db.pruneOldestArtworkCache(keepCount = 800)
    }

    init {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024L / 6L).toInt().coerceIn(8192, 49152)
        memCache = object : LruCache<String, Bitmap>(maxKb) {
            override fun sizeOf(key: String, value: Bitmap): Int =
                (value.byteCount / 1024).coerceAtLeast(1)
        }
        // One-time: earlier builds cached "no art" answers that newer fallbacks (Deezer album, Cover Art Archive) can now fill.
        Thread {
            runCatching {
                val prefs = appContext.getSharedPreferences("artwork_meta", Context.MODE_PRIVATE)
                if (!prefs.getBoolean("miss_cleared_v3", false)) {
                    db.clearNegativeArtworkMisses()
                    prefs.edit().putBoolean("miss_cleared_v3", true).apply()
                }
            }
        }.start()
    }

    fun buildCacheKey(entityType: String, artist: String, albumOrTitle: String): String {
        val normA = TrackNormalizer.normalizeArtist(artist)
        val normB = TrackNormalizer.normalizeTitle(albumOrTitle)
        return when (entityType) {
            "artist" -> "artist:$normA"
            else -> "album:$normA|${normB.ifBlank { normA }}"
        }
    }

    fun captureMediaMetadataArt(artist: String, album: String, metadata: MediaMetadata?) {
        if (metadata == null || artist.isBlank()) return
        val rawBmp = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)
        val uriStr = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_ART_URI)
        if (rawBmp != null && !rawBmp.isRecycled) {
            val scaled = scaleBitmapIfNeeded(rawBmp, 256)
            val key = buildCacheKey("album", artist, album)
            liveBitmaps.put(key, scaled)
            memCache.put(key, scaled)
        } else if (!uriStr.isNullOrBlank() && uriStr.startsWith("http", ignoreCase = true)) {
            val key = buildCacheKey("album", artist, album)
            liveUris.put(key, uriStr)
        }
    }

    fun bindArtwork(
        imageView: ImageView,
        scope: CoroutineScope,
        entityType: String,
        artist: String,
        albumOrTitle: String,
        directUrl: String = "",
        discogsToken: String = "",
        cornerRadiusDp: Int = 8,
        placeholderRes: Int = R.drawable.ic_music_note,
    ) {
        applyRoundedClip(imageView, cornerRadiusDp)
        imageView.animate().cancel()
        imageView.alpha = 1f
        val placeholderTint = android.content.res.ColorStateList.valueOf(
            androidx.core.content.ContextCompat.getColor(imageView.context, R.color.app_text_secondary)
        )
        if (artist.isBlank() && directUrl.isBlank()) {
            imageView.tag = null
            imageView.imageTintList = placeholderTint
            imageView.setImageResource(placeholderRes)
            imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE
            return
        }
        val key = buildCacheKey(entityType, artist, albumOrTitle)
        imageView.tag = key

        val instant = memCache.get(key) ?: liveBitmaps.get(key)
        if (instant != null && !instant.isRecycled) {
            imageView.imageTintList = null
            imageView.scaleType = ImageView.ScaleType.CENTER_CROP
            imageView.setImageBitmap(instant)
            return
        }

        imageView.imageTintList = placeholderTint
        imageView.setImageResource(placeholderRes)
        imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE

        scope.launch {
            val bmp = withContext(Dispatchers.IO) {
                resolveBitmap(key, entityType, artist, albumOrTitle, directUrl.ifBlank { liveUris.get(key).orEmpty() }, discogsToken)
            }
            if (imageView.tag == key && bmp != null && !bmp.isRecycled) {
                imageView.imageTintList = null
                imageView.scaleType = ImageView.ScaleType.CENTER_CROP
                imageView.setImageBitmap(bmp)
                // Soft fade-in so covers appear smoothly instead of popping in.
                imageView.alpha = 0f
                imageView.animate().alpha(1f).setDuration(160L).start()
            }
        }
    }

    /** Warms the memory cache for covers that are about to scroll into view, so they bind instantly. */
    fun prefetch(
        scope: CoroutineScope,
        entityType: String,
        artist: String,
        albumOrTitle: String,
        directUrl: String = "",
        discogsToken: String = "",
    ) {
        if (artist.isBlank() && directUrl.isBlank()) return
        val key = buildCacheKey(entityType, artist, albumOrTitle)
        if (memCache.get(key) != null || liveBitmaps.get(key) != null) return
        scope.launch(Dispatchers.IO) {
            resolveBitmap(key, entityType, artist, albumOrTitle, directUrl.ifBlank { liveUris.get(key).orEmpty() }, discogsToken)
        }
    }

    suspend fun resolveBitmap(
        cacheKey: String,
        entityType: String,
        artist: String,
        albumOrTitle: String,
        directUrl: String = "",
        discogsToken: String = "",
    ): Bitmap? {
        memCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return it }
        liveBitmaps.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return it }

        val existingDeferred = inFlight[cacheKey]
        if (existingDeferred != null) {
            return existingDeferred.await()
        }

        val deferred = CompletableDeferred<Bitmap?>()
        val raced = inFlight.putIfAbsent(cacheKey, deferred)
        if (raced != null) {
            return raced.await()
        }

        return try {
            val bmp = resolveUncached(cacheKey, entityType, artist, albumOrTitle, directUrl, discogsToken)
            if (bmp != null && !bmp.isRecycled) {
                memCache.put(cacheKey, bmp)
                writeThumb(if (directUrl.isBlank()) cacheKey else "$cacheKey|$directUrl", bmp)
            }
            deferred.complete(bmp)
            bmp
        } catch (t: Throwable) {
            deferred.complete(null)
            if (t is kotlinx.coroutines.CancellationException) throw t
            null
        } finally {
            inFlight.remove(cacheKey, deferred)
        }
    }

    private suspend fun resolveUncached(
        cacheKey: String,
        entityType: String,
        artist: String,
        albumOrTitle: String,
        directUrl: String,
        discogsToken: String,
    ): Bitmap? {
        // 0. On-disk decoded thumbnail (fastest path)
        val thumbKey = if (directUrl.isBlank()) cacheKey else "$cacheKey|$directUrl"
        readThumb(thumbKey)?.let { return it }

        // 1. Direct caller URL (e.g. Wikipedia thumbnail or pre-fetched card URL)
        if (directUrl.startsWith("http", ignoreCase = true)) {
            downloadGate.withPermit { downloadBitmap(directUrl) }?.let { return it }
        }

        // 2. Local Android MediaStore album art (zero-network, works offline)
        if (entityType != "artist" && albumOrTitle.isNotBlank()) {
            loadMediaStoreAlbumArt(artist, albumOrTitle)?.let { return it }
        }

        // 3. SQLite persistent cache (honors 30-day OK and 24-hour MISS negative cache)
        val nowSec = System.currentTimeMillis() / 1000L
        val cached = db.getArtworkCache(cacheKey)
        if (cached != null) {
            if (cached.status == "OK" && cached.imageUrl.isNotBlank() && (nowSec - cached.updatedAt) < POSITIVE_TTL_SEC) {
                downloadGate.withPermit { downloadBitmap(cached.imageUrl) }?.let { return it }
            }
            if (cached.status == "MISS" && (nowSec - cached.updatedAt) < NEGATIVE_TTL_SEC) {
                return null
            }
        }

        // 4. Remote lookup bounded by concurrency gate
        return lookupGate.withPermit {
            lookupHadError.set(false)
            val primary = TrackNormalizer.primaryArtist(artist)
            val meta = when (entityType) {
                "artist" -> lookupDeezerArtistPic(primary) ?: lookupItunesAlbumMeta(primary, "")
                else -> {
                    val verifiedAlbum = crossVerifyTrackAlbum(primary, albumOrTitle, discogsToken)
                    val targetAlbum = verifiedAlbum.ifBlank { albumOrTitle }
                    val itunes = lookupItunesAlbumMeta(primary, targetAlbum)
                    itunes
                        ?: lookupDiscogsAlbumMeta(discogsToken, primary, targetAlbum)
                        ?: lookupDeezerAlbumMeta(primary, targetAlbum)
                        ?: lookupCoverArtArchive(primary, targetAlbum)
                }
            }

            // Download first: a URL that 404s (e.g. no Cover Art Archive image) must be cached as MISS, not OK.
            val bmp = if (meta != null && meta.imageUrl.isNotBlank()) downloadBitmap(meta.imageUrl) else null
            if (meta != null && bmp != null) {
                db.upsertArtworkCache(
                    ArtworkCacheEntry(
                        cacheKey = cacheKey,
                        entityType = entityType,
                        imageUrl = meta.imageUrl,
                        releaseDate = meta.releaseDate,
                        year = meta.year,
                        genre = meta.genre,
                        updatedAt = nowSec,
                        status = "OK",
                    )
                )
                enforceCacheCeiling()
                bmp
            } else {
                // A network error, rate limit or failed download is not proof that no cover exists: retry next time.
                val transient = lookupHadError.get() == true || (meta != null && meta.imageUrl.isNotBlank())
                if (!transient) {
                    db.upsertArtworkCache(
                        ArtworkCacheEntry(
                            cacheKey = cacheKey,
                            entityType = entityType,
                            imageUrl = "",
                            updatedAt = nowSec,
                            status = "MISS",
                        )
                    )
                }
                null
            }
        }
    }

    /**
     * Backend-only cross-verification against MusicBrainz, Discogs, and Wikipedia to avoid
     * mismatched cover art (e.g. pulling The Wall art for Pink Floyd's "Dogs" instead of Animals).
     */
    private fun crossVerifyTrackAlbum(artist: String, albumOrTrack: String, discogsToken: String): String {
        if (artist.isBlank() || albumOrTrack.isBlank()) return ""
        val votes = mutableMapOf<String, Pair<String, Int>>() // norm -> (display, votes)
        fun addVote(rawAlbum: String) {
            val clean = rawAlbum.trim()
            if (clean.isBlank()) return
            val lower = clean.lowercase(Locale.US)
            if ("greatest hits" in lower || "best of" in lower || "anthology" in lower || "collection" in lower) return
            val norm = TrackNormalizer.normalizeTitle(clean)
            if (norm.isBlank()) return
            val cur = votes[norm]
            votes[norm] = (cur?.first ?: clean) to ((cur?.second ?: 0) + 1)
        }

        // Source 1: MusicBrainz recording -> studio release-group
        runCatching {
            val q = URLEncoder.encode("recording:\"$albumOrTrack\" AND artist:\"$artist\"", "UTF-8")
            throttleMusicBrainz()
            val body = executeGetText("https://musicbrainz.org/ws/2/recording?query=$q&fmt=json&limit=3") ?: return@runCatching
            val recs = JSONObject(body).optJSONArray("recordings") ?: return@runCatching
            for (i in 0 until recs.length()) {
                val rels = recs.optJSONObject(i)?.optJSONArray("releases") ?: continue
                for (j in 0 until minOf(3, rels.length())) {
                    val rel = rels.optJSONObject(j) ?: continue
                    val rg = rel.optJSONObject("release-group")
                    val primaryType = rg?.optString("primary-type", "").orEmpty()
                    val secTypes = rg?.optJSONArray("secondary-types")
                    if (primaryType.equals("Album", true) && (secTypes == null || secTypes.length() == 0)) {
                        addVote(rel.optString("title", ""))
                        break
                    }
                }
            }
        }

        // Source 2: Discogs track -> release title
        if (discogsToken.isNotBlank()) {
            runCatching {
                val aEnc = URLEncoder.encode(artist, "UTF-8")
                val tEnc = URLEncoder.encode(albumOrTrack, "UTF-8")
                val body = executeGetText("https://api.discogs.com/database/search?artist=$aEnc&track=$tEnc&type=master&per_page=3&token=$discogsToken")
                    ?: return@runCatching
                val arr = JSONObject(body).optJSONArray("results") ?: return@runCatching
                for (i in 0 until arr.length()) {
                    val title = arr.optJSONObject(i)?.optString("title", "").orEmpty()
                    val albumPart = title.substringAfter(" - ", "").trim()
                    if (albumPart.isNotBlank()) addVote(albumPart)
                }
            }
        }

        // Source 3: Wikipedia summary for song/album disambiguation
        runCatching {
            val q = URLEncoder.encode("$albumOrTrack $artist song", "UTF-8")
            val opensearch = executeGetText("https://en.wikipedia.org/w/api.php?action=opensearch&search=$q&limit=2&format=json")
                ?: return@runCatching
            val arr = org.json.JSONArray(opensearch)
            val titles = arr.optJSONArray(1) ?: return@runCatching
            val topTitle = titles.optString(0, "").trim()
            if (topTitle.isNotBlank()) {
                val sum = executeGetText("https://en.wikipedia.org/api/rest_v1/page/summary/${URLEncoder.encode(topTitle.replace(" ", "_"), "UTF-8")}")
                    ?: return@runCatching
                val extract = JSONObject(sum).optString("extract", "")
                val m = Regex("(?:from|on)\\s+(?:their|the)\\s+(?:\\d{4}\\s+)?album\\s+([A-Z][^.,;\\(\\)]{1,45})").find(extract)
                val found = m?.groupValues?.getOrNull(1)?.trim().orEmpty()
                if (found.isNotBlank()) addVote(found)
            }
        }

        val best = votes.values.maxByOrNull { it.second } ?: return ""
        return if (best.second >= 2) best.first else ""
    }

    private fun lookupDeezerArtistPic(artist: String): ResolvedArtworkMeta? {
        if (artist.isBlank()) return null
        val enc = URLEncoder.encode(artist, "UTF-8")
        val url = "https://api.deezer.com/search/artist?q=$enc&limit=2"
        val body = executeGetText(url) ?: return null
        return parseDeezerArtistPicJson(body, artist)
    }

    /** Deezer album search (no key). Cover is the album's own front cover. */
    private fun lookupDeezerAlbumMeta(artist: String, album: String): ResolvedArtworkMeta? {
        if (artist.isBlank() || album.isBlank()) return null
        val q = URLEncoder.encode("artist:\"$artist\" album:\"$album\"", "UTF-8")
        val body = executeGetText("https://api.deezer.com/search/album?q=$q&limit=3") ?: return null
        return runCatching {
            val data = JSONObject(body).optJSONArray("data") ?: return null
            val normArtist = TrackNormalizer.normalizeArtist(artist)
            for (i in 0 until data.length()) {
                val o = data.optJSONObject(i) ?: continue
                val an = TrackNormalizer.normalizeArtist(o.optJSONObject("artist")?.optString("name").orEmpty())
                if (an.isNotBlank() && normArtist.isNotBlank() && !(an.contains(normArtist) || normArtist.contains(an))) continue
                val cover = o.optString("cover_big", "").ifBlank { o.optString("cover_medium", "") }
                if (cover.isNotBlank()) return ResolvedArtworkMeta(imageUrl = cover)
            }
            null
        }.getOrNull()
    }

    private val mbLock = Any()
    private var mbLastCallMs = 0L

    /** MusicBrainz asks for at most 1 request per second. */
    private fun throttleMusicBrainz() {
        synchronized(mbLock) {
            val wait = 1100L - (System.currentTimeMillis() - mbLastCallMs)
            if (wait > 0) Thread.sleep(wait)
            mbLastCallMs = System.currentTimeMillis()
        }
    }

    /** MusicBrainz release-group search then Cover Art Archive front image (open, no key; last resort - MB asks for 1 req/s). */
    private fun lookupCoverArtArchive(artist: String, album: String): ResolvedArtworkMeta? {
        if (artist.isBlank() || album.isBlank()) return null
        val q = URLEncoder.encode("releasegroup:\"$album\" AND artist:\"$artist\"", "UTF-8")
        throttleMusicBrainz()
        val body = executeGetText("https://musicbrainz.org/ws/2/release-group?query=$q&fmt=json&limit=1") ?: return null
        val id = runCatching {
            JSONObject(body).optJSONArray("release-groups")?.optJSONObject(0)?.optString("id", "").orEmpty()
        }.getOrDefault("")
        if (id.isBlank()) return null
        return ResolvedArtworkMeta(imageUrl = "https://coverartarchive.org/release-group/$id/front-500")
    }

    private fun lookupItunesAlbumMeta(artist: String, album: String): ResolvedArtworkMeta? {
        val cleaned = artist.replace("—", " ").replace("–", " ").trim()
        val strippedAlbum = album
            .replace(Regex("\\s*[\\(\\[]\\s*[^\\)\\]]*(?:mix|version|live|remaster|deluxe|edit|mono|stereo)[^\\)\\]]*[\\)\\]]", RegexOption.IGNORE_CASE), "")
            .trim()
        val primaryCollab = cleaned.split(Regex("\\s*(?:,|;|\\bwith\\b)\\s*", RegexOption.IGNORE_CASE))
            .firstOrNull()?.trim().orEmpty()
        val artistCandidates = listOf(cleaned, primaryCollab).filter { it.isNotBlank() }.distinct()
        val albumCandidates = listOf(album, strippedAlbum).filter { it.isNotBlank() }.distinct()

        // iTunes allows roughly 20 calls a minute: cap the attempts per cover.
        var calls = 0
        fun tryIt(a: String, alb: String, entity: String): ResolvedArtworkMeta? {
            if (calls >= 3) return null
            calls++
            return queryItunesTerm(a, alb, entity)
        }
        for (a in artistCandidates) {
            for (alb in albumCandidates) tryIt(a, alb, "album")?.let { return it }
            tryIt(a, albumCandidates.firstOrNull().orEmpty(), "song")?.let { return it }
            tryIt(a, "", "album")?.let { return it }
        }
        return null
    }

    private fun queryItunesTerm(artist: String, albumOrTrack: String, entity: String): ResolvedArtworkMeta? {
        val term = listOf(artist, albumOrTrack).filter { it.isNotBlank() }.joinToString(" ").trim()
        if (term.isBlank()) return null
        val enc = URLEncoder.encode(term, "UTF-8")
        val url = "https://itunes.apple.com/search?term=$enc&entity=$entity&limit=3"
        throttleItunes()
        val body = executeGetText(url) ?: return null
        return parseItunesAlbumJson(body, artist, albumOrTrack)
    }

    private fun lookupDiscogsAlbumMeta(token: String, artist: String, album: String): ResolvedArtworkMeta? {
        if (token.isBlank() || artist.isBlank()) return null
        val aEnc = URLEncoder.encode(artist, "UTF-8")
        val rEnc = URLEncoder.encode(album, "UTF-8")
        val url = if (album.isNotBlank()) {
            "https://api.discogs.com/database/search?artist=$aEnc&release_title=$rEnc&type=master&per_page=2"
        } else {
            "https://api.discogs.com/database/search?artist=$aEnc&type=master&sort=have&sort_order=desc&per_page=2"
        }
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Discogs token=${token.trim()}")
            .header("User-Agent", AppMeta.USER_AGENT)
            .get().build()
        val body = runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            }
        }.getOrNull() ?: return null
        return parseDiscogsCoverJson(body)
    }

    /** Set when a lookup hit a network error or a rate limit/server error, so the miss is not cached as "no art exists". */
    private val lookupHadError = ThreadLocal<Boolean>()

    private fun executeGetText(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", AppMeta.USER_AGENT)
            .get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (resp.isSuccessful) {
                resp.body?.string()
            } else {
                if (resp.code == 403 || resp.code == 429 || resp.code >= 500) lookupHadError.set(true)
                null
            }
        }
    }.onFailure { lookupHadError.set(true) }.getOrNull()

    private val itunesLock = Any()
    private var itunesLastCallMs = 0L

    /** iTunes Search throttles bursts (about 20 calls a minute): space calls out so covers are not lost to 403s. */
    private fun throttleItunes() {
        synchronized(itunesLock) {
            val wait = 2000L - (System.currentTimeMillis() - itunesLastCallMs)
            if (wait > 0) Thread.sleep(wait)
            itunesLastCallMs = System.currentTimeMillis()
        }
    }

    private fun downloadBitmap(url: String): Bitmap? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", AppMeta.USER_AGENT)
            .get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val bytes = resp.body?.bytes() ?: return@use null
            decodeDownsampled(bytes, 280)
        }
    }.getOrNull()

    private fun decodeDownsampled(bytes: ByteArray, targetPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > targetPx * 2 || bounds.outHeight / sample > targetPx * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun loadMediaStoreAlbumArt(artist: String, album: String): Bitmap? {
        val normKey = "${TrackNormalizer.normalizeArtist(artist)}|${TrackNormalizer.normalizeTitle(album)}"
        val index = getOrBuildMediaStoreIndex()
        val albumId = index[normKey] ?: return null
        val uri = ContentUris.withAppendedId(MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI, albumId)
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appContext.contentResolver.loadThumbnail(uri, Size(240, 240), null)
            } else {
                null
            }
        }.getOrNull()
    }

    private fun getOrBuildMediaStoreIndex(): Map<String, Long> {
        val now = System.currentTimeMillis()
        mediaStoreAlbumIds?.let { cached ->
            if (now - mediaStoreIndexAt < 5 * 60_000L) return cached
        }
        synchronized(mediaStoreIndexLock) {
            mediaStoreAlbumIds?.let { cached ->
                if (now - mediaStoreIndexAt < 5 * 60_000L) return cached
            }
            val map = HashMap<String, Long>()
            runCatching {
                val proj = arrayOf(
                    MediaStore.Audio.Albums._ID,
                    MediaStore.Audio.Albums.ARTIST,
                    MediaStore.Audio.Albums.ALBUM,
                )
                appContext.contentResolver.query(
                    MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI,
                    proj,
                    null,
                    null,
                    null,
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val a = TrackNormalizer.normalizeArtist(c.getString(1).orEmpty())
                        val alb = TrackNormalizer.normalizeTitle(c.getString(2).orEmpty())
                        if (a.isNotBlank() && alb.isNotBlank()) {
                            map["$a|$alb"] = id
                        }
                    }
                }
            }
            mediaStoreAlbumIds = map
            mediaStoreIndexAt = now
            return map
        }
    }

    private fun scaleBitmapIfNeeded(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= maxDim && h <= maxDim) return src
        val ratio = maxDim.toFloat() / maxOf(w, h).toFloat()
        return Bitmap.createScaledBitmap(src, (w * ratio).toInt().coerceAtLeast(1), (h * ratio).toInt().coerceAtLeast(1), true)
    }

    private fun applyRoundedClip(view: ImageView, radiusDp: Int) {
        val px = (radiusDp * view.resources.displayMetrics.density)
        view.clipToOutline = true
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, px)
            }
        }
    }

    companion object {
        private const val POSITIVE_TTL_SEC = 30L * 24L * 3600L
        private const val NEGATIVE_TTL_SEC = 24L * 3600L

        @Volatile
        private var instance: ArtworkRepository? = null

        fun get(context: Context): ArtworkRepository =
            instance ?: synchronized(this) {
                instance ?: ArtworkRepository(context).also { instance = it }
            }

        fun parseDeezerArtistPicJson(json: String, targetArtist: String): ResolvedArtworkMeta? = runCatching {
            val data = JSONObject(json).optJSONArray("data") ?: return null
            val normTarget = TrackNormalizer.normalizeArtist(targetArtist)
            for (i in 0 until data.length()) {
                val o = data.optJSONObject(i) ?: continue
                val name = o.optString("name", "").trim()
                val pic = o.optString("picture_medium", "").ifBlank { o.optString("picture_big", "") }
                if (pic.isBlank() || pic.contains("default", ignoreCase = true)) continue
                if (i == 0 || TrackNormalizer.normalizeArtist(name) == normTarget) {
                    return ResolvedArtworkMeta(imageUrl = pic.replace("\\/", "/"))
                }
            }
            null
        }.getOrNull()

        fun parseItunesAlbumJson(json: String, targetArtist: String, targetAlbum: String): ResolvedArtworkMeta? = runCatching {
            val arr = JSONObject(json).optJSONArray("results") ?: return null
            val normTargetA = TrackNormalizer.normalizeArtist(targetArtist)
            val normTargetAlb = TrackNormalizer.normalizeTitle(targetAlbum)
            var fallback: ResolvedArtworkMeta? = null
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val art100 = o.optString("artworkUrl100", "").trim()
                if (art100.isBlank()) continue
                val url = art100.replace("100x100bb", "300x300bb")
                val relDate = o.optString("releaseDate", "").take(10)
                val yr = relDate.take(4).toIntOrNull() ?: 0
                val genre = o.optString("primaryGenreName", "").trim()
                val meta = ResolvedArtworkMeta(url, relDate, yr, genre)
                val resA = TrackNormalizer.normalizeArtist(o.optString("artistName", ""))
                val resAlb = TrackNormalizer.normalizeTitle(o.optString("collectionName", ""))
                val artistMatch = normTargetA.isBlank() || resA == normTargetA || normTargetA in resA || resA in normTargetA
                val albMatch = normTargetAlb.isBlank() || resAlb == normTargetAlb || normTargetAlb in resAlb
                if (artistMatch && albMatch) return meta
                if (fallback == null && artistMatch) fallback = meta
            }
            fallback
        }.getOrNull()

        fun parseDiscogsCoverJson(json: String): ResolvedArtworkMeta? = runCatching {
            val arr = JSONObject(json).optJSONArray("results") ?: return null
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val cover = o.optString("cover_image", "").ifBlank { o.optString("thumb", "") }.trim()
                if (cover.isBlank() || cover.endsWith("spacer.gif")) continue
                val yr = o.optString("year", "").toIntOrNull() ?: 0
                val genre = o.optJSONArray("genre")?.optString(0)?.trim().orEmpty()
                return ResolvedArtworkMeta(imageUrl = cover, year = yr, genre = genre)
            }
            null
        }.getOrNull()
    }
}
