package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.random.Random

/*
 * WHERE TODAY'S PICKS COME FROM (read this before changing anything).
 *
 * From the user's own data (scrobbles and the artist tags stored on the phone):
 *   - genre and style weights (DailyTaste), recency-weighted, over the whole history. A day's target genre (and a style in it)
 *     is drawn from them by the date seed; about one day in five uses a neighbouring genre; never the same genre more than
 *     three days running; the 60-day no-repeat log applies;
 *   - the "known" side: the user's own artists and albums in the target genre or style, preferring ones not played lately,
 *     with the real play count or last-played month in the reason text;
 *   - the exclusions: played albums, hidden picks, the log.
 *
 * From the bundled list (canon_artists.json / canon_albums.json):
 *   - the "new" side: artists and albums in the target genre that are not in the user's history (gateway tier for small
 *     libraries, deep tier for large ones);
 *   - everything when there is no usable data (fewer than 50 tagged plays): the picks are then general.
 *
 * No specific artist or album of the user's steers the choice of what is new, and nothing is invented: a line that cannot
 * be backed by data is left out.
 */

/** One entry of the bundled artist list: facts only (name, genre, decade). [tier] is "gateway" (a first step in) or "deep" (for people who know the basics). */
data class CanonArtist(val name: String, val genre: String, val decade: String, val tier: String = Canon.GATEWAY)

/** One entry of the bundled album list: facts only. */
data class CanonAlbum(val artist: String, val title: String, val year: Int, val genre: String, val tier: String = Canon.GATEWAY)

/** A candidate artist taken from the user's own recommendations (genre may be blank). */
data class TasteArtist(val name: String, val genre: String)

/** A candidate album taken from the user's own recommendations. */
data class TasteAlbum(val artist: String, val title: String, val year: Int, val genre: String)

/** The artist of the day. [fromTaste] = chosen near the user's listening; [nearGenre] = the favourite genre it neighbours. */
data class DailyArtist(
    val name: String,
    val genre: String,
    val decade: String = "",
    val fromTaste: Boolean = false,
    val nearGenre: String = "",
    val startWith: String = "",
    val blurb: String = "",
    /** "known" = from the user's own history, "new" = not in it, "" = general list. [plays] and [lastPlayed] (epoch seconds) are real data for "known". */
    val mode: String = "",
    val plays: Int = 0,
    val lastPlayed: Long = 0L,
)

data class DailyAlbum(
    val artist: String,
    val title: String,
    val year: Int,
    val genre: String,
    val fromTaste: Boolean = false,
    val nearGenre: String = "",
    val blurb: String = "",
    val facts: String = "",
    /** "known" = from the user's own history, "new" = not in it, "" = general list. [lastPlayed] is epoch seconds (real data for "known"). */
    val mode: String = "",
    val plays: Int = 0,
    val lastPlayed: Long = 0L,
)

/** Both picks for one local calendar day. [enrichTries] counts attempts to fetch the descriptions. */
data class DailySelection(
    val dateKey: String,
    val artist: DailyArtist,
    val album: DailyAlbum,
    val enrichTries: Int = 0,
)

/** Everything the choice depends on. Built from local data only, so choosing never waits on the network. */
data class DailyContext(
    val dateKey: String,
    val installId: String,
    val scrobbleCount: Int,
    /** User's favourite genres, most played first, in the universal vocabulary. */
    val topGenres: List<String>,
    /** Normalised artist name to number of plays. */
    val artistPlays: Map<String, Int>,
    /** "normArtist|normTitle" of albums already scrobbled. */
    val playedAlbumKeys: Set<String>,
    /** TrackNormalizer.buildKey values the user hid. */
    val dismissedKeys: Set<String>,
    val recentArtistKeys: Set<String>,
    val recentAlbumKeys: Set<String>,
    val tasteArtists: List<TasteArtist> = emptyList(),
    val tasteAlbums: List<TasteAlbum> = emptyList(),
    /** Genre and style weights from the whole library. Empty on a cold start: the picks are then general. */
    val taste: DailyTasteProfile = DailyTasteProfile.EMPTY,
    /** The user's own artists and albums (genre known), for the "known" side. */
    val knownArtists: List<KnownArtist> = emptyList(),
    val knownAlbums: List<KnownAlbum> = emptyList(),
    /** A genre that was the artist (album) of the day on each of the last three days, or "". */
    val artistStreakGenre: String = "",
    val albumStreakGenre: String = "",
)

