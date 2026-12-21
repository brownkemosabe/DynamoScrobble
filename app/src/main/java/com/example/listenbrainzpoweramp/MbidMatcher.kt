package com.example.listenbrainzpoweramp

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

    suspend fun resolve(token: String, artist: String, title: String): MbidMatch? {
        if (token.isBlank() || artist.isBlank() || title.isBlank()) return null
        val key = "rec|" + TrackNormalizer.normalizeArtist(artist) + "|" + TrackNormalizer.normalizeTitle(title)
        when (val hit = store.get(key)) {
            is MbidStore.Hit.Found -> return decode(hit.id)
            MbidStore.Hit.KnownNone -> return null
            MbidStore.Hit.Miss -> {}
        }
        // Up to three tries inside one overall budget: as tagged, then with trailing tags such as "(CSN)" removed,
        // then with only the first named artist. The first try accepts an exact match only; later ones accept a title
        // match whose artist credit overlaps, and mark it partial.
        val cleaned = cleanTitle(title, artist)
        val parts = artistParts(artist)
        val tries = buildList {
            add(Triple(artist, title, false))
            if (cleaned != title.trim()) add(Triple(artist, cleaned, true))
            if (parts.size > 1) add(Triple(parts.first(), cleaned, true))
        }
        var match: MbidMatch? = null
        var answered = false
        withTimeoutOrNull(TOTAL_BUDGET_MS) {
            for ((a, t, loose) in tries) {
                val body = fetch(token, a, t) ?: continue
                answered = true
                match = (if (loose) parseLoose(body, artist, cleaned) else parse(body, artist, title)) ?: if (!loose) parseLoose(body, artist, cleaned) else null
                if (match != null) break
            }
        }
        // Nothing answered (network error or rate limit): not proof of "no match", so nothing is cached.
        if (!answered) return null
        store.put(key, match?.let { encode(it) } ?: "")
        return match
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
        const val LOOKUP_BUDGET_MS = 4_000L
        const val TOTAL_BUDGET_MS = 8_000L

        private val QUALIFIERS = setOf("live", "demo", "mono", "stereo", "edit", "mix", "remix", "acoustic", "instrumental", "version", "remaster", "remastered", "radio", "single", "album", "reprise", "alternate", "take")
        private val SPLIT = Regex("\\s*(?:/|&|,|\\+|\\band\\b|\\bfeat\\.?|\\bfeaturing\\b|\\bwith\\b)\\s*", RegexOption.IGNORE_CASE)
        private val TAIL_TAG = Regex("\\s*\\(([^()]{1,14})\\)\\s*$")
        // Group names and their members, so a group credit and a member credit can be recognised as the same circle.
        private val GROUPS = mapOf(
            "crosby stills nash young" to listOf("crosby", "stills", "nash", "young"), "csny" to listOf("crosby", "stills", "nash", "young"),
            "crosby stills nash" to listOf("crosby", "stills", "nash"), "csn" to listOf("crosby", "stills", "nash"),
            "stills young band" to listOf("stills", "young"), "crosby nash" to listOf("crosby", "nash"),
            "buffalo springfield" to listOf("stills", "young", "buffalo springfield"), "manassas" to listOf("stills", "manassas"),
        )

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
            val acronym = m.groupValues[1].let { it.length in 2..5 && it.all { c -> c.isUpperCase() } }
            return if (tag in names2 || acronym) t.removeRange(m.range).trim() else t
        }

        private fun expand(parts: List<String>): Set<String> = parts.flatMap { p -> listOf(p) + (GROUPS[p] ?: emptyList()) }.toSet()

        private fun sameName(a: String, b: String) = a == b ||
            (b.length >= 5 && a.endsWith(" $b")) || (a.length >= 5 && b.endsWith(" $a"))

        /** True when the two credits share at least one name, group members included. */
        fun creditsOverlap(ours: String, theirs: String): Boolean {
            val x = expand(artistParts(ours)); val y = expand(artistParts(theirs))
            return x.any { a -> y.any { b -> sameName(a, b) } }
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
