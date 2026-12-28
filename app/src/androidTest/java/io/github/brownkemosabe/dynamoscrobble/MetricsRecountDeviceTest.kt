package io.github.brownkemosabe.dynamoscrobble

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Writes every figure on Trends, as the app works it out from the real history, to a private file for a second count by other means.
 * Reads only. Runs when asked: `am instrument -e recount 1 -e class ...MetricsRecountDeviceTest`. The file holds listening data: delete it.
 */
class MetricsRecountDeviceTest {
    @Test fun figures() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("recount") == "1")
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val db = DynamoDbHelper.get(ctx)
        val zone = ZoneId.systemDefault()
        val now = System.currentTimeMillis() / 1000L
        val tags = db.getAllArtistTagsMap()
        val pillars = db.getUserPillars()
        val engine = TagEnrichmentEngine(ctx, db)
        fun start(days: Int) = LocalDate.now(zone).minusDays(days - 1L).atStartOfDay(zone).toEpochSecond()
        val custom = TrendsRange.custom(LocalDate.now(zone).minusDays(100), LocalDate.now(zone).minusDays(41))
        fun pairs(l: List<CountShare>) = JSONArray(l.map { JSONArray(listOf(it.name, it.count)) })
        val out = JSONObject().put("now", now).put("zone", zone.id).put("stampBefore", db.historyStamp())
        for (range in listOf(7, 30, 365, -1, custom)) {
            val (a, b) = when { TrendsRange.isCustom(range) -> TrendsRange.bounds(range, zone); range > 0 -> start(range) to Long.MAX_VALUE; else -> 0L to Long.MAX_VALUE }
            val t = System.nanoTime()
            val r = db.withMusicSince(a, b) { rows -> TrendsCalculator.computeStream(rows, tags, pillars) { engine.findEnaoCoord(it) } }
            val t2 = System.nanoTime()
            val ret = db.markNew(r.returns!!.work(RecordReturns.minDays(range)), a)
            val t3 = System.nanoTime()
            out.put(if (TrendsRange.isCustom(range)) "custom" else "$range", JSONObject().put("ms", (t2 - t) / 1_000_000).put("returnsMs", (t3 - t2) / 1_000_000)
                .put("from", a).put("until", b).put("plays", r.totalListens).put("hours", r.totalHours).put("artists", r.uniqueArtists).put("tracks", r.uniqueTracks)
                .put("topArtists", pairs(r.topArtists)).put("topTracks", JSONArray(r.topTracks.map { JSONArray(listOf(it.artist, it.title, it.count)) }))
                .put("players", pairs(r.players)).put("hourly", JSONArray(r.hourlyCounts)).put("daily", JSONArray(r.dailyCounts.map { JSONArray(listOf(it.first, it.second)) }))
                .put("tagged", r.taggedListens).put("genreCount", r.genreCount).put("playerPlays", r.playerPlays).put("genres", pairs(r.genres)).put("styles", pairs(r.styles))
                .put("topAlbums", JSONArray(r.topAlbums.map { JSONArray(listOf(it.artist, it.album, it.count)) }))
                .put("newArtists", if (range == -1) -1 else db.newArtistsBetween(a, b)).put("qa", TrendsQa.returns(ret, range))
                .put("returns", JSONObject().put("songs", ret.songs).put("min", ret.minDays).put("noAlbum", ret.withoutAlbum)
                    .put("items", JSONArray(ret.items.map { JSONArray(listOf(it.sample.normArtist, it.key, it.days, it.isNew)) }))
                    .put("sitting", ret.sitting?.let { s -> JSONArray(listOf(s.songs, s.minutes ?: -1, s.plays.first().listenedAt, s.plays.size)) } ?: JSONObject.NULL)))
        }
        val w = db.weekRecap(start(7), now)
        out.put("week", JSONObject().put("plays", w.plays).put("before", w.playsBefore).put("artists", w.newArtists).put("songs", w.newSongs))
        val p = db.listeningProfile(now, zone)
        out.put("profile", JSONObject().put("current", p.streaks.current).put("longest", p.streaks.longest).put("songs", p.songs).put("artists", p.artists).put("albums", p.albums).put("top", p.obsession?.plays ?: 0))
        // Which genres each artist's tags stand for, so the second count needs only the plays.
        val names = db.withHistorySince(0L) { rows -> rows.mapTo(HashSet()) { it.normArtist to it.genres } }
        out.put("genreOf", JSONArray(names.map { (n, g) -> TagEnrichmentEngine.splitGenresAndStyles(((tags[n]?.tags ?: emptyList()) + g).distinct()).let { (b, s) -> JSONArray(listOf(n, JSONArray(g).toString(), JSONArray(b.take(3)), JSONArray(s.take(4)))) } }))
        out.put("leftOut", db.leftOutIds().size).put("today", db.musicCountSince(start(1)))
        out.put("stampAfter", db.historyStamp())
        File(ctx.cacheDir, "metrics.json").writeText(out.toString())
    }
}
