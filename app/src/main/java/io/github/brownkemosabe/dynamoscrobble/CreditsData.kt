package io.github.brownkemosabe.dynamoscrobble

/** Content of the Credits & Licences sheet. Kept as plain data so it can be checked by unit tests. */
object CreditsData {
    /** One credit line: the name is shown in bold, then what it provides, then its licence or terms. */
    data class Row(val name: String, val provides: String, val terms: String)

    val SERVICES = listOf(
        Row("ListenBrainz and MusicBrainz (MetaBrainz Foundation)", "listening history, loved songs, new releases, similar artists, artist credits", "MusicBrainz core data is CC0"),
        Row("Cover Art Archive", "album covers", "each cover belongs to its rights holder"),
        Row("Internet Archive (Creative Commons audio)", "last-resort album cover thumbnails for matching items that list a Creative Commons licence", "each item carries its own Creative Commons licence and Archive.org Terms of Use"),
        Row("Discogs", "genres, styles, landmark releases, artist profiles, collector counts, personnel, session notes, and your own wantlist (with your token). Data provided by Discogs. No Discogs images are used", "Discogs API Terms of Use. DynamoScrobble is not affiliated with, sponsored or endorsed by Discogs. 'Discogs' is a trademark of Zink Media, LLC"),
        Row("Last.fm", "only receives your scrobbles and now-playing updates, if you connect it. No Last.fm data is read or stored", "Last.fm API terms"),
        Row("Bandcamp", "playback detection through Android media notifications, and buttons that open Bandcamp genre discover or search pages when you tap them. The app never fetches or scrapes Bandcamp", "Bandcamp's Terms of Use and Acceptable Use Policy"),
        Row("Spotify oEmbed", "public cover thumbnails for songs, found through ListenBrainz. No account is used", "Spotify's terms"),
        Row("Wikipedia and Wikimedia (On This Day)", "anniversaries, artist photos and album covers", "text CC BY-SA 4.0, images carry their own licences"),
        Row("Wikidata and Wikimedia Commons", "artist photos, found by the artist's ID. An artist's page links to the photo's own page, which names its author and licence", "Wikidata CC0; photos under the free licence on their page"),
        Row("On This Day (onthisday.com)", "music events of the day, named on the card with a link to the source page", "content belongs to its publisher"),
        Row("Every Noise at Once (Glenn McDonald)", "the bundled genre-proximity table is inspired by this map. The app does not contact that site", "inspiration only"),
        Row("Music players (your local player, Spotify, Tidal, YouTube Music, Apple Music, TuneIn)", "playback detection through Android media notifications, and your own exported archives", "their own terms"),
    )

    const val ARTWORK =
        "Album covers, artist photos and portraits belong to their artists, labels, photographers and the services above. " +
            "They are fetched when needed, kept on your phone, and never changed or redistributed by this app."

    val LIBRARIES = listOf(
        Row("AndroidX (core, appcompat, preference, lifecycle, constraintlayout)", "", "Apache License 2.0"),
        Row("Material Components for Android", "", "Apache License 2.0"),
        Row("OkHttp (Square)", "", "Apache License 2.0"),
        Row("Kotlin and kotlinx.coroutines (JetBrains)", "", "Apache License 2.0"),
        Row("Material icons (Google)", "", "Apache License 2.0, where used"),
    )

    const val LICENCE =
        "DynamoScrobble is free software under the GNU General Public License v3.0 (GPL-3.0). " +
            "It began as a fork of the ListenBrainz plugin for Poweramp by Isaac Mills (2023-2025), whose work remains credited under the same licence. " +
            "The full licence text and the list of changes are in the LICENSE and NOTICE files in the source repository."

    const val LICENCE_URL = "https://github.com/brownkemosabe/DynamoScrobble/blob/master/LICENSE"
    const val RELEASES_URL = "https://github.com/brownkemosabe/DynamoScrobble/releases/latest"
    const val MADE_BY = "An independent, free project developed by BrownKemosabe. Originally forked from the ListenBrainz plugin for Poweramp by Isaac Mills (StratusFearMe21)."
    const val PURPOSE = "I made DynamoScrobble (Listen Deeper, Discover Further) so that your listening history, and the recommendations that shape your musical journey, belong completely to you, beholden to no commercial service.\n\nWherever you play your music (local files, YouTube Music, Spotify, Tidal, TuneIn Radio and more), it uses the power of ListenBrainz to log your listens and widen your musical palette.\n\nSee your trends, get recommendations from your own and adjacent tastes, and catch milestones such as birthdays and album anniversaries in Today in Music History.\n\nFree and open source for life. No ads, no subscription, no big company behind it.\n\nIt's still in its beta stage for Android 11+, and it's completely vibecoded, though with a lot of love.\n\nCheers - To The Power of Your Music.\nBrown Kemosabe"

    /** Every user-visible credits string, for tests. */
    fun allText(): String =
        (SERVICES + LIBRARIES).joinToString(" ") { "${it.name} ${it.provides} ${it.terms}" } + " $ARTWORK $LICENCE $MADE_BY $PURPOSE"
}
