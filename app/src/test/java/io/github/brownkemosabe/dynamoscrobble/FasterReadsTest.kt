package io.github.brownkemosabe.dynamoscrobble

import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reads that were made quicker give the same answers as the slow way they replace. */
class FasterReadsTest {
    private class Row(val name: String, val title: String, val source: String, val mbid: String, val at: Long) {
        val artist = TrackNormalizer.normalizeArtist(name)
    }

    /** The channels as they were worked out before: newest play first, every play judged. */
    private fun slowly(rows: List<Row>): Set<MusicRule.Channel> = rows.sortedByDescending { it.at }.groupBy { it.artist }.map { (a, l) ->
        val video = l.filter { MusicRule.isVideoSite(it.source) }
        MusicRule.Channel(a, l[0].name, l.size, video.size, l.any { it.mbid.isNotBlank() },
            video.filter { MusicRule.spokenTitle(it.title) }.map { TrackNormalizer.normalizeTitle(it.title) }.toSet().size,
            l.count { it.mbid.isBlank() && !YoutubeMusicGate.countsAsMusic(it.source, it.name, it.title, "") })
    }.toSet()

    private fun tally(rows: List<Row>) = ChannelTally().also { t ->
        for (r in rows) t.add(r.artist, r.name, r.title, TrackNormalizer.normalizeTitle(r.title), r.source, r.mbid.isNotBlank(), r.at)
    }.channels().toSet()

    @Test fun channelsAreTheSameInAnyOrder() {
        val names = listOf("Example Host", "EXAMPLE HOST", "The Paper Kites Club", "Who? Is: This", "", "  ", "\u0000'; DROP TABLE x;--", "Ünïcødé \uD83C\uDFB5", "x".repeat(400), "Sample Podcast")
        val titles = listOf("Blue Door", "Guest One (Full Episode)", "Guest One - full episode", "Podcast", "ep. 12", "", "%_'\"", "\uD83C\uDFB5", "Blue Door (Live)")
        val sources = listOf("youtube.com", "YouTube Music", "Poweramp", "spotify.com", "")
        for (seed in 1..40) {
            val rnd = Random(seed)
            val rows = List(300) { Row(names.random(rnd), titles.random(rnd), sources.random(rnd), if (rnd.nextInt(12) == 0) "id" else "", 1_000L + it) }
            val want = slowly(rows)
            assertEquals(want, tally(rows)); assertEquals(want, tally(rows.shuffled(rnd))); assertEquals(want, tally(rows.sortedBy { it.title }))
        }
        assertTrue(ChannelTally().channels().isEmpty())
    }

    @Test fun channelGoesByItsNewestName() {
        val t = ChannelTally()
        t.add("a", "Old Name", "One", "one", "youtube.com", false, 5L)
        t.add("a", "New Name", "Two", "two", "Poweramp", false, 9L)
        t.add("a", "Oldest Name", "Three", "three", "youtube.com", false, -3L)
        assertEquals("New Name", t.channels().single().name)
    }

    @Test fun onlyVideosTalkAppsAndEpisodesDependOnAnId() {
        for (s in listOf("youtube.com", "YouTube Music (Live)", "Pocketcasts", "com.netflix.mediaclient")) assertTrue(s, MusicRule.idDecides(s, ""))
        assertTrue(MusicRule.idDecides("spotify.com", "spotify:episode:1")); assertTrue(MusicRule.idDecides("spotify.com", "https://open.spotify.com/show/1"))
        for (s in listOf("Poweramp", "spotify.com", "TuneIn Radio", "", "'; --")) assertFalse(s, MusicRule.idDecides(s, "spotify:track:1"))
    }

    @Test fun pagesReadEveryRowOnce() {
        for (n in listOf(0, 1, 2, 3, 4, 6, 7, 100)) {
            val rows = (1..n).toList(); val got = ArrayList<Int>(); var asked = 0
            eachPage<Int>(3) { after ->
                asked++
                val page = rows.filter { after == null || it > after }.take(3)
                got.addAll(page); page.size to page.lastOrNull()
            }
            assertEquals(rows, got); assertEquals(n / 3 + 1, asked)
        }
    }

    @Test fun pagesEndWhenAKeyDoesNotMoveOn() {
        var asked = 0
        eachPage<String>(3) { asked++; 3 to "same" }
        assertEquals(2, asked)
        asked = 0
        eachPage<String>(3) { asked++; 3 to null }
        assertEquals(1, asked)
    }

