package io.github.brownkemosabe.dynamoscrobble

import java.net.URLEncoder

/**
 * What the Discogs API Terms of Use (reviewed 21 Dec 2026) require of this app, kept in one place:
 * credit and link next to Discogs data, a non-affiliation notice, no Discogs images, and no display of
 * restricted data more than six hours old.
 */
object DiscogsTerms {
    const val MAX_AGE_MS = 6L * 3600 * 1000
    const val CREDIT = "Data provided by Discogs"
    const val NOTICE = "This application uses Discogs' API but is not affiliated with, sponsored or endorsed by Discogs. 'Discogs' is a trademark of Zink Media, LLC."

    /** A discogs.com page that holds the data: the master release when known, else an artist search. */
    fun pageUrl(masterId: Long, artist: String): String =
        if (masterId > 0L) "https://www.discogs.com/master/$masterId"
        else "https://www.discogs.com/search/?q=" + URLEncoder.encode(artist, "UTF-8") + "&type=artist"

    /**
     * A saved pick built from Discogs keeps its names, year and label (open data) but loses genres, styles, format
     * and image once its data is older than six hours; the next refresh brings them back fresh.
     */
    fun applyFreshness(pick: DiscoveryPick, ageMs: Long): DiscoveryPick =
        if (pick.discogsMasterId > 0L && ageMs > MAX_AGE_MS) pick.copy(genres = pick.genres.filter { pick.lane == "Genre Drift" && pick.reason.startsWith(it) }, styles = emptyList(), formatInfo = "", imageUrl = "", editorialDetail = "")
        else pick
}
