package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.flow.update
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

data class QueuedScrobbleRow(
    val id: Long,
    val destination: String, // "LB" or "LASTFM"
    val payloadJson: String,
    val listenedAt: Long,
    val retryCount: Int,
)

data class HistoryListenRow(
    val id: Long,
    val source: String,
    val artist: String,
    val title: String,
    val album: String,
    val normArtist: String,
    val normTitle: String,
    val durationMs: Long,
    val listenedAt: Long,
    val recordingMbid: String,
    val releaseMbid: String,
    val spotifyUri: String,
    val genres: List<String>,
    val pillar: String,
    val theme: String,
    val loved: Boolean,
)

data class ArtistTagsEntry(
    val normArtist: String,
    val displayArtist: String,
    val tags: List<String>,
    val genres: List<String>,
    val enaoX: Double?,
    val enaoY: Double?,
    val enaoCluster: String,
    val updatedAt: Long,
)

data class ListeningListItem(
    val id: Long,
    val artist: String,
    val title: String,
    val album: String,
    val sourceHint: String,
    val recordingMbid: String,
    val spotifyUri: String,
    val addedAt: Long,
    val notes: String,
)

data class UserPillar(
    val id: Long,
    val name: String,
    val keywords: List<String>,
    val sortOrder: Int,
)

data class AlbumGoalItem(
    val id: Long,
    val artist: String,
    val album: String,
    val targetTracks: Int,
    val reason: String,
    val addedAt: Long,
    val completed: Boolean,
    val heardTracks: Int = 0,
)

data class ArtworkCacheEntry(
    val cacheKey: String,
    val entityType: String, // "album" or "artist"
    val imageUrl: String,
    val releaseDate: String = "",
    val year: Int = 0,
    val genre: String = "",
    val stylesCsv: String = "",
    val updatedAt: Long,
    val status: String, // "OK" or "MISS"
)

data class SeedArtistEntry(
    val normArtist: String,
    val displayArtist: String,
    val sourceMask: String, // comma-separated: DRIVE,LOCAL,SPOTIFY,HISTORY
    val genres: List<String> = emptyList(),
    val styles: List<String> = emptyList(),
    val ownedAlbums: List<String> = emptyList(),
    val updatedAt: Long,
)

data class MusicHistoryEvent(
    val eventDate: String, // "MM-dd"
    val cacheKey: String,
    val title: String,
    val subtitle: String,
    val entityType: String, // "album" or "artist" or "event"
    val artist: String,
    val album: String = "",
    val year: Int = 0,
    val imageUrl: String = "",
    val sourceLabel: String = "",
    val updatedAt: Long = 0L,
    /** One of the universal genres (GenreVocab), or blank when unknown. */
    val genre: String = "",
)

/**
 * Reads page after page until one comes back with fewer than [size] rows. [page] gets the key of the last row read (null at first) and
 * returns how many rows it read and the key of its last one. One long grouped or sorted cursor starts over for every window it fills.
 */
internal inline fun <K : Any> eachPage(size: Int, page: (after: K?) -> Pair<Int, K?>) {
    var after: K? = null
    while (true) {
        val (read, last) = page(after)
        if (read < size || last == null || last == after) return
        after = last
    }
}

/** One value worked out from a table and kept until the table's version moves. */
internal class VersionedMemo<V : Any>(private val version: () -> Long) {
    @Volatile private var kept: Pair<Long, V>? = null

    fun get(read: () -> V): V {
        kept?.let { if (it.first == version()) return it.second }
        return synchronized(this) {
            val now = version() // before reading, so a write during the read is not missed
            kept?.takeIf { it.first == now }?.second ?: read().also { kept = now to it }
        }
    }
}

