package io.github.brownkemosabe.dynamoscrobble

import android.app.Notification
import android.media.MediaMetadata
import android.os.Bundle

enum class ScrobbleSource(val displayName: String, val isLiveCapable: Boolean) {
    /** Poweramp, which announces its own tracks and file paths by broadcast. */
    POWERAMP("Poweramp", false),
    /** Every other player of local files, read from its media session. [LocalPlayers] holds the name of the app. */
    LOCAL_PLAYER(LocalPlayers.UNKNOWN_LABEL, false),
    YOUTUBE_MUSIC("YouTube Music", false),
    TUNEIN_RADIO("TuneIn Radio", true),
    SPOTIFY("Spotify", false),
    APPLE_MUSIC("Apple Music", false),
    TIDAL("Tidal", false),
    BANDCAMP("Bandcamp", false),
    ;

    companion object {
        val YOUTUBE_MUSIC_PACKAGES = setOf(
            "com.google.android.apps.youtube.music",
            "app.morphe.android.apps.youtube.music",
            "app.revanced.android.apps.youtube.music",
        )
        /** The regular YouTube app and its patched builds. Plays here are scrobbled only when [YoutubeMusicGate] says the video is music. */
        val YOUTUBE_VIDEO_PACKAGES = setOf(
            "com.google.android.youtube",
            "app.morphe.android.youtube",
            "app.revanced.android.youtube",
            "com.vanced.android.youtube",
        )
        val TUNEIN_PACKAGES = setOf(
            "radiotime.player",
            "tunein.player",
        )
        val SPOTIFY_PACKAGES = setOf(
            "com.spotify.music",
            "com.spotify.lite",
        )
        val APPLE_MUSIC_PACKAGES = setOf(
            "com.apple.android.music",
            "com.apple.android.music.classical",
        )
        val TIDAL_PACKAGES = setOf(
            "com.aspiro.tidal",
        )
        val BANDCAMP_PACKAGES = setOf(
            "com.bandcamp.android",
        )
        const val POWERAMP_PACKAGE = "com.maxmpz.audioplayer"
        val POWERAMP_DIRECT_PACKAGES = setOf(
            "com.maxmpz.audioplayer",
            "com.poweramp.v3.proxima",
        )
        val LOCAL_AUDIO_PLAYERS: Map<String, String> = linkedMapOf(
            "com.maxmpz.audioplayer" to "Poweramp",
            "com.poweramp.v3.proxima" to "Poweramp",
            "com.tbig.playerpro" to "PlayerPro",
            "com.tbig.playerprotrial" to "PlayerPro",
            "in.krosbits.musicolet" to "Musicolet",
            "com.piyush.music" to "Oto Music",
            "gonemad.gmmp" to "GoneMAD Music Player",
            "gonemad.gmmp.unlocker" to "GoneMAD Music Player",
            "com.rhmsoft.pulsar" to "Pulsar",
            "com.rhmsoft.pulsar.pro" to "Pulsar+",
            "com.musicplayer.blackplayerfree" to "BlackPlayer",
            "com.kodarkooperativet.blackplayerex" to "BlackPlayer EX",
            "com.neutroncode.mp" to "Neutron",
            "com.neutroncode.mpeval" to "Neutron",
            "app.symfonik.music.player" to "Symfonium",
            "com.foobar2000.foobar2000" to "foobar2000",
            "code.name.monkey.retromusic" to "Retro Music",
            "com.kabouzeid.gramophone" to "Phonograph",
            "com.sec.android.app.music" to "Samsung Music",
            "org.videolan.vlc" to "VLC",
        )

        fun fromPackage(pkg: String?): ScrobbleSource? = when (pkg) {
            in POWERAMP_DIRECT_PACKAGES -> POWERAMP
            else -> streamingSource(pkg) ?: if (LocalPlayers.isLocal(pkg)) LOCAL_PLAYER else null
        }

        fun streamingSource(pkg: String?): ScrobbleSource? = when (pkg) {
            in YOUTUBE_MUSIC_PACKAGES, in YOUTUBE_VIDEO_PACKAGES -> YOUTUBE_MUSIC
            in TUNEIN_PACKAGES -> TUNEIN_RADIO
            in SPOTIFY_PACKAGES -> SPOTIFY
            in APPLE_MUSIC_PACKAGES -> APPLE_MUSIC
            in TIDAL_PACKAGES -> TIDAL
            in BANDCAMP_PACKAGES -> BANDCAMP
            else -> null
        }
    }
}

