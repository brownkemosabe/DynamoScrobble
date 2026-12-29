package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Turns many small questions asked at the same moment into one request. Newest first: those are the covers now on screen. */
internal class CallBatcher<Q, A : Any>(
    private val scope: CoroutineScope,
    private val max: Int,
    private val gatherMs: Long = 40L,
    /** One answer per question, null where there is none. A null list means nobody answered. */
    private val run: (List<Q>) -> List<A?>?,
) {
    class Answer<A>(val value: A?, val failed: Boolean)

    private class Item<Q, A>(val q: Q) { val result = CompletableDeferred<Answer<A>>() }

    private val pending = ArrayList<Item<Q, A>>()
    private var running = false

    suspend fun ask(q: Q): Answer<A> {
        val item = Item<Q, A>(q)
        if (synchronized(pending) { pending.add(item); !running.also { running = true } }) scope.launch { drain() }
        try {
            return item.result.await()
        } catch (e: CancellationException) {
            synchronized(pending) { pending.remove(item) }
            throw e
        }
    }

    private suspend fun drain() {
        delay(gatherMs)
        while (true) {
            val batch = synchronized(pending) {
                pending.takeLast(max).also { b -> repeat(b.size) { pending.removeAt(pending.lastIndex) }; if (b.isEmpty()) running = false }
            }
            if (batch.isEmpty()) return
            val answers = runCatching { run(batch.map { it.q }) }.getOrNull()
            batch.forEachIndexed { i, item -> item.result.complete(Answer(answers?.getOrNull(i), failed = answers == null)) }
        }
    }
}

/**
 * The quick, open routes to a cover. Each answers a whole screen with one request:
 *  - Wikipedia names the cover of an album or a photo of an artist, and its short description says whose album it is.
 *  - ListenBrainz Labs knows which Spotify track a song is, and Spotify's public oEmbed page has that track's cover.
 * An answer is used only when the names agree. A wrong cover is worse than none.
 */
