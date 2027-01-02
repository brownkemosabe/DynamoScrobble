package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONObject

/**
 * Remembers MusicBrainz artist ids across app restarts so a repeat seed costs no request on the shared 1 request/s gate.
 * Found ids are kept 90 days. "No exact match" is kept 3 days so a miss is not retried on every refresh.
 * Storage is a single string (JSON), so the logic is testable without Android.
 */
class MbidStore(
    private val read: () -> String?,
    private val write: (String) -> Unit,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private var map: MutableMap<String, Pair<Long, String>>? = null

    sealed class Hit {
        object Miss : Hit()
        object KnownNone : Hit()
        data class Found(val id: String) : Hit()
    }

    private fun load(): MutableMap<String, Pair<Long, String>> {
        map?.let { return it }
        val out = LinkedHashMap<String, Pair<Long, String>>()
        runCatching {
            val o = JSONObject(read().orEmpty().ifBlank { "{}" })
            for (k in o.keys()) {
                val e = o.getJSONObject(k)
                out[k] = e.getLong("t") to e.optString("id", "")
            }
        }
        map = out
        return out
    }

    fun get(key: String): Hit = synchronized(lock) {
        val e = load()[key] ?: return Hit.Miss
        val ttl = if (e.second.isBlank()) NONE_TTL_MS else FOUND_TTL_MS
        if (now() - e.first > ttl) return Hit.Miss
        if (e.second.isBlank()) Hit.KnownNone else Hit.Found(e.second)
    }

    /** Many at once, written once. */
    fun putAll(found: Map<String, String>) = synchronized(lock) {
        if (found.isEmpty()) return@synchronized
        val m = load()
        for ((k, id) in found) if (k.isNotBlank()) { m.remove(k); m[k] = now() to id }
        save(m)
    }

    private fun save(m: MutableMap<String, Pair<Long, String>>) {
        while (m.size > MAX_ENTRIES) m.remove(m.keys.first())
        val o = JSONObject()
        for ((k, v) in m) o.put(k, JSONObject().put("t", v.first).put("id", v.second))
        write(o.toString())
    }

    /** Pass a blank [id] to record that MusicBrainz answered with no exact match. */
    fun put(key: String, id: String) = synchronized(lock) {
        if (key.isBlank()) return@synchronized
        val m = load()
        m.remove(key)
        m[key] = now() to id
        save(m)
    }

    companion object {
        const val FOUND_TTL_MS = 90L * 24 * 3600 * 1000
        const val NONE_TTL_MS = 3L * 24 * 3600 * 1000
        const val MAX_ENTRIES = 3000

        private const val ARTIST_FILE = "dynamo_mbid_stores"
        private const val ARTIST_KEY = "mbid_store_v3" // v3: ids come from the listener's own plays first; a search by name confused artists who share one

        @Volatile private var artists: MbidStore? = null

        /** The one store of artist ids. Two of them over the same file would undo each other's writes. */
        fun artists(context: android.content.Context): MbidStore = artists ?: synchronized(this) {
            artists ?: context.applicationContext.getSharedPreferences(ARTIST_FILE, android.content.Context.MODE_PRIVATE).let { sp ->
                MbidStore({ sp.getString(ARTIST_KEY, null) }, { sp.edit().putString(ARTIST_KEY, it).apply() })
            }.also { artists = it }
        }
    }
}
