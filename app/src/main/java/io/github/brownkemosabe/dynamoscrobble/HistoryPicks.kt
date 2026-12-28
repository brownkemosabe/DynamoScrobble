package io.github.brownkemosabe.dynamoscrobble


/**
 * "Released on this day": albums from the user's own listening history whose release date (from cover lookups, YYYY-MM-DD)
 * falls on today's month and day. Pure functions so they can be tested without a database.
 */
object PersonalReleases {
    data class Hit(val artist: String, val album: String, val releaseDate: String, val genre: String, val yearsAgo: Int, val plays: Int)

    private val MONTHS = arrayOf(
        "January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November", "December",
    )

    /**
     * [played] is (artist, album, plays) from the user's history. [releasesOn] maps an artwork cache key to (release date, genre).
     * Most-played artists come first. Dates that are not a full YYYY-MM-DD, or are not in the past, are ignored.
     */
    fun match(
        played: List<Triple<String, String, Int>>,
        releasesOn: Map<String, Pair<String, String>>,
        keyOf: (String, String) -> String,
        curYear: Int,
        limit: Int = 2,
    ): List<Hit> {
        if (releasesOn.isEmpty()) return emptyList()
        val seen = HashSet<String>()
        val hits = mutableListOf<Hit>()
        for ((artist, album, plays) in played) {
            if (artist.isBlank() || album.isBlank()) continue
            val rel = releasesOn[keyOf(artist, album)] ?: continue
            val date = rel.first
            if (!Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(date)) continue
            val year = date.take(4).toInt()
            if (year < 1900 || year >= curYear) continue
            if (!seen.add(keyOf(artist, album))) continue
            hits.add(Hit(artist, album, date, GenreVocab.fromTag(rel.second), curYear - year, plays))
        }
        return hits.sortedByDescending { it.plays }.take(limit)
    }

    fun toEvent(hit: Hit, mmDd: String, nowSec: Long): MusicHistoryEvent {
        val year = hit.releaseDate.take(4)
        val month = hit.releaseDate.substring(5, 7).toInt().coerceIn(1, 12)
        val day = hit.releaseDate.substring(8, 10).toInt()
        val ago = PickText.yearsAgoText(hit.yearsAgo)
        return MusicHistoryEvent(
            eventDate = mmDd,
            cacheKey = "me_release_${hit.releaseDate}|${hit.artist.take(24)}|${hit.album.take(24)}",
            title = hit.album,
            subtitle = "$year • Released $ago: ${hit.album} by ${hit.artist} came out on $day ${MONTHS[month - 1]} $year (in your history)",
            entityType = "history",
            artist = hit.artist,
            album = hit.album,
            year = year.toInt(),
            imageUrl = "",
            sourceLabel = "$year • Released $ago",
            updatedAt = nowSec,
            genre = hit.genre,
        )
    }

    /** True for the entries this object builds. */
    fun isPersonal(ev: MusicHistoryEvent): Boolean = ev.cacheKey.startsWith("me_release_")
}

/** Kind of a Today in Music History entry, read from its cache key ("wiki6_births_1903|Ray Noble"). */
object HistoryKinds {
    /** Added to the key of a birthday or memorial of one of the user's own top-100 artists: it is not capped as "a person". */
    const val MINE_SUFFIX = "|mine"
    fun isMine(cacheKey: String): Boolean = cacheKey.endsWith(MINE_SUFFIX)
    fun isPerson(cacheKey: String): Boolean =
        (cacheKey.startsWith(CURRENT_PREFIX + "births_") || cacheKey.startsWith(CURRENT_PREFIX + "deaths_")) && !isMine(cacheKey)
    /** Prefix of entries built by the current rules. Anything cached under another prefix is rebuilt, never shown. */
    /**
     * Bump this number whenever the relevance rules in MusicRelevance change. Saved entries built by older rules then fail
     * [isCurrent], are rebuilt and never shown (v0.439: entries saved by the old filter stayed on screen after the fix).
     */
    const val CURRENT_PREFIX = "wiki9_"
    /**
     * Name used to look up a cover. Events from the music day list carry no artist of their own (the title stands in), so guessing a cover
     * from it can show the wrong record. Without a real image or a person, the card keeps its plain placeholder.
     */
    fun coverArtist(pick: DiscoveryPick): String =
        if (pick.entityType == "history" && pick.imageUrl.isBlank() && pick.kind != "Birthday" && pick.kind != "Death") "" else pick.artist

