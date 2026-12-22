package com.example.listenbrainzpoweramp

/** Content of the Credits & Licences sheet. Kept as plain data so it can be checked by unit tests. */
object CreditsData {
    /** One credit line: the name is shown in bold, then what it provides, then its licence or terms. */
    data class Row(val name: String, val provides: String, val terms: String)

    val SERVICES = listOf(
        Row("ListenBrainz and MusicBrainz (MetaBrainz Foundation)", "listening history, new releases, similar artists, artist credits", "MusicBrainz core data is CC0"),
        Row("Cover Art Archive", "album covers", "each cover belongs to its rights holder"),
        Row("Discogs", "genres, styles, landmark releases, artist profiles, collector counts, personnel, session notes, and your own wantlist (with your token). Data provided by Discogs. No Discogs images are used", "Discogs API Terms of Use. DynamoScrobble is not affiliated with, sponsored or endorsed by Discogs. 'Discogs' is a trademark of Zink Media, LLC"),
        Row("Last.fm", "only receives your scrobbles and now-playing updates, if you connect it. No Last.fm data is read or stored", "Last.fm API terms"),
        Row("iTunes Search (Apple)", "album details and cover thumbnails", "Apple's terms"),
        Row("Spotify oEmbed", "public cover thumbnails for tracks played on Spotify. No account is used", "Spotify's terms"),
        Row("Wikipedia and Wikimedia (On This Day)", "anniversaries and article thumbnails", "text CC BY-SA 4.0, images carry their own licences"),
        Row("Every Noise at Once (Glenn McDonald)", "the bundled genre-proximity table is inspired by this map. The app does not contact that site", "inspiration only"),
        Row("Music players (Poweramp, Spotify, Tidal, YouTube Music, Apple Music, TuneIn, local players)", "playback detection through Android media notifications, and your own exported archives", "their own terms"),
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
            "It is a fork of listenbrainz-poweramp by Isaac Mills (2023-2025). " +
            "The full licence text and the list of changes are in the LICENSE and NOTICE files in the source repository."

    const val LICENCE_URL = "https://github.com/brownkemosabe/DynamoScrobble/blob/master/LICENSE"
    const val RELEASES_URL = "https://github.com/brownkemosabe/DynamoScrobble/releases/latest"
    const val MADE_BY = "Developed by BrownKemosabe as a purely vibecoded creation. Originally forked from the listenbrainz-poweramp plugin (developed by StratusFearMe21 / Isaac Mills)."
    const val PURPOSE = "DynamoScrobble records what you play across your music apps and helps you discover what to hear next. Free, open source and private: listening analysis stays on your device, and no analytical data is used for advertising, tracking, or profiling."

    /** Every user-visible credits string, for tests. */
    fun allText(): String =
        (SERVICES + LIBRARIES).joinToString(" ") { "${it.name} ${it.provides} ${it.terms}" } + " $ARTWORK $LICENCE $MADE_BY $PURPOSE"
}
