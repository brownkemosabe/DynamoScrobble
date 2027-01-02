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

/** Runs [job] once things have been quiet for [quietMs]. However many ask in the meantime, it runs once. */
internal class WhenQuiet(private val scope: CoroutineScope, private val quietMs: Long, private val job: () -> Unit) {
    private var askedAt = 0L
    private var waiting = false

    private fun now() = System.nanoTime() / 1_000_000L

    fun ask() {
        if (synchronized(this) { askedAt = now(); !waiting.also { waiting = true } }) scope.launch {
            while (true) {
                val left = synchronized(this@WhenQuiet) { (askedAt + quietMs - now()).also { if (it <= 0L) waiting = false } }
                if (left <= 0L) break
                delay(left)
            }
            runCatching { job() }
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
    data class Page(val artist: String, /** Blank for a photo of the artist. */ val album: String, /** [album] is the name of a single, not of an album. */ val single: Boolean = false)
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

    /** The sleeve of a single. */
    suspend fun single(artist: String, title: String) = pages.ask(Page(artist, title, single = true))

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
            val film = if (p.single) null else soundtrackOf(p.album)
            val list = when {
                p.album.isBlank() -> listOf(a, "$a (musician)", "$a (band)")
                p.single -> withoutSameSongNotes(p.album).let { listOf("$it ($a song)", "$it (song)", it) }
                film != null -> listOf("$film (soundtrack)", film, "$film (album)")
                else -> listOf(b, "$b (album)", "$b ($a album)")
            }
            return list.filter { it.isNotBlank() && it.length < 200 && !BAD.containsMatchIn(it) }
        }

        /** How players write a soundtrack: "(Music From The Soundtrack)", "[Original Motion Picture Soundtrack]", "- O.S.T.". Wikipedia writes "(soundtrack)". */
        private const val SOUNDTRACK_WORDS = "(?:soundtrack|motion picture|original score|o\\.s\\.t|ost\\b|(?:music|songs) (?:from|for) the (?:\\w+ ){0,3}(?:film|movie|series|picture))"
        /** Words that only lead up to "soundtrack". Any other word belongs to the film: "Star Wars: The Empire Strikes Back" is not "Star Wars". */
        private const val SOUNDTRACK_LEAD = "(?:(?:the|an?|original|official|music|songs|from|for|and|inspired|by|television|tv|series|film|movie|game)\\s+){0,8}"
        private val SOUNDTRACK_NOTE = Regex("(?:\\s*[(\\[][^()\\[\\]]*\\b$SOUNDTRACK_WORDS[^()\\[\\]]*[)\\]]|(?:\\s+[-\u2013\u2014]|:)\\s+$SOUNDTRACK_LEAD$SOUNDTRACK_WORDS[^()\\[\\]:]*|\\s+(?:o\\.s\\.t\\.?|ost|(?:original|official) (?:motion picture |television |film |game )?(?:soundtrack|score)))\\s*$", RegexOption.IGNORE_CASE)

        /** The film or show a soundtrack album belongs to, or null when the name does not say it is a soundtrack. */
        fun soundtrackOf(album: String): String? {
            if (album.length > 200) return null
            var name = album.trim()
            var said = false
            repeat(3) {
                val cut = name.replace(SOUNDTRACK_NOTE, "")
                if (cut != name) { said = true; name = cut } else name = name.replace(EDITION, "")
            }
            return name.trim().takeIf { said && it.isNotBlank() }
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
                if (src.startsWith("https://") && !NON_COVER_IMAGE.containsMatchIn(src)) {
                    Found(title, o.optString("description", ""), src, aliasesFor(title))
                } else null
            }
        }.getOrNull()

        private val NAME_TAG = Regex("\\s*\\([^)]*\\)$")
        private val NON_COVER_IMAGE = Regex("(?:no_image|no-image|ambox_|question_book|wiki_letter|placeholder|symbol_)", RegexOption.IGNORE_CASE)
        /** Wikipedia's own label, "(Sade album)". Any other bracket, "(Taylor's Version)", is part of the name. */
        private val ALBUM_TAG = Regex("\\s*\\([^)]*\\b(?:album|EP|soundtrack|mixtape|score|compilation)\\)$", RegexOption.IGNORE_CASE)
        private val ALBUM_BY = Regex("\\b(?:album|EP|soundtrack|mixtape|score|compilation|single|song)\\b.*? by (.+)$", RegexOption.IGNORE_CASE)
        private val RELEASE = Regex("\\b(?:album|EP|soundtrack|mixtape|score|compilation)\\b", RegexOption.IGNORE_CASE)
        private val SOUNDTRACK = Regex("\\b(?:soundtrack|score)\\b", RegexOption.IGNORE_CASE)
        /** "single album" is a Korean name for a short album. */
        private val SINGLE = Regex("\\b(?:single|song)\\b(?! album)", RegexOption.IGNORE_CASE)
        /** Only the performer counts: "song written by Irving Berlin" does not say whose sleeve is shown. */
        private val SINGLE_BY = Regex("\\b(?:single|song)(?: (?:recorded|performed|released))? by (.+)$", RegexOption.IGNORE_CASE)
        private val AFTER_PERFORMER = Regex("\\s+(?:(?:covered|originally|written|popularized|popularised|produced)\\b|from (?:the|their|his|her) ).*$", RegexOption.IGNORE_CASE)
        private val SONG_TAG = Regex("\\s*\\([^)]*\\b(?:song|single)\\)$", RegexOption.IGNORE_CASE)
        private val TOGETHER = Regex("\\s*(?:,|&|\\band\\b|\\bwith\\b)\\s*", RegexOption.IGNORE_CASE)
        private val MUSICAL = listOf("musician", "singer", "pianist", "saxophon", "guitarist", "drummer", "composer", "trumpet", "rapper", "vocalist",
            "producer", "bassist", "songwriter", "dj", "disc jockey", "violinist", "cellist", "orchestra", "ensemble", "flautist", "flutist", "organist", "percussionist", "harpist", "conductor", "music")
        private val COLLECTIVE = Regex("\\b(?:band|group|duo|trio)s?\\b")
        /** These are always musicians, with no other word about music: "South Korean boy band", "American girl group". */
        private val ACT = Regex("\\b(?:(?:boy|girl)[- ]?(?:band|group)|supergroup)s?\\b")
        private val MUSIC_CONTEXT = Regex("\\b(?:rock|pop|jazz|folk|blues|soul|funk|metal|punk|indie|electronic|ambient|hip[- ]hop|rap|country|reggae|r&b|classical|music|musical|vocal|instrumental|synth|disco|gospel|doo[- ]wop|new wave|ska|grunge|shoegaze|psych\\w*|prog\\w*|alt[- ]|experimental|afrobeat|qawwali|bluegrass|dub|techno|house|trance|lo[- ]?fi|soundtrack|score|choir|choral)\\b")

