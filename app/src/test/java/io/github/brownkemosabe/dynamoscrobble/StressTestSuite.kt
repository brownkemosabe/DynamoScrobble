package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class StressTestSuite {

    @Test
    fun trendsCalculatorHandlesTwentyThousandRowsFast() {
        val rows = ArrayList<HistoryListenRow>(20_000)
        val baseTs = 1_700_000_000L
        for (i in 0 until 20_000) {
            val artist = "Artist ${i % 120}"
            val title = "Track ${i % 600}"
            rows.add(
                HistoryListenRow(
                    id = i.toLong(),
                    source = if (i % 5 == 0) "TuneIn Radio" else "Poweramp",
                    artist = artist,
                    title = title,
                    album = "Album ${i % 40}",
                    normArtist = TrackNormalizer.normalizeArtist(artist),
                    normTitle = TrackNormalizer.normalizeTitle(title),
                    durationMs = 210_000L,
                    listenedAt = baseTs + (i * 220L),
                    recordingMbid = "",
                    releaseMbid = "",
                    spotifyUri = "",
                    genres = listOf(if (i % 2 == 0) "alternative rock" else "jazz"),
                    pillar = "",
                    theme = "",
                    loved = false,
                )
            )
        }
        val pillars = listOf(
            UserPillar(1, "Rock & Alt", listOf("rock", "alt"), 1),
            UserPillar(2, "Jazz", listOf("jazz"), 2),
        )
        val t0 = System.currentTimeMillis()
        val report = TrendsCalculator.compute(rows, emptyMap(), pillars)
        val elapsedMs = System.currentTimeMillis() - t0

        assertEquals(20_000, report.totalListens)
        assertEquals(120, report.uniqueArtists)
        assertTrue("Expected < 2500ms, took ${elapsedMs}ms", elapsedMs < 2500L)
    }

    @Test
    fun qaGateIsThreadSafeUnderConcurrentLoad() {
        val pool = Executors.newFixedThreadPool(8)
        for (i in 0 until 200) {
            pool.submit {
                DynamoQaGate.verifyScrobble(
                    ListenPayload(1_700_000_000L + i, "Artist $i", "Track $i", "Album", 200_000L)
                )
                DynamoQaGate.verifyButtonAction("ConcurrentTap", true, "#$i")
            }
        }
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        val snap = DynamoQaGate.snapshot()
        assertTrue(snap.scrobblesPassed >= 200)
        assertTrue(snap.actionsVerified >= 200)
    }

    @Test
    fun normalizerFuzzHandlesUnicodeBracketsAndBlankSafely() {
        assertEquals("", TrackNormalizer.normalizeTitle(""))
        assertEquals("", TrackNormalizer.normalizeArtist("   "))
        assertEquals("everlong", TrackNormalizer.normalizeTitle("Everlong [Deluxe Edition] (2011 Remaster)"))
        assertEquals("kun faya kun", TrackNormalizer.normalizeTitle("Kun Faya Kun (From \"Rockstar\")"))
        assertTrue(TrackNormalizer.normalizeArtist("A.R. Rahman").isNotBlank())
        assertTrue(TrackNormalizer.normalizeTitle("東京事変 - 群青日和").isNotBlank())
    }

    @Test
    fun scrobbleStateMachineSurvivesRapidToggleAndRepeatFuzz() {
        var nowMs = 10_000L
        var scrobbles = 0
        val sm = ScrobbleStateMachine(clockMs = { nowMs }, epochSec = { 1_700_000_000L + nowMs / 1000L })
        val track = TrackInfo("p/1.flac", "Artist", "Song", "Album", 120_000L) // threshold 60s

        sm.onTrackChanged(track, 0, true, MetadataRequirements())
        for (step in 1..6) {
            nowMs += 10_000L
            scrobbles += sm.onStateChanged(PlaybackState.PAUSED).count { it is EngineAction.SubmitScrobble }
            nowMs += 30_000L // paused time must NOT count
            sm.onStateChanged(PlaybackState.PLAYING)
        }
        val tick1 = sm.onScrobbleCheckTick()
        scrobbles += tick1.count { it is EngineAction.SubmitScrobble }
        assertEquals(1, scrobbles)

        // Repeat-1 at 0s -> must scrobble a second time
        sm.onTrackChanged(track, 0, true, MetadataRequirements())
        nowMs += 60_000L
        val tick2 = sm.onScrobbleCheckTick()
        scrobbles += tick2.count { it is EngineAction.SubmitScrobble }
        assertEquals(2, scrobbles)
    }

    @Test
    fun recommendationPipelineSurvivesHostileInput() {
        val rnd = java.util.Random(428)
        val sources = listOf("ListenBrainz", "Last.fm", "Music Map", "Deezer", "Unknown Source")
        val names = (0 until 400).map { "Artist ${it % 250}" } + listOf("", "   ", "Bill Evans", "bill  evans", "ÄÖÜ ✓ \u0000", "x".repeat(5000))
        val cands = (0 until 20_000).map {
            SimilarCandidate(names[rnd.nextInt(names.size)], sources[rnd.nextInt(sources.size)], rnd.nextInt(60), rnd.nextInt(60))
        }
        val t0 = System.nanoTime()
        val merged = SimilarArtistConsensus.merge(cands, "Bill Evans", exclude = setOf(TrackNormalizer.normalizeArtist("Artist 7")))
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("merge took ${ms}ms", ms < 3_000)
        assertTrue(merged.none { TrackNormalizer.normalizeArtist(it.name) == TrackNormalizer.normalizeArtist("Bill Evans") })
        assertTrue(merged.none { TrackNormalizer.normalizeArtist(it.name) == TrackNormalizer.normalizeArtist("Artist 7") })
        assertEquals(merged.size, merged.map { TrackNormalizer.normalizeArtist(it.name) }.toSet().size)
        assertTrue(merged.zipWithNext().all { (a, b) -> a.score >= b.score })
        // Hostile page content never throws and never invents names.
        assertEquals(emptyList<String>(), MusicMapParser.parse("<a id=s0>" .repeat(1000), "Bill Evans"))
        assertEquals(emptyList<String>(), MusicMapParser.parse("", ""))
        // Dedup and shuffle on large inputs.
        assertEquals(5, ThrowbackPicker.pick((1..100_000).toList(), 7L).size)
        assertEquals(0, ThrowbackPicker.pick(emptyList<Int>(), 7L).size)
        assertEquals(10, Diversify.byBucket((1..1000).map { "same" to it }, { it.first }, limit = 10).size)
    }
}