    @Test fun aKeptValueIsReadAgainOnlyWhenItsTableChanges() {
        val version = AtomicLong(0L); var reads = 0
        val memo = VersionedMemo<List<Int>> { version.get() }
        val a = memo.get { reads++; listOf(1) }
        assertSame(a, memo.get { reads++; listOf(2) }); assertEquals(1, reads)
        version.incrementAndGet()
        assertEquals(listOf(3), memo.get { reads++; listOf(3) }); assertEquals(2, reads)
        // A write during the read: that answer is not kept as the new state.
        version.incrementAndGet()
        memo.get { version.incrementAndGet(); listOf(4) }
        assertEquals(listOf(5), memo.get { listOf(5) })
        // A read that fails keeps nothing.
        version.incrementAndGet()
        assertTrue(runCatching { memo.get { error("disk") } }.isFailure)
        assertEquals(listOf(6), memo.get { listOf(6) })
    }

    @Test fun manyAskingAtOnceShareOneRead() {
        val reads = AtomicInteger(); val memo = VersionedMemo<String> { 7L }
        val all = List(8) { Thread { repeat(50) { memo.get { reads.incrementAndGet(); Thread.sleep(20); "x" } } }.apply { start() } }
        all.forEach { it.join() }
        assertEquals(1, reads.get())
    }

    @Test fun cancellingStopsTheReadAndDropsItsError() = runBlocking {
        val started = CountDownLatch(1); val stopped = CountDownLatch(1); val went = AtomicBoolean(false)
        val job = launch(Dispatchers.Default) {
            stoppable<Unit>({ stopped.countDown() }) { started.countDown(); check(stopped.await(5, TimeUnit.SECONDS)); throw IllegalStateException("stopped") }
            went.set(true)
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertEquals(0L, stopped.count); assertTrue(job.isCancelled); assertFalse(went.get())
    }

    @Test fun aReadLeftAloneAnswersOrFailsAsBefore() = runBlocking {
        val stops = AtomicInteger()
        assertEquals(4, stoppable({ stops.incrementAndGet() }) { 4 })
        assertEquals("disk", runCatching { stoppable({ stops.incrementAndGet() }) { error("disk") } }.exceptionOrNull()?.message)
        assertEquals(0, stops.get())
    }

    /** The match as it was made before, with every pattern built again for every tag. */
    private fun slowFind(map: Map<String, EnaoCoord>, tags: List<String>): EnaoCoord? {
        for (t in tags) map[t.lowercase(Locale.US)]?.let { return it }
        val keys = map.entries.sortedByDescending { it.key.length }
        for (t in tags) keys.firstOrNull { (k, _) -> k.length >= 4 && Regex("\\b${Regex.escape(k)}\\b").containsMatchIn(t.lowercase(Locale.US)) }?.let { return it.value }
        return null
    }

    @Test fun genresMatchAsBefore() {
        val file = listOf("src/main/assets/enao_genres.json", "app/src/main/assets/enao_genres.json").map { java.io.File(it) }.first { it.exists() }
        val o = JSONObject(file.readText()).getJSONObject("genres")
        val map = LinkedHashMap<String, EnaoCoord>()
        for (k in o.keys()) o.getJSONObject(k).let { map[k.lowercase(Locale.US)] = EnaoCoord(it.getDouble("x"), it.getDouble("y"), it.optString("cluster", "")) }
        // Names a pattern could trip over, and two of one length.
        map["a+b (c)"] = EnaoCoord(.1, .1, "odd"); map["\\e\\q"] = EnaoCoord(.2, .2, "odd"); map["abcd"] = EnaoCoord(.3, .3, "first"); map["efgh"] = EnaoCoord(.4, .4, "second")
        val words = map.keys.toList() + listOf("nordic", "post", "neo", "", " ", "_", "É", "folk_metal", "folké", "rap", "(", "[", "\\E", "efgh abcd", "\u0000", "\uD83C\uDFB5")
        val fast = GenreMatcher(map); val rnd = Random(4)
        repeat(4_000) {
            val tags = List(rnd.nextInt(0, 5)) { List(rnd.nextInt(1, 4)) { words.random(rnd).let { w -> if (rnd.nextBoolean()) w.uppercase(Locale.US) else w } }.joinToString(listOf(" ", "-", "", "_").random(rnd)) }
            assertEquals(tags.toString(), slowFind(map, tags), fast.find(tags))
        }
        assertNull(fast.find(emptyList())); assertNull(GenreMatcher(emptyMap()).find(listOf("jazz")))
        assertNull(fast.find(listOf("zzz"))); assertNull("the same answer when asked again", fast.find(listOf("zzz")))
    }
}