/** One of the user's own artists with a known genre; [styles] are lower-case stored tags. */
data class KnownArtist(val name: String, val genre: String, val styles: List<String>, val plays: Int, val lastPlayed: Long)

/** One of the user's own albums. */
data class KnownAlbum(val artist: String, val album: String, val genre: String, val styles: List<String>, val plays: Int, val lastPlayed: Long)

/** What was chosen on one day, kept for the genre-streak rule. */
data class DayMeta(val dateKey: String, val artistGenre: String, val albumGenre: String, val albumMode: String)

object Canon {
    const val GATEWAY = "gateway"
    const val DEEP = "deep"

    private fun tierOf(o: JSONObject): String = if (o.optString("tier").trim().equals(DEEP, ignoreCase = true)) DEEP else GATEWAY

    fun parseArtists(json: String): List<CanonArtist> = runCatching {
        val arr = JSONObject(json).getJSONArray("artists")
        (0 until arr.length()).map { arr.getJSONObject(it) }.mapNotNull { o ->
            val n = o.optString("name").trim()
            if (n.isBlank()) null else CanonArtist(n, o.optString("genre").trim(), o.optString("decade").trim(), tierOf(o))
        }
    }.getOrDefault(emptyList())

    fun parseAlbums(json: String): List<CanonAlbum> = runCatching {
        val arr = JSONObject(json).getJSONArray("albums")
        (0 until arr.length()).map { arr.getJSONObject(it) }.mapNotNull { o ->
            val a = o.optString("artist").trim()
            val t = o.optString("title").trim()
            if (a.isBlank() || t.isBlank()) null else CanonAlbum(a, t, o.optInt("year", 0), o.optString("genre").trim(), tierOf(o))
        }
    }.getOrDefault(emptyList())
}

object DailyPicker {
    const val TASTE_PERCENT = 70
    const val NO_REPEAT_DAYS = 60
    /** An artist played this often is not "new" any more: it keeps them out of Artist of the Day (albums are only ruled out once played). */
    const val FAMILIAR_PLAYS = 10

    /** Libraries smaller than this are shown gateway entries; larger ones get the deeper cuts. */
    const val SMALL_LIBRARY = 200
    const val MIN_SCROBBLES_FOR_TASTE = SMALL_LIBRARY

    const val STREAK_DAYS = 3
    /** Share of days whose target genre is a neighbour of the favourites, and the known/new split. */
    const val ADJACENT_PERCENT = 20
    const val KNOWN_PERCENT = 50
    /** A style inside the target genre is used on this share of days when styles are known. */
    const val STYLE_PERCENT = 60

    /** Maximum length of the description on a daily card: whole sentences only, or nothing. */
    const val CARD_BLURB_CHARS = 160
    const val PERSONNEL_CHARS = 110

