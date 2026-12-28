package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** The IDs a match supplies. A blank recording id means no confident match. */
/** `partial` marks a looser match (title exact, artist credit only overlapping): it never supplies a release id. */
data class MbidMatch(val recordingMbid: String, val releaseMbid: String, val artistMbids: List<String>, val releaseName: String = "", val partial: Boolean = false) {
    val found get() = recordingMbid.isNotBlank()
}

/**
 * Finds the nearest MusicBrainz recording for a scrobble that carries no ids, so ListenBrainz does not have to guess.
 * Only an exact artist and title match is accepted; a wrong id is worse than none because ListenBrainz trusts it.
 * Answers (including "no match") are kept on the device, so each track costs at most one request.
 */
class MbidMatcher(
    private val store: MbidStore,
    client: OkHttpClient,
    private val baseUrl: String = "https://api.listenbrainz.org",
) {
    // A hard call limit: cancelling a coroutine does not stop a blocking call, so the client itself must give up.
    private val client: OkHttpClient = client.newBuilder()
        .callTimeout(LOOKUP_BUDGET_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        .connectTimeout(LOOKUP_BUDGET_MS, java.util.concurrent.TimeUnit.MILLISECONDS).build()

    /** Last outcome in words (status and a short body head), for diagnostics. Never holds the token. */
    @Volatile var lastDiag: String = ""

    /** Lookups the server has answered since start-up; tells the weekly check whether it was online. */
    @Volatile var answers: Int = 0
        private set

    suspend fun resolve(token: String, artist: String, title: String): MbidMatch? {
        if (token.isBlank() || artist.isBlank() || title.isBlank()) return null
        val key = "rec2|" + TrackNormalizer.normalizeArtist(artist) + "|" + TrackNormalizer.normalizeTitle(title)
        when (val hit = store.get(key)) {
            is MbidStore.Hit.Found -> return decode(hit.id)
            MbidStore.Hit.KnownNone -> return null
            MbidStore.Hit.Miss -> {}
        }
        // A scrobble waits at most TOTAL_BUDGET_MS for this; past that it is sent as it is.
        // Up to three tries inside one overall budget: as tagged, then with trailing tags such as "(CSN)" removed,
        // then with only the first named artist. The first try accepts an exact match only; later ones accept a title
        // match whose artist credit overlaps, and mark it partial.
        // Edition notes ("2011 Remaster", "Stereo Mix") are left off for another try. A live take or a remix keeps its note, and
        // nothing "closest" is ever taken: a wrong id is worse than none.
        val tagged = cleanTitle(title, artist)
        val cleaned = if (SameSong.take(tagged).isEmpty()) FastCovers.withoutSameSongNotes(tagged).ifBlank { tagged } else tagged
        val parts = artistParts(artist)
        val tries = buildList {
            add(Triple(artist, title, false))
            if (cleaned != title.trim()) add(Triple(artist, cleaned, true))
            if (parts.size > 1) add(Triple(parts.first(), cleaned, true))
        }
        var match: MbidMatch? = null
        var answered = false
        var unanswered = false
        var completed = false
        withTimeoutOrNull(TOTAL_BUDGET_MS) {
            for ((a, t, loose) in tries) {
                val body = fetch(token, a, t)
                if (body == null) { unanswered = true; continue }
                answered = true
                answers++
                match = if (loose) parseLoose(body, artist, cleaned) else parse(body, artist, title)
                if (match != null) break
            }
            completed = true
        }
        // Nothing answered (network error or rate limit): not proof of "no match", so nothing is cached.
        if (!answered) return null
        // A found match is kept; "no match" is kept only when every try finished, not when the time budget cut them short.
        if (match != null) store.put(key, encode(match!!)) else if (completed && !unanswered) store.put(key, "")
        return match
    }

    /** Whether this song by this artist exists. Null when nobody answered, which is not a no. */
    suspend fun isKnownSong(token: String, artist: String, title: String): Boolean? {
        if (resolve(token, artist, title)?.found == true) return true
        val clean = cleanTitle(title, artist)
        fun q(s: String) = s.replace("\\", " ").replace("\"", " ")
        val query = "recording:\"${q(clean)}\" AND artist:\"${q(artistParts(artist).firstOrNull() ?: artist)}\""
        ServiceGates.MUSICBRAINZ.await()
        val body = withTimeoutOrNull(TOTAL_BUDGET_MS) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    client.newCall(Request.Builder().url("https://musicbrainz.org/ws/2/recording?limit=25&fmt=json&query=" + java.net.URLEncoder.encode(query, "UTF-8"))
                        .header("User-Agent", AppMeta.USER_AGENT).get().build()).execute().use { if (it.isSuccessful) it.body?.string() else null }
                }.getOrNull()
            }
        }?.takeIf { "\"recordings\"" in it } ?: return null
        return holdsSong(body, artist, clean)
    }

    private suspend fun fetch(token: String, artist: String, title: String): String? {
        val url = "$baseUrl/1/metadata/lookup/?artist_name=" + java.net.URLEncoder.encode(artist, "UTF-8") +
            "&recording_name=" + java.net.URLEncoder.encode(title, "UTF-8")
        val req = Request.Builder().url(url).header("User-Agent", AppMeta.USER_AGENT)
            .header("Authorization", "Token ${token.trim()}").get().build()
        return withTimeoutOrNull(LOOKUP_BUDGET_MS) {
            runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    client.newCall(req).execute().use { r -> val b = r.body?.string().orEmpty(); lastDiag = "HTTP ${r.code} " + runCatching { JSONObject(b).let { "got [" + it.optString("artist_credit_name") + " - " + it.optString("recording_name") + "]" } }.getOrDefault(b.take(80)); if (r.isSuccessful) b else null }
                }
            }.getOrNull()
        }
    }

    companion object {
        /** Uploaders often leave accents out of titles. */
        private fun plain(t: String) = java.text.Normalizer.normalize(TrackNormalizer.normalizeTitle(t), java.text.Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

        private fun plainName(t: String) = java.text.Normalizer.normalize(t, java.text.Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

        /** A MusicBrainz search answer that contains this very title by an overlapping artist credit. */
        fun holdsSong(json: String, artist: String, title: String): Boolean = runCatching {
            val arr = JSONObject(json).getJSONArray("recordings")
            (0 until arr.length()).map { arr.getJSONObject(it) }.any { r ->
                val credit = r.optJSONArray("artist-credit")
                val names = (0 until (credit?.length() ?: 0)).joinToString(" & ") { credit!!.optJSONObject(it)?.optString("name").orEmpty() }
                plain(r.optString("title")) == plain(title) && creditsOverlap(plainName(artist), plainName(names))
            }
        }.getOrDefault(false)

        const val LOOKUP_BUDGET_MS = 4_000L
        const val TOTAL_BUDGET_MS = 6_000L

        private val CSNY = listOf("david crosby", "stephen stills", "graham nash", "neil young")
        private val CSN = listOf("david crosby", "stephen stills", "graham nash")
        private val QUALIFIERS = setOf("live", "demo", "mono", "stereo", "edit", "mix", "remix", "acoustic", "instrumental", "version", "remaster", "remastered", "radio", "single", "album", "reprise", "alternate", "take")
        private val SPLIT = Regex("\\s*(?:/|&|,|\\+|\\band\\b|\\bfeat\\.?|\\bfeaturing\\b|\\bwith\\b)\\s*", RegexOption.IGNORE_CASE)
        private val TAIL_TAG = Regex("\\s*\\(([^()]{1,14})\\)\\s*$")
        // Group names and their members, so a group credit and a member credit can be recognised as the same circle.
        private val GROUPS = mapOf(
            "crosby stills nash young" to CSNY, "csny" to CSNY,
            "crosby stills nash" to CSN, "csn" to CSN,
            "stills young band" to listOf("stephen stills", "neil young"), "crosby nash" to listOf("david crosby", "graham nash"),
            "buffalo springfield" to listOf("stephen stills", "neil young"), "manassas" to listOf("stephen stills"),
        )
        // A credit that lists two or more of these surnames is a group credit; each surname then stands for the full name.
        private val SURNAMES = mapOf("crosby" to "david crosby", "stills" to "stephen stills", "nash" to "graham nash", "young" to "neil young")

        fun parse(json: String, artist: String, title: String): MbidMatch? = runCatching {
            val o = JSONObject(json)
            val rec = o.optString("recording_mbid", "")
            if (rec.isBlank()) return null
            val sameArtist = TrackNormalizer.normalizeArtist(o.optString("artist_credit_name", "")) == TrackNormalizer.normalizeArtist(artist)
            val sameTitle = TrackNormalizer.normalizeTitle(o.optString("recording_name", "")) == TrackNormalizer.normalizeTitle(title)
            if (!sameArtist || !sameTitle) return null
            val arr = o.optJSONArray("artist_mbids")
            val artists = (0 until (arr?.length() ?: 0)).map { arr!!.optString(it) }.filter { it.isNotBlank() }
            MbidMatch(rec, o.optString("release_mbid", ""), artists, o.optString("release_name", ""))
        }.getOrNull()

        /** Names in an artist credit, split on / & , + and feat. */
        fun artistParts(credit: String): List<String> = SPLIT.split(credit).map { TrackNormalizer.normalizeArtist(it) }.filter { it.isNotBlank() }

        /** Drops one trailing tag such as "(CSN)" or "(Stills)" when it names the artist or is a short acronym; "(Live)" and the like stay. */
        fun cleanTitle(title: String, artist: String): String {
            val t = title.trim()
            val m = TAIL_TAG.find(t) ?: return t
            val tag = TrackNormalizer.normalizeArtist(m.groupValues[1])
            if (tag.isBlank() || tag.split(" ").any { it in QUALIFIERS }) return t
            val names = artistParts(artist)
            val names2 = names + names.flatMap { it.split(" ") } + GROUPS.keys
            return if (tag in names2) t.removeRange(m.range).trim() else t
        }

        /** The names a credit stands for: its parts, group aliases, and (for a group credit) each member's full name. */
        private fun expand(parts: List<String>): Set<String> {
            val out = parts.toMutableSet()
            parts.forEach { p -> GROUPS[p]?.let { out.addAll(it) } }
            val surnames = parts.filter { it in SURNAMES }
            if (surnames.size >= 2) surnames.forEach { out.add(SURNAMES.getValue(it)) }
            return out
        }

        /** True when the two credits share at least one whole name. A shared surname or last word alone is never enough. */
        fun creditsOverlap(ours: String, theirs: String): Boolean {
            val x = expand(artistParts(ours)); val y = expand(artistParts(theirs))
            return x.any { it in y }
        }

        /** Looser match: the title is exact (after tag clean-up) and the artist credits overlap. Marked partial. */
        fun parseLoose(json: String, artist: String, title: String): MbidMatch? = runCatching {
            val o = JSONObject(json)
            val rec = o.optString("recording_mbid", "")
            if (rec.isBlank()) return null
            val ourTitle = TrackNormalizer.normalizeTitle(cleanTitle(title, artist))
            val theirTitle = TrackNormalizer.normalizeTitle(cleanTitle(o.optString("recording_name", ""), o.optString("artist_credit_name", "")))
            if (ourTitle.length < 3 || ourTitle != theirTitle) return null
            if (!creditsOverlap(artist, o.optString("artist_credit_name", ""))) return null
            val arr = o.optJSONArray("artist_mbids")
            val artists = (0 until (arr?.length() ?: 0)).map { arr!!.optString(it) }.filter { it.isNotBlank() }
            MbidMatch(rec, "", artists, "", partial = true)
        }.getOrNull()

        fun encode(m: MbidMatch) = listOf(m.recordingMbid, m.releaseMbid, m.artistMbids.joinToString(","), m.releaseName.replace("|", " "), if (m.partial) "p" else "").joinToString("|")

        fun decode(s: String): MbidMatch? {
            val p = s.split("|")
            if (p.size < 3 || p[0].isBlank()) return null
            return MbidMatch(p[0], p[1], p[2].split(",").filter { it.isNotBlank() }, p.getOrElse(3) { "" }, p.getOrElse(4) { "" } == "p")
        }
    }
}