data class ParsedExternalMedia(
    val source: ScrobbleSource,
    val artist: String,
    val title: String,
    val album: String,
    val durationMs: Long,
    val isLiveStream: Boolean,
    /** Name of the app that played it. */
    val player: String = source.displayName,
    /** The only sign of music is a dash in a video title: recorded only if MusicBrainz knows the song. */
    val needsProof: Boolean = false,
)

object MediaMetadataParser {
    private val VEVO_SUFFIX = Regex("\\s*VEVO$", RegexOption.IGNORE_CASE)
    private val TOPIC_SUFFIX = Regex("\\s*-\\s*Topic$", RegexOption.IGNORE_CASE)
    private val DASH_SPLIT = Regex("\\s+[-–—]\\s+")
    private val NOISE_TITLE_PATTERNS = listOf(
        Regex("^(buffering|connecting|loading|advertisement|commercial|ad break|sponsor)\\b.*", RegexOption.IGNORE_CASE),
        Regex("^live(\\s+(stream|broadcast|radio))?$", RegexOption.IGNORE_CASE),
        Regex(".*\\b(adwizz|triton|kbps|aac\\+|mp3 stream)\\b.*", RegexOption.IGNORE_CASE),
        Regex("^https?://.*", RegexOption.IGNORE_CASE),
        Regex("^tunein(\\s+radio)?$", RegexOption.IGNORE_CASE),
        Regex("^[A-Z0-9]{3,5}\\s+(\\d{2,3}(\\.\\d)?\\s*(fm|am))\\b.*", RegexOption.IGNORE_CASE),
    )
    private val STATION_HINT = Regex("\\b(fm|am|radio|hits|network|broadcast|podcast|live)\\b", RegexOption.IGNORE_CASE)

    fun fromAndroidMedia(
        source: ScrobbleSource,
        metadata: MediaMetadata?,
        notifExtras: Bundle? = null,
        packageName: String? = null,
    ): ParsedExternalMedia? {
        val metaArtist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            ?: ""
        val metaTitle = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: ""
        val metaAlbum = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L

        val notifTitle = notifExtras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val notifText = notifExtras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val notifSub = notifExtras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()

        return parseRaw(
            source = source,
            rawArtist = metaArtist.ifBlank { notifText },
            rawTitle = metaTitle.ifBlank { notifTitle },
            rawAlbum = metaAlbum.ifBlank { notifSub },
            durationMs = durationMs.coerceAtLeast(0L),
            stationHint = notifSub.ifBlank { notifTitle },
            videoApp = packageName in ScrobbleSource.YOUTUBE_VIDEO_PACKAGES,
        )
    }

    fun parseRaw(
        source: ScrobbleSource,
        rawArtist: String,
        rawTitle: String,
        rawAlbum: String = "",
        durationMs: Long = 0L,
        stationHint: String = "",
        videoApp: Boolean = false,
    ): ParsedExternalMedia? {
        return when (source) {
            ScrobbleSource.YOUTUBE_MUSIC -> parseYoutubeMusic(rawArtist, rawTitle, rawAlbum, durationMs, videoApp)
            ScrobbleSource.TUNEIN_RADIO -> parseTuneIn(rawArtist, rawTitle, rawAlbum, durationMs, stationHint)
            ScrobbleSource.SPOTIFY -> parseSpotify(rawArtist, rawTitle, rawAlbum, durationMs)
            ScrobbleSource.APPLE_MUSIC -> parseAppleMusic(rawArtist, rawTitle, rawAlbum, durationMs)
            ScrobbleSource.TIDAL -> parseTidal(rawArtist, rawTitle, rawAlbum, durationMs)
            ScrobbleSource.BANDCAMP -> parseBandcamp(rawArtist, rawTitle, rawAlbum, durationMs)
            ScrobbleSource.POWERAMP, ScrobbleSource.LOCAL_PLAYER -> parseGenericLocal(source, rawArtist, rawTitle, rawAlbum, durationMs)
        }
    }

