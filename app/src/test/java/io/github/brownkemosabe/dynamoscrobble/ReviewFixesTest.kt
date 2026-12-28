package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ReviewFixesTest {
    private val min = 60_000L

    @Test fun aLongPieceOnASelfTitledAlbumIsMusicInAMusicApp() {
        assertFalse(MediaMetadataParser.spokenEpisode("Ash Ra Tempel", "Traummaschine", "Ash Ra Tempel", 25 * min, byLength = false))
        assertFalse(MediaMetadataParser.spokenEpisode("Someone", "Long Piece", "", 25 * min, byLength = false))
        assertTrue("still by length elsewhere", MediaMetadataParser.spokenEpisode("Some Show", "Something", "Some Show", 40 * min))
        assertTrue("a podcast by name", MediaMetadataParser.spokenEpisode("Some Podcast", "Something", "Some Podcast", 40 * min, byLength = false))
    }

    @Test fun severalNamesInOneCreditMayBeLongTogether() {
        assertTrue(YoutubeMusicGate.plausibleCredit("Floating Points, Pharoah Sanders & The London Symphony Orchestra"))
        assertTrue(YoutubeMusicGate.countsAsMusic("youtube", "Floating Points, Pharoah Sanders & The London Symphony Orchestra", "Movement 1", ""))
        assertFalse(YoutubeMusicGate.plausibleCredit("AOC wants a Senate seat, and here is what everyone in the whole party thinks about that"))
    }

    @Test fun aChannelWhosePlaysAreAllLeftOutIsNotCalledMusic() {
        fun c(plays: Int, single: Int) = MusicRule.Channel("therapy", "Therapy?", plays, plays, false, 0, single)
        assertFalse(c(5, 5).music)
        assertTrue(c(5, 4).music)
        assertTrue(c(5, 0).music)
    }

    @Test fun aCancelledCallDoesNotWaitAtTheDoor() {
        val door = OneDoor(waitMs = 8_000L)
        val inside = CountDownLatch(1); val leave = CountDownLatch(1)
        // The first request holds the door while it is still opening its connection.
        val client = okhttp3.OkHttpClient.Builder().addInterceptor(door).eventListenerFactory { door.listener }.retryOnConnectionFailure(false)
            .dns(object : okhttp3.Dns { override fun lookup(hostname: String): List<java.net.InetAddress> { inside.countDown(); leave.await(9, TimeUnit.SECONDS); throw java.net.UnknownHostException("test") } }).build()
        fun call() = client.newCall(okhttp3.Request.Builder().url("http://one.test/").build())
        val first = Thread { runCatching { call().execute().close() } }.apply { start() }
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        val second = call(); val done = CountDownLatch(1)
        Thread { runCatching { second.execute().close() }; done.countDown() }.start()
        Thread.sleep(250)
        assertEquals("waiting", 1L, done.count)
        second.cancel()
        assertTrue("left at once", done.await(1_500, TimeUnit.MILLISECONDS))
        leave.countDown(); first.join(5_000)
    }

    @Test fun aRowSaysOnlyWhatIsTrueOfEveryCard() {
        fun row(vararg r: String) = seedSubtitle(r.map { DiscoveryPick(artist = "A", title = "B", album = "", lane = "Builds On", reason = it) }, "general")
        assertEquals("Because you played Tern lately and play a lot of Rock", row("Similar to Tern", "Similar to Tern", "Because you play a lot of Rock"))
        assertEquals("Because you played Tern and Halden lately", row("Similar to Tern", "Fans of Halden"))
        assertEquals("Because you play a lot of Jazz", row("From the free jazz side of your Jazz listening"))
        assertEquals("general", row("Similar to Tern", "Sits between Tern and Halden (dub)"))
        assertEquals("general", row("Similar to A", "Similar to B", "Similar to C", "Similar to D", "Similar to E"))
        assertEquals("general", row())
    }

    @Test fun aCardNeverBorrowsAGenre() {
        val muse = DiscoveryPick(artist = "Muse", title = "Muse", album = "", lane = "Recommended Artists", reason = "Fans of The Black Keys", entityType = "artist")
        val tags = mapOf(TrackNormalizer.normalizeArtist("The Black Keys") to listOf("blues"))
        assertEquals("nothing known: no genre", "", CardGenre.of(muse, { tags[it] }, emptyMap()))
        assertEquals("its own once found", "Rock", CardGenre.of(muse, { (tags + ("muse" to listOf("rock")))[it] }, emptyMap()))
        assertTrue(CardGenre.wanted(muse)); assertFalse(CardGenre.wanted(muse.copy(genres = listOf("Rock"))))
        assertFalse("an event is not a musician", CardGenre.wanted(muse.copy(entityType = "history", kind = "Release")))
    }

    @Test fun anEventHeadlineIsNotAnArtist() {
        val e = DiscoveryPick(artist = "Kiss", title = "Kiss", album = "", lane = "Today History", reason = "Prince releases the single", entityType = "history", kind = "Release")
        assertEquals("", CardGenre.of(e, { listOf("rock") }, emptyMap()))
        assertEquals("Rock", CardGenre.of(e.copy(artist = "Born today: Paul Stanley", kind = "Birthday"), { listOf("rock") }, emptyMap()))
    }
}