internal class FastCovers(
    scope: CoroutineScope,
    private val post: (url: String, body: String, json: Boolean) -> String?,
) {
    data class Page(val artist: String, /** Blank for a photo of the artist. */ val album: String)
    data class Song(val artist: String, val album: String, val title: String, val recordingMbid: String)

    private val pages = CallBatcher<Page, String>(scope, PAGES) { qs ->
        val titles = qs.flatMap { titlesFor(it) }.distinct()
        if (titles.isEmpty()) return@CallBatcher qs.map { null }
        val body = post(WIKI, "action=query&format=json&formatversion=2&redirects=1&prop=pageimages%7Cdescription&piprop=thumbnail&pithumbsize=250&pilicense=any&pilimit=50&titles=" +
            java.net.URLEncoder.encode(titles.joinToString("|"), "UTF-8"), false)
        body?.let { parsePages(it) }?.let { found -> qs.map { pickPage(found, it) } }
    }

    private val byName = CallBatcher<Song, List<String>>(scope, SONGS) { qs ->
        labs("spotify-id-from-metadata", qs.map { JSONObject().put("artist_name", it.artist).put("release_name", it.album).put("track_name", it.title) })
    }
    private val byId = CallBatcher<Song, List<String>>(scope, SONGS) { qs ->
        labs("spotify-id-from-mbid", qs.map { JSONObject().put("recording_mbid", it.recordingMbid) })
    }

    /** Which album a song is on, from ListenBrainz itself. Then Wikipedia can name the cover, also when Labs does not answer. */
    private val albumOf = CallBatcher<Song, String>(scope, SONGS) { qs ->
        val ask = JSONArray().also { a -> qs.forEach { a.put(JSONObject().put("artist_name", it.artist).put("recording_name", it.title)) } }
        post("https://api.listenbrainz.org/1/metadata/lookup/", JSONObject().put("recordings", ask).toString(), true)?.let { parseAlbums(it, qs) }
    }

    /** The cover page of the album a song is on. */
    suspend fun pageOfSong(s: Song): CallBatcher.Answer<String> {
        val a = albumOf.ask(s)
        return a.value?.let { page(TrackNormalizer.primaryArtist(s.artist), it) } ?: CallBatcher.Answer(null, a.failed)
    }

    @Volatile private var labsRestUntil = 0L

    /** Labs is an experimental service. When it does not answer, it is left alone for a while instead of holding up every cover. */
    private fun labs(name: String, ask: List<JSONObject>): List<List<String>?>? {
        if (System.currentTimeMillis() < labsRestUntil) return null
        val ids = post("$LABS/$name/json", JSONArray(ask).toString(), true)?.let { parseTracks(it, ask) }
        if (ids == null) labsRestUntil = System.currentTimeMillis() + LABS_REST_MS
        return ids
    }

    suspend fun page(artist: String, album: String) = pages.ask(Page(artist, album))

    /** Spotify track ids for a song. With an album named, only that album's own track will do. */
    suspend fun tracks(s: Song): CallBatcher.Answer<List<String>> {
        if (s.album.isBlank() && s.recordingMbid.isNotBlank()) byId.ask(s).let { if (!it.value.isNullOrEmpty()) return it }
        return byName.ask(s)
    }

    companion object {
        const val PAGES = 16 // three titles each, and Wikipedia takes 50 at a time
        const val SONGS = 40
        const val LABS_REST_MS = 20_000L
        private const val WIKI = "https://en.wikipedia.org/w/api.php"
        private const val LABS = "https://labs.api.listenbrainz.org"

        private val EDITION = Regex("\\s*[(\\[][^)\\]]*(?:remaster|deluxe|edition|expanded|anniversary|bonus|reissue|mono|stereo)[^)\\]]*[)\\]]\\s*$", RegexOption.IGNORE_CASE)
        private val BAD = Regex("[|#<>\\[\\]{}_\\u0000-\\u001F]")

        fun titlesFor(p: Page): List<String> {
            val a = p.artist.trim()
            val b = p.album.trim().replace(EDITION, "")
            val list = if (p.album.isBlank()) listOf(a, "$a (musician)", "$a (band)") else listOf(b, "$b (album)", "$b ($a album)")
            return list.filter { it.isNotBlank() && it.length < 200 && !BAD.containsMatchIn(it) }
        }

        data class Found(val title: String, val about: String, val image: String, val aliases: List<String> = emptyList())

        fun parsePages(json: String): List<Found>? = runCatching {
            val query = JSONObject(json).getJSONObject("query")
            val incoming = HashMap<String, MutableList<String>>()
            fun recordLinks(arr: JSONArray?) {
                if (arr == null) return
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val from = o.optString("from", "")
                    val to = o.optString("to", "")
                    if (from.isNotBlank() && to.isNotBlank()) incoming.getOrPut(to) { ArrayList() }.add(from)
                }
            }
            recordLinks(query.optJSONArray("normalized"))
            recordLinks(query.optJSONArray("redirects"))
            fun aliasesFor(title: String): List<String> {
                val seen = LinkedHashSet<String>()
                val queue = ArrayDeque<String>()
                queue.add(title)
                while (queue.isNotEmpty()) {
                    val cur = queue.removeFirst()
                    for (prev in incoming[cur].orEmpty()) {
                        if (prev != title && seen.add(prev)) queue.add(prev)
                    }
                }
                return seen.toList()
            }
            val a = query.getJSONArray("pages")
            (0 until a.length()).mapNotNull { i ->
                val o = a.getJSONObject(i)
                val src = o.optJSONObject("thumbnail")?.optString("source", "").orEmpty()
                val title = o.optString("title", "")
                if (src.startsWith("https://")) Found(title, o.optString("description", ""), src, aliasesFor(title)) else null
            }
        }.getOrNull()

        private val NAME_TAG = Regex("\\s*\\([^)]*\\)$")
        /** Wikipedia's own label, "(Sade album)". Any other bracket, "(Taylor's Version)", is part of the name. */
        private val ALBUM_TAG = Regex("\\s*\\([^)]*\\b(?:album|EP|soundtrack|mixtape|score|compilation)\\)$", RegexOption.IGNORE_CASE)
        private val ALBUM_BY = Regex("\\b(?:album|EP|soundtrack|mixtape|score|compilation|single|song)\\b.*? by (.+)$", RegexOption.IGNORE_CASE)
        private val RELEASE = Regex("\\b(?:album|EP|soundtrack|mixtape|score|compilation)\\b", RegexOption.IGNORE_CASE)
        private val MUSICAL = listOf("musician", "singer", "band", "pianist", "saxophon", "guitarist", "drummer", "composer", "trumpet", "rapper", "vocalist", "duo", "trio", "group",
            "producer", "bassist", "songwriter", "dj", "disc jockey", "violinist", "cellist", "orchestra", "ensemble", "flautist", "flutist", "organist", "percussionist", "harpist", "conductor", "music")

        /** True only when a Wikipedia short description names a musician or musical act (word-bounded, never an album). */
        fun isMusicianDescription(description: String): Boolean {
            val d = description.lowercase(Locale.US)
            return d.isNotBlank() && MUSICAL.any { Regex("\\b${Regex.escape(it)}").containsMatchIn(d) } && ALBUM_BY.find(description) == null
        }

        fun pickPage(found: List<Found>, want: Page): String? {
            val artist = TrackNormalizer.normalizeArtist(want.artist)
            if (artist.isBlank()) return null
            if (want.album.isBlank()) return found.firstOrNull { f ->
                val names = listOf(f.title) + f.aliases
                names.any { TrackNormalizer.normalizeArtist(it.replace(NAME_TAG, "")) == artist } &&
                    isMusicianDescription(f.about)
            }?.image
            val album = TrackNormalizer.normalizeTitle(want.album.replace(EDITION, ""))
            if (album.isBlank()) return null
            return found.firstOrNull { f ->
                if (!RELEASE.containsMatchIn(f.about)) return@firstOrNull false
                val by = TrackNormalizer.normalizeArtist(ALBUM_BY.find(f.about)?.groupValues?.get(1).orEmpty())
                val names = listOf(f.title) + f.aliases
                // Whole words, so "Can" is not "Candi Staton". Check canonical page and matched alias for re-recordings.
                val nameOk = names.any { n ->
                    (TrackNormalizer.normalizeTitle(n) == album || TrackNormalizer.normalizeTitle(n.replace(ALBUM_TAG, "")) == album) &&
                        rerecorded(n) == rerecorded(want.album)
                }
                nameOk && rerecorded(f.title) == rerecorded(want.album) &&
                    by.isNotBlank() && (" $artist " in " $by " || " $by " in " $artist ")
            }?.image
        }

        private fun rerecorded(s: String) = Regex("\\bversion\\)", RegexOption.IGNORE_CASE).containsMatchIn(s)

        private val TRACK_ID = Regex("[A-Za-z0-9]{22}")

        /** Answers may come in any order, or leave a song out, so each is matched to its question by name or id. */
        fun parseTracks(json: String, asked: List<JSONObject>): List<List<String>?>? = runCatching {
            val a = JSONArray(json)
            fun key(o: JSONObject) = if (o.optString("recording_mbid").length == 36 && asked.first().has("recording_mbid")) o.optString("recording_mbid")
                else listOf("artist_name", "release_name", "track_name").joinToString("\u0000") { o.optString(it, "") }
            val got = (0 until a.length()).associate { i ->
                val o = a.getJSONObject(i); val ids = o.optJSONArray("spotify_track_ids") ?: JSONArray()
                key(o) to (0 until ids.length()).map { ids.optString(it) }.filter { TRACK_ID.matches(it) }
            }
            asked.map { got[key(it)] }
        }.getOrNull()

        /** Album names in the order asked. The lookup is fuzzy, so its own answer must name the same song and artist. */
        fun parseAlbums(json: String, asked: List<Song>): List<String?>? = runCatching {
            val a = JSONArray(json)
            val out = arrayOfNulls<String>(asked.size)
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val at = o.optInt("index", if (a.length() == asked.size) i else -1)
                val q = asked.getOrNull(at) ?: continue
                val album = o.optString("release_name", "")
                val credit = TrackNormalizer.normalizeArtist(o.optString("artist_credit_name", "")); val want = TrackNormalizer.normalizeArtist(TrackNormalizer.primaryArtist(q.artist))
                val low = album.lowercase(Locale.US)
                if (album.isNotBlank() && want.isNotBlank() && " $want " in " $credit " &&
                    TrackNormalizer.normalizeTitle(o.optString("recording_name", "")) == TrackNormalizer.normalizeTitle(q.title) &&
                    listOf("greatest hits", "very best", "best of", "anthology").none { it in low }) out[at] = album
            }
            out.toList()
        }.getOrNull()

        /** Notes about a recording that do not make it another song: "2011 Remaster", "(feat. X)", "Mono". A live take or a remix is another. */
        private val SAME_SONG = Regex("\\s*(?:[-\u2013\u2014]\\s*(?:\\d{4}\\s+)?(?:digital\\s+)?remaster(?:ed)?(?:\\s+\\d{4})?(?:\\s+version)?|[-\u2013\u2014]\\s*(?:mono|stereo|album version|single version)|[(\\[][^)\\]]*(?:remaster|feat\\.?|ft\\.?|featuring|with|mono|stereo|album version|single version)\\b[^)\\]]*[)\\]])\\s*$", RegexOption.IGNORE_CASE)

        fun songKey(title: String): String = TrackNormalizer.albumKey(withoutSameSongNotes(title))

        fun withoutSameSongNotes(title: String): String {
            var t = title.trim()
            repeat(3) { t = t.replace(SAME_SONG, "") }
            return t
        }

        /** The cover on a track's public page, only if the page names the same song. The page does not name the artist, so a title inside another ("Home" in "Coming Home") proves nothing. */
        fun oEmbedCover(json: String, title: String): String? = runCatching {
            val o = JSONObject(json)
            val img = o.optString("thumbnail_url", "")
            val got = songKey(o.optString("title", "")); val want = songKey(title)
            img.takeIf { it.startsWith("https://") && got.isNotBlank() && got == want }
        }.getOrNull()
    }
}
