package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistAndRadioTest {
    private val now = 1_800_000_000L
    private val day = 86_400L
    private val id = "0a1b2c3d-1111-4222-8333-444455556666"
    private fun song(a: String, t: String, plays: Int, firstAgo: Long, lastAgo: Long) = SongTotals(PlaylistTrack(a, t), a.lowercase(), plays, now - firstAgo * day, now - lastAgo * day)

    @Test fun eachRecipeKeepsItsPromise() {
        val songs = listOf(song("Old", "Loved", 9, 900, 500), song("Old", "Current", 9, 900, 2), song("Old", "Hardly", 1, 900, 100), song("Fresh", "Find", 3, 20, 1), song("Rare", "Once", 1, 800, 700))
        fun names(r: Recipe) = PlaylistMaker.candidates(r, songs, now).map { it.first.track.title }
        assertEquals(listOf("Loved"), names(Recipe.REDISCOVER))
        assertEquals(listOf("Hardly"), names(Recipe.DEEPER))
        assertEquals(listOf("Find"), names(Recipe.RECENT_FINDS))
        // Everything is new to someone who has just started, so it would mean nothing.
        assertTrue(PlaylistMaker.candidates(Recipe.RECENT_FINDS, listOf(song("A", "B", 2, 10, 1)), now).isEmpty())
    }

    @Test fun aMixIsVariedRepeatableAndNeverBackToBack() {
        val from = (1..40).flatMap { a -> (1..6).map { song("Artist $a", "Song $it", it, 900, 500) to it.toDouble() } }
        val l = PlaylistMaker.compose(from, 7L)
        assertEquals(PlaylistMaker.SIZE, l.size); assertEquals(l, PlaylistMaker.compose(from, 7L)); assertFalse(l == PlaylistMaker.compose(from, 8L))
        assertTrue(l.groupBy { it.artist }.values.all { it.size <= PlaylistMaker.PER_ARTIST })
        assertTrue(l.zipWithNext().all { (a, b) -> a.artist != b.artist })
        assertTrue(PlaylistMaker.compose(emptyList(), 1L).isEmpty())
    }

    @Test fun playlistsFromOtherToolsAreRead() {
        val want = listOf("Björk" to "Jóga", "Fela Kuti" to "Water, No Get Enemy")
        val csvs = listOf(
            "Track Name,Artist Name(s),Album Name,Track URI\nJóga,Björk,Homogenic,spotify:track:abc\n\"Water, No Get Enemy\",Fela Kuti,Expensive Shit,",
            "title;artist;album\nJóga;Björk;Homogenic\nWater, No Get Enemy;Fela Kuti;",
            "#EXTM3U\n#EXTINF:305,Björk - Jóga\n/a.flac\n#EXTINF:660,Fela Kuti - Water, No Get Enemy\n/b.flac",
            """[{"title":"Jóga","artist":"Björk"},{"title":"Water, No Get Enemy","artist":"Fela Kuti"}]""",
            """{"playlist":{"title":"P","track":[{"title":"Jóga","creator":"Björk","identifier":["https://musicbrainz.org/recording/$id"]},{"title":"Water, No Get Enemy","creator":"Fela Kuti"}]}}""",
        )
        for (c in csvs) assertEquals(c, want, PlaylistReader.parse(c)!!.tracks.map { it.artist to it.title })
        assertEquals("spotify:track:abc", PlaylistReader.parse(csvs[0])!!.tracks[0].spotifyUri)
        assertEquals(id, PlaylistReader.parse(csvs[4])!!.tracks[0].recordingMbid); assertEquals("P", PlaylistReader.parse(csvs[4])!!.name)
        for (bad in listOf("", "hello", "{", "a,b\n1,2", "[]", "<html></html>")) assertNull(bad, PlaylistReader.parse(bad))
    }

    @Test fun whatIsExportedCanBeReadBack() {
        val t = listOf(PlaylistTrack("AC/DC", "It's a \"Long\" Way, Man", "TNT", id), PlaylistTrack("Кино", "Группа крови"))
        val items = t.map { it.toListItem() }
        assertEquals(t, PlaylistReader.parse(ListeningListExporter.toCsv(items))!!.tracks)
        assertEquals(t, PlaylistReader.parse(ListeningListExporter.toJson(items))!!.tracks)
        assertEquals(t.take(1), PlaylistReader.parse(ListenBrainzPlaylists.createBody("N", t, "me"))!!.tracks)
    }

    @Test fun listenBrainzGetsAPrivatePlaylistInItsOwnFormat() {
        val p = JSONObject(ListenBrainzPlaylists.createBody("My mix", listOf(PlaylistTrack("A", "T", "", id), PlaylistTrack("B", "No id")), "me")).getJSONObject("playlist")
        assertEquals("My mix", p.getString("title"))
        assertEquals(1, p.getJSONArray("track").length())
        assertEquals("https://musicbrainz.org/recording/$id", p.getJSONArray("track").getJSONObject(0).getJSONArray("identifier").getString(0))
        assertFalse(p.getJSONObject("extension").getJSONObject("https://musicbrainz.org/doc/jspf#playlist").getBoolean("public"))
        val list = ListenBrainzPlaylists.parseList("""{"playlists":[{"playlist":{"title":"Weekly","creator":"lb","identifier":"https://listenbrainz.org/playlist/$id"}},{"playlist":{"title":"bad"}}]}""")
        assertEquals(listOf(RemotePlaylist(id, "Weekly", "lb")), list); assertTrue(ListenBrainzPlaylists.parseList("busy").isEmpty())
    }

    @Test fun aKeptPlaylistComesBackExactly() {
        val p = SavedPlaylist("x", "Mix “1”", listOf(PlaylistTrack("Björk", "Jóga", "Homogenic", id, "spotify:track:a"), PlaylistTrack("愛", "T")), "lb")
        assertEquals(p, SavedPlaylist.fromJson(p.toJson())); assertNull(SavedPlaylist.fromJson("{"))
    }

    /** A stand-in for ListenBrainz: an update must never leave the account with an empty list, and never touch someone else's. */
    @Test fun updatingAddsBeforeItRemoves() {
        val calls = ArrayList<Pair<String, String>>(); var failAdd = false; var owner = "me"
        val stub = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request(); val path = req.url.encodedPath
            calls.add(path to (req.body?.let { b -> okio.Buffer().also { b.writeTo(it) }.readUtf8() } ?: ""))
            val out = when {
                path.endsWith("/create") -> """{"playlist_mbid":"$id"}"""
                req.method == "GET" -> """{"playlist":{"title":"Old","creator":"$owner","annotation":"n","track":[{},{},{}],"extension":{"e":{"public":true}}}}"""
                else -> """{"status":"ok"}"""
            }
            okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1).code(if (failAdd && "/item/add" in path) 503 else 200).message("x")
                .body(okhttp3.ResponseBody.Companion.run { out.toResponseBody(null) }).build()
        }.build()
        run {
            val api = ListenBrainzPlaylists("t", "me", stub)
            val many = (1..150).map { PlaylistTrack("A$it", "T$it", "", id) }
            assertEquals(Created(id, 150), api.create("N", many))
            assertEquals(listOf("/1/playlist/create", "/1/playlist/$id/item/add"), calls.map { it.first }); calls.clear()
            assertTrue(api.update(id, "New", many))
            assertEquals(listOf("/1/playlist/$id", "/1/playlist/$id/item/add/0", "/1/playlist/$id/item/add/100", "/1/playlist/$id/item/delete", "/1/playlist/edit/$id"), calls.map { it.first })
            assertEquals(150 to 3, JSONObject(calls[3].second).let { it.getInt("index") to it.getInt("count") })
            assertTrue(JSONObject(calls[4].second).getJSONObject("playlist").getJSONObject("extension").getJSONObject("e").getBoolean("public"))
            calls.clear(); failAdd = true
            assertEquals(Created(id, 100), api.create("N", many)); calls.clear()
            assertFalse(api.update(id, "New", many)); assertFalse(calls.any { "delete" in it.first })
            calls.clear(); failAdd = false; owner = "someone"
            assertFalse(api.update(id, "New", many)); assertEquals(1, calls.size)
        }
    }

    @Test fun coversLoadInTheOrderTheyAreSeen() {
        val p = listOf("A", "A", "A", "A", "B", "B").mapIndexed { i, l -> DiscoveryPick("a$i", "t", "", l, "") }
        assertEquals(listOf("a0", "a1", "a2", "a4", "a5", "a3"), coverOrder(p).map { it.artist })
    }

    @Test fun aLongFirstSentenceIsShortenedOnlyWhereItIsWhole() {
        assertEquals("Marcus Garvey is the third album by reggae artist Burning Spear.", DailyPicker.cardBlurb("Marcus Garvey is the third album by reggae artist Burning Spear, released in 1975 on Fox Records in Jamaica and then internationally on Island Records later in the year. The album is named after a man."))
    }

    private val coords = mapOf("post-rock" to (0.5 to 0.5), "progressive rock" to (0.45 to 0.5), "neoclassical" to (0.55 to 0.5), "jazz" to (0.1 to 0.1), "soul jazz" to (0.12 to 0.12), "r&b" to (0.9 to 0.9))

    @Test fun radioNamesKeepTheSpellingListenBrainzKnows() {
        for (t in coords.keys) assertEquals(t, DriftSuggestion.tagOf(DriftSuggestion.display(t), coords.keys))
        assertEquals("R&B", DriftSuggestion.display("r&b"))
    }

    @Test fun radiosFollowTheLatestListening() {
        val tags = mapOf("p" to listOf("Progressive Rock"), "n" to listOf("neoclassical"), "j" to listOf("jazz"))
        fun pick(plays: List<Pair<String, Long>>) = RadioChoices.pick(plays, { tags[it].orEmpty() }, coords, setOf("jazz", "neoclassical", "progressive rock"))
        val old = List(60) { "p" to 25 * day } + List(50) { "n" to 25 * day }
        assertEquals(listOf("progressive rock", "neoclassical"), pick(old).filter { !it.near }.map { it.tag })
        assertTrue(pick(old).any { it.near && it.tag == "post-rock" })
        // A dozen jazz plays today outweigh a hundred from last month.
        val today = pick(old + List(12) { "j" to 3_600L })
        assertEquals("jazz", today.first().tag); assertTrue(today.any { it.near && it.tag == "soul jazz" })
        assertTrue(pick(emptyList()).isEmpty())
    }
}
