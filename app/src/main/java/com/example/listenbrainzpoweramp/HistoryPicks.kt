package com.example.listenbrainzpoweramp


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

/** Kind of a Today in Music History entry, read from its cache key ("wiki5_births_1903|Ray Noble"). */
object HistoryKinds {
    /** Added to the key of a birthday or memorial of one of the user's own top-100 artists: it is not capped as "a person". */
    const val MINE_SUFFIX = "|mine"
    fun isMine(cacheKey: String): Boolean = cacheKey.endsWith(MINE_SUFFIX)
    fun isPerson(cacheKey: String): Boolean =
        (cacheKey.startsWith("wiki5_births_") || cacheKey.startsWith("wiki5_deaths_")) && !isMine(cacheKey)
    /** Prefix of entries built by the current rules. Anything cached under another prefix is rebuilt, never shown. */
    /**
     * Bump this number whenever the relevance rules in MusicRelevance change. Saved entries built by older rules then fail
     * [isCurrent], are rebuilt and never shown (v0.439: entries saved by the old filter stayed on screen after the fix).
     */
    const val CURRENT_PREFIX = "wiki5_"
    fun isCurrent(cacheKey: String): Boolean = cacheKey.startsWith(CURRENT_PREFIX)

    fun bucket(cacheKey: String): String = when {
        isMine(cacheKey) -> "mine"
        cacheKey.startsWith("wiki5_births_") -> "births"
        cacheKey.startsWith("wiki5_deaths_") -> "deaths"
        cacheKey.startsWith("wiki5_selected_") -> "selected"
        cacheKey.startsWith("wiki5_events_") -> "events"
        cacheKey.startsWith("me_release_") -> "personal"
        else -> "other"
    }
}

/** Final mix for the lane: personal releases first, then the date feed, people capped. */
fun mixTodayHistory(events: List<MusicHistoryEvent>, limit: Int = 8, maxPeople: Int = 3): List<MusicHistoryEvent> =
    HistoryMix.select(
        ranked = events,
        isPerson = { HistoryKinds.isPerson(it.cacheKey) },
        bucketOf = { HistoryKinds.bucket(it.cacheKey) },
        limit = limit,
        maxPeople = maxPeople,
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
)