    private fun parseGenericLocal(
        source: ScrobbleSource,
        rawArtist: String,
        rawTitle: String,
        rawAlbum: String,
        durationMs: Long,
    ): ParsedExternalMedia? {
        val artist = rawArtist.trim()
        val title = rawTitle.trim()
        val album = rawAlbum.trim()
        if (artist.isBlank() || title.isBlank()) return null
        return ParsedExternalMedia(
            source = source,
            artist = artist,
            title = title,
            album = if (album.equals(title, ignoreCase = true)) "" else album,
            durationMs = durationMs,
            isLiveStream = false,
        )
    }

    private fun parseTidal(
        rawArtist: String,
        rawTitle: String,
        rawAlbum: String,
        durationMs: Long,
    ): ParsedExternalMedia? {
        val artist = rawArtist.trim()
        val title = rawTitle.trim()
        val album = rawAlbum.trim()
        if (artist.isBlank() || title.isBlank()) return null
        return ParsedExternalMedia(
            source = ScrobbleSource.TIDAL,
            artist = artist,
            title = title,
            album = if (album.equals(title, ignoreCase = true)) "" else album,
            durationMs = durationMs,
            isLiveStream = false,
        )
    }

    private fun parseBandcamp(
        rawArtist: String,
        rawTitle: String,
        rawAlbum: String,
        durationMs: Long,
    ): ParsedExternalMedia? {
        val artist = rawArtist.trim()
        val title = rawTitle.trim()
        val album = rawAlbum.trim()
        if (artist.isBlank() || title.isBlank()) return null
        return ParsedExternalMedia(
            source = ScrobbleSource.BANDCAMP,
            artist = artist,
            title = title,
            album = if (album.equals(title, ignoreCase = true)) "" else album,
            durationMs = durationMs,
            isLiveStream = false,
        )
    }

    /**
     * A streaming app sends a show's name as the artist, often as the album too. Length alone proves nothing: a jazz or classical
     * piece can last half an hour, and it names an album of its own.
     */
    internal fun spokenEpisode(artist: String, title: String, album: String, durationMs: Long, byLength: Boolean = true): Boolean {
        val show = album.isBlank() || album.equals(artist, ignoreCase = true)
        if (PODCAST_NAME.containsMatchIn(artist) && (show || PODCAST_NAME.containsMatchIn(album))) return true
        // "Episode 2100" that lasts far longer than a song of that name would.
        if (YoutubeMusicGate.isSpokenTitle(title) && durationMs > 10L * 60_000L) return true
        return byLength && show && durationMs > 15L * 60_000L
    }
    private val PODCAST_NAME = Regex("\\bpodcasts?\\b", RegexOption.IGNORE_CASE)

    private fun parseSpotify(
        rawArtist: String,
        rawTitle: String,
        rawAlbum: String,
        durationMs: Long,
    ): ParsedExternalMedia? {
        val artist = rawArtist.trim()
        val title = rawTitle.trim()
        val album = rawAlbum.trim()
        if (artist.isBlank() || title.isBlank()) return null
        if (spokenEpisode(artist, title, album, durationMs)) return null
        return ParsedExternalMedia(
            source = ScrobbleSource.SPOTIFY,
            artist = artist,
            title = title,
            album = if (album.equals(title, ignoreCase = true)) "" else album,
            durationMs = durationMs,
            isLiveStream = false,
        )
    }