    /** Stable 64-bit hash (FNV-1a) of the date, the install id and a salt. Same inputs, same number, on every device and run. */
    fun seedFor(dateKey: String, installId: String, salt: String = ""): Long {
        var h = -3750763034362895579L
        for (b in "$dateKey|$installId|$salt".toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toLong() and 0xff)
            h *= 1099511628211L
        }
        return h
    }

    /** True when the user has any taste signal: enough scrobbles, favourite genres, or recommendations to lean on. */
    fun hasTasteSignal(ctx: DailyContext): Boolean =
        ctx.scrobbleCount >= MIN_SCROBBLES_FOR_TASTE || ctx.topGenres.isNotEmpty() || ctx.tasteArtists.isNotEmpty()

    /** The 70/30 rule, decided by the seed: true = taste-adjacent, false = wildcard from the bundled list. */
    fun useTaste(ctx: DailyContext, salt: String): Boolean {
        if (!hasTasteSignal(ctx)) return false
        return Random(seedFor(ctx.dateKey, ctx.installId, "mode-$salt")).nextInt(100) < TASTE_PERCENT
    }

    fun artistKey(name: String) = TrackNormalizer.normalizeArtist(name)
    fun albumKey(artist: String, title: String) = "${TrackNormalizer.normalizeArtist(artist)}|${TrackNormalizer.normalizeTitle(title)}"

    /** "Bill Evans" and "Bill Evans Trio" are the same artist for this rule. */
    fun sameArtist(a: String, b: String): Boolean {
        val x = artistKey(a)
        val y = artistKey(b)
        if (x.isBlank() || y.isBlank()) return false
        if (x == y) return true
        return (x.length >= 4 && y.startsWith("$x ")) || (y.length >= 4 && x.startsWith("$y "))
    }

    private fun nearGenreOf(genre: String, top: List<String>): String =
        top.take(3).firstOrNull { genre in (GenreVocab.ADJACENT[it] ?: emptyList()) }.orEmpty()

    /** Relaxation levels: 0 = every exclusion, 1 = allow recent repeats, 2 = also allow familiar artists, 3 = only hidden items stay out. */
    private const val LAST_LEVEL = 3

    private fun artistOk(name: String, ctx: DailyContext, level: Int): Boolean {
        val k = artistKey(name)
        if (k.isBlank()) return false
        if (TrackNormalizer.buildKey(name, name) in ctx.dismissedKeys) return false
        if (level < 2 && (ctx.artistPlays[k] ?: 0) >= FAMILIAR_PLAYS) return false
        if (level < 1 && k in ctx.recentArtistKeys) return false
        return true
    }

    /** Only an album already played (artist and title) is ruled out; knowing the artist is no reason to skip a record you never heard. */
    private fun albumOk(artist: String, title: String, ctx: DailyContext, level: Int): Boolean {
        val ak = artistKey(artist)
        if (ak.isBlank() || title.isBlank()) return false
        if (TrackNormalizer.buildKey(artist, title) in ctx.dismissedKeys) return false
        if (albumKey(artist, title) in ctx.playedAlbumKeys) return false
        if (level < 1 && albumKey(artist, title) in ctx.recentAlbumKeys) return false
        return true
    }

    /** Small libraries start with gateway entries, larger ones with deep cuts; the other tier is the last resort. */
    private fun tierPhases(ctx: DailyContext): List<String?> =
        if (ctx.scrobbleCount < SMALL_LIBRARY) listOf(Canon.GATEWAY, null) else listOf(Canon.DEEP, null)

    private fun <T> choose(pool: List<T>, rng: Random, nameOf: (T) -> String): T? =
        if (pool.isEmpty()) null else pool.sortedBy { nameOf(it).lowercase() }[rng.nextInt(pool.size)]

    private fun genreBlocked(genre: String, streak: String, level: Int): Boolean =
        level < 1 && genre.isNotBlank() && streak.isNotBlank() && genre.equals(streak, ignoreCase = true)

    /** The day's target: a genre, and a style within it when styles are known. Pure; same inputs, same target. */
    data class Target(val genre: String, val style: String = "")

    private fun <T> weightedChoice(items: List<Pair<T, Long>>, rng: Random): T? {
        if (items.isEmpty()) return null
        val total = items.sumOf { it.second.coerceAtLeast(1L) }
        var r = (rng.nextDouble() * total).toLong()
        for ((t, w) in items) { r -= w.coerceAtLeast(1L); if (r < 0) return t }
        return items.last().first
    }

    fun targetFor(ctx: DailyContext, salt: String, streak: String): Target? {
        val t = ctx.taste
        if (t.isEmpty) return null
        val rng = Random(seedFor(ctx.dateKey, ctx.installId, "target-$salt"))
        val weights = t.topGenres.map { it to (t.genreWeights[it] ?: 1L) }
        val allowed = weights.filter { !it.first.equals(streak, ignoreCase = true) }.ifEmpty { weights }
        val adjacent = GenreVocab.adjacentTo(t.topGenres).filter { !it.equals(streak, ignoreCase = true) }
        val genre = if (rng.nextInt(100) < ADJACENT_PERCENT && adjacent.isNotEmpty()) adjacent[rng.nextInt(adjacent.size)]
        else weightedChoice(allowed, rng) ?: return null
        val styles = t.stylesOf(genre)
        val style = if (styles.isNotEmpty() && rng.nextInt(100) < STYLE_PERCENT) weightedChoice(styles.map { it to (t.styleWeights[it] ?: 1L) }, rng).orEmpty() else ""
        return Target(genre, style)
    }

    /** The target first, then the user's other genres by weight, then neighbours: tried before any repeat is allowed. */
    private fun fallbackTargets(ctx: DailyContext, first: Target, streak: String): List<Target> {
        val others = (ctx.taste.topGenres + GenreVocab.adjacentTo(ctx.taste.topGenres))
            .filter { !it.equals(first.genre, true) && !it.equals(streak, true) }.distinct().map { Target(it) }
        return listOf(first) + others
    }

    private fun isKnownDay(ctx: DailyContext, salt: String) =
        Random(seedFor(ctx.dateKey, ctx.installId, "mode-$salt")).nextInt(100) < KNOWN_PERCENT

    /** Known artists in the target, a style match first when the target has a style; oldest last-played first. */
    private fun pickKnownArtist(ctx: DailyContext, target: Target, rng: Random, level: Int): DailyArtist? {
        val inGenre = ctx.knownArtists.filter { it.genre == target.genre && artistKnownOk(it.name, ctx, level) }
        val styled = if (target.style.isBlank()) emptyList() else inGenre.filter { target.style in it.styles }
        val pool = styled.ifEmpty { inGenre }
        if (pool.isEmpty()) return null
        val oldest = pool.sortedWith(compareBy<KnownArtist> { it.lastPlayed }.thenBy { it.name.lowercase() }).take(5)
        val k = oldest[rng.nextInt(oldest.size)]
        return DailyArtist(k.name, k.genre, fromTaste = true, mode = "known", plays = k.plays, lastPlayed = k.lastPlayed)
    }

    private fun artistKnownOk(name: String, ctx: DailyContext, level: Int): Boolean {
        val k = artistKey(name)
        if (k.isBlank() || TrackNormalizer.buildKey(name, name) in ctx.dismissedKeys) return false
        return level >= 1 || k !in ctx.recentArtistKeys
    }

    private fun pickNewArtist(ctx: DailyContext, canon: List<CanonArtist>, target: Target, rng: Random, level: Int): DailyArtist? {
        for (tier in tierPhases(ctx)) {
            val pool = canon.filter {
                (tier == null || it.tier == tier) && it.genre == target.genre && artistOk(it.name, ctx, level) &&
                    (level >= 2 || (ctx.artistPlays[artistKey(it.name)] ?: 0) == 0)
            }
            choose(pool, rng) { it.name }?.let { return DailyArtist(it.name, it.genre, it.decade, fromTaste = true, mode = "new") }
        }
        return null
    }

    fun pickArtist(ctx: DailyContext, canon: List<CanonArtist>): DailyArtist {
        val target = targetFor(ctx, "artist", ctx.artistStreakGenre)
        if (target != null) {
            val rng = Random(seedFor(ctx.dateKey, ctx.installId, "artist"))
            val knownFirst = isKnownDay(ctx, "artist")
            val targets = fallbackTargets(ctx, target, ctx.artistStreakGenre)
            for (level in 0..LAST_LEVEL) {
                val order = if (knownFirst) listOf(true, false) else listOf(false, true)
                for (t in targets) for (known in order) {
                    (if (known) pickKnownArtist(ctx, t, rng, level) else pickNewArtist(ctx, canon, t, rng, level))?.let { return it }
                }
            }
        }
        return legacyArtist(ctx, canon)
    }

    private fun legacyArtist(ctx: DailyContext, canon: List<CanonArtist>): DailyArtist {
        val taste = useTaste(ctx, "artist")
        val rng = Random(seedFor(ctx.dateKey, ctx.installId, "artist"))
        val adjacent = GenreVocab.adjacentTo(ctx.topGenres).toSet()
        val streak = ctx.artistStreakGenre
        for (level in 0..LAST_LEVEL) {
            if (taste) {
                val fromRecs = ctx.tasteArtists.filter { artistOk(it.name, ctx, level) && !genreBlocked(it.genre, streak, level) }
                for (tier in tierPhases(ctx)) {
                    val fromCanon = canon.filter { (tier == null || it.tier == tier) && it.genre in adjacent && artistOk(it.name, ctx, level) && !genreBlocked(it.genre, streak, level) }
                    val useRecs = fromRecs.isNotEmpty() && (fromCanon.isEmpty() || rng.nextBoolean())
                    if (useRecs) {
                        val t = choose(fromRecs, rng) { it.name }!!
                        val c = canon.firstOrNull { artistKey(it.name) == artistKey(t.name) }
                        return DailyArtist(c?.name ?: t.name, t.genre.ifBlank { c?.genre.orEmpty() }, c?.decade.orEmpty(), fromTaste = true)
                    }
                    choose(fromCanon, rng) { it.name }?.let {
                        return DailyArtist(it.name, it.genre, it.decade, fromTaste = true, nearGenre = nearGenreOf(it.genre, ctx.topGenres))
                    }
                }
            }
            for (tier in tierPhases(ctx)) {
                choose(canon.filter { (tier == null || it.tier == tier) && artistOk(it.name, ctx, level) && !genreBlocked(it.genre, streak, level) }, rng) { it.name }?.let {
                    return DailyArtist(it.name, it.genre, it.decade)
                }
            }
        }
        val c = canon.firstOrNull() ?: CanonArtist("Miles Davis", "Jazz", "1950s")
        return DailyArtist(c.name, c.genre, c.decade)
    }

    private fun pickKnownAlbum(ctx: DailyContext, target: Target, aotd: String, rng: Random, level: Int): DailyAlbum? {
        val inGenre = ctx.knownAlbums.filter {
            it.genre == target.genre && it.lastPlayed > 0 && !sameArtist(it.artist, aotd) &&
                TrackNormalizer.buildKey(it.artist, it.album) !in ctx.dismissedKeys &&
                (level >= 1 || albumKey(it.artist, it.album) !in ctx.recentAlbumKeys)
        }
        val styled = if (target.style.isBlank()) emptyList() else inGenre.filter { target.style in it.styles }
        val pool = styled.ifEmpty { inGenre }
        if (pool.isEmpty()) return null
        val oldest = pool.sortedWith(compareBy<KnownAlbum> { it.lastPlayed }.thenBy { it.album.lowercase() }).take(5)
        val k = oldest[rng.nextInt(oldest.size)]
        return DailyAlbum(k.artist, k.album, 0, k.genre, fromTaste = true, mode = "known", plays = k.plays, lastPlayed = k.lastPlayed)
    }

    private fun pickNewAlbum(ctx: DailyContext, canon: List<CanonAlbum>, target: Target, aotd: String, rng: Random, level: Int): DailyAlbum? {
        for (tier in tierPhases(ctx)) {
            val pool = canon.filter {
                (tier == null || it.tier == tier) && it.genre == target.genre && !sameArtist(it.artist, aotd) && albumOk(it.artist, it.title, ctx, level)
            }
            choose(pool, rng) { it.artist + it.title }?.let { return DailyAlbum(it.artist, it.title, it.year, it.genre, fromTaste = true, mode = "new") }
        }
        return null
    }

    fun pickAlbum(ctx: DailyContext, canon: List<CanonAlbum>, artistOfTheDay: String): DailyAlbum {
        val target = targetFor(ctx, "album", ctx.albumStreakGenre)
        if (target != null) {
            val rng = Random(seedFor(ctx.dateKey, ctx.installId, "album"))
            val knownFirst = isKnownDay(ctx, "album")
            val targets = fallbackTargets(ctx, target, ctx.albumStreakGenre)
            for (level in 0..LAST_LEVEL) {
                val order = if (knownFirst) listOf(true, false) else listOf(false, true)
                for (t in targets) for (known in order) {
                    (if (known) pickKnownAlbum(ctx, t, artistOfTheDay, rng, level) else pickNewAlbum(ctx, canon, t, artistOfTheDay, rng, level))?.let { return it }
                }
            }
        }
        return legacyAlbum(ctx, canon, artistOfTheDay, forceWild = false)
    }

    private fun legacyAlbum(ctx: DailyContext, canon: List<CanonAlbum>, artistOfTheDay: String, forceWild: Boolean): DailyAlbum {
        val taste = !forceWild && useTaste(ctx, "album")
        val rng = Random(seedFor(ctx.dateKey, ctx.installId, "album"))
        val adjacent = GenreVocab.adjacentTo(ctx.topGenres).toSet()
        fun ok(artist: String, title: String, level: Int) =
            !sameArtist(artist, artistOfTheDay) && albumOk(artist, title, ctx, level)
        fun okG(artist: String, title: String, genre: String, level: Int) =
            ok(artist, title, level) && !genreBlocked(genre, ctx.albumStreakGenre, level)
        for (level in 0..LAST_LEVEL) {
            if (taste) {
                val fromRecs = ctx.tasteAlbums.filter { okG(it.artist, it.title, it.genre, level) }
                for (tier in tierPhases(ctx)) {
                    val fromCanon = canon.filter { (tier == null || it.tier == tier) && it.genre in adjacent && okG(it.artist, it.title, it.genre, level) }
                    val useRecs = fromRecs.isNotEmpty() && (fromCanon.isEmpty() || rng.nextBoolean())
                    if (useRecs) {
                        val t = choose(fromRecs, rng) { it.artist + it.title }!!
                        return DailyAlbum(t.artist, t.title, t.year, t.genre, fromTaste = true, nearGenre = nearGenreOf(t.genre, ctx.topGenres))
                    }
                    choose(fromCanon, rng) { it.artist + it.title }?.let {
                        return DailyAlbum(it.artist, it.title, it.year, it.genre, fromTaste = true, nearGenre = nearGenreOf(it.genre, ctx.topGenres))
                    }
                }
            }
            for (tier in tierPhases(ctx)) {
                choose(canon.filter { (tier == null || it.tier == tier) && okG(it.artist, it.title, it.genre, level) }, rng) { it.artist + it.title }?.let {
                    return DailyAlbum(it.artist, it.title, it.year, it.genre)
                }
            }
        }
        val c = canon.firstOrNull { !sameArtist(it.artist, artistOfTheDay) }
            ?: listOf(CanonAlbum("Miles Davis", "Kind of Blue", 1959, "Jazz"), CanonAlbum("John Coltrane", "A Love Supreme", 1965, "Jazz"))
                .first { !sameArtist(it.artist, artistOfTheDay) }
        return DailyAlbum(c.artist, c.title, c.year, c.genre)
    }

    /** Both picks for the day. Never empty: with no bundled list it falls back to one well-known pair. */
    fun select(ctx: DailyContext, artists: List<CanonArtist>, albums: List<CanonAlbum>): DailySelection {
        val a = pickArtist(ctx, artists)
        // "Start with": a bundled album by the same artist, when there is one (a fact from the list, not a claim).
        val start = albums.filter { sameArtist(it.artist, a.name) }
            .sortedWith(compareBy<CanonAlbum>({ it.tier != Canon.GATEWAY }, { it.year })).firstOrNull()?.title.orEmpty()
        val al = pickAlbum(ctx, albums, a.name)
        return DailySelection(ctx.dateKey, a.copy(startWith = start), al)
    }

    // ---- Plain-English reasons (source-free). The sheet already says "Why this pick:", so no prefix here. ----

    private fun times(n: Int) = if (n == 1) "1 time" else "$n times"

    private val MONTHS = arrayOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")

    /** "March" for this year, "March 2024" otherwise; blank when there is no real date. */
    fun monthOf(epochSec: Long, todayKey: String, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String {
        if (epochSec <= 0L) return ""
        val d = java.time.Instant.ofEpochSecond(epochSec).atZone(zone).toLocalDate()
        val year = runCatching { LocalDate.parse(todayKey).year }.getOrDefault(d.year)
        return MONTHS[d.monthValue - 1] + if (d.year != year) " ${d.year}" else ""
    }

    fun artistReason(a: DailyArtist): String = when {
        a.mode == "known" && a.plays > 0 -> "You've played them ${times(a.plays)}. A good day to revisit."
        a.mode == "new" && a.genre.isNotBlank() -> "New to you: ${a.genre}"
        a.fromTaste && a.nearGenre.isNotBlank() -> "Close to the ${a.nearGenre} you play"
        a.fromTaste -> "Close to the music you already play"
        a.genre.isNotBlank() -> "A cornerstone of ${a.genre} you may not have reached yet"
        else -> ""
    }

    fun albumReason(a: DailyAlbum, todayKey: String = LocalDate.now().toString()): String {
        val month = if (a.mode == "known") monthOf(a.lastPlayed, todayKey) else ""
        return when {
            month.isNotBlank() -> "Revisit: you last played this in $month"
            a.mode == "new" && a.genre.isNotBlank() -> "New to you: ${a.genre}"
            a.fromTaste && a.nearGenre.isNotBlank() -> "Close to the ${a.nearGenre} you play"
            a.fromTaste -> "Close to the music you already play"
            a.genre.isNotBlank() -> "A landmark ${a.genre} album you may not have heard"
            else -> ""
        }
    }

    /**
     * The description on a daily card: whole sentences within [CARD_BLURB_CHARS], or nothing. If the first sentence does not
     * fit, no text is shown (never half a sentence, never filler). The sheet shows the full description.
     */
    private val CLAUSE = Regex(",? (?:and |first |originally )?(?:released|recorded|issued|produced|featuring|which|known for|best known)\\b")

    fun cardBlurb(text: String): String {
        val c = TextFix.completeSentences(text, CARD_BLURB_CHARS)
        if (c.isNotBlank() && c.length <= CARD_BLURB_CHARS) return c
        // "X is the third album by Y, released in 1975 on ..." is already a whole sentence at the comma.
        val cut = CLAUSE.findAll(text).lastOrNull { it.range.first in 30 until CARD_BLURB_CHARS } ?: return ""
        val head = text.substring(0, cut.range.first)
        return if (Regex(" (?:is|was|are|were) ").containsMatchIn(head) && !Regex("[.!?] ").containsMatchIn(head) && head.count { it == '(' } == head.count { it == ')' }) "$head." else ""
    }

    /** Up to three musicians, whole names only: "With Herbie Hancock (piano), Harvey Mason (drums)." Producers only when no player is known. */
    fun personnelLine(facts: String, maxChars: Int = PERSONNEL_CHARS): String {
        val all = facts.split('\n').firstOrNull { it.trim().startsWith("Personnel:", true) }?.substringAfter(':')?.trim()?.trimEnd('.').orEmpty()
            .split(Regex("(?<=\\)),\\s*")).map { it.trim() }.filter { it.isNotBlank() }
        val players = all.filter { AlbumCredits.isPlayer(it.substringAfterLast('(', "").trimEnd(')')) }
        var text = ""
        for (p in players.ifEmpty { all }.take(3)) {
            val next = if (text.isBlank()) "With $p" else "$text, $p"
            if (next.length + 1 > maxChars) break
            text = next
        }
        return if (text.isBlank()) "" else "$text."
    }

    /**
     * The Album of the Day introduction: what the record is, then who plays on it. Without an article the first line comes from
     * the recording note or the label. Every word is a stored fact; with none, nothing is shown.
     */
    fun albumCardText(blurb: String, facts: String): String {
        val lines = facts.split('\n').map { it.trim() }.filter { it.isNotBlank() }
        fun field(prefix: String) = lines.firstOrNull { it.startsWith(prefix, true) }?.substringAfter(':')?.trim()?.trimEnd('.').orEmpty()
        val intro = cardBlurb(blurb).ifBlank {
            val recorded = field("Notes:").takeIf { it.length in 1..CARD_BLURB_CHARS - 1 && it.contains("record", true) }?.let { "$it." }.orEmpty()
            val label = field("Label:").takeIf { it.isNotBlank() }?.let { "Released on $it." }.orEmpty()
            listOf(recorded, label).filter { it.isNotBlank() }.joinToString(" ").takeIf { it.length <= CARD_BLURB_CHARS } ?: recorded.ifBlank { label }
        }
        return listOf(intro, personnelLine(facts)).filter { it.isNotBlank() }.joinToString("\n")
    }

    // ---- 60-day no-repeat log ----

    data class LogEntry(val dateKey: String, val kind: String, val key: String)

    fun appendLog(log: List<LogEntry>, sel: DailySelection, todayKey: String): List<LogEntry> {
        val kept = pruneLog(log, todayKey).filterNot { it.dateKey == sel.dateKey }
        return kept + LogEntry(sel.dateKey, "artist", artistKey(sel.artist.name)) +
            LogEntry(sel.dateKey, "album", albumKey(sel.album.artist, sel.album.title))
    }

    /** Entries from the last [NO_REPEAT_DAYS] days before today (today's own entry is not a "recent" exclusion). */
    fun recentKeys(log: List<LogEntry>, todayKey: String, kind: String): Set<String> =
        pruneLog(log, todayKey).filter { it.kind == kind && it.dateKey != todayKey }.map { it.key }.toSet()

    fun pruneLog(log: List<LogEntry>, todayKey: String): List<LogEntry> {
        val today = parseDay(todayKey) ?: return log
        return log.filter { e ->
            val d = parseDay(e.dateKey) ?: return@filter false
            ChronoUnit.DAYS.between(d, today) in 0 until NO_REPEAT_DAYS.toLong() + 1
        }
    }

    // ---- Genre streak and wildcard memory (kept apart from the 60-day log) ----

    fun appendMeta(meta: List<DayMeta>, sel: DailySelection, todayKey: String): List<DayMeta> {
        val today = parseDay(todayKey)
        val kept = meta.filter { m ->
            val d = parseDay(m.dateKey)
            m.dateKey != sel.dateKey && d != null && (today == null || ChronoUnit.DAYS.between(d, today) in 0..NO_REPEAT_DAYS.toLong())
        }
        return kept + DayMeta(sel.dateKey, sel.artist.genre, sel.album.genre, sel.album.mode)
    }

    /** The genre when each of the [STREAK_DAYS] days before today chose it, else "". Missing days break the streak. */
    fun streakGenre(meta: List<DayMeta>, todayKey: String, of: (DayMeta) -> String): String {
        val today = parseDay(todayKey) ?: return ""
        val byDate = meta.associateBy { it.dateKey }
        val genres = (1..STREAK_DAYS).map { n -> byDate[today.minusDays(n.toLong()).toString()]?.let(of).orEmpty() }
        return if (genres.all { it.isNotBlank() && it.equals(genres[0], ignoreCase = true) }) genres[0] else ""
    }

    fun encodeMeta(meta: List<DayMeta>): String {
        val arr = JSONArray()
        meta.forEach { arr.put(JSONObject().put("d", it.dateKey).put("ag", it.artistGenre).put("bg", it.albumGenre).put("m", it.albumMode)) }
        return arr.toString()
    }

    fun decodeMeta(json: String?): List<DayMeta> = runCatching {
        val arr = JSONArray(json ?: "[]")
        (0 until arr.length()).map { arr.getJSONObject(it) }.map { DayMeta(it.optString("d"), it.optString("ag"), it.optString("bg"), it.optString("m")) }
    }.getOrDefault(emptyList())

    private fun parseDay(key: String): LocalDate? = runCatching { LocalDate.parse(key) }.getOrNull()

    fun encodeLog(log: List<LogEntry>): String {
        val arr = JSONArray()
        log.forEach { arr.put(JSONObject().put("d", it.dateKey).put("k", it.kind).put("key", it.key)) }
        return arr.toString()
    }

    fun decodeLog(json: String?): List<LogEntry> = runCatching {
        val arr = JSONArray(json ?: "[]")
        (0 until arr.length()).map { arr.getJSONObject(it) }.map { LogEntry(it.optString("d"), it.optString("k"), it.optString("key")) }
    }.getOrDefault(emptyList())

    // ---- Stored selection ----

    fun encode(sel: DailySelection): String {
        val a = sel.artist
        val b = sel.album
        return JSONObject()
            .put("date", sel.dateKey)
            .put("tries", sel.enrichTries)
            .put("artist", JSONObject().put("n", a.name).put("g", a.genre).put("dec", a.decade).put("t", a.fromTaste)
                .put("near", a.nearGenre).put("sw", a.startWith).put("bl", a.blurb)
                .put("m", a.mode).put("p", a.plays).put("lp", a.lastPlayed))
            .put("album", JSONObject().put("a", b.artist).put("t", b.title).put("y", b.year).put("g", b.genre)
                .put("ft", b.fromTaste).put("near", b.nearGenre).put("bl", b.blurb).put("f", b.facts)
                .put("m", b.mode).put("p", b.plays).put("lp", b.lastPlayed))
            .toString()
    }

    fun decode(json: String?): DailySelection? = runCatching {
        val o = JSONObject(json ?: return null)
        val a = o.getJSONObject("artist")
        val b = o.getJSONObject("album")
        DailySelection(
            dateKey = o.getString("date"),
            enrichTries = o.optInt("tries", 0),
            artist = DailyArtist(a.getString("n"), a.optString("g"), a.optString("dec"), a.optBoolean("t"), a.optString("near"), a.optString("sw"), a.optString("bl"),
                a.optString("m"), a.optInt("p"), a.optLong("lp")),
            album = DailyAlbum(b.getString("a"), b.getString("t"), b.optInt("y"), b.optString("g"), b.optBoolean("ft"), b.optString("near"), b.optString("bl"), b.optString("f"),
                b.optString("m"), b.optInt("p"), b.optLong("lp")),
        )
    }.getOrNull()
}
