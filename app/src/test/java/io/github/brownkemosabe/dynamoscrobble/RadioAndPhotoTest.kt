package io.github.brownkemosabe.dynamoscrobble

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioAndPhotoTest {
    private val day = 86_400L
    private val tags = mapOf("r" to listOf("rock", "classic rock", "hard rock"), "j" to listOf("jazz", "soul jazz"), "s" to listOf("soul", "funk"), "e" to listOf("electronic"), "a" to listOf("ambient"))
    private fun pick(vararg plays: Pair<String, Int>, known: Set<String> = emptySet()) =
        RadioChoices.pick(plays.flatMap { (a, n) -> List(n) { a to day } }, { tags[it].orEmpty() }, known)

    @Test fun radiosAreBroadAndEveryKindOfMusicGetsATurn() {
        val c = pick("r" to 90, "j" to 20, "s" to 10, "e" to 5, "a" to 3)
        val now = c.filter { !it.near }.map { it.tag }
        assertTrue(now.toString(), now.size >= 6)
        assertTrue(now.toString(), now.take(4).containsAll(listOf("rock", "jazz", "soul")))
        assertTrue(c.count { it.near } >= 4)
        assertEquals(c.map { GenreRoots.key(it.tag) }.distinct().size, c.size)
    }

    @Test fun aNewListenerStillGetsAChoice() {
        val c = pick("r" to 2)
        assertTrue(c.size >= 8); assertEquals("rock", c.first().tag)
        assertTrue(pick().isEmpty())
    }

    @Test fun bandcampOffersAtLeastTwoOfTheListenersGenres() {
        assertEquals(listOf("Rock", "Jazz"), BandcampRecs.topGenres(listOf("Rock", "Jazz"), listOf("Folk")))
        assertEquals(listOf("Rock", "Folk"), BandcampRecs.topGenres(listOf("Rock", "rock", ""), listOf("Rock", "Folk", "Jazz")))
        assertEquals(4, BandcampRecs.topGenres(List(9) { "Genre $it" }, emptyList()).size)
        assertTrue(BandcampRecs.topGenres(emptyList(), listOf("", "!!")).isEmpty())
    }

    private val a = "aaaaaaaa-0000-4000-8000-000000000001"
    private val b = "aaaaaaaa-0000-4000-8000-000000000002"

    @Test fun aScreenOfArtistsSharesOneRequestPerStep() = runBlocking {
        val asked = java.util.Collections.synchronizedList(ArrayList<String>())
        val p = ArtistPhotos(CoroutineScope(Dispatchers.Default)) { url ->
            asked.add(url)
            if ("listenbrainz" in url) """[{"artist_mbid":"$a","rels":{"wikidata":"https://www.wikidata.org/wiki/Q5"}},{"artist_mbid":"$b","rels":{}}]"""
            else """{"entities":{"Q5":{"claims":{"P18":[{"rank":"normal","mainsnak":{"datavalue":{"value":"Ada Moss live (2019).jpg"}}}]}}}}"""
        }
        val (x, y) = listOf(a, b).map { async { p.photo(it) } }.awaitAll()
        assertEquals("https://commons.wikimedia.org/wiki/Special:FilePath/Ada_Moss_live_%282019%29.jpg?width=250", x.url)
        assertNull(y.url); assertTrue(!y.failed); assertEquals(2, asked.size)
    }

    @Test fun logosAndBrokenAnswersGiveNoPhoto() = runBlocking {
        fun names(v: String) = ArtistPhotos.photoNames("""{"entities":{"Q5":{"claims":{"P18":[{"mainsnak":{"datavalue":{"value":"$v"}}}]}}}}""")
        for (bad in listOf("Ada Moss logo.png", "Signature of Ada.jpg", "song.ogg", "a|b.jpg", "x")) assertTrue(bad, names(bad)!!.isEmpty())
        assertEquals(1, names("Ada Moss.jpg")!!.size)
        // An error page says nothing about the artist, so it must not be kept as "no photo".
        assertNull(ArtistPhotos.photoNames("<html>")); assertNull(ArtistPhotos.wikidataIds("{}"))
        assertTrue(ArtistPhotos(CoroutineScope(Dispatchers.Default)) { null }.photo(a).failed)
        assertNull(ArtistPhotos(CoroutineScope(Dispatchers.Default)) { error("not asked") }.photo("../../x").url)
    }

    @Test fun aSleeveComesFromAnAlbumTheArtistLeads() {
        fun rec(who: String, caa: Long, type: String) = """{"artists":[{"artist_mbid":"$who"}],"caa_id":$caa,"caa_release_mbid":"$a","type":"$type"}"""
        fun of(vararg r: String) = ArtistPhotos.ownSleeves("""[{"artist_mbid":"$a","release_group":[${r.joinToString(",")}]}]""")!![a]
        assertEquals("https://coverartarchive.org/release/$a/7-250.jpg", of(rec(b, 3, "Album"), rec(a, 0, "Album"), rec(a, 5, "Single"), rec(a, 7, "Album")))
        assertNull(of(rec(b, 3, "Album"))); assertNull(of()); assertNull(ArtistPhotos.ownSleeves("{\"code\":401}"))
    }

    @Test fun aSequelKeepsItsOwnSoundtrack() {
        assertEquals("Star Wars: The Empire Strikes Back", FastCovers.soundtrackOf("Star Wars: The Empire Strikes Back - Original Motion Picture Soundtrack"))
        assertEquals("Star Wars: The Force Awakens", FastCovers.soundtrackOf("Star Wars: The Force Awakens Original Motion Picture Soundtrack"))
        assertEquals("Easy Rider", FastCovers.soundtrackOf("Easy Rider (Music From The Soundtrack)"))
        assertEquals("Some Film", FastCovers.soundtrackOf("Some Film: Music from the Motion Picture"))
        assertNull(FastCovers.soundtrackOf("Songs: Ohia"))
    }

    private fun track(artist: String, title: String, id: String, lane: String = "Deep Cuts") = DiscoveryPick(artist, title, "Night Tapes", lane, "", recordingMbid = id)
    private fun file(caa: Long) = org.json.JSONObject("""{"artist":{"name":"Ada Moss","artists":[{"name":"Ada Moss","artist_mbid":"$a"}]},"release":{"name":"First Light","caa_id":$caa,"caa_release_mbid":"$b"},"tag":{"artist":[{"tag":"jazz","count":3,"genre_mbid":"g","artist_mbid":"$a"}]}}""")

    @Test fun aTrackBringsItsOwnSleeveAndABootlegGoesLast() {
        val out = PickSleeves.settle(listOf(track("Ada Moss", "Bootleg", a), track("Ada Moss", "Real", b), track("Bo Lind", "Unknown", "")), mapOf(a to file(0), b to file(9)))
        assertEquals(listOf("Real", "Unknown", "Bootleg"), out.map { it.title })
        assertEquals("https://coverartarchive.org/release/$b/9-250.jpg", out[0].imageUrl); assertEquals("First Light", out[0].album); assertEquals(listOf("Jazz"), out[0].genres)
        assertEquals("Night Tapes", out[2].album); assertEquals("", out[2].imageUrl)
    }

    @Test fun aRowWhoseServiceWasSlowStays() {
        val old = listOf(track("A", "1", "", "Pathbreaking"), track("B", "2", "", "Deep Cuts"), track("C", "3", "", "Today History"), track("D", "4", "", "Pathbreaking"))
        val fresh = listOf(track("E", "5", "", "Deep Cuts"), track("D", "4", "", "Fresh"))
        assertEquals(listOf("5", "4", "1"), RefreshPolicy.keepRows(fresh, old).map { it.title })
    }

    @Test fun aCroonerIsNotCloseToAFunkSinger() {
        assertTrue(ReasonCheck.unrelated(listOf("soul", "funk", "contemporary r&b"), listOf("easy listening", "swing", "vocal jazz")))
        assertTrue(!ReasonCheck.unrelated(listOf("soul", "funk", "pop"), listOf("disco", "soul", "r&b")))
    }

    @Test fun aJointCreditLeadsToTheFirstPerson() {
        assertEquals(a, ArtistPhotos.leadArtist("""{"$b":{"artist":{"artists":[{"artist_mbid":"$a"},{"artist_mbid":"$b"}]}}}""", b))
        assertNull(ArtistPhotos.leadArtist("{}", b))
    }

    @Test fun theRoomAroundEveryTabIsTheSame() {
        val widths = listOf(67f, 101f, 143f); val room = 574f
        val x = NavSpacing.shifts(widths, room); val slot = room / 3
        val left = widths.indices.map { slot * (it + 0.5f) + x[it] - widths[it] / 2 }
        val gaps = listOf(left[0], left[1] - left[0] - widths[0], left[2] - left[1] - widths[1], room - left[2] - widths[2])
        for (g in gaps) assertEquals(gaps[0], g, 0.01f)
        // With the bar's own padding the room at both ends still matches the room between.
        val p = NavSpacing.shifts(widths, room, 20f)
        val at = widths.indices.map { 20f + slot * (it + 0.5f) + p[it] - widths[it] / 2 }
        val seen = listOf(at[0], at[1] - at[0] - widths[0], at[2] - at[1] - widths[1], room + 40f - at[2] - widths[2])
        for (g in seen) assertEquals(seen[0], g, 0.01f)
        assertEquals(listOf(0f, 0f, 0f), NavSpacing.shifts(listOf(300f, 300f, 300f), room)) // no room left: untouched
        assertTrue(NavSpacing.shifts(emptyList(), room).isEmpty())
    }

    @Test fun weeklyListsAreFoundBehindTheYearlyOnes() {
        val all = listOf("Top Discoveries of 2026 for x", "Top Missed Recordings of 2026 for x", "Daily Jams for x", "Weekly Jams for x, week of", "Weekly Exploration for x", "Weekly Jams for x, week before")
        assertEquals(listOf("Weekly Exploration", "Weekly Jams"), WeeklyLists.first(all) { it }.map(WeeklyLists::label))
        assertEquals("Top Discoveries", WeeklyLists.label(all[0])); assertEquals("Made for you", WeeklyLists.label("Something new"))
    }

    @Test fun onlyTiesInMusicAreAReasonToListen() {
        fun rels(vararg t: String) = """{"relations":[${t.mapIndexed { i, x -> """{"type":"$x","artist":{"name":"Person $i"}}""" }.joinToString(",")}]}"""
        val got = DiscoveryEngine.parseMusicBrainzArtistRelsJson(rels("married", "member of band", "parent", "collaboration"), "Ada Moss", 5)
        assertEquals(listOf("Shared a band with Ada Moss", "Made records with Ada Moss"), got.map { it.reason })
    }

    @Test fun aRenamedPlayerIsKnownByItsOwnName() {
        val apps = mapOf("com.mod.pamp" to "Poweramp", "x.y.z" to "Poweramp Full Mod", "a.b" to "PlayerPro", "c.d" to "Music", "e.f" to "Powerampere", "com.spotify.music" to "Poweramp", "com.maxmpz.audioplayer" to "Poweramp")
        assertEquals(mapOf("com.mod.pamp" to "Poweramp", "x.y.z" to "Poweramp", "a.b" to "PlayerPro"), LocalPlayers.renamedAmong(apps))
    }

    @Test fun theArtistMostOfTheListenersPlaysNameIsMeant() {
        assertEquals(a, ArtistIds.mostNamed(listOf(b, a, a, "", "junk"))); assertNull(ArtistIds.mostNamed(listOf("", "x")))
    }

    @Test fun aCommonsPhotoLeadsToItsAuthorAndOthersDoNot() {
        assertEquals("https://commons.wikimedia.org/wiki/File:Ada_Moss.jpg", ArtistPhotos.creditPage("https://commons.wikimedia.org/wiki/Special:FilePath/Ada_Moss.jpg?width=250"))
        assertEquals("https://commons.wikimedia.org/wiki/File:Ada_Moss.jpg", ArtistPhotos.creditPage("https://thumb.wikimedia.org/wikipedia/commons/thumb/0/0b/Ada_Moss.jpg/250px-Ada_Moss.jpg?x=1"))
        assertNull(ArtistPhotos.creditPage("https://thumb.wikimedia.org/wikipedia/en/thumb/2/20/Sleeve.jpg/250px-Sleeve.jpg")); assertNull(ArtistPhotos.creditPage(""))
    }
}