    private fun parseAppleMusic(
        rawArtist: String,
        rawTitle: String,
        rawAlbum: String,
        durationMs: Long,
    ): ParsedExternalMedia? {
        val artist = rawArtist.trim()
        val title = rawTitle.trim()
        if (artist.isBlank() || title.isBlank()) return null
        val album = TrackNormalizer.cleanAppleMusicAlbum(rawAlbum)
        if (spokenEpisode(artist, title, rawAlbum.trim(), durationMs, byLength = false)) return null
        return ParsedExternalMedia(
            source = ScrobbleSource.APPLE_MUSIC,
            artist = artist,
            title = title,
            album = if (album.equals(title, ignoreCase = true)) "" else album,
            durationMs = durationMs,
            isLiveStream = false,
        )
    }

    private fun parseYoutubeMusic(
        rawArtist: String,
        rawTitle: String,
        rawAlbum: String,
        durationMs: Long,
        videoApp: Boolean = false,
    ): ParsedExternalMedia? {
        val topicChannel = TOPIC_SUFFIX.containsMatchIn(rawArtist.trim())
        var artist = rawArtist.trim().replace(TOPIC_SUFFIX, "").trim().replace(VEVO_SUFFIX, "").trim()
        var title = rawTitle.trim()
        val album = rawAlbum.trim()

        // A video channel is not the artist: "Artist - Song (Official Video)" carries the artist in the title.
        if (videoApp && DASH_SPLIT.containsMatchIn(title)) {
            val parts = title.split(DASH_SPLIT, limit = 2)
            if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                artist = parts[0].trim()
                title = parts[1].trim()
            }
        }
        if (!YoutubeMusicGate.isMusic(rawTitle, rawArtist, album, durationMs, videoApp, topicChannel)) return null
        val needsProof = videoApp && !topicChannel && album.isBlank() && !YoutubeMusicGate.saysMusic(rawTitle, rawArtist)
        title = YoutubeMusicGate.cleanTitle(title)

        if (artist.isBlank() && DASH_SPLIT.containsMatchIn(title)) {
            val parts = title.split(DASH_SPLIT, limit = 2)
            if (parts.size == 2) {
                artist = parts[0].trim().replace(TOPIC_SUFFIX, "").trim()
                title = parts[1].trim()
            }
        }

        if (artist.isBlank() || title.isBlank()) return null

        return ParsedExternalMedia(
            source = ScrobbleSource.YOUTUBE_MUSIC,
            artist = artist,
            title = title,
            album = if (album.equals(title, ignoreCase = true)) "" else album,
            durationMs = durationMs,
            isLiveStream = durationMs <= 0L,
            needsProof = needsProof,
        )
    }

    private fun parseTuneIn(
        rawArtist: String,
        rawTitle: String,
        rawAlbum: String,
        durationMs: Long,
        stationHint: String,
    ): ParsedExternalMedia? {
        var artist = rawArtist.trim()
        var title = rawTitle.trim()
        var album = rawAlbum.trim()

        if (title.isBlank() && artist.isBlank()) return null

        // TuneIn frequently packs "Artist - Song Title" into title while placing the station in artist/album
        val artistLooksLikeStation = artist.isBlank() ||
            (stationHint.isNotBlank() && artist.equals(stationHint, ignoreCase = true)) ||
            (album.isNotBlank() && artist.equals(album, ignoreCase = true)) ||
            STATION_HINT.containsMatchIn(artist)

        if (DASH_SPLIT.containsMatchIn(title) && artistLooksLikeStation) {
            val parts = title.split(DASH_SPLIT, limit = 2)
            if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                if (album.isBlank() && artist.isNotBlank()) {
                    album = artist
                }
                artist = parts[0].trim()
                title = parts[1].trim()
            }
        } else if (artist.isNotBlank() && DASH_SPLIT.containsMatchIn(artist) && title.equals(stationHint, ignoreCase = true)) {
            // Occasionally TuneIn puts "Artist - Song" in text and station in title
            val parts = artist.split(DASH_SPLIT, limit = 2)
            if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                if (album.isBlank()) album = title
                artist = parts[0].trim()
                title = parts[1].trim()
            }
        }

        if (artist.isBlank() || title.isBlank()) return null
        if (title.equals(artist, ignoreCase = true)) return null
        if (stationHint.isNotBlank() && title.equals(stationHint, ignoreCase = true)) return null
        if (NOISE_TITLE_PATTERNS.any { it.matches(title) }) return null
        if (NOISE_TITLE_PATTERNS.any { it.matches(artist) }) return null

        return ParsedExternalMedia(
            source = ScrobbleSource.TUNEIN_RADIO,
            artist = artist,
            title = title,
            album = album,
            durationMs = durationMs,
            isLiveStream = durationMs <= 0L,
        )
    }
}

