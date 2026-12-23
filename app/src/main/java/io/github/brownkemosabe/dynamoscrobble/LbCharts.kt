package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONArray
import org.json.JSONObject

data class LbGenreHour(val genre: String, val hour: Int, val listens: Long)
data class LbArtistPoint(val artist: String, val unit: String, val listens: Long)
data class LbArtistTrend(val artist: String, val total: Long, val perUnit: List<Long>)
data class LbDayPart(val name: String, val total: Long, val genres: List<Pair<String, Long>>)

/** Parsing and shaping for the three online-account charts. Pure, so it is unit-tested without a phone. */
object LbCharts {
    fun rangeName(days: Int) = when (days) { 7 -> "week"; 30 -> "month"; 365 -> "year"; else -> "all_time" }

    private fun items(body: String, name: String): List<JSONObject> = runCatching {
        val arr: JSONArray = JSONObject(body).getJSONObject("payload").getJSONArray(name)
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }.getOrDefault(emptyList())

    /** Listens per decade, oldest first, from per-year counts. */
    fun parseDecades(body: String): List<Pair<Int, Long>> = items(body, "era_activity")
        .map { it.optInt("year", 0) to it.optLong("listen_count", 0L) }
        .filter { it.first in 1880..2100 && it.second > 0L }
        .groupBy({ it.first / 10 * 10 }, { it.second })
        .map { it.key to it.value.sum() }.sortedBy { it.first }

    fun parseGenreHours(body: String): List<LbGenreHour> = items(body, "genre_activity")
        .map { LbGenreHour(it.optString("genre").trim(), it.optInt("hour", -1), it.optLong("listen_count", 0L)) }
        .filter { it.genre.isNotEmpty() && it.hour in 0..23 && it.listens > 0L }

    fun parseArtistPoints(body: String): List<LbArtistPoint> = items(body, "artist_evolution_activity")
        .map { LbArtistPoint(it.optString("artist_name").trim(), it.optString("time_unit").trim(), it.optLong("listen_count", 0L)) }
        .filter { it.artist.isNotEmpty() && it.unit.isNotEmpty() && it.listens > 0L }

    /** Four six-hour parts of the local day, each with its three most played genres. Server hours are UTC. */
    fun dayParts(rows: List<LbGenreHour>, utcOffsetMinutes: Int): List<LbDayPart> {
        val names = listOf("Night", "Morning", "Afternoon", "Evening")
        val byPart = rows.groupBy { (((it.hour * 60 + utcOffsetMinutes) % 1440 + 1440) % 1440) / 360 }
        return names.mapIndexed { i, name ->
            val list = byPart[i].orEmpty()
            val genres = list.groupBy({ it.genre }, { it.listens }).map { it.key to it.value.sum() }
                .sortedByDescending { it.second }
            val total = genres.sumOf { it.second }
            // A genre needs 2 plays and 5% of the slot: one stray community tag on one artist is noise.
            LbDayPart(name, total, genres.filter { it.second >= 2 && it.second * 20 >= total }.take(3))
        }
    }

    private val ORDERED = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
        "january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december")

    private fun unitOrder(unit: String): Int =
        unit.toIntOrNull() ?: ORDERED.indexOf(unit.lowercase(java.util.Locale.US))

    /** Adds the steps nobody played in, so two days a week apart are not drawn side by side. */
    private fun fillSteps(present: List<String>): List<String> {
        if (present.size < 2) return present
        val numbers = present.map { it.toIntOrNull() }
        if (numbers.all { it != null }) {
            // Days of a month start at 1; years start at the first one heard.
            val first = if (numbers.first()!! <= 31) 1 else numbers.first()!!
            return (first..numbers.last()!!).map { it.toString() }
        }
        val at = present.map { ORDERED.indexOf(it.lowercase(java.util.Locale.US)) }
        if (at.any { it < 0 }) return present
        val start = if (at.first() < 7) 0 else 7
        return (start..at.last()).map { i -> ORDERED[i].replaceFirstChar { it.uppercase() } }
    }

    /** The first and last moment the server's figures cover, in seconds; null when it does not say. */
    fun parsePeriod(body: String): Pair<Long, Long>? = runCatching {
        val p = JSONObject(body).getJSONObject("payload")
        val from = p.getLong("from_ts"); val to = p.getLong("to_ts")
        if (from > 0L && to > from) from to to else null
    }.getOrNull()

    /** The most played artists, each with its listens in every time step, in calendar order. */
    fun artistTrends(points: List<LbArtistPoint>, top: Int = 5): Pair<List<String>, List<LbArtistTrend>> {
        val units = fillSteps(points.map { it.unit }.distinct().sortedBy { unitOrder(it) })
        val trends = points.groupBy { it.artist }.map { (artist, list) ->
            val perUnit = units.map { u -> list.filter { it.unit == u }.sumOf { it.listens } }
            LbArtistTrend(artist, perUnit.sum(), perUnit)
        }.filter { TrendsQa.realName(it.artist) }.sortedByDescending { it.total }.take(top)
        return TrendsQa.evolution(units, trends)
    }
}