    /** A person's page title without its disambiguation ("JoJo (singer)" becomes "JoJo"), so tag and genre lookups find them. */
    fun personName(title: String): String = title.replace(Regex("\\s*\\([^)]*\\)\\s*$"), "").trim()

    /** Entries from the music-only day source (onthisday.com/music). Bump the number when its parsing rules change. */
    const val OTD_PREFIX = "otd3_"
    fun isCurrent(cacheKey: String): Boolean = cacheKey.startsWith(CURRENT_PREFIX) || cacheKey.startsWith(OTD_PREFIX)

    /** Page that an entry came from, so a card can open its source: the day page for music-site entries, the article for Wikipedia. */
    fun sourceUrl(cacheKey: String, eventDate: String, title: String): String = when {
        cacheKey.startsWith(OTD_PREFIX) -> eventDate.split("-").let { p ->
            val mm = p.getOrNull(0)?.toIntOrNull(); val dd = p.getOrNull(1)?.toIntOrNull()
            if (mm != null && dd != null) OnThisDayMusic.url(mm, dd) else ""
        }
        cacheKey.startsWith(CURRENT_PREFIX) && title.isNotBlank() -> "https://en.wikipedia.org/wiki/" + java.net.URLEncoder.encode(title.trim().replace(' ', '_'), "UTF-8").replace("+", "_")
        else -> ""
    }

    /** Plain-English type of an entry, from its source label ("1956 \u2022 Birthday", "1967 \u2022 Released 59 years ago"). Never blank. */
    fun typeLabel(sourceLabel: String): String {
        val part = sourceLabel.substringAfter("\u2022", sourceLabel).trim()
        return when {
            part.startsWith("Birthday", true) -> "Birthday"
            part.startsWith("Memorial", true) -> "Death"
            part.startsWith("Released", true) -> "Anniversary"
            part.startsWith("Premiere", true) -> "Premiere"
            part.startsWith("Live Concert", true) -> "Concert"
            else -> "Event"
        }
    }

    fun bucket(cacheKey: String): String = when {
        isMine(cacheKey) -> "mine"
        cacheKey.startsWith(CURRENT_PREFIX + "births_") -> "births"
        cacheKey.startsWith(CURRENT_PREFIX + "deaths_") -> "deaths"
        cacheKey.startsWith(CURRENT_PREFIX + "selected_") -> "selected"
        cacheKey.startsWith(CURRENT_PREFIX + "events_") || cacheKey.startsWith(OTD_PREFIX + "events_") -> "events"
        cacheKey.startsWith("me_release_") -> "personal"
        else -> "other"
    }
}

/** Final mix for the lane: personal releases first, then the date feed, people capped. */
fun mixTodayHistory(events: List<MusicHistoryEvent>, limit: Int = 12, maxPeople: Int = 5): List<MusicHistoryEvent> =
    HistoryMix.select(
        ranked = events,
        isPerson = { HistoryKinds.isPerson(it.cacheKey) },
        bucketOf = { HistoryKinds.bucket(it.cacheKey) },
        limit = limit,
        maxPeople = maxPeople,
        maxPerBucket = 6,
    )