/**
 * Decides whether something playing in YouTube (or a patched build such as Morphe) is music, so talk, news, gaming and
 * tutorials never reach the scrobble engine. Pure text and length rules: no network, no battery cost.
 *
 * In the YouTube Music app almost everything is music, so only clear non-music markers and very long items are refused.
 * In the video app a play must also show a positive sign: an auto-generated "- Topic" channel, an album tag from the
 * app, or a title that reads "Artist - Song" or says official audio, video, lyrics, visualizer or live.
 */
object YoutubeMusicGate {
    // HARD: never music, in either app. SOFT: ordinary words that are also song titles ("How to Save a Life", "Good News"), so they
    // block only in the video app, and never for a Topic channel or an item the app tags with an album.
    private val NON_MUSIC_HARD = Regex(
        "\\b(podcast|episode|ep\\.? ?\\d+|unboxing|tutorial|vlog|trailer|teaser|gameplay|walkthrough|lecture|documentary|asmr|" +
            "live ?stream(?:ing)?|sermon|audiobook|full movie|full episode|shorts|#shorts|full match|study music|sleep music|white noise|rain sounds)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val NON_MUSIC_SOFT = Regex(
        "\\b(interview|reaction|reacts?|review|how to|news|highlights|speech|explained|breakdown|analysis|commentary|top \\d+)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val MUSIC_SIGNAL = Regex(
        "\\b(official (?:music )?(?:audio|video|lyric video|visuali[sz]er)|lyrics?|lyric video|visuali[sz]er|music video|" +
            "audio|live (?:at|from|in)|remaster(?:ed)?|feat\\.?|ft\\.?)\\b|\\(live\\)|\\[live\\]",
        RegexOption.IGNORE_CASE,
    )
    /** Words an uploader puts on a song and on nothing else. Together with "Artist - Song" they are proof enough. */
    private val STRONG_SIGNAL = Regex(
        "\\b(official (?:music )?(?:audio|video|lyric video|visuali[sz]er)|lyrics?|lyric video|music video|remaster(?:ed)?)\\b", RegexOption.IGNORE_CASE)
    /** Spoken word, even with an album tag. Other hard words are also song titles ("White Noise", "Trailer Trash"). */
    private val SPOKEN = Regex("\\b(podcast|episode|ep\\.? ?\\d+|audiobook|full episode|full movie)\\b", RegexOption.IGNORE_CASE)
    private val FULL_ALBUM = Regex("\\b(full album|complete album|full lp|entire album)\\b", RegexOption.IGNORE_CASE)
    private val DASH = Regex("\\s+[-\u2013\u2014]\\s+")
    private val TITLE_NOISE = Regex(
        "\\s*[\\(\\[]\\s*(?:official\\s*)?(?:music\\s*)?(?:video|audio|lyric video|lyrics|visuali[sz]er|hd|4k|hq)\\s*[\\)\\]]\\s*$",
        RegexOption.IGNORE_CASE,
    )

    const val MIN_MS = 45_000L
    const val MAX_SONG_MS = 20L * 60_000L
    const val MAX_ANY_MS = 30L * 60_000L

