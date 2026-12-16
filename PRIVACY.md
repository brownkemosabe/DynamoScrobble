# Privacy Policy

This is the same text shown in the app under Settings > About > Privacy Policy.

DynamoScrobble is free, open-source software (GPL-3.0) with zero ads, zero analytics, and zero tracking.

1. On-device storage
Your scrobble history, Listening List, taste trends, and cached artwork stay on your phone in private app storage (a SQLite database, dynamoscrobble.db, plus a small image cache) with Android cloud backup disabled (allowBackup=false).

2. Accounts & tokens
Your ListenBrainz token, Last.fm session/API keys, and Discogs token are encrypted with Android Keystore AES-256-GCM and sent only to the service you choose to connect.

3. On-demand metadata & artwork
When loading Trends, Discover, or album covers, the app sends only artist, album, track, or style queries to MusicBrainz, Cover Art Archive, Discogs, Deezer, iTunes Search, and Wikipedia. Those lookup services see only the name being looked up (and, as with any web request, your IP address). Your account and listening history are never sent to them.

4. Notifications & local audio
Notification Access is used strictly to read media playback from the players you enable (Spotify can also show a local live preview while its switch is OFF; nothing is sent from that preview). Music folder access (optional) reads audio tags locally and never uploads files.

Update checks (at most once a day when the app opens, and whenever you tap Check for updates) contact the GitHub Releases API for this project; no personal data is sent.

5. Your control
You can clear cached artwork, export your Listening List (CSV/JSON), or revoke Notification Access at any time in Settings.
