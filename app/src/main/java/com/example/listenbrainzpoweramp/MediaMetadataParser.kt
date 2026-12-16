package com.example.listenbrainzpoweramp

import android.app.Notification
import android.media.MediaMetadata
import android.os.Bundle

enum class ScrobbleSource(val displayName: String, val isLiveCapable: Boolean) {
    POWERAMP("Poweramp", false),
    YOUTUBE_MUSIC("YouTube Music", false),
    TUNEIN_RADIO("TuneIn Radio", true),
    SPOTIFY("Spotify", false),
    APPLE_MUSIC("Apple Music", false),
    TIDAL("Tidal", false),
    ;

    companion object {
        val YOUTUBE_MUSIC_PACKAGES = setOf(
            "com.google.android.apps.youtube.music",
            "app.morphe.android.apps.youtube.music",
            "app.revanced.android.apps.youtube.music",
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

        fun isDirectPowerampPackage(pkg: String?): Boolean = pkg in POWERAMP_DIRECT_PACKAGES

        fun localPlayerDisplayName(pkg: String?): String =
            LOCAL_AUDIO_PLAYERS[pkg] ?: "Local Player"

        fun fromPackage(pkg: String?): ScrobbleSource? = when (pkg) {
            in LOCAL_AUDIO_PLAYERS.keys -> POWERAMP
            in YOUTUBE_MUSIC_PACKAGES -> YOUTUBE_MUSIC
            in TUNEIN_PACKAGES -> TUNEIN_RADIO
            in SPOTIFY_PACKAGES -> SPOTIFY
            in APPLE_MUSIC_PACKAGES -> APPLE_MUSIC
            in TIDAL_PACKAGES -> TIDAL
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
)

object MediaMetadataParser {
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
        )
    }

    fun parseRaw(
        source: ScrobbleSource,
        rawArtist: String,
        rawTitle: String,
        rawAlbum: String = "",
        durationMs: Long = 0L,
        stationHint: String = "",
    ): ParsedExternalMedia? {
        return when (source) {
            ScrobbleSource.YOUTUBE_MUSIC -> parseYoutubeMusic(rawArtist, rawTitle, rawAlbum, durationMs)
            ScrobbleSource.TUNEIN_RADIO -> parseTuneIn(rawArtist, rawTitle, rawAlbum, durationMs, stationHint)
            ScrobbleSource.SPOTIFY -> parseSpotify(rawArtist, rawTitle, rawAlbum, durationMs)
            ScrobbleSource.APPLE_MUSIC -> parseAppleMusic(rawArtist, rawTitle, rawAlbum, durationMs)
            ScrobbleSource.TIDAL -> parseTidal(rawArtist, rawTitle, rawAlbum, durationMs)
            ScrobbleSource.POWERAMP -> parseGenericLocal(rawArtist, rawTitle, rawAlbum, durationMs)
        }
    }

    private fun parseGenericLocal(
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
            source = ScrobbleSource.POWERAMP,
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
        // Skip podcasts/audiobooks (> 25 min or episode markers)
        if (durationMs > 25L * 60L * 1000L) return null
        if (album.equals(artist, ignoreCase = true) && durationMs > 15L * 60L * 1000L) return null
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
    ): ParsedExternalMedia? {
        var artist = rawArtist.trim().replace(TOPIC_SUFFIX, "").trim()
        var title = rawTitle.trim()
        val album = rawAlbum.trim()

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