    fun isMusic(title: String, channel: String, album: String, durationMs: Long, videoApp: Boolean, topicChannel: Boolean): Boolean {
        val t = title.trim()
        if (t.isBlank()) return false
        val tagged = topicChannel || album.isNotBlank()
        val refused = if (tagged) SPOKEN else NON_MUSIC_HARD
        if (refused.containsMatchIn(t) || refused.containsMatchIn(channel)) return false
        if (videoApp && !topicChannel && album.isBlank() && (NON_MUSIC_SOFT.containsMatchIn(t) || NON_MUSIC_SOFT.containsMatchIn(channel))) return false
        val fullAlbum = FULL_ALBUM.containsMatchIn(t)
        // Live streams report no length. Music live streams (radio, 24/7 lofi) are not tracks.
        if (videoApp && durationMs <= 0L) return false
        if (durationMs in 1 until MIN_MS) return false
        if (!fullAlbum && durationMs > MAX_ANY_MS) return false
        if (!videoApp) return true
        if (durationMs > MAX_SONG_MS && !fullAlbum) return false
        if (topicChannel || album.isNotBlank()) return true
        if (endsWithShow(t, channel)) return false
        return saysMusic(t, channel) || MUSIC_SIGNAL.containsMatchIn(t) || looksLikeArtistAndSong(t)
    }

    /** The title or channel leaves no doubt that it is music; anything less has to be known to MusicBrainz. */
    fun saysMusic(title: String, channel: String): Boolean = channel.trim().endsWith("VEVO", ignoreCase = true) ||
        FULL_ALBUM.containsMatchIn(title) || (STRONG_SIGNAL.containsMatchIn(title) && looksLikeArtistAndSong(title))

    /** "What happened today - SNL" on the channel Saturday Night Live: the last part names the programme, so the first is a headline. */
    internal fun endsWithShow(title: String, channel: String): Boolean {
        val last = title.split(DASH).takeIf { it.size > 1 }?.last()?.let { TrackNormalizer.normalizeArtist(it) }.orEmpty()
        val ch = TrackNormalizer.normalizeArtist(channel)
        if (last.isBlank() || ch.isBlank()) return false
        val initials = ch.split(' ').filter { it.isNotBlank() }.joinToString("") { it.take(1) }
        return last == ch || (last.length >= 2 && last == initials) || (last.length >= 3 && ch.startsWith("$last "))
    }

    private fun looksLikeArtistAndSong(title: String): Boolean {
        val parts = title.split(DASH, limit = 2)
        return parts.size == 2 && plausibleArtist(parts[0]) && parts[1].trim().length in 1..90
    }

    /** A name, not a headline: short, few words, no sentence punctuation. */
    fun plausibleArtist(name: String): Boolean {
        val n = name.trim()
        return n.length in 1..60 && n.split(Regex("\\s+")).size <= 8 && !Regex("[:?|]|\\.\\.\\.|\u2026").containsMatchIn(n)
    }

    /** Several names in one credit may be long together: "Floating Points, Pharoah Sanders & The London Symphony Orchestra". */
    fun plausibleCredit(credit: String): Boolean = plausibleArtist(credit) || credit.length <= 120 && credit.split(Regex("\\s*[,&]\\s*")).let { l -> l.size > 1 && l.all { plausibleArtist(it) } }

    /**
     * Whether a stored play belongs in the figures. Older versions recorded some videos that are not music; those rows stay in
     * the history but do not count. A MusicBrainz id, or any player other than YouTube, is taken as music.
     */
    fun countsAsMusic(source: String, artist: String, title: String, recordingMbid: String): Boolean =
        recordingMbid.isNotBlank() || !source.contains("youtube", ignoreCase = true) ||
            (plausibleCredit(artist) && !SPOKEN.containsMatchIn(title))

    fun isSpokenTitle(title: String) = SPOKEN.containsMatchIn(title)

    /** "(Official Video)" and similar tags are not part of the track name. */
    fun cleanTitle(title: String): String = title.replace(TITLE_NOISE, "").trim().ifBlank { title.trim() }
}
