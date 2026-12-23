package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.delay

/**
 * Weekly check that local scrobbles are well matched. It re-tests only tracks still without a recording id, slowly
 * (one lookup per 1.2 s, inside ListenBrainz's limit), and records how many remain unmatched. It saves ids it finds to rows that have none (never overwrites an existing id).
 */
object MbidAudit {
    const val INTERVAL_MS = 7L * 24 * 3600 * 1000
    const val BATCH = 40

    /** Spreads the sample across artists so one large album cannot crowd out everything else. */
    fun spread(pairs: List<Pair<String, String>>, perArtist: Int, limit: Int): List<Pair<String, String>> {
        val seen = HashMap<String, Int>()
        val out = ArrayList<Pair<String, String>>()
        for (p in pairs) {
            val k = TrackNormalizer.normalizeArtist(p.first)
            val n = seen.getOrDefault(k, 0)
            if (n >= perArtist) continue
            seen[k] = n + 1; out.add(p)
            if (out.size >= limit) break
        }
        return out
    }

    fun due(lastRunMs: Long, nowMs: Long) = nowMs - lastRunMs >= INTERVAL_MS

    suspend fun runIfDue(
        prefs: android.content.SharedPreferences,
        db: DynamoDbHelper,
        matcher: MbidMatcher,
        token: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (token.isBlank() || !due(prefs.getLong("mbid_audit_last", 0L), nowMs)) return
        val pairs = spread(db.queryUnmatchedRecent(nowMs / 1000L - 30L * 86_400L, BATCH * 10), perArtist = 3, limit = BATCH)
        var matched = 0
        val answeredBefore = matcher.answers
        for ((artist, title) in pairs) {
            val m = runCatching { matcher.resolve(token, artist, title) }.getOrNull()
            if (m?.found == true) { matched++; if (!m.partial) runCatching { db.writeBackMbids(artist, title, m.recordingMbid, "") } }
            delay(1_200L)
        }
        if (pairs.isNotEmpty()) ServiceStatusStore.log("Match check sample: ${pairs.first().first} - ${pairs.first().second} -> ${matcher.lastDiag}")
        // Offline for the whole run: leave it due, so it is tried again rather than recorded as done.
        if (pairs.isNotEmpty() && matched == 0 && matcher.answers == answeredBefore) return
        prefs.edit()
            .putLong("mbid_audit_last", nowMs)
            .putInt("mbid_audit_checked", pairs.size)
            .putInt("mbid_audit_matched", matched)
            .apply()
        ServiceStatusStore.log("Weekly match check: $matched of ${pairs.size} unmatched tracks were matched this week and their ids saved to history")
    }
}