fun MusicHistoryEvent.toPick(): DiscoveryPick = DiscoveryPick(
    artist = artist,
    title = title,
    album = album.ifBlank { title },
    lane = "Today History",
    reason = subtitle,
    entityType = "history",
    imageUrl = imageUrl,
    year = if (year > 0) year.toString() else "",
    genres = if (genre.isNotBlank()) listOf(genre) else emptyList(),
    editorialDetail = subtitle,
    eventDate = eventDate,
    kind = HistoryKinds.typeLabel(sourceLabel),
    sourceUrl = HistoryKinds.sourceUrl(cacheKey, eventDate, title),
)



/**
 * Music-only "on this day" entries from onthisday.com/music (events by day). Every entry is about music by construction, so there is no
 * relevance guesswork. The page is public HTML with one list item per entry: a year, the text and sometimes a source link.
 */
object OnThisDayMusic {
    private val MONTHS = listOf("january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december")
    private val ITEM = Regex("<li[^>]*class=\"event[^\"]*\"[^>]*>(.*?)</li>", RegexOption.DOT_MATCHES_ALL)
    private val YEAR = Regex("<a[^>]*class=\"date\"[^>]*>\\s*(\\d{3,4})\\s*</a>")
    private val REF = Regex("<a[^>]*href=\"(https?://[^\"]+)\"[^>]*class=\"ref\"[^>]*>.*?</a>", RegexOption.DOT_MATCHES_ALL)
    private val QUOTED = Regex("\"([^\"]{2,60})\"")

    fun url(mm: Int, dd: Int): String = "https://www.onthisday.com/music/events/${MONTHS[(mm - 1).coerceIn(0, 11)]}/$dd"

    private fun decode(s: String): String = s.replace("&quot;", "\"").replace("&#039;", "'").replace("&amp;", "&")
        .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&#8217;", "\u2019")

    private val THEATER_NOISE = Regex("\\b(broadway|theat(?:er|re)|musical|closes|closed|opens|opened|opera house|curtain|stage production|revival)\\b", RegexOption.IGNORE_CASE)

    private fun label(text: String, yearsAgo: Int): String = when {
        Regex("\\b(releases?|released|album|lp|single|ep)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) && yearsAgo > 0 -> "Released ${PickText.yearsAgoText(yearsAgo)}"
        Regex("\\b(concert|performs?|performed|festival|tour|gig)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "Live Concert"
        else -> ""
    }

    /**
     * Concerts and album/single releases only, newest first. Generic trivia, awards and stage openings/closings are dropped
     * so every card represents a real music release or performance.
     */
    fun parse(html: String, mm: Int, dd: Int, curYear: Int, nowSec: Long, limit: Int = 8): List<MusicHistoryEvent> {
        val mmDd = String.format(java.util.Locale.US, "%02d-%02d", mm, dd)
        return ITEM.findAll(html).mapNotNull { m ->
            val raw = m.groupValues[1]
            val year = YEAR.find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            val text = decode(raw.replace(YEAR, "").replace(REF, "").replace(Regex("<[^>]+>"), " ")).replace(Regex("\\s+"), " ").trim()
            if (text.length < 12) return@mapNotNull null
            if (THEATER_NOISE.containsMatchIn(text)) return@mapNotNull null
            val yearsAgo = if (year > 1900 && curYear > year) curYear - year else 0
            val kindLabel = label(text, yearsAgo)
            if (kindLabel.isEmpty()) return@mapNotNull null
            val title = QUOTED.find(text)?.groupValues?.get(1) ?: text.take(60).substringBeforeLast(' ', text.take(60))
            MusicHistoryEvent(
                eventDate = mmDd,
                cacheKey = "${HistoryKinds.OTD_PREFIX}events_${year}|${title.take(28)}",
                title = title,
                subtitle = "$year \u2022 $kindLabel: $text",
                entityType = "history",
                artist = title,
                album = "",
                year = year,
                imageUrl = "",
                sourceLabel = "$year \u2022 $kindLabel",
                updatedAt = nowSec,
                // Releases and concerts only: "performs at the Jazz Festival" says nothing about who performs.
                genre = "",
            )
        }.sortedByDescending { it.year }.take(limit).toList()
    }
}
