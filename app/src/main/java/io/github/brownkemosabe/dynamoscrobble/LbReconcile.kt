package io.github.brownkemosabe.dynamoscrobble

/**
 * When the local copy of a ListenBrainz history needs a full walk.
 *
 * Incremental sync only asks for listens newer than the newest one already held, so listens that arrive on ListenBrainz
 * with past dates (history importers, offline scrobblers catching up) never reach it. ListenBrainz's own listen count
 * reveals them: [expected] is the count we would see if only new listens had arrived since the last full walk; when the
 * real count is higher, something was added in the past and the whole history is walked again (only missing rows insert).
 */
object LbReconcilePolicy {
    /** A few listens of slack: the count and the listens endpoint can disagree briefly. */
    const val TOLERANCE = 5L

    fun needsWalk(remoteCount: Long, expected: Long, cursor: Long): Boolean =
        cursor > 0L || (remoteCount >= 0L && remoteCount > expected + TOLERANCE)

    /** After an incremental pull that saw [newListens] listens newer than the last cursor. */
    fun afterIncremental(expected: Long, newListens: Int): Long = if (expected <= 0L) expected else expected + newListens

    /** A remote count below what we expected means listens were deleted on ListenBrainz: follow it down. */
    fun followDeletions(remoteCount: Long, expected: Long): Long =
        if (remoteCount in 0 until expected) remoteCount else expected
}

data class ReconcileProgress(val done: Boolean, val fetched: Int, val inserted: Int, val message: String)

/** Plain summary for the Sync buttons. */
object SyncSummary {
    fun text(added: Int, rec: ReconcileProgress): String = when {
        !rec.done -> "+$added listens. Still matching older history with ListenBrainz in the background"
        added == 0 -> "Up to date with ListenBrainz"
        else -> "+$added listens from ListenBrainz"
    }
}
