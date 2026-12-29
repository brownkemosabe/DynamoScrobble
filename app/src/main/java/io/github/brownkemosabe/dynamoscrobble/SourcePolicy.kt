package io.github.brownkemosabe.dynamoscrobble

/**
 * Which outside services may feed recommendations, and how far each is trusted.
 * Status records what the service's published terms were found to say when checked (Dec 2026); it is not legal advice.
 * Only [Status.VERIFIED] and [Status.USER_KEY] sources feed recommendations. A NOT_STATED one is used only for what its note says.
 */
object SourcePolicy {
    enum class Status {
        /** Published terms read; use at this volume, with caching and a descriptive User-Agent, is allowed. */
        VERIFIED,
        /** Runs on the listener's own key or token; the app's use was not independently checked. */
        USER_KEY,
        /** Published terms were found to restrict this use. */
        RESTRICTED,
        /** No terms found. Off until the operator confirms in writing. */
        NOT_STATED,
    }

    data class Source(val name: String, val status: Status, val weight: Double, val note: String)

    val ALL = listOf(
        Source("ListenBrainz", Status.VERIFIED, 0.6, "1 call/s per app, User-Agent with contact, 429 handled"),
        Source("MusicBrainz", Status.VERIFIED, 0.95, "about 1 call/s per IP, User-Agent with contact"),
        Source("Wikipedia", Status.VERIFIED, 0.8, "descriptive User-Agent, 3 or fewer concurrent calls, cache"),
        Source("Last.fm", Status.RESTRICTED, 0.0, "API terms read 21 Dec 2026: reads need a Pro account, store only temporarily and credit Last.fm; the app only sends scrobbles"),
        Source("Discogs", Status.USER_KEY, 0.85, "API terms read 21 Dec 2026: credit and link, no images, restricted data shown for six hours at most"),
        Source("Music Map", Status.NOT_STATED, 0.8, "no terms published; needs the operator's written OK"),
        Source("Deezer", Status.RESTRICTED, 0.6, "terms bar local copies of metadata and need approved access"),
        Source("iTunes Search", Status.RESTRICTED, 0.0, "Apple page read 23 Dec 2026: artwork only beside a store badge, to promote store content; not used"),
        Source("Cover Art Archive", Status.NOT_STATED, 0.0, "API page read 23 Dec 2026: no rate limit or restriction stated; each cover belongs to its rights holder"),
        Source("ListenBrainz Labs", Status.NOT_STATED, 0.0, "index and API pages read 23 Dec 2026: no separate terms stated; used for similar artists and song ids, a screen per request"),
        Source("Spotify oEmbed", Status.NOT_STATED, 0.0, "terms and design pages read 23 Dec 2026: display allowed, cache temporary, shown whole with a link back; Widget Terms not read"),
        Source("Bandcamp", Status.NOT_STATED, 0.0, "Acceptable Use Policy checked via web search 29 Dec 2026: prohibits automated scraping and data mining; Bandcamp recommendations use only CC0 MusicBrainz/ListenBrainz data and link out to official pages; scrobbling uses Android media notifications. Pre-existing linked-album cover fetch flagged for owner review"),
    )

    private val byName = ALL.associateBy { it.name }

    fun status(name: String): Status? = byName[name]?.status

    fun allowed(name: String): Boolean = byName[name]?.status.let { it == Status.VERIFIED || it == Status.USER_KEY }

    fun weights(): Map<String, Double> = ALL.filter { allowed(it.name) }.associate { it.name to it.weight }
}
