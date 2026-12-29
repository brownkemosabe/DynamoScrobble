# Privacy Policy

This is the same text shown in the app under Settings > About > Privacy Policy.

DynamoScrobble is an independent, free, open-source project (GPL-3.0) with no ads, no subscription and no company behind it. Listening analysis stays on your device, and no analytical data is used for advertising, tracking, or profiling.

1. On-device storage
Your scrobble history, Listening List, taste trends, and cached artwork stay on your phone in private app storage (a SQLite database, dynamoscrobble.db, plus a small image cache) with Android cloud backup disabled (allowBackup=false).

2. Accounts & tokens
Your ListenBrainz token, Last.fm session/API keys, and Discogs token are encrypted with Android Keystore AES-256-GCM and sent only to the service you choose to connect. You can export your settings and these keys as one file encrypted with a passphrase you choose; it is written only to the folder you pick, and DynamoScrobble never uploads it. If you tap Love on a song, that choice is kept on your phone and, when ListenBrainz is connected and the song has a MusicBrainz match, sent to your ListenBrainz page. Playlists you make stay on your phone. One is sent to your ListenBrainz account, as a private playlist, only when you choose to send it and confirm. If you delete a play in History and confirm, the app asks ListenBrainz to delete that listen from your account and removes it from your phone.

3. On-demand metadata & artwork
When loading Trends, Discover, or album covers, the app sends only artist, album, track, or style queries to ListenBrainz (public metadata and similar-artist lookups), MusicBrainz, Cover Art Archive, Discogs and Wikipedia. DynamoScrobble never fetches or scrapes Bandcamp pages or APIs; Bandcamp buttons only open bandcamp.com in your browser or the Bandcamp app when you tap them. Today in Music History also reads the public page for the day on onthisday.com; only the date is sent. For a song's cover, ListenBrainz may name the matching Spotify track, and the app asks Spotify's public oEmbed page for its cover; no Spotify account or login is used. Those lookup services see only the name or link being looked up (and, as with any web request, your IP address). Your account and listening history are never sent to them. ListenBrainz is the exception, because it is your own account: the app reads your listens, statistics, recommendations, new releases, playlists and loved songs by your username, and some of these requests, genre radio and song lookups carry your ListenBrainz token. Today's Picks (Artist and Album of the Day) are chosen on your phone from your own history; only the chosen artist or album name is looked up for its description and cover. If you add a Discogs token, the app also reads your own Discogs collection and wantlist to shape recommendations; that stays on your phone.

4. Notifications & local audio
Notification Access is used strictly to read media playback from the players you enable. For YouTube, the title, channel and length are checked on the phone to tell music from other videos. When only the title looks like a song, its artist and title are looked up on ListenBrainz or MusicBrainz, and nothing is stored or sent to your account unless the song exists there. Playback is read only while a player is active, and the app sleeps again shortly after the music stops (Spotify can also show a local live preview while its switch is OFF; nothing is sent from that preview). Plays from any local music player on your phone are recorded; other apps are read only if you enable them. Music folder access (optional) reads audio tags locally and never uploads files. A history file you choose to import (JSON, JSONL or CSV) is read once on your phone, shown to you in a preview, and never uploaded or copied elsewhere.

Update checks (at most once a day, also in the background unless you turn that off in Settings, and whenever you tap Check for updates) contact the GitHub Releases API for this project; no personal data is sent.

5. Your control
You can clear cached artwork, export every play you have recorded (ListenBrainz format or CSV), export your Listening List (CSV, JSON or a ListenBrainz playlist file), or revoke Notification Access at any time in Settings.