        /** True only when a Wikipedia short description names a musician or musical act (word-bounded, never an album or non-musical "band"/"group"). */
        fun isMusicianDescription(description: String): Boolean {
            val d = description.lowercase(Locale.US)
            if (d.isBlank() || ALBUM_BY.find(description) != null) return false
            if (ACT.containsMatchIn(d)) return true
            if (MUSICAL.any { Regex("\\b${Regex.escape(it)}").containsMatchIn(d) }) return true
            return COLLECTIVE.containsMatchIn(d) && MUSIC_CONTEXT.containsMatchIn(d)
        }

        fun pickPage(found: List<Found>, want: Page): String? {
            val artist = TrackNormalizer.normalizeArtist(want.artist)
            if (artist.isBlank()) return null
            if (want.album.isBlank()) return found.firstOrNull { f ->
                val names = listOf(f.title) + f.aliases
                names.any { TrackNormalizer.normalizeArtist(it.replace(NAME_TAG, "")) == artist } &&
                    isMusicianDescription(f.about)
            }?.image
            if (want.single) return pickSingle(found, want)
            val album = TrackNormalizer.normalizeTitle(want.album.replace(EDITION, ""))
            if (album.isBlank()) return null
            val film = soundtrackOf(want.album)?.let { TrackNormalizer.normalizeTitle(it) }.orEmpty()
            val credited = if (artist == "various" || artist == "va") "various artists" else artist
            return found.firstOrNull { f ->
                val release = RELEASE.find(f.about) ?: return@firstOrNull false
                // "1989 single by X from the album Y" is the page of a single.
                if ((SINGLE.find(f.about)?.range?.first ?: Int.MAX_VALUE) < release.range.first) return@firstOrNull false
                val by = TrackNormalizer.normalizeArtist(ALBUM_BY.find(f.about)?.groupValues?.get(1).orEmpty())
                val names = listOf(f.title) + f.aliases
                // Whole words, so "Can" is not "Candi Staton". Check canonical page and matched alias for re-recordings.
                // The film's name alone is enough only for a page that says it is a soundtrack.
                val isSoundtrack = film.isNotBlank() && (names + f.about).any { SOUNDTRACK.containsMatchIn(it) }
                val nameOk = names.any { n ->
                    val plain = TrackNormalizer.normalizeTitle(n.replace(ALBUM_TAG, ""))
                    (TrackNormalizer.normalizeTitle(n) == album || plain == album ||
                        (isSoundtrack && (plain == film || soundtrackOf(n)?.let { TrackNormalizer.normalizeTitle(it) } == film))) &&
                        rerecorded(n) == rerecorded(want.album)
                }
                nameOk && rerecorded(f.title) == rerecorded(want.album) &&
                    by.isNotBlank() && (" $credited " in " $by " || " $by " in " $credited ")
            }?.image
        }

        /** Only a page described as a single or song by this artist. A film, a hero or another singer's song of that name will not do. */
        private fun pickSingle(found: List<Found>, want: Page): String? {
            val title = TrackNormalizer.normalizeTitle(withoutSameSongNotes(want.album))
            if (title.isBlank()) return null
            fun acts(s: String) = (listOf(s) + s.split(TOGETHER)).map { TrackNormalizer.normalizeArtist(it) }.filter { it.isNotBlank() }
            return found.firstOrNull { f ->
                val by = SINGLE_BY.find(f.about)?.groupValues?.get(1)?.replace(AFTER_PERFORMER, "").orEmpty()
                val names = listOf(f.title) + f.aliases
                names.any {
                    (TrackNormalizer.normalizeTitle(it) == title || TrackNormalizer.normalizeTitle(it.replace(SONG_TAG, "")) == title) &&
                        rerecorded(it) == rerecorded(want.album)
                } && rerecorded(f.title) == rerecorded(want.album) &&
                    by.isNotBlank() && (TrackNormalizer.normalizeArtist(want.artist) in acts(by) || TrackNormalizer.normalizeArtist(by) in acts(want.artist))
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
