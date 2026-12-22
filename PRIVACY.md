# Privacy Policy

This is the same text shown in the app under Settings > About > Privacy Policy.

DynamoScrobble is free, open-source software (GPL-3.0). Listening analysis stays on your device, and no analytical data is used for advertising, tracking, or profiling.

1. On-device storage
Your scrobble history, Listening List, taste trends, and cached artwork stay on your phone in private app storage (a SQLite database, dynamoscrobble.db, plus a small image cache) with Android cloud backup disabled (allowBackup=false).

2. Accounts & tokens
Your ListenBrainz token, Last.fm session/API keys, and Discogs token are encrypted with Android Keystore AES-256-GCM and sent only to the service you choose to connect. You can export your settings and these keys as one file encrypted with a passphrase you choose; it is written only to the folder you pick, and DynamoScrobble never uploads it.

3. On-demand metadata & artwork
When loading Trends, Discover, or album covers, the app sends only artist, album, track, or style queries to ListenBrainz (public metadata and similar-artist lookups), MusicBrainz, Cover Art Archive, Discogs, iTunes Search and Wikipedia. When a listen carries a Spotify link, the app asks Spotify's public oEmbed page for that cover; no Spotify account or login is used. Those lookup services see only the name or link being looked up (and, as with any web request, your IP address). Your account and listening history are never sent to them. The one exception: Trends asks ListenBrainz for the public statistics of your own ListenBrainz username, and genre radio is requested with your ListenBrainz token. Today's Picks (Artist and Album of the Day) are chosen on your phone from your own history; only the chosen artist or album name is looked up for its description and cover. If you add a Discogs token, the app also reads your own Discogs collection and wantlist to shape recommendations; that stays on your phone.

4. Notifications & local audio
Notification Access is used strictly to read media playback from the players you enable. For YouTube, the title, channel and length are checked on the phone to tell music from other videos; nothing from a video that is not music is stored or sent. Playback is read only while a player is active, and the app sleeps again shortly after the music stops (Spotify can also show a local live preview while its switch is OFF; nothing is sent from that preview). Music folder access (optional) reads audio tags locally and never uploads files. A history file you choose to import (JSON, JSONL or CSV) is read once on your phone, shown to you in a preview, and never uploaded or copied elsewhere.

Update checks (at most once a day when the app opens, and whenever you tap Check for updates) contact the GitHub Releases API for this project; no personal data is sent.

5. Your control
You can clear cached artwork, export your Listening List (CSV, JSON or a ListenBrainz playlist file), or revoke Notification Access at any time in Settings.
