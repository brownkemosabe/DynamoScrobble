package io.github.brownkemosabe.dynamoscrobble

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.net.URLEncoder
import kotlin.math.abs

/**
 * Removing one play, from the listener's ListenBrainz history and from this phone. ListenBrainz goes first: if it cannot be reached,
 * nothing changes anywhere. It removes the listen later (usually shortly after the hour), so the phone notes what was deleted and
 * never takes it back in from a sync or an import.
 */
internal object DeletePlay {
    /** A noted deletion refuses only the very same play: a new one a moment later is a new play. */
    const val EXACT_SEC = 3L
    /** Another client may stamp the same play at its end. The app already takes two this close for one play (see the history insert). */
    const val COPY_SEC = 180L
    const val DDL = "CREATE TABLE IF NOT EXISTS deleted_plays (norm_artist TEXT NOT NULL, norm_title TEXT NOT NULL, listened_at INTEGER NOT NULL, PRIMARY KEY (norm_artist, norm_title, listened_at))"

    data class Remote(val listenedAt: Long, val msid: String, val artist: String, val title: String)

    enum class Outcome { BOTH, PHONE_ONLY, NO_COPY, FAILED, PARTIAL }

    fun sameSong(artist: String, title: String, row: HistoryListenRow): Boolean =
        TrackNormalizer.normalizeTitle(title) == row.normTitle && SameSong.sharesArtists(artist, row.artist)

    fun window(row: HistoryListenRow): Long = maxOf(COPY_SEC, row.durationMs / 1000L + 30L)

    /**
     * The listens on the account that are this play. [rows] are the line History shows; [kept] are other plays on the phone that
     * stay. A listen as close to one of those as to this play belongs to it and is left alone.
     */
    fun copies(listens: List<Remote>, rows: List<HistoryListenRow>, kept: List<HistoryListenRow> = emptyList()): List<Remote> =
        listens.filter { l ->
            val near = rows.filter { abs(it.listenedAt - l.listenedAt) <= window(it) && sameSong(l.artist, l.title, it) }.minOfOrNull { abs(it.listenedAt - l.listenedAt) }
            near != null && kept.none { k -> sameSong(l.artist, l.title, k) && (abs(k.listenedAt - l.listenedAt) < near ||
                (abs(k.listenedAt - l.listenedAt) == near && TrackNormalizer.normalizeArtist(l.artist) == k.normArtist)) }
        }

    /** What would be deleted on the account, to be shown before anything is. Null when it could not be read. */
    fun find(api: Account, rows: List<HistoryListenRow>, kept: List<HistoryListenRow>): List<Remote>? {
        val w = rows.maxOf { window(it) }
        return api.around(rows.minOf { it.listenedAt } - w, rows.maxOf { it.listenedAt } + w)?.let { copies(it, rows, kept) }
    }

    /**
     * Deletes exactly [listens], which the listener saw. [api] is null when no account is connected. [forget] runs only when the
     * account no longer holds any of them.
     */
    fun run(api: Account?, listens: List<Remote>, forget: (List<Remote>) -> Unit): Outcome {
        if (api == null) { forget(emptyList()); return Outcome.PHONE_ONLY }
        var gone = 0
        for (l in listens) { if (!api.delete(l)) return if (gone == 0) Outcome.FAILED else Outcome.PARTIAL; gone++ }
        forget(listens)
        return if (listens.isEmpty()) Outcome.NO_COPY else Outcome.BOTH
    }

    /** The two documented ListenBrainz calls: listens between two times, and delete one of them. */
    class Account(private val token: String, private val user: String, private val http: okhttp3.OkHttpClient = ListenBrainzClient.defaultClient()) {
        private val base = "https://api.listenbrainz.org"

        private fun request(path: String) = okhttp3.Request.Builder().url(base + path).header("User-Agent", AppMeta.USER_AGENT).header("Authorization", "Token $token")

        /** Null when it could not be read: not reachable is never taken for "not there". */
        fun around(from: Long, to: Long): List<Remote>? = runCatching {
            val u = URLEncoder.encode(user, "UTF-8").replace("+", "%20")
            http.newCall(request("/1/user/$u/listens?min_ts=${from - 1}&max_ts=${to + 1}&count=100").get().build()).execute().use { r ->
                if (!r.isSuccessful) return null
                val a = JSONObject(HttpLimits.textOrEmpty(r, 4_000_000L)).getJSONObject("payload").getJSONArray("listens")
                (0 until a.length()).mapNotNull { i ->
                    val o = a.getJSONObject(i); val m = o.getJSONObject("track_metadata")
                    Remote(o.getLong("listened_at"), o.optString("recording_msid"), m.optString("artist_name"), m.optString("track_name")).takeIf { it.msid.isNotBlank() }
                }
            }
        }.getOrNull()

