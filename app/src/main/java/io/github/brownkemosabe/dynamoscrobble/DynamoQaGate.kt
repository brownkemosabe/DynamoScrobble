package io.github.brownkemosabe.dynamoscrobble

import java.util.concurrent.atomic.AtomicInteger

data class QaAuditSummary(
    val scrobblesPassed: Int,
    val scrobblesRejected: Int,
    val recsPassed: Int,
    val recsRejected: Int,
    val actionsVerified: Int,
    val recentChecks: List<String>,
)

/**
 * Built-in runtime QA gate modeled on `/qa` principles:
 * - Assume data is wrong until verified.
 * - Verify scrobbles, recommendations (with trend provenance), and sequential UI actions
 *   before presenting them in the GUI.
 */
object DynamoQaGate {

    private val UUID_RE = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", RegexOption.IGNORE_CASE)
    private val AD_NOISE_RE = Regex("^(advertisement|commercial|ad break|buffering|connecting|loading)$", RegexOption.IGNORE_CASE)

    private val scrobblesPassed = AtomicInteger(0)
    private val scrobblesRejected = AtomicInteger(0)
    private val recsPassed = AtomicInteger(0)
    private val recsRejected = AtomicInteger(0)
    private val actionsVerified = AtomicInteger(0)
    private val checks = ArrayDeque<String>()

    @Synchronized
    private fun record(tag: String, msg: String) {
        val line = "[$tag] $msg"
        checks.addFirst(line)
        while (checks.size > 40) checks.removeLast()
        ServiceStatusStore.log(line)
    }

    fun verifyScrobble(payload: ListenPayload, nowSec: Long = System.currentTimeMillis() / 1000L): Pair<Boolean, String> {
        if (payload.artistName.isBlank() || payload.trackName.isBlank()) {
            scrobblesRejected.incrementAndGet()
            record("QA-SCROBBLE", "REJECT blank artist/title")
            return false to "Missing artist or title"
        }
        if (AD_NOISE_RE.matches(payload.trackName.trim()) || AD_NOISE_RE.matches(payload.artistName.trim())) {
            scrobblesRejected.incrementAndGet()
            record("QA-SCROBBLE", "REJECT noise/ad: ${payload.artistName} - ${payload.trackName}")
            return false to "Filtered station/ad text"
        }
        val ts = payload.listenedAt
        if (ts != null && (ts < 1_000_000_000L || ts > nowSec + 300L)) {
            scrobblesRejected.incrementAndGet()
            record("QA-SCROBBLE", "REJECT invalid timestamp=$ts")
            return false to "Invalid scrobble timestamp"
        }
        if (payload.recordingMbid.isNotBlank() && !UUID_RE.matches(payload.recordingMbid)) {
            scrobblesRejected.incrementAndGet()
            record("QA-SCROBBLE", "REJECT malformed recording_mbid=${payload.recordingMbid}")
            return false to "Malformed recording MBID"
        }
        scrobblesPassed.incrementAndGet()
        record("QA-SCROBBLE", "PASS [${payload.mediaPlayer}] ${payload.artistName} - ${payload.trackName}")
        return true to "OK"
    }

    fun verifyRecommendations(
        candidates: List<DiscoveryPick>,
        recentPlayedKeys: Set<String>,
    ): Pair<List<DiscoveryPick>, Int> {
        val verified = mutableListOf<DiscoveryPick>()
        val seenKeys = mutableSetOf<String>()
        var rejected = 0

        for (rawPick in candidates) {
            val pick = rawPick.sanitized()
            val a = pick.artist.trim()
            val t = pick.title.trim()
            if (a.isBlank() || t.isBlank() || pick.reason.isBlank()) {
                rejected += 1
                continue
            }
            val key = TrackNormalizer.buildKey(a, t)
            // Keep verified Bandcamp cards deduplicated within their own lane so they survive when the artist also appears elsewhere.
            val dedupeKey = if (pick.lane == BandcampRecs.LANE) "${pick.lane}|$key" else key
            if (dedupeKey in seenKeys) {
                rejected += 1
                continue
            }
            if (pick.entityType == "track" && pick.lane != "Rediscover" && key in recentPlayedKeys) {
                rejected += 1
                continue
            }
            if (pick.recordingMbid.isNotBlank() && !UUID_RE.matches(pick.recordingMbid)) {
                rejected += 1
                continue
            }
            seenKeys.add(dedupeKey)
            verified.add(pick)
        }

        recsPassed.addAndGet(verified.size)
        recsRejected.addAndGet(rejected)
        record("QA-REC", "Verified ${verified.size}/${candidates.size} picks (rejected $rejected duplicates/stale/incomplete)")
        return verified to rejected
    }

    fun verifyButtonAction(step: String, verifiedOk: Boolean, detail: String = "") {
        if (verifiedOk) {
            actionsVerified.incrementAndGet()
            record("QA-UI", "PASS $step${if (detail.isNotBlank()) " - $detail" else ""}")
        } else {
            record("QA-UI", "FAIL $step${if (detail.isNotBlank()) " - $detail" else ""}")
        }
    }

    @Synchronized
    fun snapshot(): QaAuditSummary = QaAuditSummary(
        scrobblesPassed = scrobblesPassed.get(),
        scrobblesRejected = scrobblesRejected.get(),
        recsPassed = recsPassed.get(),
        recsRejected = recsRejected.get(),
        actionsVerified = actionsVerified.get(),
        recentChecks = checks.toList(),
    )
}
