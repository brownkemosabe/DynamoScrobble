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

    /** Pass a blank [id] to record that MusicBrainz answered with no exact match. */
    fun put(key: String, id: String) = synchronized(lock) {
        if (key.isBlank()) return@synchronized
        val m = load()
        m.remove(key)
        m[key] = now() to id
        while (m.size > MAX_ENTRIES) m.remove(m.keys.first())
        val o = JSONObject()
        for ((k, v) in m) o.put(k, JSONObject().put("t", v.first).put("id", v.second))
        write(o.toString())
    }

    companion object {
        const val FOUND_TTL_MS = 90L * 24 * 3600 * 1000
        const val NONE_TTL_MS = 3L * 24 * 3600 * 1000
        const val MAX_ENTRIES = 1500
    }
}
