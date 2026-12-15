package com.example.listenbrainzpoweramp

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

class DynamoDbHelper private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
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
        createAlbumGoalsTable(db)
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

    private fun seedDefaultPillars(db: SQLiteDatabase) {
        val defaults = listOf(
            Triple("Rock & Alt", "rock,alt,alternative,grunge,post-grunge,punk,metal,indie rock,classic rock,hard rock,progressive", 1),
            Triple("Acoustic & Singer-Songwriter", "acoustic,folk,singer-songwriter,americana,country,unplugged,indie folk", 2),
            Triple("Electronic & Ambient", "electronic,ambient,synth,idm,house,techno,downtempo,chillwave,lo-fi,trip-hop,post-rock", 3),
            Triple("Jazz", "jazz,modal jazz,spiritual jazz,bebop,hard bop,post-bop,cool jazz,jazz fusion,swing,bossa nova", 4),
            Triple("Soul", "soul,neo-soul,r&b,funk,motown,soul-jazz", 5),
            Triple("Blues", "blues,electric blues,delta blues,chicago blues,blues rock", 6),
            Triple("Indian & World", "indian,bollywood,hindustani,carnatic,sufi,ghazal,qawwali,world,indian fusion,classical indian,indie india", 7),
            Triple("Pop & Hip-Hop", "pop,hip-hop,hip hop,rap,trap,synthpop,dance,rnb", 8),
        )
        for ((name, kw, order) in defaults) {
            val cv = ContentValues().apply {
                put("name", name)
                put("keywords_csv", kw)
                put("sort_order", order)
            }
            db.insertWithOnConflict("user_pillars", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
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

    // --- History ---
    fun insertHistoryBatch(items: List<HistoryListenRow>, dedupWindowSec: Long = 120L): Int {
        if (items.isEmpty()) return 0
        val db = writableDatabase
        var inserted = 0
        db.beginTransaction()
        try {
            for (item in items) {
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
                        val applicableWindow = if (sameSource) dedupWindowSec else maxOf(180L, (item.durationMs / 1000L) + 30L)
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
                        db.delete(
                            "listening_list",
                            "norm_artist = ? AND norm_title = ? AND added_at <= ?",
                            arrayOf(item.normArtist, item.normTitle, item.listenedAt.toString()),
                        )
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return inserted
    }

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
            "poweramp" -> clauses.add("lower(source) LIKE '%poweramp%'")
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
        while (c.moveToNext()) {
            val genres = runCatching {
                val arr = JSONArray(c.getString(12))
                List(arr.length()) { i -> arr.optString(i) }.filter { it.isNotBlank() }
            }.getOrDefault(emptyList())
            rows.add(
                HistoryListenRow(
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
                )
            )
        }
        return rows
    }

    fun historyCountSince(sinceTs: Long): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM scrobble_history WHERE listened_at >= ?",
            arrayOf(sinceTs.toString()),
        ).use { c -> return if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    fun historyBounds(sourceFilter: String? = null, searchQuery: String = ""): Triple<Int, Long, Long> {
        val (whereClause, args) = buildHistoryFilterClause(sourceFilter, searchQuery)
        readableDatabase.rawQuery(
            "SELECT COUNT(*), COALESCE(MIN(listened_at), 0), COALESCE(MAX(listened_at), 0) FROM scrobble_history WHERE $whereClause",
            args.toTypedArray(),
        ).use { c ->
            return if (c.moveToFirst()) Triple(c.getInt(0), c.getLong(1), c.getLong(2)) else Triple(0, 0L, 0L)
        }
    }

    fun queryHistoryPageKeyset(
        beforeTs: Long?,
        beforeId: Long?,
        sourceFilter: String? = null,
        searchQuery: String = "",
        limit: Int = 200,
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
            args.toTypedArray(),
        ).use { c ->
            return readHistoryRows(c)
        }
    }

    fun queryLongTailArtists(excludeAfterTs: Long, limit: Int = 12): List<String> {
        val out = mutableListOf<String>()
        readableDatabase.rawQuery(
            """
            SELECT MIN(artist), COUNT(*) AS c, MAX(listened_at) AS last_ts
            FROM scrobble_history
            GROUP BY norm_artist
            HAVING c BETWEEN 1 AND 3 AND last_ts < ?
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

    fun hasPlayedRecently(normArtist: String, normTitle: String, sinceTs: Long): Boolean {
        readableDatabase.rawQuery(
            "SELECT 1 FROM scrobble_history WHERE norm_artist = ? AND norm_title = ? AND listened_at >= ? LIMIT 1",
            arrayOf(normArtist, normTitle, sinceTs.toString()),
        ).use { c -> return c.moveToFirst() }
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

    fun upsertArtistTags(entry: ArtistTagsEntry) {
        val cv = ContentValues().apply {
            put("norm_artist", entry.normArtist)
            put("display_artist", entry.displayArtist)
            put("tags_json", JSONArray(entry.tags).toString())
            put("genres_json", JSONArray(entry.genres).toString())
            if (entry.enaoX != null) put("enao_x", entry.enaoX) else putNull("enao_x")
            if (entry.enaoY != null) put("enao_y", entry.enaoY) else putNull("enao_y")
            put("enao_cluster", entry.enaoCluster)
            put("updated_at", entry.updatedAt)
        }
        writableDatabase.insertWithOnConflict("artist_tags_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getAllArtistTagsMap(): Map<String, ArtistTagsEntry> {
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
    }

    fun removeFromListeningList(id: Long) {
        writableDatabase.delete("listening_list", "id = ?", arrayOf(id.toString()))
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
    fun addAlbumGoal(artist: String, album: String, targetTracks: Int = 8, reason: String = ""): Long {
        val a = artist.trim()
        val alb = album.trim()
        if (a.isBlank() || alb.isBlank()) return -1L
        val cv = ContentValues().apply {
            put("artist", a)
            put("album", alb)
            put("norm_artist", TrackNormalizer.normalizeArtist(a))
            put("norm_album", alb.lowercase(java.util.Locale.US))
            put("target_tracks", targetTracks.coerceIn(1, 40))
            put("reason", reason.trim())
            put("added_at", System.currentTimeMillis() / 1000L)
            put("completed", 0)
        }
        return writableDatabase.insertWithOnConflict("album_goals", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun getAlbumGoalsWithProgress(): List<AlbumGoalItem> {
        val out = mutableListOf<AlbumGoalItem>()
        val db = readableDatabase
        db.rawQuery(
            "SELECT id, artist, album, norm_artist, norm_album, target_tracks, reason, added_at, completed FROM album_goals ORDER BY completed ASC, added_at DESC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val normA = c.getString(3)
                val normAlb = c.getString(4)
                val matchedTitles = HashSet<String>()
                db.rawQuery(
                    "SELECT DISTINCT norm_title, album FROM scrobble_history WHERE norm_artist = ? AND album != ''",
                    arrayOf(normA),
                ).use { hc ->
                    while (hc.moveToNext()) {
                        val histAlb = hc.getString(1).trim().lowercase(java.util.Locale.US)
                        val isMatch = histAlb == normAlb ||
                            (normAlb.length >= 5 && (histAlb.startsWith("$normAlb (") || histAlb.startsWith("$normAlb [")))
                        if (isMatch) matchedTitles.add(hc.getString(0))
                    }
                }
                val heard = matchedTitles.size
                val target = c.getInt(5).coerceAtLeast(1)
                val isDone = c.getInt(8) == 1 || heard >= target
                out.add(
                    AlbumGoalItem(
                        id = c.getLong(0),
                        artist = c.getString(1),
                        album = c.getString(2),
                        targetTracks = target,
                        reason = c.getString(6),
                        addedAt = c.getLong(7),
                        completed = isDone,
                        heardTracks = heard,
                    )
                )
            }
        }
        return out
    }

    fun setAlbumGoalCompleted(id: Long, completed: Boolean) {
        val cv = ContentValues().apply { put("completed", if (completed) 1 else 0) }
        writableDatabase.update("album_goals", cv, "id = ?", arrayOf(id.toString()))
    }

    fun removeAlbumGoal(id: Long) {
        writableDatabase.delete("album_goals", "id = ?", arrayOf(id.toString()))
    }

    private fun parseStringArray(json: String): List<String> = runCatching {
        val arr = JSONArray(json)
        List(arr.length()) { i -> arr.optString(i) }.filter { it.isNotBlank() }
    }.getOrDefault(emptyList())

    companion object {
        private const val DB_NAME = "dynamoscrobble.db"
        private const val DB_VERSION = 5

        @Volatile
        private var instance: DynamoDbHelper? = null

        fun get(context: Context): DynamoDbHelper =
            instance ?: synchronized(this) {
                instance ?: DynamoDbHelper(context).also { instance = it }
            }
    }
}
