package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Finds MusicBrainz release groups for many covers with few requests. MusicBrainz allows one request a second, so asking
 * per cover makes a screen of covers wait in line. Lookups that arrive together share one search instead.
 * Each answer is still matched to its own artist and title: sharing a request never loosens the match.
 */
class ReleaseGroupBatcher(
    private val scope: CoroutineScope,
    private val awaitSlot: suspend () -> Unit,
    /** Runs the search; null means it failed. */
    private val search: (query: String, limit: Int) -> String?,
) {
    /** [ids] best first. [failed] means no answer was obtained, which is not the same as "no such album". */
    data class Answer(val ids: List<String>, val failed: Boolean)

    internal data class Group(val id: String, val title: String, val credit: String, val plainAlbum: Boolean)

    private class Item(val artist: String, val album: String) { val result = CompletableDeferred<Answer>() }

    private val pending = ArrayList<Item>()
    private var running = false

    suspend fun find(artist: String, album: String): Answer {
        if (artist.isBlank() || album.isBlank()) return Answer(emptyList(), failed = false)
        val item = Item(artist, album)
        val start = synchronized(pending) { pending.add(item); !running.also { running = true } }
        if (start) scope.launch { drain() }
        try {
            return item.result.await()
        } catch (e: CancellationException) {
            synchronized(pending) { pending.remove(item) }
            throw e
        }
    }

    private suspend fun drain() {
        delay(GATHER_MS) // a screen asks for its covers within a few milliseconds
        while (true) {
            if (synchronized(pending) { if (pending.isEmpty()) running = false; !running }) return
            runCatching { awaitSlot() }
            // Newest first: after a scroll, the covers now on screen are the ones asked for last.
            val batch = synchronized(pending) { pending.takeLast(BATCH).also { b -> repeat(b.size) { pending.removeAt(pending.lastIndex) } } }
            if (batch.isEmpty()) continue
            val body = runCatching { search(batch.joinToString(" OR ") { clause(it.artist, it.album) }, LIMIT) }.getOrNull()
            val parsed = body?.let { parse(it) }
            val retry = ArrayList<Item>()
            for (item in batch) {
                val ids = parsed?.let { pick(it.first, item.artist, item.album, exactOnly = it.second && batch.size > 1) }.orEmpty()
                when {
                    ids.isNotEmpty() -> item.result.complete(Answer(ids, failed = false))
                    parsed == null -> item.result.complete(Answer(emptyList(), failed = true))
                    // The answer was cut off, so "not in it" proves nothing: in a shared search ask for this one alone.
                    parsed.second && batch.size > 1 -> retry.add(item)
                    else -> item.result.complete(Answer(emptyList(), failed = parsed.second))
                }
            }
            // Only after every ready answer has gone out: each of these waits for its own turn.
            for (item in retry) {
                runCatching { awaitSlot() }
                // The turns are a second apart; the answers may overlap.
                scope.launch {
                    val own = runCatching { search(clause(item.artist, item.album), OWN_LIMIT) }.getOrNull()?.let { parse(it) }
                    val ids = own?.let { pick(it.first, item.artist, item.album) }.orEmpty()
                    item.result.complete(Answer(ids, failed = own == null || (ids.isEmpty() && own.second)))
                }
            }
        }
    }

    internal companion object {
        const val GATHER_MS = 60L
        const val BATCH = 12
        const val LIMIT = 100
        const val OWN_LIMIT = 25

        private fun quoted(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

        fun clause(artist: String, album: String) = "(releasegroup:${quoted(album)} AND artist:${quoted(artist)})"

        /** The groups, and whether the server had more than it sent. Null when this is not a search answer. */
        fun parse(body: String): Pair<List<Group>, Boolean>? = runCatching {
            val root = JSONObject(body)
            val arr = root.optJSONArray("release-groups") ?: return null
            val groups = (0 until arr.length()).mapNotNull { i ->
                val g = arr.optJSONObject(i) ?: return@mapNotNull null
                val credit = g.optJSONArray("artist-credit")
                val name = buildString {
                    if (credit != null) for (k in 0 until credit.length()) {
                        val c = credit.optJSONObject(k) ?: continue
                        append(c.optString("name", "").ifBlank { c.optJSONObject("artist")?.optString("name", "").orEmpty() })
                        append(c.optString("joinphrase", ""))
                    }
                }
                val id = g.optString("id", "")
                if (id.isBlank()) null else Group(
                    id, g.optString("title", ""), name,
                    g.optString("primary-type", "").equals("Album", true) && (g.optJSONArray("secondary-types")?.length() ?: 0) == 0,
                )
            }
            groups to (root.optInt("count", arr.length()) > arr.length())
        }.getOrNull()

        /**
         * Whole words, and the found name must contain the wanted one, as a search for this cover alone would require.
         * A shared answer also holds other covers' albums: "Can" must not match "Candi Staton", nor "Weezer (Green Album)" plain "Weezer".
         */
        private fun containsWanted(artist: String, album: String, g: Group): Boolean {
            fun has(found: String, wanted: String) = wanted.isNotBlank() && " $wanted " in " $found "
            return has(TrackNormalizer.normalizeArtist(g.credit), TrackNormalizer.normalizeArtist(artist)) &&
                has(TrackNormalizer.normalizeTitle(g.title), TrackNormalizer.normalizeTitle(album))
        }

        /** Up to two ids that match this artist and title: the exact title before a longer one, a studio album before a single or live set. */
        fun pick(groups: List<Group>, artist: String, album: String, exactOnly: Boolean = false): List<String> {
            val want = TrackNormalizer.normalizeTitle(album)
            return groups.filter { ArtworkRepository.candidateMatches(artist, album, it.credit, it.title) && containsWanted(artist, album, it) }
                .filter { !exactOnly || TrackNormalizer.normalizeTitle(it.title) == want }
                .sortedBy { (if (TrackNormalizer.normalizeTitle(it.title) == want) 0 else 2) + (if (it.plainAlbum) 0 else 1) }
                .map { it.id }.distinct().take(2)
        }
    }
}