class DynamoDbHelper private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    @Volatile
    private var sourceCacheChecked = false

    /** Moves on with every play added, changed or removed, so every figure on screen knows when it is out of date. Starts anew with the app. */
    val historyVersion = kotlinx.coroutines.flow.MutableStateFlow(System.currentTimeMillis())
    /** Moves with every record saved or taken off the Listening List, from whatever screen. */
    val savedVersion = java.util.concurrent.atomic.AtomicLong(0L)
    val tagsVersion = java.util.concurrent.atomic.AtomicLong(0L)
    /** Artists looked up without finding a genre. No figure changes, so the page is not drawn again, but they must not be asked for again. */
    private val tagsLookedUp = java.util.concurrent.atomic.AtomicLong(0L)
    /** Moves on when a MusicBrainz id was saved that changes no figure. Only links, covers and "is this the same song" depend on it. */
    internal val idsVersion = java.util.concurrent.atomic.AtomicLong(0L)
    private val tagsMemo = VersionedMemo<Map<String, ArtistTagsEntry>> { tagsVersion.get() * 1_000_000L + tagsLookedUp.get() }
    private val appContext = context.applicationContext
    private val leftOut by lazy { LeftOutPlays(appContext, ::getAppState, { k, v -> putAppState(k, v) }, ::historyChanged) }

    /** Row ids that are not music and so count in no figure. Also brings the table the queries use up to date. */
    fun leftOutIds(): Set<Long> = leftOut.ids(writableDatabase, historyVersion.value)

    /** Second copies of a play already in the history. Lists leave them out as the figures do. */
    fun copyIds(): Set<Long> { leftOutIds(); return leftOut.copies }

    /** Channels from video sites, for the listener to judge. */
    internal fun videoChannels(): List<MusicRule.Channel> = LeftOutPlays.channels(readableDatabase)

    fun marksChanged() = historyChanged()

    /** Whether the app's own rule, without the listener's mark, leaves out every play of the artist. */
    fun allLeftOut(normArtist: String): Boolean {
        val out = LeftOutPlays.find(readableDatabase, MusicMarks.notMusic(appContext) - normArtist, MusicMarks.music(appContext) - normArtist)
        var plays = 0; var left = 0
        readableDatabase.rawQuery("SELECT id FROM scrobble_history WHERE norm_artist = ?", arrayOf(normArtist)).use { c -> while (c.moveToNext()) { plays++; if (c.getLong(0) in out) left++ } }
        return plays > 0 && left == plays
    }

    private fun historyChanged() { historyVersion.update { it + 1 } }

    /** What the figures were worked out from: the plays held and the state of the history. */
    fun historyStamp() = "${historyCount()}|${latestHistoryTs()}|${historyVersion.value}"

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    /**
     * Self-heal: a database already stamped v8 by an earlier build can lack app_state (Discover picks live there),
     * and onUpgrade never runs for it. Both statements are idempotent and cheap.
     */
    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (db.isReadOnly) return
        db.execSQL(APP_STATE_DDL)
        db.execSQL(LeftOutPlays.DDL)
        db.execSQL(DeletePlay.DDL)
        // source_cache is only a cache: if its schema is unreadable, rebuild it rather than fail every open.
        try {
            ensureSourceCacheTable(db)
        } catch (e: Exception) {
            runCatching {
                db.execSQL("DROP TABLE IF EXISTS source_cache")
                ensureSourceCacheTable(db)
            }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE pending_scrobbles (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                destination TEXT NOT NULL,
                payload_json TEXT NOT NULL,
                listened_at INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                retry_count INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_pending_dest_time ON pending_scrobbles(destination, listened_at ASC)")

        db.execSQL(
            """
            CREATE TABLE scrobble_history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                source TEXT NOT NULL,
                artist TEXT NOT NULL,
                title TEXT NOT NULL,
                album TEXT NOT NULL DEFAULT '',
                norm_artist TEXT NOT NULL,
                norm_title TEXT NOT NULL,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                listened_at INTEGER NOT NULL,
                recording_mbid TEXT NOT NULL DEFAULT '',
                release_mbid TEXT NOT NULL DEFAULT '',
                artist_mbids_json TEXT NOT NULL DEFAULT '[]',
                spotify_uri TEXT NOT NULL DEFAULT '',
                genres_json TEXT NOT NULL DEFAULT '[]',
                pillar TEXT NOT NULL DEFAULT '',
                theme TEXT NOT NULL DEFAULT '',
                loved INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_hist_time ON scrobble_history(listened_at DESC)")
        db.execSQL("CREATE INDEX idx_hist_norm ON scrobble_history(norm_artist, norm_title, listened_at)")
        createHistoryUniqueIndex(db)

        db.execSQL(
            """
            CREATE TABLE artist_tags_cache (
                norm_artist TEXT PRIMARY KEY,
                display_artist TEXT NOT NULL,
                tags_json TEXT NOT NULL DEFAULT '[]',
                genres_json TEXT NOT NULL DEFAULT '[]',
                enao_x REAL,
                enao_y REAL,
                enao_cluster TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE listening_list (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                artist TEXT NOT NULL,
                title TEXT NOT NULL,
                album TEXT NOT NULL DEFAULT '',
                norm_artist TEXT NOT NULL,
                norm_title TEXT NOT NULL,
                source_hint TEXT NOT NULL DEFAULT '',
                recording_mbid TEXT NOT NULL DEFAULT '',
                spotify_uri TEXT NOT NULL DEFAULT '',
                added_at INTEGER NOT NULL,
                notes TEXT NOT NULL DEFAULT '',
                UNIQUE(norm_artist, norm_title) ON CONFLICT REPLACE
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE user_pillars (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL UNIQUE,
                keywords_csv TEXT NOT NULL,
                sort_order INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        seedDefaultPillars(db)

        // v8: small durable app state that must never be evicted with the cache.
        db.execSQL(APP_STATE_DDL)
        db.execSQL(LeftOutPlays.DDL)
        db.execSQL(DeletePlay.DDL)

        // v8: per-source cache with TTL, conditional GET, single-flight.
        ensureSourceCacheTable(db)
        createAlbumGoalsTable(db)
        createV6Tables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createAlbumGoalsTable(db)
        }
        if (oldVersion < 3) {
            // Remove exact duplicates (keep the oldest row) so the unique index can be created.
            db.execSQL(
                """
                DELETE FROM scrobble_history WHERE id NOT IN (
                    SELECT MIN(id) FROM scrobble_history
                    GROUP BY source, norm_artist, norm_title, listened_at
                )
                """.trimIndent()
            )
            createHistoryUniqueIndex(db)
        }
        if (oldVersion < 4) {
            db.delete("user_pillars", "name = ?", arrayOf("Jazz, Soul & Blues"))
            seedDefaultPillars(db)
        }
        if (oldVersion < 5) {
            db.delete("user_pillars", "name = ?", arrayOf("Jazz, Soul & Blues"))
            db.execSQL("UPDATE user_pillars SET sort_order = 7, keywords_csv = REPLACE(keywords_csv, ',fusion,', ',indian fusion,') WHERE name = 'Indian & World'")
            db.execSQL("UPDATE user_pillars SET sort_order = 8 WHERE name = 'Pop & Hip-Hop'")
            seedDefaultPillars(db)
        }
        if (oldVersion < 6) {
            val legacyBuckets = arrayOf(
                "Rock & Alt",
                "Acoustic & Singer-Songwriter",
                "Electronic & Ambient",
                "Indian & World",
                "Pop & Hip-Hop",
                "Jazz, Soul & Blues",
            )
            val placeholders = legacyBuckets.joinToString(",") { "?" }
            db.delete("user_pillars", "name IN ($placeholders)", legacyBuckets)
            seedDefaultPillars(db)
            createV6Tables(db)
        }
        if (oldVersion < 7) {
            // Fresh v6 tables created just above already have the column; an existing v6 table needs it added.
            runCatching { db.execSQL(MIGRATE_6_TO_7_SQL) }
        }
        if (oldVersion < 8) {
            runCatching { db.execSQL(
                "CREATE TABLE IF NOT EXISTS app_state (" +
                "state_key TEXT PRIMARY KEY, value TEXT, updated_at INTEGER NOT NULL DEFAULT 0)"
            ) }
            // Add per-source cache table (idempotent: an existing table is verified and completed, never trusted blind).
            ensureSourceCacheTable(db)
        }
    }

    // A newer app version's database must never crash an older build; keep the data as is.
    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    private fun createHistoryUniqueIndex(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_hist_unique ON scrobble_history(source, norm_artist, norm_title, listened_at)"
        )
    }

    private fun createAlbumGoalsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS album_goals (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                artist TEXT NOT NULL,
                album TEXT NOT NULL,
                norm_artist TEXT NOT NULL,
                norm_album TEXT NOT NULL,
                target_tracks INTEGER NOT NULL DEFAULT 8,
                reason TEXT NOT NULL DEFAULT '',
                added_at INTEGER NOT NULL,
                completed INTEGER NOT NULL DEFAULT 0,
                UNIQUE(norm_artist, norm_album) ON CONFLICT REPLACE
            )
            """.trimIndent()
        )
    }

    private fun createV6Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS artwork_cache (
                cache_key TEXT PRIMARY KEY,
                entity_type TEXT NOT NULL,
                image_url TEXT NOT NULL DEFAULT '',
                release_date TEXT NOT NULL DEFAULT '',
                year INTEGER NOT NULL DEFAULT 0,
                genre TEXT NOT NULL DEFAULT '',
                styles_csv TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL,
                status TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_art_updated ON artwork_cache(updated_at)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS seed_artists (
                norm_artist TEXT PRIMARY KEY,
                display_artist TEXT NOT NULL,
                source_mask TEXT NOT NULL DEFAULT '',
                genres_csv TEXT NOT NULL DEFAULT '',
                styles_csv TEXT NOT NULL DEFAULT '',
                owned_albums_json TEXT NOT NULL DEFAULT '[]',
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS music_history_events (
                event_date TEXT NOT NULL,
                cache_key TEXT NOT NULL,
                title TEXT NOT NULL,
                subtitle TEXT NOT NULL,
                entity_type TEXT NOT NULL,
                artist TEXT NOT NULL,
                album TEXT NOT NULL DEFAULT '',
                year INTEGER NOT NULL DEFAULT 0,
                image_url TEXT NOT NULL DEFAULT '',
                source_label TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL,
                genre TEXT NOT NULL DEFAULT '',
                PRIMARY KEY(event_date, cache_key)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS dismissed_picks (
                norm_key TEXT PRIMARY KEY,
                dismissed_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun seedDefaultPillars(db: SQLiteDatabase) {
        // Canonical Standard Genres only (never blended umbrellas, and kept strictly separate from Styles).
        val defaults = listOf(
            Triple("Rock", "rock,classic rock,hard rock,progressive rock,prog rock,post-rock,krautrock,psychedelic rock,blues rock,garage rock", 1),
            Triple("Alternative", "alternative,alt rock,alternative rock,indie rock,grunge,post-grunge,shoegaze,britpop,post-punk,indie", 2),
            Triple("Jazz", "jazz,modal jazz,spiritual jazz,bebop,hard bop,post-bop,cool jazz,jazz fusion,swing,bossa nova,free jazz,nu jazz", 3),
            Triple("Blues", "blues,electric blues,delta blues,chicago blues,country blues,modern blues", 4),
            Triple("Soul", "soul,neo-soul,motown,memphis soul,r&b,rnb,soul-jazz,northern soul", 5),
            Triple("Funk", "funk,p-funk,jazz-funk,afrobeat,boogie,disco", 6),
            Triple("Folk", "folk,acoustic,singer-songwriter,americana,indie folk,chamber folk", 7),
            Triple("Electronic", "electronic,idm,house,techno,synth,trip-hop,downtempo,chillwave,electronica,synthpop", 8),
            Triple("Ambient", "ambient,drone,dark ambient,soundscape,minimalism", 9),
            Triple("Pop", "pop,indie pop,art pop,dream pop,baroque pop", 10),
            Triple("Hip-Hop", "hip-hop,hip hop,rap,trap,boom bap,instrumental hip-hop", 11),
            Triple("Metal", "metal,heavy metal,progressive metal,doom metal,thrash metal", 12),
            Triple("Classical", "classical,chamber music,orchestral,modern classical,baroque,piano", 13),
            Triple("Reggae", "reggae,dub,roots reggae,ska,rocksteady", 14),
            Triple("Indian", "indian,hindustani,carnatic,sufi,ghazal,qawwali,bollywood,indian fusion,indie india,classical indian", 15),
            Triple("World", "world,latin,afro-cuban,flamenco,celtic,fado,ethio-jazz,bossa", 16),
        )
        for ((name, kw, order) in defaults) {
            val cv = ContentValues().apply {
                put("name", name)
                put("keywords_csv", kw)
                put("sort_order", order)
            }
            db.insertWithOnConflict("user_pillars", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    // --- Pending Queue ---
    fun enqueuePending(destination: String, payloadJson: String, listenedAt: Long): Long {
        val cv = ContentValues().apply {
            put("destination", destination)
            put("payload_json", payloadJson)
            put("listened_at", listenedAt)
            put("created_at", System.currentTimeMillis() / 1000L)
            put("retry_count", 0)
        }
        return writableDatabase.insert("pending_scrobbles", null, cv)
    }

    fun getPendingBatch(destination: String, limit: Int): List<QueuedScrobbleRow> {
        val rows = mutableListOf<QueuedScrobbleRow>()
        readableDatabase.rawQuery(
            "SELECT id, destination, payload_json, listened_at, retry_count FROM pending_scrobbles WHERE destination = ? ORDER BY listened_at ASC LIMIT ?",
            arrayOf(destination, limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                rows.add(
                    QueuedScrobbleRow(
                        id = c.getLong(0),
                        destination = c.getString(1),
                        payloadJson = c.getString(2),
                        listenedAt = c.getLong(3),
                        retryCount = c.getInt(4),
                    )
                )
            }
        }
        return rows
    }

    fun deletePendingIds(ids: List<Long>) {
        if (ids.isEmpty()) return
        val placeholders = ids.joinToString(",") { "?" }
        writableDatabase.delete(
            "pending_scrobbles",
            "id IN ($placeholders)",
            ids.map { it.toString() }.toTypedArray(),
        )
    }

    fun incrementPendingRetry(ids: List<Long>) {
        if (ids.isEmpty()) return
        val placeholders = ids.joinToString(",") { "?" }
        writableDatabase.execSQL(
            "UPDATE pending_scrobbles SET retry_count = retry_count + 1 WHERE id IN ($placeholders)",
            ids.map { it.toString() }.toTypedArray(),
        )
    }

    fun pendingCount(destination: String? = null): Int {
        val sql = if (destination == null) {
            "SELECT COUNT(*) FROM pending_scrobbles"
        } else {
            "SELECT COUNT(*) FROM pending_scrobbles WHERE destination = ?"
        }
        val args = if (destination == null) emptyArray() else arrayOf(destination)
        readableDatabase.rawQuery(sql, args).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    /** Queued rows per destination ("LB", "LASTFM", or anything else found in the wild), for the restore guard. */
    fun pendingDestinations(): Map<String, Int> {
        val out = HashMap<String, Int>()
        readableDatabase.rawQuery("SELECT destination, COUNT(*) FROM pending_scrobbles GROUP BY destination", null).use { c ->
            while (c.moveToNext()) out[c.getString(0).orEmpty()] = c.getInt(1)
        }
        return out
    }

    // --- History ---
    /**
     * Import path. Unlike [insertHistoryBatch] there is no 180 s window and no metadata update, so two genuine plays 90 s apart
     * both survive. A row is skipped only when the same artist and title already exist within 3 s from ANY source (so importing
     * an export of what is already synced adds nothing), or when it is identical to an earlier import row.
     * The Listening List is not touched. Returns how many rows were new.
     */
    fun insertHistoryExact(items: List<HistoryListenRow>): Int {
        if (items.isEmpty()) return 0
        val db = writableDatabase
        var inserted = 0
        db.beginTransaction()
        try {
            val anyDeleted = db.rawQuery("SELECT 1 FROM deleted_plays LIMIT 1", null).use { it.moveToFirst() }
            for (raw in items) {
                val item = raw.repaired()
                if (anyDeleted && DeletePlay.refused(db, item)) continue
                // Already synced from another source (ListenBrainz, Last.fm, a player)? Same artist, title and second (+-3 s): skip.
                var dup = false
                db.rawQuery(
                    "SELECT 1 FROM scrobble_history WHERE norm_artist = ? AND norm_title = ? AND listened_at BETWEEN ? AND ? LIMIT 1",
                    arrayOf(item.normArtist, item.normTitle, (item.listenedAt - 3L).toString(), (item.listenedAt + 3L).toString()),
                ).use { c -> dup = c.moveToFirst() }
                if (dup) continue
                val cv = ContentValues().apply {
                    put("source", item.source); put("artist", item.artist); put("title", item.title); put("album", item.album)
                    put("norm_artist", item.normArtist); put("norm_title", item.normTitle)
                    put("duration_ms", item.durationMs); put("listened_at", item.listenedAt)
                    put("recording_mbid", item.recordingMbid); put("release_mbid", item.releaseMbid)
                    put("artist_mbids_json", "[]"); put("spotify_uri", item.spotifyUri)
                    put("genres_json", JSONArray(item.genres).toString())
                    put("pillar", item.pillar); put("theme", item.theme); put("loved", if (item.loved) 1 else 0)
                }
                if (db.insertWithOnConflict("scrobble_history", null, cv, SQLiteDatabase.CONFLICT_IGNORE) > 0L) inserted += 1
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (inserted > 0) historyChanged()
        return inserted
    }

    fun insertHistoryBatch(items: List<HistoryListenRow>, dedupWindowSec: Long = 120L, endStamped: Boolean = false): Int {
        if (items.isEmpty()) return 0
        val db = writableDatabase
        var inserted = 0
        var filled = false
        db.beginTransaction()
        try {
            val anyDeleted = db.rawQuery("SELECT 1 FROM deleted_plays LIMIT 1", null).use { it.moveToFirst() }
            for (raw in items) {
                val item = raw.repaired()
                if (anyDeleted && DeletePlay.refused(db, item, if (endStamped) DeletePlay.window(item) else DeletePlay.EXACT_SEC)) continue
                val crossWindow = maxOf(dedupWindowSec, (item.durationMs / 1000L) + 60L, 180L)
                val minTs = item.listenedAt - crossWindow
                val maxTs = item.listenedAt + crossWindow
                var exists = false
                db.rawQuery(
                    "SELECT id, source, listened_at, recording_mbid, spotify_uri FROM scrobble_history WHERE norm_artist = ? AND norm_title = ? AND listened_at BETWEEN ? AND ?",
                    arrayOf(item.normArtist, item.normTitle, minTs.toString(), maxTs.toString()),
                ).use { c ->
                    while (c.moveToNext()) {
                        val existingId = c.getLong(0)
                        val existingSource = c.getString(1)
                        val existingTs = c.getLong(2)
                        val sameSource = existingSource.equals(item.source, ignoreCase = true)
                        // A song shorter than the window can really have been played again inside it.
                        val applicableWindow = if (sameSource) (if (!endStamped && item.durationMs in 30_000L..133_000L) minOf(dedupWindowSec, item.durationMs / 1000L * 9L / 10L - 1L) else dedupWindowSec) else maxOf(180L, (item.durationMs / 1000L) + 30L)
                        if (kotlin.math.abs(existingTs - item.listenedAt) <= applicableWindow) {
                            exists = true
                            val existingMbid = c.getString(3)
                            val existingUri = c.getString(4)
                            if ((existingMbid.isEmpty() && item.recordingMbid.isNotEmpty()) ||
                                (existingUri.isEmpty() && item.spotifyUri.isNotEmpty())
                            ) {
                                val upd = ContentValues().apply {
                                    if (existingMbid.isEmpty() && item.recordingMbid.isNotEmpty()) {
                                        put("recording_mbid", item.recordingMbid)
                                    }
                                    if (existingUri.isEmpty() && item.spotifyUri.isNotEmpty()) {
                                        put("spotify_uri", item.spotifyUri)
                                    }
                                }
                                db.update("scrobble_history", upd, "id = ?", arrayOf(existingId.toString()))
                                filled = true
                            }
                            break
                        }
                    }
                }
                if (!exists) {
                    val cv = ContentValues().apply {
                        put("source", item.source)
                        put("artist", item.artist)
                        put("title", item.title)
                        put("album", item.album)
                        put("norm_artist", item.normArtist)
                        put("norm_title", item.normTitle)
                        put("duration_ms", item.durationMs)
                        put("listened_at", item.listenedAt)
                        put("recording_mbid", item.recordingMbid)
                        put("release_mbid", item.releaseMbid)
                        put("artist_mbids_json", "[]")
                        put("spotify_uri", item.spotifyUri)
                        put("genres_json", JSONArray(item.genres).toString())
                        put("pillar", item.pillar)
                        put("theme", item.theme)
                        put("loved", if (item.loved) 1 else 0)
                    }
                    val rowId = db.insertWithOnConflict("scrobble_history", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                    if (rowId > 0L) {
                        inserted += 1
                        if (db.delete(
                            "listening_list",
                            "norm_artist = ? AND norm_title = ? AND added_at <= ?",
                            arrayOf(item.normArtist, item.normTitle, item.listenedAt.toString()),
                        ) > 0) savedVersion.incrementAndGet()
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (inserted > 0 || filled) historyChanged()
        return inserted
    }

    /** Whether a play stored under this player's name has arrived. */
    fun hasPlaysFrom(source: String): Boolean = readableDatabase.rawQuery("SELECT 1 FROM scrobble_history WHERE source IN (?, ?) LIMIT 1", arrayOf(source, "$source (Live)")).use { it.moveToFirst() }

    /** Songs hearted before the app kept its own list, or hearted on the ListenBrainz site. */
    fun lovedSongs(): List<Pair<String, String>> = readableDatabase.rawQuery("SELECT artist, title FROM scrobble_history WHERE loved = 1 GROUP BY norm_artist, norm_title", null)
        .use { c -> buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) } }

    /** Every hearted song or item, including songs loved earlier or on ListenBrainz. */
    fun heartKeys(): Set<String> = Marks.all(appContext, Marks.HEARTS).mapTo(HashSet()) { it.key } + lovedSongs().map { Marks.keyOf(Marks.TRACK, it.first, it.second) }

    fun historyCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM scrobble_history", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun latestHistoryTs(sourcePrefix: String? = null): Long {
        val sql = if (sourcePrefix == null) {
            "SELECT COALESCE(MAX(listened_at), 0) FROM scrobble_history"
        } else {
            "SELECT COALESCE(MAX(listened_at), 0) FROM scrobble_history WHERE source LIKE ?"
        }
        val args = if (sourcePrefix == null) emptyArray() else arrayOf("$sourcePrefix%")
        readableDatabase.rawQuery(sql, args).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    fun oldestHistoryTs(): Long {
        readableDatabase.rawQuery("SELECT COALESCE(MIN(listened_at), 0) FROM scrobble_history", null).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    private fun escapeLike(raw: String): String =
        raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    private fun buildHistoryFilterClause(sourceFilter: String?, searchQuery: String): Pair<String, List<String>> {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        when (sourceFilter?.trim()?.lowercase(java.util.Locale.US)) {
            null, "", "all" -> Unit
            "spotify" -> clauses.add("(lower(source) LIKE '%spotify%' OR lower(spotify_uri) LIKE '%spotify%')")
            LOCAL_FILTER -> {
                val known = LocalPlayers.knownLabels(); val added = LocalPlayers.addedLabels()
                clauses.add((known.map { "lower(source) LIKE ? ESCAPE '\\'" } + added.map { "lower(source) IN (?, ?)" }).joinToString(" OR ", "(", ")"))
                known.forEach { args.add("%${escapeLike(it.lowercase(java.util.Locale.US))}%") }
                added.forEach { val l = it.lowercase(java.util.Locale.US); args.add(l); args.add("$l (live)") }
            }
            "youtube music", "youtube" -> clauses.add("(lower(source) LIKE '%youtube%' OR lower(source) LIKE '%yt music%')")
            "tunein", "tunein radio" -> clauses.add("lower(source) LIKE '%tunein%'")
            "last.fm", "lastfm" -> clauses.add("lower(source) LIKE '%last%'")
            "apple music", "apple" -> clauses.add("lower(source) LIKE '%apple%'")
            else -> {
                clauses.add("lower(source) LIKE ? ESCAPE '\\'")
                args.add("%${escapeLike(sourceFilter.trim().lowercase(java.util.Locale.US))}%")
            }
        }
        val q = searchQuery.trim().lowercase(java.util.Locale.US)
        if (q.isNotEmpty()) {
            val pat = "%${escapeLike(q)}%"
            clauses.add("(lower(artist) LIKE ? ESCAPE '\\' OR lower(title) LIKE ? ESCAPE '\\' OR lower(album) LIKE ? ESCAPE '\\')")
            args.add(pat)
            args.add(pat)
            args.add(pat)
        }
        return (if (clauses.isEmpty()) "1=1" else clauses.joinToString(" AND ")) to args
    }

    private fun readHistoryRows(c: android.database.Cursor): List<HistoryListenRow> {
        val rows = mutableListOf<HistoryListenRow>()
        while (c.moveToNext()) rows.add(readHistoryRow(c))
        return rows
    }

    private fun readHistoryRow(c: android.database.Cursor): HistoryListenRow {
        val genres = runCatching {
            val arr = JSONArray(c.getString(12))
            List(arr.length()) { i -> arr.optString(i) }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
        return HistoryListenRow(
            id = c.getLong(0),
            source = c.getString(1),
            artist = c.getString(2),
            title = c.getString(3),
            album = c.getString(4),
            normArtist = c.getString(5),
            normTitle = c.getString(6),
            durationMs = c.getLong(7),
            listenedAt = c.getLong(8),
            recordingMbid = c.getString(9),
            releaseMbid = c.getString(10),
            spotifyUri = c.getString(11),
            genres = genres,
            pillar = c.getString(13),
            theme = c.getString(14),
            loved = c.getInt(15) == 1,
        ).repaired()
    }

    /** Track keys ("normArtist|normTitle") and album keys ("normArtist|normalisedAlbum") over the whole library, no cap. */
    fun playedKeys(): Pair<HashSet<String>, HashSet<String>> {
        val tracks = HashSet<String>()
        val albums = HashSet<String>()
        // Songs come straight from the index, page by page; albums are asked for on their own, so no song is read once per album.
        eachPage<Pair<String, String>>(3_000) { after ->
            readableDatabase.rawQuery("SELECT DISTINCT norm_artist, norm_title FROM scrobble_history ${if (after == null) "" else "WHERE (norm_artist, norm_title) > (?, ?) "}" +
                "ORDER BY norm_artist, norm_title LIMIT 3000", after?.let { arrayOf(it.first, it.second) }).use { c ->
                var last = after
                while (c.moveToNext()) { last = c.getString(0) to c.getString(1); tracks.add(last.first + "|" + last.second) }
                c.count to last
            }
        }
        readableDatabase.rawQuery("SELECT DISTINCT norm_artist, album FROM scrobble_history WHERE album <> ''", null).use { c ->
            while (c.moveToNext()) {
                val alb = c.getString(1).orEmpty()
                if (alb.isNotBlank()) albums.add(c.getString(0) + "|" + TrackNormalizer.normalizeTitle(alb))
            }
        }
        return tracks to albums
    }

    /** A track played [minPlays]+ times, not since [notSinceTs], with its most recent row as the sample. */
    data class ThrowbackRow(val sample: HistoryListenRow, val plays: Int)

    /**
     * Old favourites across the whole library, most-played first. SQLite fills the bare columns from the row holding
     * MAX(listened_at), so each sample is the latest play of that track.
     */
    fun queryThrowbacks(notSinceTs: Long, minPlays: Int = 3, limit: Int = 200): List<ThrowbackRow> {
        val left = leftOutIds() // checked again below: a full phone cannot store the list
        val out = ArrayList<ThrowbackRow>()
        readableDatabase.rawQuery(
            """
            SELECT id, source, artist, title, album, norm_artist, norm_title, duration_ms,
                   MAX(listened_at), recording_mbid, release_mbid, spotify_uri, genres_json, pillar, theme, loved, COUNT(DISTINCT listened_at / 180) AS plays
            FROM scrobble_history
            WHERE ${LeftOutPlays.COUNTS}
            GROUP BY norm_artist, norm_title
            HAVING plays >= CAST(? AS INTEGER) AND MAX(listened_at) < CAST(? AS INTEGER)
            ORDER BY plays DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(minPlays.toString(), notSinceTs.toString(), limit.toString()),
        ).use { c -> while (c.moveToNext()) if (c.getLong(0) !in left) out.add(ThrowbackRow(readHistoryRow(c), c.getInt(16))) }
        return out
    }

    /**
     * Tracks heard only on TuneIn radio (never from any other source), latest play first. One row per track.
     */
    fun queryRadioOnlyCatches(limit: Int = 300): List<HistoryListenRow> {
        readableDatabase.rawQuery(
            """
            SELECT id, source, artist, title, album, norm_artist, norm_title, duration_ms,
                   MAX(listened_at), recording_mbid, release_mbid, spotify_uri, genres_json, pillar, theme, loved
            FROM scrobble_history
            WHERE ${LeftOutPlays.COUNTS}
            GROUP BY norm_artist, norm_title
            HAVING SUM(CASE WHEN lower(source) LIKE '%tunein%' THEN 0 ELSE 1 END) = 0
            ORDER BY MAX(listened_at) DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(limit.toString()),
        ).use { c -> return readHistoryRows(c) }
    }

    /**
     * Every listen since [sinceTs], newest first, with no row cap. Read in pages keyed on (time, id): one long cursor is
     * re-run from the start each time its 2 MB window fills, which is slow on a large history.
     */
    fun <T> withHistorySince(sinceTs: Long, untilTs: Long = Long.MAX_VALUE, block: (Sequence<HistoryListenRow>) -> T): T = block(sequence {
        var lastTs = if (untilTs == Long.MAX_VALUE) untilTs else untilTs - 1 // untilTs itself is not included
        var lastId = Long.MAX_VALUE
        while (true) {
            val page = readableDatabase.rawQuery(
                """
                SELECT id, source, artist, title, album, norm_artist, norm_title, duration_ms,
                       listened_at, recording_mbid, release_mbid, spotify_uri, genres_json, pillar, theme, loved
                FROM scrobble_history
                WHERE listened_at >= ? AND listened_at <= ? AND (listened_at < ? OR id < ?)
                ORDER BY listened_at DESC, id DESC
                LIMIT 3000
                """.trimIndent(),
                arrayOf(sinceTs.toString(), lastTs.toString(), lastTs.toString(), lastId.toString()),
            ).use { c -> readHistoryRows(c) }
            if (page.isEmpty()) break
            yieldAll(page)
            lastTs = page.last().listenedAt
            lastId = page.last().id
        }
    })

    /** The plays every figure is worked out from: music only, and nothing dated after tomorrow. */
    fun <T> withMusicSince(sinceTs: Long, untilTs: Long = Long.MAX_VALUE, block: (Sequence<HistoryListenRow>) -> T): T {
        val out = leftOutIds()
        return withHistorySince(sinceTs, minOf(untilTs, System.currentTimeMillis() / 1000L + 86_400L)) { rows -> block(if (out.isEmpty()) rows else rows.filter { it.id !in out }) }
    }

    /** Plays per player over the last 90 days, by the name shown for it. */
    fun playsByPlayer(): Map<String, Int> {
        val out = HashMap<String, Int>()
        readableDatabase.rawQuery("SELECT source, spotify_uri <> '', COUNT(*) FROM scrobble_history WHERE listened_at >= ? GROUP BY 1, 2", arrayOf((System.currentTimeMillis() / 1000L - 90L * 86_400L).toString())).use { c ->
            while (c.moveToNext()) { val k = TrendsCalculator.formatPlayerDisplay(c.getString(0), if (c.getInt(1) == 1) "spotify" else ""); out[k] = (out[k] ?: 0) + c.getInt(2) }
        }
        return out
    }

    fun musicCountSince(sinceTs: Long): Int {
        leftOutIds()
        return readableDatabase.rawQuery("SELECT COUNT(*) FROM scrobble_history WHERE listened_at >= ? AND ${LeftOutPlays.COUNTS}", arrayOf(sinceTs.toString())).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    /** Recent plays that may stand for the listener's taste. */
    fun queryMusicSince(sinceTs: Long, limit: Int = 50_000): List<HistoryListenRow> { val out = leftOutIds(); return queryHistorySince(sinceTs, limit).filter { it.id !in out } }

    fun historyCountSince(sinceTs: Long): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM scrobble_history WHERE listened_at >= ?",
            arrayOf(sinceTs.toString()),
        ).use { c -> return if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    /** [stop] ends the search early; it then throws OperationCanceledException. */
    fun historyBounds(sourceFilter: String? = null, searchQuery: String = "", stop: android.os.CancellationSignal? = null): Triple<Int, Long, Long> {
        val (whereClause, args) = buildHistoryFilterClause(sourceFilter, searchQuery)
        readableDatabase.rawQuery(
            "SELECT COUNT(*), COALESCE(MIN(listened_at), 0), COALESCE(MAX(listened_at), 0) FROM scrobble_history WHERE $whereClause",
            args.toTypedArray(), stop,
        ).use { c ->
            return if (c.moveToFirst()) Triple(c.getInt(0), c.getLong(1), c.getLong(2)) else Triple(0, 0L, 0L)
        }
    }

    /** [stop] ends the search early; it then throws OperationCanceledException. */
    fun queryHistoryPageKeyset(
        beforeTs: Long?,
        beforeId: Long?,
        sourceFilter: String? = null,
        searchQuery: String = "",
        limit: Int = 200,
        stop: android.os.CancellationSignal? = null,
    ): List<HistoryListenRow> {
        val (filterSql, filterArgs) = buildHistoryFilterClause(sourceFilter, searchQuery)
        val args = mutableListOf<String>()
        args.addAll(filterArgs)
        val keysetSql = when {
            beforeTs != null && beforeId != null -> {
                args.add(beforeTs.toString())
                args.add(beforeTs.toString())
                args.add(beforeId.toString())
                " AND (listened_at < ? OR (listened_at = ? AND id < ?))"
            }
            beforeTs != null -> {
                args.add(beforeTs.toString())
                " AND listened_at <= ?"
            }
            else -> ""
        }
        args.add(limit.toString())
        readableDatabase.rawQuery(
            """
            SELECT id, source, artist, title, album, norm_artist, norm_title, duration_ms,
                   listened_at, recording_mbid, release_mbid, spotify_uri, genres_json, pillar, theme, loved
            FROM scrobble_history
            WHERE $filterSql$keysetSql
            ORDER BY listened_at DESC, id DESC
            LIMIT ?
            """.trimIndent(),
            args.toTypedArray(), stop,
        ).use { c ->
            return readHistoryRows(c)
        }
    }

    fun queryLongTailArtists(excludeAfterTs: Long, limit: Int = 12): List<String> {
        leftOutIds()
        val out = mutableListOf<String>()
        readableDatabase.rawQuery(
            """
            SELECT MIN(artist), COUNT(*) AS c, MAX(listened_at) AS last_ts
            FROM scrobble_history
            WHERE ${LeftOutPlays.COUNTS}
            GROUP BY norm_artist
            HAVING c BETWEEN 1 AND 3 AND last_ts < CAST(? AS INTEGER)
            ORDER BY RANDOM()
            LIMIT ?
            """.trimIndent(),
            arrayOf(excludeAfterTs.toString(), limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val a = c.getString(0).orEmpty().trim()
                if (a.isNotBlank()) out.add(a)
            }
        }
        return out
    }

    fun queryHistorySince(sinceTs: Long, limit: Int = 50_000): List<HistoryListenRow> {
        readableDatabase.rawQuery(
            """
            SELECT id, source, artist, title, album, norm_artist, norm_title, duration_ms,
                   listened_at, recording_mbid, release_mbid, spotify_uri, genres_json, pillar, theme, loved
            FROM scrobble_history
            WHERE listened_at >= ?
            ORDER BY listened_at DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(sinceTs.toString(), limit.toString()),
        ).use { c ->
            return readHistoryRows(c)
        }
    }

    /** Plays per normalised artist over the whole library (one GROUP BY, no row limit). */
    fun getArtistPlayCounts(): Map<String, Int> {
        leftOutIds()
        val out = HashMap<String, Int>()
        readableDatabase.rawQuery("SELECT norm_artist, COUNT(*) FROM scrobble_history WHERE ${LeftOutPlays.COUNTS} GROUP BY norm_artist", null).use { c ->
            while (c.moveToNext()) out[c.getString(0)] = c.getInt(1)
        }
        return out
    }

    /** Per-artist totals over the whole library in one GROUP BY: all-time, last 90 days, last 30 days, and listening time. */
    fun getArtistTasteStats(nowSec: Long): List<ArtistStat> {
        leftOutIds()
        val out = ArrayList<ArtistStat>()
        readableDatabase.rawQuery(
            """
            SELECT norm_artist, MIN(artist), COUNT(*),
                   SUM(CASE WHEN listened_at >= ? THEN 1 ELSE 0 END),
                   SUM(CASE WHEN listened_at >= ? THEN 1 ELSE 0 END),
                   SUM(duration_ms), MAX(listened_at)
            FROM scrobble_history WHERE ${LeftOutPlays.COUNTS} GROUP BY norm_artist
            """.trimIndent(),
            arrayOf((nowSec - 90L * 86_400L).toString(), (nowSec - 30L * 86_400L).toString()),
        ).use { c ->
            while (c.moveToNext()) { if (TrackNormalizer.isPlaceholderArtist(c.getString(1))) continue; out.add(ArtistStat(c.getString(0), c.getString(1).orEmpty(), c.getInt(2), c.getInt(3), c.getInt(4), c.getLong(5), c.getLong(6))) }
        }
        return out
    }

    /** One row per distinct (artist, album) in the whole library, with its play count. Rows without an album are left out. */
    data class AlbumPlays(val normArtist: String, val artist: String, val album: String, val plays: Int)

    fun getAlbumPlayCounts(): List<AlbumPlays> {
        leftOutIds()
        val out = mutableListOf<AlbumPlays>()
        readableDatabase.rawQuery(
            "SELECT norm_artist, MIN(artist), album, COUNT(*) FROM scrobble_history WHERE album <> '' AND ${LeftOutPlays.COUNTS} GROUP BY norm_artist, album",
            null,
        ).use { c ->
            while (c.moveToNext()) out.add(AlbumPlays(c.getString(0), c.getString(1), c.getString(2), c.getInt(3)))
        }
        return out
    }

    /** Albums in the whole library with plays and the time of the latest play (epoch seconds), one GROUP BY. */
    data class AlbumHistory(val normArtist: String, val artist: String, val album: String, val plays: Int, val lastPlayed: Long)

    fun getAlbumHistory(): List<AlbumHistory> {
        leftOutIds()
        val out = mutableListOf<AlbumHistory>()
        readableDatabase.rawQuery(
            "SELECT norm_artist, MIN(artist), album, COUNT(*), MAX(listened_at) FROM scrobble_history WHERE album <> '' AND ${LeftOutPlays.COUNTS} GROUP BY norm_artist, album",
            null,
        ).use { c -> while (c.moveToNext()) out.add(AlbumHistory(c.getString(0), c.getString(1), c.getString(2), c.getInt(3), c.getLong(4))) }
        return out
    }

    // --- Artist Tags Cache ---
    fun getArtistTags(normArtist: String): ArtistTagsEntry? {
        readableDatabase.rawQuery(
            "SELECT norm_artist, display_artist, tags_json, genres_json, enao_x, enao_y, enao_cluster, updated_at FROM artist_tags_cache WHERE norm_artist = ?",
            arrayOf(normArtist),
        ).use { c ->
            if (!c.moveToFirst()) return null
            val tags = parseStringArray(c.getString(2))
            val genres = parseStringArray(c.getString(3))
            val x = if (c.isNull(4)) null else c.getDouble(4)
            val y = if (c.isNull(5)) null else c.getDouble(5)
            return ArtistTagsEntry(
                normArtist = c.getString(0),
                displayArtist = c.getString(1),
                tags = tags,
                genres = genres,
                enaoX = x,
                enaoY = y,
                enaoCluster = c.getString(6),
                updatedAt = c.getLong(7),
            )
        }
    }

    /** Empties the derived artist-tag cache (it is rebuilt from open sources). */
    fun clearArtistTags() { writableDatabase.delete("artist_tags_cache", null, null); tagsVersion.incrementAndGet() }

    fun upsertArtistTags(entry: ArtistTagsEntry) {
        writableDatabase.insertWithOnConflict("artist_tags_cache", null, tagValues(entry), SQLiteDatabase.CONFLICT_REPLACE)
        tagsVersion.incrementAndGet()
    }

    private fun tagValues(entry: ArtistTagsEntry) = ContentValues().apply {
        put("norm_artist", entry.normArtist)
        put("display_artist", entry.displayArtist)
        put("tags_json", JSONArray(entry.tags).toString())
        put("genres_json", JSONArray(entry.genres).toString())
        if (entry.enaoX != null) put("enao_x", entry.enaoX) else putNull("enao_x")
        if (entry.enaoY != null) put("enao_y", entry.enaoY) else putNull("enao_y")
        put("enao_cluster", entry.enaoCluster)
        put("updated_at", entry.updatedAt)
    }

    /** A few recordings of an artist from the history, the most played first. */
    fun recordingsOf(normArtist: String, limit: Int = 5): List<String> {
        val out = ArrayList<String>()
        readableDatabase.rawQuery("SELECT recording_mbid FROM scrobble_history WHERE norm_artist = ? AND length(recording_mbid) = 36 GROUP BY recording_mbid ORDER BY COUNT(*) DESC LIMIT CAST(? AS INTEGER)",
            arrayOf(normArtist, limit.toString())).use { c -> while (c.moveToNext()) out.add(c.getString(0)) }
        return out
    }

    /** An artist in the history whose genres are not known, with a recording they are credited on. */
    data class ArtistToLearn(val normArtist: String, val artist: String, val recordingMbid: String)

    /**
     * Most played first. An artist once found to have no genre is asked about again after a month; the ones marked so before this
     * lookup by id existed are asked about once more.
     */
    fun artistsWithoutGenres(nowSec: Long, limit: Int): List<ArtistToLearn> {
        leftOutIds()
        val first = getAppState(GENRES_BY_ID_SINCE)?.toLongOrNull() ?: nowSec.also { putAppState(GENRES_BY_ID_SINCE, it.toString()) }
        val out = ArrayList<ArtistToLearn>()
        readableDatabase.rawQuery(
            """
            SELECT scrobble_history.norm_artist, artist, recording_mbid, COUNT(*) AS n, MAX(listened_at)
            FROM scrobble_history LEFT JOIN artist_tags_cache t ON t.norm_artist = scrobble_history.norm_artist
            WHERE length(recording_mbid) = 36 AND scrobble_history.norm_artist <> '' AND ${LeftOutPlays.COUNTS}
              AND (t.norm_artist IS NULL OR (t.tags_json = '[]' AND t.updated_at < CAST(? AS INTEGER)))
            GROUP BY scrobble_history.norm_artist ORDER BY n DESC LIMIT CAST(? AS INTEGER)
            """.trimIndent(),
            arrayOf(maxOf(first, nowSec - 30L * 86_400L).toString(), limit.toString()),
        ).use { c -> while (c.moveToNext()) out.add(ArtistToLearn(c.getString(0), c.getString(1).orEmpty(), c.getString(2))) }
        return out
    }

    /** Adds genres for artists that have none. Genres already known are never replaced. Moves [tagsVersion] once. */
    fun addArtistGenres(rows: List<ArtistTagsEntry>) {
        if (rows.isEmpty()) return
        val w = writableDatabase
        w.beginTransaction()
        try {
            for (e in rows) {
                val cv = tagValues(e)
                if (w.update("artist_tags_cache", cv, "norm_artist = ? AND tags_json = '[]'", arrayOf(e.normArtist)) == 0) {
                    w.insertWithOnConflict("artist_tags_cache", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                }
            }
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
        if (rows.any { it.tags.isNotEmpty() }) tagsVersion.incrementAndGet() else tagsLookedUp.incrementAndGet()
    }

    /**
     * The play of a song that carries the record it is usually heard on. A service can file one song under a film or a collection;
     * the record it was played from most is the one its cover should show. Null when no play names a record.
     */
    fun usualRecord(artist: String, title: String): HistoryListenRow? {
        val of = arrayOf(TrackNormalizer.normalizeArtist(artist), TrackNormalizer.normalizeTitle(title))
        // The newest play of each record, with how often the song was played from it. Equal counts go to the newer one.
        readableDatabase.rawQuery(
            "SELECT $ROW_COLUMNS, COUNT(*) AS n, MAX(listened_at) AS last FROM scrobble_history " +
                "WHERE norm_artist = ? AND norm_title = ? AND album <> '' GROUP BY lower(album) ORDER BY n DESC, last DESC LIMIT 1", of,
        ).use { c -> return if (c.moveToFirst()) readHistoryRow(c) else null }
    }

    /** Every stored artist with its tags. One copy is shared by all who ask until a tag changes, so it can only be read. */
    fun getAllArtistTagsMap(): Map<String, ArtistTagsEntry> = tagsMemo.get { java.util.Collections.unmodifiableMap(readArtistTags()) }

    private fun readArtistTags(): Map<String, ArtistTagsEntry> {
        val out = mutableMapOf<String, ArtistTagsEntry>()
        readableDatabase.rawQuery(
            "SELECT norm_artist, display_artist, tags_json, genres_json, enao_x, enao_y, enao_cluster, updated_at FROM artist_tags_cache",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val x = if (c.isNull(4)) null else c.getDouble(4)
                val y = if (c.isNull(5)) null else c.getDouble(5)
                val norm = c.getString(0)
                out[norm] = ArtistTagsEntry(
                    normArtist = norm,
                    displayArtist = c.getString(1),
                    tags = parseStringArray(c.getString(2)),
                    genres = parseStringArray(c.getString(3)),
                    enaoX = x,
                    enaoY = y,
                    enaoCluster = c.getString(6),
                    updatedAt = c.getLong(7),
                )
            }
        }
        return out
    }

    // --- Listening List ---
    fun addToListeningList(
        artist: String,
        title: String,
        album: String = "",
        sourceHint: String = "",
        recordingMbid: String = "",
        spotifyUri: String = "",
        notes: String = "",
    ) {
        val cv = ContentValues().apply {
            put("artist", artist.trim())
            put("title", title.trim())
            put("album", album.trim())
            put("norm_artist", TrackNormalizer.normalizeArtist(artist))
            put("norm_title", TrackNormalizer.normalizeTitle(title))
            put("source_hint", sourceHint)
            put("recording_mbid", recordingMbid)
            put("spotify_uri", spotifyUri)
            put("added_at", System.currentTimeMillis() / 1000L)
            put("notes", notes)
        }
        writableDatabase.insertWithOnConflict("listening_list", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        savedVersion.incrementAndGet()
    }

    /** Saves a whole playlist; songs already on the list stay as they are. Returns how many were added. */
    internal fun addAllToListeningList(tracks: List<PlaylistTrack>, from: String): Int {
        val have = getListeningList().map { TrackNormalizer.buildKey(it.artist, it.title) }.toSet()
        val new = tracks.filter { it.key !in have }.distinctBy { it.key }
        writableDatabase.beginTransaction()
        try {
            // The list shows the newest first, so the last song goes in first.
            for (t in new.asReversed()) addToListeningList(artist = t.artist, title = t.title, album = t.album, sourceHint = from, recordingMbid = t.recordingMbid, spotifyUri = t.spotifyUri, notes = Marks.TRACK)
            writableDatabase.setTransactionSuccessful()
        } finally { writableDatabase.endTransaction() }
        return new.size
    }

    fun removeFromListeningList(id: Long) {
        writableDatabase.delete("listening_list", "id = ?", arrayOf(id.toString()))
        savedVersion.incrementAndGet()
    }

    fun isInListeningList(artist: String, title: String): Boolean {
        val na = TrackNormalizer.normalizeArtist(artist)
        val nt = TrackNormalizer.normalizeTitle(title)
        readableDatabase.rawQuery(
            "SELECT 1 FROM listening_list WHERE norm_artist = ? AND norm_title = ? LIMIT 1",
            arrayOf(na, nt),
        ).use { c -> return c.moveToFirst() }
    }

    fun getListeningList(): List<ListeningListItem> {
        val out = mutableListOf<ListeningListItem>()
        readableDatabase.rawQuery(
            "SELECT id, artist, title, album, source_hint, recording_mbid, spotify_uri, added_at, notes FROM listening_list ORDER BY added_at DESC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    ListeningListItem(
                        id = c.getLong(0),
                        artist = c.getString(1),
                        title = c.getString(2),
                        album = c.getString(3),
                        sourceHint = c.getString(4),
                        recordingMbid = c.getString(5),
                        spotifyUri = c.getString(6),
                        addedAt = c.getLong(7),
                        notes = c.getString(8),
                    )
                )
            }
        }
        return out
    }

    // --- User Pillars ---
    fun getUserPillars(): List<UserPillar> {
        val out = mutableListOf<UserPillar>()
        readableDatabase.rawQuery(
            "SELECT id, name, keywords_csv, sort_order FROM user_pillars ORDER BY sort_order ASC, id ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    UserPillar(
                        id = c.getLong(0),
                        name = c.getString(1),
                        keywords = c.getString(2).split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() },
                        sortOrder = c.getInt(3),
                    )
                )
            }
        }
        return out
    }

    fun upsertUserPillar(name: String, keywordsCsv: String) {
        val cv = ContentValues().apply {
            put("name", name.trim())
            put("keywords_csv", keywordsCsv.trim())
            put("sort_order", 10)
        }
        writableDatabase.insertWithOnConflict("user_pillars", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // --- Album Goals ---

    // --- Artwork Cache (v6, bounded LRU + negative cache) ---
    fun getArtworkCache(cacheKey: String): ArtworkCacheEntry? {
        if (cacheKey.isBlank()) return null
        readableDatabase.rawQuery(
            "SELECT cache_key, entity_type, image_url, release_date, year, genre, styles_csv, updated_at, status FROM artwork_cache WHERE cache_key = ? LIMIT 1",
            arrayOf(cacheKey),
        ).use { c ->
            if (!c.moveToFirst()) return null
            return ArtworkCacheEntry(
                cacheKey = c.getString(0),
                entityType = c.getString(1),
                imageUrl = c.getString(2),
                releaseDate = c.getString(3),
                year = c.getInt(4),
                genre = c.getString(5),
                stylesCsv = c.getString(6),
                updatedAt = c.getLong(7),
                status = c.getString(8),
            )
        }
    }

    /** Album cover-lookup rows whose release date falls on [mmDd] ("12-17"): cache key to (release date, genre). */
    fun getAlbumReleasesOn(mmDd: String): Map<String, Pair<String, String>> {
        val out = HashMap<String, Pair<String, String>>()
        readableDatabase.rawQuery(
            "SELECT cache_key, release_date, genre FROM artwork_cache WHERE entity_type = 'album' AND status = 'OK' AND length(release_date) = 10 AND substr(release_date, 6) = ?",
            arrayOf(mmDd),
        ).use { c ->
            while (c.moveToNext()) out[c.getString(0)] = c.getString(1) to c.getString(2)
        }
        return out
    }

    fun upsertArtworkCache(entry: ArtworkCacheEntry) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("cache_key", entry.cacheKey)
                put("entity_type", entry.entityType)
                put("image_url", entry.imageUrl)
                put("release_date", entry.releaseDate)
                put("year", entry.year)
                put("genre", entry.genre)
                put("styles_csv", entry.stylesCsv)
                put("updated_at", entry.updatedAt)
                put("status", entry.status)
            }
            db.insertWithOnConflict("artwork_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            db.execSQL(
                """
                DELETE FROM artwork_cache WHERE cache_key IN (
                    SELECT cache_key FROM artwork_cache ORDER BY updated_at DESC LIMIT -1 OFFSET 2500
                )
                """.trimIndent()
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun clearNegativeArtworkMisses() {
        writableDatabase.delete("artwork_cache", "status = ?", arrayOf("MISS"))
    }

    /** Removes the album covers that came from a lookup by song, and names them. */
    fun takeSongLookupSleeves(): List<String> {
        val where = "entity_type = 'album' AND release_date = '' AND image_url LIKE 'https://coverartarchive.org/release/%-250.jpg'"
        val keys = ArrayList<String>()
        readableDatabase.rawQuery("SELECT cache_key FROM artwork_cache WHERE $where", null).use { c -> while (c.moveToNext()) keys.add(c.getString(0)) }
        if (keys.isNotEmpty()) writableDatabase.delete("artwork_cache", where, null)
        return keys
    }

    fun clearAllArtworkCache() {
        writableDatabase.delete("artwork_cache", null, null)
    }

    fun pruneOldestArtworkCache(keepCount: Int = 800) {
        writableDatabase.execSQL(
            """
            DELETE FROM artwork_cache
            WHERE cache_key NOT IN (
                SELECT cache_key FROM artwork_cache ORDER BY updated_at DESC LIMIT ?
            )
            """.trimIndent(),
            arrayOf(keepCount.coerceAtLeast(100)),
        )
    }

    // --- Seed Artists (v6: Drive + Local MediaStore + Spotify Follow) ---
    fun upsertSeedArtistsBatch(entries: List<SeedArtistEntry>) {
        if (entries.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existingByNorm = HashMap<String, SeedArtistEntry>()
            db.rawQuery(
                "SELECT norm_artist, display_artist, source_mask, genres_csv, styles_csv, owned_albums_json, updated_at FROM seed_artists",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val norm = c.getString(0)
                    existingByNorm[norm] = SeedArtistEntry(
                        normArtist = norm,
                        displayArtist = c.getString(1),
                        sourceMask = c.getString(2),
                        genres = c.getString(3).split(',').map { it.trim() }.filter { it.isNotBlank() },
                        styles = c.getString(4).split(',').map { it.trim() }.filter { it.isNotBlank() },
                        ownedAlbums = parseStringArray(c.getString(5)),
                        updatedAt = c.getLong(6),
                    )
                }
            }
            for (e in entries) {
                val prev = existingByNorm[e.normArtist]
                val mergedSources = ((prev?.sourceMask.orEmpty().split(',') + e.sourceMask.split(','))
                    .map { it.trim().uppercase(java.util.Locale.US) }
                    .filter { it.isNotBlank() })
                    .distinct()
                    .joinToString(",")
                val mergedGenres = ((prev?.genres ?: emptyList()) + e.genres).filter { it.isNotBlank() }.distinct()
                val mergedStyles = ((prev?.styles ?: emptyList()) + e.styles).filter { it.isNotBlank() }.distinct()
                val mergedAlbums = ((prev?.ownedAlbums ?: emptyList()) + e.ownedAlbums).filter { it.isNotBlank() }.distinct()
                val cv = ContentValues().apply {
                    put("norm_artist", e.normArtist)
                    put("display_artist", e.displayArtist.ifBlank { prev?.displayArtist.orEmpty() })
                    put("source_mask", mergedSources)
                    put("genres_csv", mergedGenres.joinToString(","))
                    put("styles_csv", mergedStyles.joinToString(","))
                    put("owned_albums_json", JSONArray(mergedAlbums).toString())
                    put("updated_at", e.updatedAt)
                }
                db.insertWithOnConflict("seed_artists", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                existingByNorm[e.normArtist] = e.copy(
                    sourceMask = mergedSources,
                    genres = mergedGenres,
                    styles = mergedStyles,
                    ownedAlbums = mergedAlbums,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getAllSeedArtists(): List<SeedArtistEntry> {
        val out = mutableListOf<SeedArtistEntry>()
        readableDatabase.rawQuery(
            "SELECT norm_artist, display_artist, source_mask, genres_csv, styles_csv, owned_albums_json, updated_at FROM seed_artists",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    SeedArtistEntry(
                        normArtist = c.getString(0),
                        displayArtist = c.getString(1),
                        sourceMask = c.getString(2),
                        genres = c.getString(3).split(',').map { it.trim() }.filter { it.isNotBlank() },
                        styles = c.getString(4).split(',').map { it.trim() }.filter { it.isNotBlank() },
                        ownedAlbums = parseStringArray(c.getString(5)),
                        updatedAt = c.getLong(6),
                    )
                )
            }
        }
        return out
    }

    // --- Today in Music History Cache (v6) ---
    fun getMusicHistoryEvents(eventDate: String): List<MusicHistoryEvent> {
        val out = mutableListOf<MusicHistoryEvent>()
        readableDatabase.rawQuery(
            HISTORY_EVENTS_SELECT_SQL,
            arrayOf(eventDate),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    MusicHistoryEvent(
                        eventDate = c.getString(0),
                        cacheKey = c.getString(1),
                        title = c.getString(2),
                        subtitle = c.getString(3),
                        entityType = c.getString(4),
                        artist = c.getString(5),
                        album = c.getString(6),
                        year = c.getInt(7),
                        imageUrl = c.getString(8),
                        sourceLabel = c.getString(9),
                        updatedAt = c.getLong(10),
                        genre = c.getString(11),
                    )
                )
            }
        }
        return out
    }

    /** Sets the genre of one saved entry. Touches nothing else, so a late background lookup cannot overwrite a newer refresh. */
    fun updateMusicHistoryGenre(eventDate: String, cacheKey: String, genre: String) {
        val cv = ContentValues().apply { put("genre", genre) }
        writableDatabase.update("music_history_events", cv, "event_date = ? AND cache_key = ?", arrayOf(eventDate, cacheKey))
    }

    fun replaceMusicHistoryEvents(eventDate: String, events: List<MusicHistoryEvent>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("music_history_events", "event_date = ?", arrayOf(eventDate))
            for (ev in events) {
                val cv = ContentValues().apply {
                    put("event_date", eventDate)
                    put("cache_key", ev.cacheKey)
                    put("title", ev.title)
                    put("subtitle", ev.subtitle)
                    put("entity_type", ev.entityType)
                    put("artist", ev.artist)
                    put("album", ev.album)
                    put("year", ev.year)
                    put("image_url", ev.imageUrl)
                    put("source_label", ev.sourceLabel)
                    put("updated_at", ev.updatedAt)
                    put("genre", ev.genre)
                }
                db.insertWithOnConflict("music_history_events", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // --- Dismissed Picks (v6) ---
    fun dismissPick(normKey: String) {
        if (normKey.isBlank()) return
        val cv = ContentValues().apply {
            put("norm_key", normKey)
            put("dismissed_at", System.currentTimeMillis() / 1000L)
        }
        writableDatabase.insertWithOnConflict("dismissed_picks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun undismissPick(normKey: String) { writableDatabase.delete("dismissed_picks", "norm_key = ?", arrayOf(normKey)) }

    /** Distinct artist and title pairs heard since [sinceTs] that still carry no recording id (newest first). */
    fun queryUnmatchedRecent(sinceTs: Long, limit: Int): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        readableDatabase.rawQuery(
            "SELECT artist, title FROM scrobble_history WHERE listened_at >= ? " +
                "GROUP BY norm_artist, norm_title HAVING MAX(recording_mbid) = '' ORDER BY MAX(listened_at) DESC LIMIT ?",
            arrayOf(sinceTs.toString(), limit.toString()),
        ).use { c -> while (c.moveToNext()) out.add(c.getString(0) to c.getString(1)) }
        return out
    }

    /**
     * Records ids found for a track on every history row of it that has none; rows that already have ids are left alone. The figures are
     * only out of date when the id can change one: a release groups albums, and an id can bring back a video or a play from a talk app.
     */
    fun writeBackMbids(artist: String, title: String, recordingMbid: String, releaseMbid: String): Int {
        if (recordingMbid.isBlank()) return 0
        val na = TrackNormalizer.normalizeArtist(artist); val nt = TrackNormalizer.normalizeTitle(title)
        val cv = ContentValues().apply { put("recording_mbid", recordingMbid); if (releaseMbid.isNotBlank()) put("release_mbid", releaseMbid) }
        return writableDatabase.update("scrobble_history", cv, "norm_artist = ? AND norm_title = ? AND recording_mbid = ''", arrayOf(na, nt))
            .also { if (it > 0) { if (releaseMbid.isNotBlank() || idDecides(na)) historyChanged() else idsVersion.incrementAndGet() } }
    }

    /** Asked for the whole artist: one matched song makes every play of a channel music. */
    private fun idDecides(normArtist: String): Boolean = readableDatabase.rawQuery("SELECT DISTINCT source, spotify_uri FROM scrobble_history WHERE norm_artist = ?", arrayOf(normArtist))
        .use { c -> while (c.moveToNext()) if (MusicRule.idDecides(c.getString(0), c.getString(1))) return true; false }

    fun getDismissedPickKeys(): Set<String> {
        val out = HashSet<String>()
        readableDatabase.rawQuery("SELECT norm_key FROM dismissed_picks", null).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    private fun parseStringArray(json: String): List<String> = runCatching {
        val arr = JSONArray(json)
        List(arr.length()) { i -> arr.optString(i) }.filter { it.isNotBlank() }
    }.getOrDefault(emptyList())

    // --- Source Cache (v8) ---

    /**
     * One idempotent create/upgrade for source_cache, shared by onCreate, onUpgrade and onOpen.
     *
     * No runCatching: a schema error must surface, not be swallowed. An existing table is completed with any missing
     * column, then read back; the result is verified against the required column set.
     */
    fun ensureSourceCacheTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS source_cache (
                cache_key TEXT PRIMARY KEY,
                source TEXT NOT NULL,
                url TEXT,
                etag TEXT,
                last_modified TEXT,
                fetched_at INTEGER NOT NULL,
                ttl_sec INTEGER NOT NULL DEFAULT 21600, -- 6 hours default
                body TEXT
            )
            """.trimIndent()
        )
        val existing = readTableColumns(db, "source_cache")
        check("cache_key" in existing) { "source_cache is missing its primary key column" }
        val addable = listOf(
            "source" to "TEXT NOT NULL DEFAULT ''",
            "url" to "TEXT",
            "etag" to "TEXT",
            "last_modified" to "TEXT",
            "fetched_at" to "INTEGER NOT NULL DEFAULT 0",
            "ttl_sec" to "INTEGER NOT NULL DEFAULT 21600",
            "body" to "TEXT",
        )
        for ((column, ddl) in addable) {
            if (column !in existing) db.execSQL("ALTER TABLE source_cache ADD COLUMN $column $ddl")
        }
        val verified = readTableColumns(db, "source_cache")
        val missing = REQUIRED_SOURCE_CACHE_COLUMNS - verified
        check(missing.isEmpty()) { "source_cache schema incomplete after migration" }
    }

    private fun readTableColumns(db: SQLiteDatabase, table: String): Set<String> {
        val out = HashSet<String>()
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            while (c.moveToNext()) out.add(c.getString(1))
        }
        return out
    }

    fun getAppState(key: String): String? {
        readableDatabase.rawQuery("SELECT value FROM app_state WHERE state_key = ? LIMIT 1", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    fun putAppState(key: String, value: String, updatedAt: Long = System.currentTimeMillis() / 1000L) {
        val cv = ContentValues().apply {
            put("state_key", key)
            put("value", value)
            put("updated_at", updatedAt)
        }
        writableDatabase.insertWithOnConflict("app_state", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getSourceCache(key: String): SourceCacheEntry? {
        readableDatabase.rawQuery(
            "SELECT cache_key, source, url, etag, last_modified, fetched_at, ttl_sec, body FROM source_cache WHERE cache_key = ? LIMIT 1",
            arrayOf(key),
        ).use { c ->
            if (!c.moveToFirst()) return null
            return SourceCacheEntry(
                key = c.getString(0),
                source = c.getString(1).orEmpty(),
                url = c.getString(2).orEmpty(),
                etag = c.getString(3).orEmpty(),
                lastModified = c.getString(4).orEmpty(),
                fetchedAt = c.getLong(5),
                ttlSec = c.getLong(6),
                body = if (c.isNull(7)) null else c.getString(7),
            )
        }
    }

    fun putSourceCache(entry: SourceCacheEntry) {
        val cv = ContentValues().apply {
            put("cache_key", entry.key)
            put("source", entry.source)
            put("url", entry.url)
            put("etag", entry.etag)
            put("last_modified", entry.lastModified)
            put("fetched_at", entry.fetchedAt)
            put("ttl_sec", entry.ttlSec)
            if (entry.body == null) putNull("body") else put("body", entry.body)
        }
        writableDatabase.insertWithOnConflict("source_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun touchSourceCache(key: String, fetchedAt: Long, etag: String, lastModified: String) {
        val cv = ContentValues().apply {
            put("fetched_at", fetchedAt)
            if (etag.isNotBlank()) put("etag", etag)
            if (lastModified.isNotBlank()) put("last_modified", lastModified)
        }
        writableDatabase.update("source_cache", cv, "cache_key = ?", arrayOf(key))
    }

    fun clearSourceCache() {
        writableDatabase.delete("source_cache", null, null)
    }

    /** Byte size of the stored text, measured as bytes (CAST to BLOB), not characters. */
    fun sourceCacheSizeBytes(): Long {
        readableDatabase.rawQuery(
            """
            SELECT COALESCE(SUM(
                LENGTH(CAST(cache_key AS BLOB)) +
                LENGTH(CAST(source AS BLOB)) +
                LENGTH(CAST(COALESCE(url, '') AS BLOB)) +
                LENGTH(CAST(COALESCE(etag, '') AS BLOB)) +
                LENGTH(CAST(COALESCE(last_modified, '') AS BLOB)) +
                LENGTH(CAST(COALESCE(body, '') AS BLOB))
            ), 0) FROM source_cache
            """.trimIndent(),
            null,
        ).use { c -> return if (c.moveToFirst()) c.getLong(0) else 0L }
    }

    /** Evicts oldest-fetched rows until the table fits [maxBytes] (or is empty). One size scan, then subtract. */
    fun pruneSourceCache(maxBytes: Long) {
        if (maxBytes <= 0L) return
        val target = (maxBytes * 8L) / 10L
        data class Row(val key: String, val bytes: Long)

        val rows = mutableListOf<Row>()
        var total = 0L
        readableDatabase.rawQuery(
            """
            SELECT cache_key,
                LENGTH(CAST(cache_key AS BLOB)) +
                LENGTH(CAST(source AS BLOB)) +
                LENGTH(CAST(COALESCE(url, '') AS BLOB)) +
                LENGTH(CAST(COALESCE(etag, '') AS BLOB)) +
                LENGTH(CAST(COALESCE(last_modified, '') AS BLOB)) +
                LENGTH(CAST(COALESCE(body, '') AS BLOB))
            FROM source_cache ORDER BY fetched_at ASC
            """.trimIndent(),
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val row = Row(c.getString(0), c.getLong(1))
                rows.add(row)
                total += row.bytes
            }
        }
        if (total <= maxBytes) return
        var index = 0
        while (index < rows.size && total > target) {
            val batch = rows.subList(index, minOf(index + 100, rows.size))
            val placeholders = batch.joinToString(",") { "?" }
            writableDatabase.delete("source_cache", "cache_key IN ($placeholders)", batch.map { it.key }.toTypedArray())
            total -= batch.sumOf { it.bytes }
            index += batch.size
        }
    }

    /** Approximate stored size of the artwork metadata rows, so the cache ceiling covers every store. */
    fun artworkCacheSizeBytes(): Long {
        readableDatabase.rawQuery(
            """
            SELECT COALESCE(SUM(
                LENGTH(CAST(cache_key AS BLOB)) + LENGTH(CAST(entity_type AS BLOB)) +
                LENGTH(CAST(image_url AS BLOB)) + LENGTH(CAST(release_date AS BLOB)) +
                LENGTH(CAST(genre AS BLOB)) + LENGTH(CAST(styles_csv AS BLOB))
            ), 0) FROM artwork_cache
            """.trimIndent(),
            null,
        ).use { c -> return if (c.moveToFirst()) c.getLong(0) else 0L }
    }

    companion object {
        /** History filter covering every player of local files. */
        const val LOCAL_FILTER = "local players"
        private const val DB_NAME = "dynamoscrobble.db"
        private const val DB_VERSION = 8
        private const val GENRES_BY_ID_SINCE = "genres.by_id.since"
        private const val ROW_COLUMNS = "id, source, artist, title, album, norm_artist, norm_title, duration_ms, listened_at, recording_mbid, release_mbid, " +
            "spotify_uri, genres_json, pillar, theme, loved"
        private const val APP_STATE_DDL =
            "CREATE TABLE IF NOT EXISTS app_state (" +
            "state_key TEXT PRIMARY KEY, value TEXT, updated_at INTEGER NOT NULL DEFAULT 0)"

        private val REQUIRED_SOURCE_CACHE_COLUMNS =
            setOf("cache_key", "source", "url", "etag", "last_modified", "fetched_at", "ttl_sec", "body")

        /** 6 to 7: Today in Music History entries carry a genre. Additive; existing rows get a blank genre. */
        const val MIGRATE_6_TO_7_SQL = "ALTER TABLE music_history_events ADD COLUMN genre TEXT NOT NULL DEFAULT ''"

        /**
         * Cached history is read back in the order it was written (rowid), which is the rank order of the first build of
         * the day. Without an ORDER BY the cached list could come back in any order.
         */
        const val HISTORY_EVENTS_SELECT_SQL =
            "SELECT event_date, cache_key, title, subtitle, entity_type, artist, album, year, image_url, source_label, updated_at, genre " +
                "FROM music_history_events WHERE event_date = ? ORDER BY rowid ASC"

        @Volatile
        private var instance: DynamoDbHelper? = null

        fun get(context: Context): DynamoDbHelper =
            instance ?: synchronized(this) {
                instance ?: DynamoDbHelper(context).also { instance = it }
            }
    }
}
