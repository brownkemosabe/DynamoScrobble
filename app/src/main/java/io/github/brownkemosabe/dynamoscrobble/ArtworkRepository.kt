package io.github.brownkemosabe.dynamoscrobble

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.view.View
import android.widget.ImageView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Extra identifiers a caller already holds (from ListenBrainz listens/picks); they unlock better cover sources. */
data class ArtHints(val spotifyUri: String = "", val recordingMbid: String = "", val releaseMbid: String = "",
    /** The name given is an album, not a track title standing in for one. */
    val albumKnown: Boolean = false,
    /** The song, when the name asked for is its album. */
    val track: String = "",
)

data class ResolvedArtworkMeta(
    val imageUrl: String,
    val releaseDate: String = "",
    val year: Int = 0,
    val genre: String = "",
    val albumName: String = "",
)

class ArtworkRepository private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val db = DynamoDbHelper.get(appContext)

    private val memCache: LruCache<String, Bitmap>
    private val liveBitmaps = LruCache<String, Bitmap>(16)
    private val liveUris = LruCache<String, String>(16)
    private val keyCache = LruCache<String, String>(2000)
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Bitmap?>>()
    private val mediaStoreIndexLock = Any()

    @Volatile
    private var mediaStoreAlbumIds: Map<String, Long>? = null

    @Volatile
    private var mediaStoreIndexAt: Long = 0L

    // Image downloads and metadata lookups use separate gates so a slow lookup chain never blocks cached covers.
    private val downloadGate = Semaphore(16)
    /** Public song pages: small answers over one shared connection, so a screenful can be asked for at once. */
    private val songPageGate = Semaphore(16)
    private val lookupGate = Semaphore(5)
    private val itunesGate = Semaphore(1)
    /** Tracks the active cover load per ImageView so recycling cancels off-screen work immediately. */
    private val bindJobs = java.util.WeakHashMap<ImageView, Job>()
    /** Covers that failed for a passing reason, and when to try them again. */
    private val retryAfter = java.util.concurrent.ConcurrentHashMap<String, Long>()

    @Volatile
    private var warmedAt = 0L

    /** Opens the connections to the cover servers ahead of the first cover, at most once every four minutes. */
    fun warmConnections() {
        val now = System.currentTimeMillis()
        if (now - warmedAt < 4 * 60_000L) return
        warmedAt = now
        for (url in listOf("https://en.wikipedia.org/w/api.php", "https://upload.wikimedia.org/robots.txt", "https://labs.api.listenbrainz.org/", "https://open.spotify.com/robots.txt", "https://coverartarchive.org/", "https://api.listenbrainz.org/", "https://musicbrainz.org/robots.txt")) {
            val req = Request.Builder().url(url).head().header("User-Agent", AppMeta.USER_AGENT).build()
            httpClient.newCall(req).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) { warmedAt = 0L }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) { response.close() }
            })
        }
    }

    private val thumbDir = File(appContext.cacheDir, "art_thumbs").apply { mkdirs() }
    private val httpCacheDir = File(appContext.cacheDir, "art_http")
    private val sourceCache by lazy { SourceCache.get(appContext) }
    private val httpClient: OkHttpClient = AppHttp.builder()
        // Fixed at 300 MB: the user ceiling is enforced by eviction, never by resizing a live disk cache.
        .cache(Cache(httpCacheDir, OKHTTP_CACHE_MAX_BYTES))
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    fun getCacheCeilingMb(): Int {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(appContext)
        // 256 was the largest choice before; whoever picked it wanted the most.
        return prefs.getInt("cache_ceiling_mb", DEFAULT_CACHE_CEILING_MB).let { if (it == 256) MAX_CACHE_CEILING_MB else it }.coerceIn(MIN_CACHE_CEILING_MB, MAX_CACHE_CEILING_MB)
    }

    fun setCacheCeilingMb(mb: Int) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(appContext)
        prefs.edit().putInt("cache_ceiling_mb", mb.coerceIn(MIN_CACHE_CEILING_MB, MAX_CACHE_CEILING_MB)).apply()
        Thread { runCatching { enforceCacheCeiling() } }.start()
    }

    /** Every store the ceiling covers: HTTP cache, thumbnails, artwork metadata, per-source cache. */
    fun getCacheSizeBytes(): Long = runCatching {
        (httpClient.cache?.size() ?: 0L) + thumbBytes() + db.artworkCacheSizeBytes() + sourceCache.sizeBytes()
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
        inFlight.clear()
        runCatching { httpClient.cache?.evictAll() }
        runCatching { thumbDir.listFiles()?.forEach { it.delete() } }
        runCatching { db.clearAllArtworkCache() }
        // Same scope for the per-source cache: it is cache, so it goes; history, queue and Listening List never do.
        runCatching { sourceCache.clearAll() }
    }

    fun enforceCacheCeiling() {
        val maxBytes = getCacheCeilingMb().toLong() * 1024L * 1024L
        val sourceShare = maxBytes / 4L
        runCatching { pruneThumbs(maxBytes / 2L) }
        if (db.artworkCacheSizeBytes() > sourceShare) runCatching { db.pruneOldestArtworkCache(keepCount = 800) }
        if (sourceCache.sizeBytes() > sourceShare) runCatching { sourceCache.pruneTo(sourceShare) }
        val cache = httpClient.cache
        if (cache != null) {
            runCatching {
                var curSize = cache.size()
                val otherBytes = thumbBytes() + db.artworkCacheSizeBytes() + sourceCache.sizeBytes()
                val httpBudget = (maxBytes - otherBytes).coerceAtLeast(maxBytes / 4L)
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
        // Lists ask for the same keys over and over while scrolling; the name clean-up behind a key is regex work.
        val raw = "$entityType\u0000$artist\u0000$albumOrTitle"
        return keyCache.get(raw) ?: computeCacheKey(entityType, artist, albumOrTitle).also { keyCache.put(raw, it) }
    }

    private fun computeCacheKey(entityType: String, artist: String, albumOrTitle: String): String {
        val normA = TrackNormalizer.normalizeArtist(artist)
        val normB = TrackNormalizer.normalizeTitle(albumOrTitle)
        // ART_RULES_VERSION: bump when matching rules change so covers resolved under old rules are not reused.
        return when (entityType) {
            "artist" -> "$ART_RULES_VERSION|artist:$normA"
            else -> "$ART_RULES_VERSION|album:$normA|${normB.ifBlank { normA }}"
        }
    }

    private val coverKeeper = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    @Volatile private var settling: Pair<String, Int>? = null

    /**
     * Saves the player's own cover, so a played album has it after a restart too. A player can announce the new song a moment before
     * its cover, so the picture is kept only if the same album still shows the same picture a few seconds later.
     */
    private fun keepPlayerCover(key: String, bmp: Bitmap) {
        val seen = key to PlayerCover.fingerprint(bmp)
        if (settling == seen) return
        val before = settling
        settling = seen
        // The picture of the album before, under a new name: wait for the player to send the right one.
        if (before != null && before.first != key && before.second == seen.second) return
        coverKeeper.launch {
            kotlinx.coroutines.delay(PLAYER_COVER_SETTLE_MS)
            if (settling == seen && !bmp.isRecycled && PlayerCover.usable(bmp.width, bmp.height) && isThisAlbumsOwn(key, seen.second)) writeThumb(key, bmp)
        }
    }

    /**
     * Many players send the same picture for every album without a cover. The second album that brings it gives it away: it is
     * forgotten for the first one too and never kept again.
     */
    private fun isThisAlbumsOwn(key: String, print: Int): Boolean = synchronized(coverKeeper) {
        val sp = appContext.getSharedPreferences("player_covers", Context.MODE_PRIVATE)
        val before = sp.getString("$print", null)
        when {
            before == key -> true
            // One album under several song artists, as on a compilation.
            before.orEmpty().isNotEmpty() && before.orEmpty().substringAfterLast('|') == key.substringAfterLast('|') -> true
            before == null -> { sp.edit().apply { if (sp.all.size > 3_000) clear() }.putString("$print", key).apply(); true }
            else -> { if (before.isNotEmpty()) { thumbFile(before).delete(); memCache.remove(before); liveBitmaps.remove(before) }; sp.edit().putString("$print", "").apply(); false }
        }
    }

    /** [keep]: the picture is an album cover, not a frame of a video. */
    fun captureMediaMetadataArt(artist: String, album: String, metadata: MediaMetadata?, keep: Boolean = false) {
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
            if (keep && album.isNotBlank()) keepPlayerCover(key, scaled)
        } else if (!uriStr.isNullOrBlank() && uriStr.startsWith("http", ignoreCase = true)) {
            val key = buildCacheKey("album", artist, album)
            liveUris.put(key, uriStr)
        }
    }

    /** Asks again for covers under [root] that did not arrive, for example because the phone was offline. */
    fun retryMissing(root: android.view.ViewGroup) {
        for (i in 0 until root.childCount) when (val v = root.getChildAt(i)) {
            is android.view.ViewGroup -> retryMissing(v)
            is ImageView -> if (v.imageTintList != null && !isLoading(v)) (v.getTag(R.id.cover_retry) as? Function0<*>)?.invoke()
        }
    }

    /** True while a cover asked for by this view is still on its way. */
    fun isLoading(imageView: ImageView): Boolean = bindJobs[imageView]?.isActive == true

    fun bindArtwork(
        imageView: ImageView,
        scope: CoroutineScope,
        entityType: String,
        artist: String,
        albumOrTitle: String,
        directUrl: String = "",
        discogsToken: String = "",
        placeholderRes: Int = R.drawable.ic_music_note,
        hints: ArtHints = ArtHints(),
    ) {
        imageView.animate().cancel()
        bindJobs.remove(imageView)?.cancel()
        imageView.alpha = 1f
        val placeholderTint = android.content.res.ColorStateList.valueOf(
            androidx.core.content.ContextCompat.getColor(imageView.context, R.color.app_text_secondary)
        )
        if (artist.isBlank() && directUrl.isBlank()) {
            imageView.tag = null
            imageView.setBackgroundColor(androidx.core.content.ContextCompat.getColor(imageView.context, R.color.app_card_alt))
            imageView.imageTintList = placeholderTint
            imageView.setImageResource(placeholderRes)
            imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE
            return
        }
        val key = buildCacheKey(entityType, artist, albumOrTitle)
        imageView.tag = key
        imageView.setTag(R.id.cover_retry, { bindArtwork(imageView, scope, entityType, artist, albumOrTitle, directUrl, discogsToken, placeholderRes, hints) })

        val instant = memCache.get(key) ?: liveBitmaps.get(key)
        if (instant != null && !instant.isRecycled) {
            imageView.setBackgroundColor(androidx.core.content.ContextCompat.getColor(imageView.context, R.color.app_card_alt))
            imageView.imageTintList = null
            imageView.scaleType = ImageView.ScaleType.CENTER_CROP
            imageView.setImageBitmap(instant)
            return
        }

        imageView.setBackgroundColor(DesignMotion.placeholderColor(
            androidx.core.content.ContextCompat.getColor(imageView.context, R.color.app_card_alt), key))
        imageView.imageTintList = placeholderTint
        imageView.setImageResource(placeholderRes)
        imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE

        val askedAt = android.os.SystemClock.uptimeMillis()
        bindJobs[imageView] = scope.launch {
            val bmp = withContext(Dispatchers.IO) {
                resolveBitmap(key, entityType, artist, albumOrTitle, directUrl.ifBlank { liveUris.get(key).orEmpty() }, discogsToken, hints)
            }
            if (imageView.tag == key && bmp != null && !bmp.isRecycled) {
                imageView.imageTintList = null
                imageView.scaleType = ImageView.ScaleType.CENTER_CROP
                imageView.setImageBitmap(bmp)
                // Soft fade-in for covers that took a while. One already on the phone just appears: fading it would look like loading.
                if (android.os.SystemClock.uptimeMillis() - askedAt > INSTANT_COVER_MS) {
                    imageView.alpha = 0f
                    imageView.animate().alpha(1f).setDuration(160L).start()
                }
            }
        }
    }

    /** Reads a cover already saved on the phone into memory ahead of scrolling. Never uses the network. */
    fun prefetchSaved(scope: CoroutineScope, artist: String, albumOrTitle: String) {
        if (artist.isBlank()) return
        val key = buildCacheKey("album", artist, albumOrTitle)
        if (memCache.get(key) != null || liveBitmaps.get(key) != null) return
        scope.launch(Dispatchers.IO) { readThumb(key)?.let { memCache.put(key, it) } }
    }

    /** Warms the memory cache for covers that are about to scroll into view, so they bind instantly. */
    fun prefetch(
        scope: CoroutineScope,
        entityType: String,
        artist: String,
        albumOrTitle: String,
        directUrl: String = "",
        discogsToken: String = "",
        hints: ArtHints = ArtHints(),
    ) {
        if (artist.isBlank() && directUrl.isBlank()) return
        val key = buildCacheKey(entityType, artist, albumOrTitle)
        if (memCache.get(key) != null || liveBitmaps.get(key) != null) return
        scope.launch(Dispatchers.IO) {
            resolveBitmap(key, entityType, artist, albumOrTitle, directUrl.ifBlank { liveUris.get(key).orEmpty() }, discogsToken, hints)
        }
    }

    suspend fun resolveBitmap(
        cacheKey: String,
        entityType: String,
        artist: String,
        albumOrTitle: String,
        directUrl: String = "",
        discogsToken: String = "",
        hints: ArtHints = ArtHints(),
    ): Bitmap? {
        val deferred = CompletableDeferred<Bitmap?>()
        while (true) {
            memCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return it }
            liveBitmaps.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return it }
            val running = inFlight.putIfAbsent(cacheKey, deferred) ?: break
            try {
                return running.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                // The row that started this load scrolled away. This caller still wants the cover, so it takes over.
                kotlin.coroutines.coroutineContext.ensureActive()
            }
        }

        return try {
            val bmp = resolveUncached(cacheKey, entityType, artist, albumOrTitle, directUrl, discogsToken, hints)
            if (bmp != null && !bmp.isRecycled) {
                bmp.prepareToDraw() // hands it to the graphics chip now, not in the middle of a scroll
                memCache.put(cacheKey, bmp)
                writeThumb(if (directUrl.isBlank()) cacheKey else "$cacheKey|$directUrl", bmp)
            }
            deferred.complete(bmp)
            bmp
        } catch (t: Throwable) {
            inFlight.remove(cacheKey, deferred)
            if (t is kotlinx.coroutines.CancellationException) {
                deferred.cancel()
                throw t
            }
            deferred.complete(null)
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
        hints: ArtHints,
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

        // 4. Remote lookup bounded by concurrency gate.
        // Principle: open, identifier-based sources first (ListenBrainz / MusicBrainz / Cover Art Archive), then any
        // streamer catalogue that needs no account, then keyed services. Every candidate passes `candidateMatches`,
        // and a candidate whose image will not download does not end the search: the next source is tried.
        retryAfter[cacheKey]?.let { if (System.currentTimeMillis() < it) return null }
        // Lookups hold a lookup slot and downloads a download slot, so a slow image never stops other covers being found.
        // The error flag is per thread, and each step may resume on another one, so it is collected after every step.
        val quick = quickCover(entityType, artist, albumOrTitle, hints)
        if (quick.cover != null) {
            val (url, bmp) = quick.cover
            db.upsertArtworkCache(ArtworkCacheEntry(cacheKey = cacheKey, entityType = entityType, imageUrl = url, updatedAt = nowSec, status = "OK"))
            enforceCacheCeiling()
            return bmp
        }
        var hadError = quick.failed
        val lookupStarted = android.os.SystemClock.elapsedRealtime()
        fun <T> step(block: () -> T): T {
            lookupHadError.set(false)
            return try { block() } finally { if (lookupHadError.get() == true) hadError = true }
        }
        return run {
            val primary = TrackNormalizer.primaryArtist(artist)
            val sources: List<Pair<String, () -> ResolvedArtworkMeta?>> = if (entityType == "artist") {
                listOf(
                    "deezer" to { if (SourcePolicy.allowed("Deezer")) lookupDeezerArtistPic(primary) else null },
                    "spotify" to { lookupSpotifyOEmbed(hints.spotifyUri, wantType = "artist") },
                    "wikipedia" to { lookupWikipediaArtistThumb(primary) },
                    ITUNES_SOURCE to { if (SourcePolicy.allowed("iTunes Search")) lookupItunesAlbumMeta(primary, "") else null },
                )
            } else {
                // Working out which album a lone track belongs to costs several slow, queued calls. A known album never needs it,
                // and a track needs it only when its own name found nothing.
                val trackAlbum by lazy { if (hints.albumKnown) "" else crossVerifyTrackAlbum(primary, albumOrTitle, discogsToken) }
                listOf(
                    // A release id already on the scrobble names its Cover Art Archive image directly: no search, no queue.
                    "release-id" to { if (hints.releaseMbid.isNotBlank()) ResolvedArtworkMeta(imageUrl = "https://coverartarchive.org/release/${hints.releaseMbid}/front-250") else null },
                    "listenbrainz" to { lookupListenBrainzCover(primary, albumOrTitle, hints.recordingMbid, entityType) },
                    MB_SOURCE to { null },
                    BANDCAMP_SOURCE to { null },
                    "spotify" to { lookupSpotifyOEmbed(hints.spotifyUri, wantType = "track") },
                    MB_TRACK_SOURCE to { trackAlbum.takeIf { it.isNotBlank() }?.let { ResolvedArtworkMeta(imageUrl = "", albumName = it) } },
                    ITUNES_SOURCE to { if (SourcePolicy.allowed("iTunes Search")) lookupItunesAlbumMeta(primary, trackAlbum.ifBlank { albumOrTitle }) else null },
                    "deezer" to { if (SourcePolicy.allowed("Deezer")) lookupDeezerAlbumMeta(primary, trackAlbum.ifBlank { albumOrTitle }) else null },
                )
            }

            /** Release groups for this name, as images to try. Waiting for the shared search holds no lookup slot. */
            suspend fun fromMusicBrainz(name: String): List<ResolvedArtworkMeta> {
                val answer = releaseGroups.find(primary, name)
                if (answer.failed) hadError = true
                return answer.ids.map { ResolvedArtworkMeta(imageUrl = "https://coverartarchive.org/release-group/$it/front-250") }
            }

            var meta: ResolvedArtworkMeta? = null
            var bmp: Bitmap? = null
            var group = ""
            val steps = ArrayList<String>()
            search@ for ((name, lookup) in sources) {
                val t0 = android.os.SystemClock.elapsedRealtime()
                val found: List<ResolvedArtworkMeta> = when (name) {
                    MB_SOURCE -> fromMusicBrainz(albumOrTitle).also { group = it.firstOrNull()?.imageUrl.orEmpty().substringAfter("/release-group/", "").substringBefore('/') }
                    // Independent releases often have a Bandcamp page and no archived cover. MusicBrainz says which page is the album's own.
                    BANDCAMP_SOURCE -> if (group.isBlank()) emptyList() else {
                        ServiceGates.MUSICBRAINZ.await()
                        listOfNotNull(step { runCatching { lookupBandcamp(group, albumOrTitle) }.getOrNull() })
                    }
                    // iTunes calls are spaced seconds apart: they queue on their own, never in a slot another cover could use.
                    ITUNES_SOURCE -> listOfNotNull(itunesGate.withPermit { step { runCatching { lookup() }.getOrNull() } })
                    else -> {
                        val m = lookupGate.withPermit { step { runCatching { lookup() }.getOrNull() } }
                        if (name == MB_TRACK_SOURCE && m != null) fromMusicBrainz(m.albumName) else listOfNotNull(m)
                    }
                }
                val t1 = android.os.SystemClock.elapsedRealtime()
                if (t1 - t0 > 5) steps.add("$name ask ${t1 - t0}")
                for (m in found) {
                    if (m.imageUrl.isBlank()) continue
                    val t2 = android.os.SystemClock.elapsedRealtime()
                    // The Cover Art Archive hands off to archive.org, which can be slow: give the direct path a short budget, then move on.
                    val b = downloadGate.withPermit { step { downloadBitmap(m.imageUrl, if (name == "release-id") DIRECT_COVER_BUDGET_MS else 0L) } }
                    steps.add("$name image ${android.os.SystemClock.elapsedRealtime() - t2}${if (b == null) " none" else ""}")
                    if (b != null) {
                        android.util.Log.i("Covers", "$name found after ${android.os.SystemClock.elapsedRealtime() - lookupStarted} ms (${steps.joinToString()})")
                        meta = m; bmp = b; break@search
                    }
                }
            }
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
                android.util.Log.i("Covers", "nothing after ${android.os.SystemClock.elapsedRealtime() - lookupStarted} ms (${steps.joinToString()})")
                // A network error, rate limit or failed download is not proof that no cover exists: retry next time.
                if (hadError) {
                    // Not proof there is no cover, but do not run the whole chain again on the very next redraw.
                    retryAfter[cacheKey] = System.currentTimeMillis() + RETRY_AFTER_MS
                } else {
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

    private class Quick(val cover: Pair<String, Bitmap>?, val failed: Boolean)

    private val fast = FastCovers(CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)) { url, body, json ->
        val req = Request.Builder().url(url).header("User-Agent", AppMeta.USER_AGENT)
            .post(body.toRequestBody((if (json) "application/json" else "application/x-www-form-urlencoded").toMediaType()))
            .apply { if (url.startsWith("https://api.listenbrainz.org/")) SecurePrefs.getSecret(appContext, "lb_token").trim().let { if (it.isNotBlank()) header("Authorization", "Token $it") } }.build()
        var answer: String? = null
        // ListenBrainz sometimes presents another site's certificate. That connection is refused, never trusted; the next one is usually right.
        for (attempt in 1..3) {
            val wrongServer = runCatching {
                (if (openSlowly(req.url.host)) patientClient else quickClient).newCall(req).execute().use { r ->
                    if (r.isSuccessful) answer = HttpLimits.textOrEmpty(r, 2_000_000L).ifBlank { null }
                    else android.util.Log.i("Covers", "${req.url.host} answered ${r.code}")
                }
            }.onFailure { android.util.Log.i("Covers", "${req.url.host} did not answer: ${it.javaClass.simpleName}") }.exceptionOrNull() is javax.net.ssl.SSLPeerUnverifiedException
            if (!wrongServer) break
        }
        answer
    }

    /** Same connections as every other call, but gives up early: the slower routes are still there. */
    private val quickClient by lazy { httpClient.newBuilder().callTimeout(QUICK_CALL_MS, TimeUnit.MILLISECONDS).build() }

    /**
     * These servers can take ten seconds to open a connection and then answer in half a second. Giving up halfway throws the
     * connection away and the next cover pays for it all again, so it is left to finish; every later request shares it.
     */
    private fun openSlowly(host: String) = host.endsWith("listenbrainz.org") || host.endsWith("musicbrainz.org")
    private val patientClient by lazy { httpClient.newBuilder().callTimeout(PATIENT_CALL_MS, TimeUnit.MILLISECONDS).build() }

    /** One shared request finds the covers of a whole screen, and the images come from fast servers. */
    private suspend fun quickCover(entityType: String, artist: String, name: String, hints: ArtHints): Quick = kotlinx.coroutines.coroutineScope {
        val primary = TrackNormalizer.primaryArtist(artist)
        if (primary.isBlank() || (entityType != "artist" && name.isBlank())) return@coroutineScope Quick(null, false)
        val started = android.os.SystemClock.elapsedRealtime()
        var failed = false
        var named = 0L
        suspend fun image(url: String, from: String): Quick? {
            named = android.os.SystemClock.elapsedRealtime() - started
            val b = downloadGate.withPermit { kotlinx.coroutines.runInterruptible(Dispatchers.IO) { lookupHadError.set(false); downloadBitmap(url).also { if (lookupHadError.get() == true) failed = true } } } ?: return null
            android.util.Log.i("Covers", "$from found after ${android.os.SystemClock.elapsedRealtime() - started} ms (named after $named)")
            return Quick(url to b, false)
        }
        val album = if (entityType == "artist") "" else if (hints.albumKnown) name else ""
        val track = if (entityType == "artist") "" else hints.track.ifBlank { if (hints.albumKnown) "" else name }
        val song = FastCovers.Song(artist, album, track, hints.recordingMbid)
        // Both routes start together and the first cover wins, so one slow or silent service holds nothing up.
        val routes = listOf<suspend () -> Quick?>(
            suspend {
                val a = when {
                    entityType == "artist" || album.isNotBlank() -> fast.page(primary, album)
                    track.isNotBlank() -> fast.pageOfSong(song)
                    else -> null
                }
                if (a?.failed == true) failed = true
                a?.value?.let { image(it, "wikipedia") }
            },
            suspend {
                val ids = when {
                    track.isBlank() -> emptyList()
                    hints.spotifyUri.isNotBlank() -> listOfNotNull(Regex("track[:/]([A-Za-z0-9]{22})").find(hints.spotifyUri)?.groupValues?.get(1))
                    else -> fast.tracks(song).also { if (it.failed) failed = true }.value.orEmpty()
                }
                ids.take(2).firstNotNullOfOrNull { id ->
                    songPageGate.withPermit {
                        kotlinx.coroutines.runInterruptible(Dispatchers.IO) { lookupHadError.set(false); executeGetText("https://open.spotify.com/oembed?url=spotify:track:$id").also { if (lookupHadError.get() == true) failed = true } }
                    }?.let { FastCovers.oEmbedCover(it, track) }?.let { image(it, "spotify") }
                }
            },
        )
        val answers = kotlinx.coroutines.channels.Channel<Quick?>(routes.size)
        val jobs = routes.map { route ->
            launch {
                val q = try { route() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { failed = true; null }
                answers.send(q)
            }
        }
        var won: Quick? = null
        for (k in routes.indices) {
            won = answers.receive() ?: continue
            // A streaming catalogue often files a song under a collection. When no album was named, the original album gets a moment to answer.
            if (k == 0 && album.isBlank() && track.isNotBlank() && "wikimedia.org" !in won!!.cover!!.first) won = kotlinx.coroutines.withTimeoutOrNull((QUICK_TARGET_MS - (android.os.SystemClock.elapsedRealtime() - started)).coerceIn(0L, 500L)) { answers.receive() } ?: won
            break
        }
        jobs.forEach { it.cancel() }
        won ?: Quick(null, failed)
    }

    /** The cover shown on the album's own Bandcamp page, when MusicBrainz links one. */
    private fun lookupBandcamp(releaseGroup: String, album: String): ResolvedArtworkMeta? {
        val links = executeGetText("https://musicbrainz.org/ws/2/release?release-group=$releaseGroup&inc=url-rels&fmt=json&limit=25") ?: return null
        val page = FastCovers.bandcampPage(links) ?: return null
        val html = executeGetText(page) ?: return null
        return FastCovers.bandcampCover(html, album)?.let { ResolvedArtworkMeta(imageUrl = it) }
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
                ServiceGates.DISCOGS.awaitBlocking()
                val body = executeGetText("https://api.discogs.com/database/search?artist=$aEnc&track=$tEnc&type=master&per_page=3", "Discogs token=$discogsToken")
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
            for (i in 0 until data.length()) {
                val o = data.optJSONObject(i) ?: continue
                if (!candidateMatches(artist, album, o.optJSONObject("artist")?.optString("name").orEmpty(), o.optString("title", ""))) continue
                val cover = o.optString("cover_big", "").ifBlank { o.optString("cover_medium", "") }
                if (cover.isNotBlank()) return ResolvedArtworkMeta(imageUrl = cover)
            }
            null
        }.getOrNull()
    }


    /** MusicBrainz asks for at most 1 request per second; the gate is shared with every other MusicBrainz caller. */
    private fun throttleMusicBrainz() = ServiceGates.MUSICBRAINZ.awaitBlocking()

    /** MusicBrainz release-group search shared between covers, then the Cover Art Archive front image (open, no key). */
    private val releaseGroups = ReleaseGroupBatcher(
        CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO),
        awaitSlot = { ServiceGates.MUSICBRAINZ.await() },
        search = { q, limit ->
            val url = "https://musicbrainz.org/ws/2/release-group?query=${URLEncoder.encode(q, "UTF-8")}&fmt=json&limit=$limit"
            // A busy server answers 503 now and then. Another turn, a little later each time, is cheaper than a missing cover.
            executeGetText(url) ?: run { throttleMusicBrainz(); executeGetText(url) } ?: run { Thread.sleep(2_500L); throttleMusicBrainz(); executeGetText(url) }
        },
    )

    /**
     * ListenBrainz first. With a recording MBID (any ListenBrainz listen or pick has one) the public metadata endpoint
     * names the exact release and its Cover Art Archive image id. Without one, the authenticated lookup uses the
     * user's own token (entered once in Settings, stored encrypted on this device only).
     */
    private fun lookupListenBrainzCover(artist: String, album: String, recordingMbid: String, entityType: String = "track"): ResolvedArtworkMeta? {
        if (recordingMbid.isNotBlank()) {
            val json = JSONObject().put("recording_mbids", org.json.JSONArray().put(recordingMbid)).put("inc", "release").toString()
            val req = Request.Builder().url("https://api.listenbrainz.org/1/metadata/recording/")
                .header("User-Agent", AppMeta.USER_AGENT)
                .post(json.toRequestBody("application/json".toMediaType())).build()
            val body = runCatching {
                httpClient.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) { if (r.code == 429 || r.code >= 500) lookupHadError.set(true); null } else r.body?.string()
                }
            }.onFailure { lookupHadError.set(true) }.getOrNull() ?: return null
            val rel = runCatching { JSONObject(body).optJSONObject(recordingMbid)?.optJSONObject("release") }.getOrNull() ?: return null
            coverFromLbRelease(rel, artist, album)?.let { return it }
        }
        // Never feed an album title into the recording lookup: it can match a single or greatest-hits track instead of the album.
        if (entityType == "album") return null
        val token = SecurePrefs.getSecret(appContext, "lb_token")
        if (token.isNotBlank() && artist.isNotBlank() && album.isNotBlank()) {
            val url = "https://api.listenbrainz.org/1/metadata/lookup/?artist_name=${URLEncoder.encode(artist, "UTF-8")}" +
                "&recording_name=${URLEncoder.encode(album, "UTF-8")}"
            val req = Request.Builder().url(url).header("User-Agent", AppMeta.USER_AGENT)
                .header("Authorization", "Token ${token.trim()}").get().build()
            val body = runCatching {
                httpClient.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) { if (r.code == 429 || r.code >= 500) lookupHadError.set(true); null } else r.body?.string()
                }
            }.getOrNull() ?: return null
            val o = runCatching { JSONObject(body) }.getOrNull() ?: return null
            val relMbid = o.optString("release_mbid", "")
            val relName = o.optString("release_name", "")
            val wantLow = album.lowercase(Locale.US)
            val gotLow = relName.lowercase(Locale.US)
            val compilationMismatch = relName.isNotBlank() &&
                listOf("greatest hits", "very best", "best of", "anthology").any { it in gotLow && it !in wantLow }
            // The lookup is fuzzy: require its own answer to match the artist, recording and (when given) non-compilation release.
            if (relMbid.isNotBlank() && !compilationMismatch &&
                candidateMatches(artist, "", o.optString("artist_credit_name", ""), "") &&
                (relName.isBlank() || candidateMatches(artist, album, o.optString("artist_credit_name", ""), relName)) &&
                TrackNormalizer.normalizeTitle(o.optString("recording_name", "")).let { it.isNotBlank() && it == TrackNormalizer.normalizeTitle(album) }
            ) {
                return ResolvedArtworkMeta(imageUrl = "https://coverartarchive.org/release/$relMbid/front-250", year = o.optInt("year", 0))
            }
        }
        return null
    }

    private fun coverFromLbRelease(rel: JSONObject, wantArtist: String, wantAlbum: String): ResolvedArtworkMeta? {
        val caaRelease = rel.optString("caa_release_mbid", "")
        val caaId = rel.optLong("caa_id", 0L)
        val relName = rel.optString("name", "")
        val wantLow = wantAlbum.lowercase(Locale.US)
        val gotLow = relName.lowercase(Locale.US)
        if (wantAlbum.isNotBlank() && relName.isNotBlank() &&
            listOf("greatest hits", "very best", "best of", "anthology").any { it in gotLow && it !in wantLow }
        ) return null
        // The release named by ListenBrainz belongs to the recording, so vet it against the artist (and reject compilations for specific albums).
        if (!candidateMatches(wantArtist, "", rel.optString("album_artist_name", wantArtist), "")) return null
        val yr = rel.optInt("year", 0)
        return when {
            caaRelease.isNotBlank() && caaId > 0L -> ResolvedArtworkMeta(imageUrl = "https://coverartarchive.org/release/$caaRelease/$caaId-250.jpg", year = yr)
            rel.optString("mbid", "").isNotBlank() -> ResolvedArtworkMeta(imageUrl = "https://coverartarchive.org/release/${rel.optString("mbid")}/front-250", year = yr)
            else -> null
        }
    }

    /** Spotify's public oEmbed needs no account or key; the track URI comes from the user's own ListenBrainz/Spotify listens. */
    private fun lookupSpotifyOEmbed(spotifyUri: String, wantType: String): ResolvedArtworkMeta? {
        val m = Regex("(?:spotify:|open\\.spotify\\.com/)(track|album|artist)[:/]([A-Za-z0-9]{10,})").find(spotifyUri) ?: return null
        if (wantType == "artist" && m.groupValues[1] != "artist") return null
        val body = executeGetText("https://open.spotify.com/oembed?url=spotify:${m.groupValues[1]}:${m.groupValues[2]}") ?: return null
        val thumb = runCatching { JSONObject(body).optString("thumbnail_url", "") }.getOrDefault("")
        return thumb.takeIf { it.startsWith("https://") }?.let { ResolvedArtworkMeta(imageUrl = it) }
    }

    /** Wikipedia page thumbnail for an artist (freely licensed in most cases). Accepted only if the page is about a musician. */
    private fun lookupWikipediaArtistThumb(artist: String): ResolvedArtworkMeta? {
        if (artist.isBlank()) return null
        val title = URLEncoder.encode(artist.trim().replace(" ", "_"), "UTF-8")
        val body = executeGetText("https://en.wikipedia.org/api/rest_v1/page/summary/$title") ?: return null
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val blurb = (o.optString("description", "") + " " + o.optString("extract", "").take(240)).lowercase(Locale.US)
        val musical = listOf("musician", "singer", "band", "pianist", "saxophon", "guitarist", "drummer", "composer", "trumpet", "rapper", "vocalist", "duo", "trio", "group")
        if (musical.none { it in blurb }) return null
        if (!candidateMatches(artist, "", o.optString("title", ""), "")) return null
        val src = o.optJSONObject("thumbnail")?.optString("source", "").orEmpty()
        return src.takeIf { it.startsWith("https://") }?.let { ResolvedArtworkMeta(imageUrl = it) }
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

    /** Set when a lookup hit a network error or a rate limit/server error, so the miss is not cached as "no art exists". */
    private val lookupHadError = ThreadLocal<Boolean>()

    private fun executeGetText(url: String, auth: String = ""): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", AppMeta.USER_AGENT)
            .apply { if (auth.isNotBlank()) header("Authorization", auth) }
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

    private fun downloadBitmap(url: String, budgetMs: Long = 0L): Bitmap? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", AppMeta.USER_AGENT)
            .get().build()
        // The budget applies to waiting for data: cutting off a connection that is still opening throws it away, and the next cover pays again.
        val callClient = if (budgetMs > 0L) httpClient.newBuilder().readTimeout(budgetMs, TimeUnit.MILLISECONDS).build() else httpClient
        callClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                // 404 means "this source has no image"; anything else may be temporary.
                if (resp.code == 403 || resp.code == 429 || resp.code >= 500) lookupHadError.set(true)
                return@use null
            }
            val bytes = resp.body?.bytes() ?: return@use null
            decodeDownsampled(bytes, 280)
        }
    }.onFailure { lookupHadError.set(true) }.getOrNull()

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

    companion object {
        private const val MB_SOURCE = "musicbrainz"
        private const val BANDCAMP_SOURCE = "bandcamp"
        private const val MB_TRACK_SOURCE = "musicbrainz-track"
        private const val ITUNES_SOURCE = "itunes"
        /** A cover that arrives sooner than this came from the phone, not the network. */
        private const val INSTANT_COVER_MS = 120L
        private const val PLAYER_COVER_SETTLE_MS = 4_000L
        private const val POSITIVE_TTL_SEC = 30L * 24L * 3600L
        private const val NEGATIVE_TTL_SEC = 24L * 3600L

        /** Default user ceiling: covers seen once should not have to be fetched again. The phone may still clear it when space runs out. */
        const val DEFAULT_CACHE_CEILING_MB = 300
        const val MIN_CACHE_CEILING_MB = 32
        const val MAX_CACHE_CEILING_MB = 300

        /** OkHttp's disk cache size is fixed; raising the user ceiling only changes how much we keep. */
        const val DIRECT_COVER_BUDGET_MS = 10_000L
        /** A cover should be on screen within two seconds, drawing included. */
        private const val QUICK_TARGET_MS = 1_600L
        private const val QUICK_CALL_MS = 4_000L
        private const val PATIENT_CALL_MS = 16_000L
        const val RETRY_AFTER_MS = 60_000L
        const val OKHTTP_CACHE_MAX_BYTES = 300L * 1024L * 1024L

        /** Values offered in Settings (Agent A owns the picker). */
        val CACHE_CEILING_CHOICES: List<Int> = listOf(32, 64, 128, 200, 300)

        @Volatile
        private var instance: ArtworkRepository? = null

        fun get(context: Context): ArtworkRepository =
            instance ?: synchronized(this) {
                instance ?: ArtworkRepository(context).also { instance = it }
            }

        /** 3: LB/MB/CAA first, Spotify/Wikipedia fallbacks, every candidate vetted by [candidateMatches]; v1 took the first hit. */
        const val ART_RULES_VERSION = "v3"

        /** Same key [buildCacheKey] gives an album, usable without an instance. */
        fun albumCacheKey(artist: String, album: String): String {
            val normA = TrackNormalizer.normalizeArtist(artist)
            val normB = TrackNormalizer.normalizeTitle(album)
            return "$ART_RULES_VERSION|album:$normA|${normB.ifBlank { normA }}"
        }

        /**
         * The single gate for any cover candidate from any provider. A candidate is accepted only if its artist matches
         * and, when an album/track was asked for, its album (or track) matches too. Blank candidate fields are not
         * evidence of a match when the target is set.
         */
        internal fun candidateMatches(
            targetArtist: String, targetAlbum: String,
            candArtist: String, candAlbum: String, candTrack: String = "",
        ): Boolean {
            val wantA = TrackNormalizer.normalizeArtist(targetArtist)
            val wantAlb = TrackNormalizer.normalizeTitle(targetAlbum)
            val gotA = TrackNormalizer.normalizeArtist(candArtist)
            val gotAlb = TrackNormalizer.normalizeTitle(candAlbum)
            val gotTrack = TrackNormalizer.normalizeTitle(candTrack)
            val artistOk = wantA.isBlank() || (gotA.isNotBlank() && (gotA == wantA || wantA in gotA || gotA in wantA))
            if (!artistOk) return false
            if (wantAlb.isBlank()) return true
            val albumOk = gotAlb.isNotBlank() && (gotAlb == wantAlb || wantAlb in gotAlb || gotAlb in wantAlb)
            return albumOk || (gotTrack.isNotBlank() && gotTrack == wantAlb)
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
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val art100 = o.optString("artworkUrl100", "").trim()
                if (art100.isBlank()) continue
                val url = art100.replace("100x100bb", "300x300bb")
                val relDate = o.optString("releaseDate", "").take(10)
                val yr = relDate.take(4).toIntOrNull() ?: 0
                val genre = o.optString("primaryGenreName", "").trim()
                val meta = ResolvedArtworkMeta(url, relDate, yr, genre)
                if (candidateMatches(targetArtist, targetAlbum, o.optString("artistName", ""),
                        o.optString("collectionName", ""), o.optString("trackName", ""))) return meta
            }
            null
        }.getOrNull()

    }
}