        fun delete(l: Remote): Boolean = runCatching {
            val body = JSONObject().put("listened_at", l.listenedAt).put("recording_msid", l.msid).toString()
            val rb = okhttp3.RequestBody.Companion.run { body.toRequestBody(okhttp3.MediaType.Companion.run { "application/json; charset=utf-8".toMediaType() }) }
            http.newCall(request("/1/delete-listen").post(rb).build()).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    fun refused(db: SQLiteDatabase, row: HistoryListenRow, within: Long = EXACT_SEC): Boolean = db.rawQuery(
        "SELECT 1 FROM deleted_plays WHERE norm_artist = ? AND norm_title = ? AND listened_at BETWEEN ? AND ? LIMIT 1",
        arrayOf(row.normArtist, row.normTitle, (row.listenedAt - within).toString(), (row.listenedAt + within).toString()),
    ).use { it.moveToFirst() }
}

/** The plays History shows as this one line: the row itself, the copies folded into it, and those hidden as second copies. */
internal fun DynamoDbHelper.samePlays(row: HistoryListenRow): List<HistoryListenRow> {
    val near = nearbyPlays(row).filter {
        it.id == row.id || (it.normArtist == row.normArtist && ListenDedup.samePlay(row.listenedAt, row.source, it.listenedAt, it.source, row.durationMs) && abs(row.listenedAt - it.listenedAt) <= DeletePlay.window(row))
    }
    val hidden = PlayCopies.together(readableDatabase, row.id, row.listenedAt) - near.map { it.id }.toSet()
    if (hidden.isEmpty()) return near
    val out = ArrayList(near)
    readableDatabase.rawQuery("SELECT id, listened_at, source, artist, norm_artist, duration_ms, title, norm_title FROM scrobble_history WHERE id IN (${hidden.joinToString(",")})", null).use { c ->
        while (c.moveToNext()) out.add(row.copy(id = c.getLong(0), listenedAt = c.getLong(1), source = c.getString(2), artist = c.getString(3), normArtist = c.getString(4),
            durationMs = c.getLong(5), title = c.getString(6), normTitle = c.getString(7)))
    }
    return out
}

/** Every play of this title within ten minutes, whoever it is credited to; [row] itself comes first. */
internal fun DynamoDbHelper.nearbyPlays(row: HistoryListenRow): List<HistoryListenRow> {
    val out = arrayListOf(row)
    readableDatabase.rawQuery(
        "SELECT id, listened_at, source, artist, norm_artist, duration_ms FROM scrobble_history WHERE norm_title = ? AND listened_at BETWEEN ? AND ? AND id <> ?",
        arrayOf(row.normTitle, (row.listenedAt - 600L).toString(), (row.listenedAt + 600L).toString(), row.id.toString()),
    ).use { c -> while (c.moveToNext()) out.add(row.copy(id = c.getLong(0), listenedAt = c.getLong(1), source = c.getString(2), artist = c.getString(3), normArtist = c.getString(4), durationMs = c.getLong(5))) }
    return out
}

/** Takes the play off this phone: its rows, the copies still waiting to be sent, and a note so it is not read back in. */
internal fun DynamoDbHelper.deletePlays(rows: List<HistoryListenRow>, remote: List<DeletePlay.Remote>) {
    val db = writableDatabase
    db.beginTransaction()
    try {
        fun note(artist: String, title: String, at: Long) = db.execSQL(
            "INSERT OR IGNORE INTO deleted_plays(norm_artist, norm_title, listened_at) VALUES (?,?,?)",
            arrayOf<Any>(TrackNormalizer.normalizeArtist(artist), TrackNormalizer.normalizeTitle(title), at),
        )
        for (r in rows) {
            db.execSQL("INSERT OR IGNORE INTO deleted_plays(norm_artist, norm_title, listened_at) VALUES (?,?,?)", arrayOf<Any>(r.normArtist, r.normTitle, r.listenedAt))
            db.delete("scrobble_history", "id = ?", arrayOf(r.id.toString()))
            val waiting = db.rawQuery("SELECT id, payload_json FROM pending_scrobbles WHERE listened_at BETWEEN ? AND ?",
                arrayOf((r.listenedAt - DeletePlay.EXACT_SEC).toString(), (r.listenedAt + DeletePlay.EXACT_SEC).toString()),
            ).use { c -> buildList { while (c.moveToNext()) if (isThisPlay(c.getString(1), r)) add(c.getLong(0)) } }
            for (id in waiting) db.delete("pending_scrobbles", "id = ?", arrayOf(id.toString()))
        }
        for (l in remote) note(l.artist, l.title, l.listenedAt)
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
    marksChanged()
}

/** A queued payload that is this play. */
internal fun isThisPlay(payloadJson: String, row: HistoryListenRow): Boolean = runCatching {
    val o = org.json.JSONObject(payloadJson); val m = o.optJSONObject("track_metadata") ?: o
    val at = o.optLong("listened_at", row.listenedAt)
    kotlin.math.abs(at - row.listenedAt) <= DeletePlay.EXACT_SEC &&
        DeletePlay.sameSong(m.optString("artist_name", m.optString("artist")), m.optString("track_name", m.optString("track")), row)
}.getOrDefault(false)
