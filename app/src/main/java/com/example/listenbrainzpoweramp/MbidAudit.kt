package com.example.listenbrainzpoweramp

import kotlinx.coroutines.delay

/**
 * Weekly check that local scrobbles are well matched. It re-tests only tracks still without a recording id, slowly
 * (one lookup per 1.2 s, inside ListenBrainz's limit), and records how many remain unmatched. It never edits history.
 */
object MbidAudit {
    const val INTERVAL_MS = 7L * 24 * 3600 * 1000
    const val BATCH = 40

    fun due(lastRunMs: Long, nowMs: Long) = nowMs - lastRunMs >= INTERVAL_MS

    suspend fun runIfDue(
        prefs: android.content.SharedPreferences,
        db: DynamoDbHelper,
        matcher: MbidMatcher,
        token: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (token.isBlank() || !due(prefs.getLong("mbid_audit_last", 0L), nowMs)) return
        val pairs = db.queryUnmatchedRecent(nowMs / 1000L - 30L * 86_400L, BATCH)
        var matched = 0
        for ((artist, title) in pairs) {
            if (runCatching { matcher.resolve(token, artist, title) }.getOrNull()?.found == true) matched++
            delay(1_200L)
        }
        prefs.edit()
            .putLong("mbid_audit_last", nowMs)
            .putInt("mbid_audit_checked", pairs.size)
            .putInt("mbid_audit_matched", matched)
            .apply()
        ServiceStatusStore.log("Weekly match check: $matched of ${pairs.size} unmatched tracks were matched this week (not yet written back to history)")
    }
}
