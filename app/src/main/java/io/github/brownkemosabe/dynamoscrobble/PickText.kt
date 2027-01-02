package io.github.brownkemosabe.dynamoscrobble

import java.util.Locale

/**
 * Plain-language text for pick cards and the pick sheet. Pure functions, no Android types, so they are unit-tested.
 * Rule: no service names on cards or sheets. Those belong in Settings, Credits, onboarding and privacy text only.
 */
object PickText {
    private val MONTHS = arrayOf(
        "January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November", "December",
    )

    /** Names that must never reach a card or pick sheet. */
    val SERVICE_NAMES = Regex("ListenBrainz|Music ?Map|Deezer|Last\\.?fm|Discogs|MusicBrainz|iTunes|Wikipedia", RegexOption.IGNORE_CASE)

    fun mentionsService(text: String): Boolean = SERVICE_NAMES.containsMatchIn(text)

    /** Drops " • Deezer, ListenBrainz" style tails that older saved picks carry. Keeps every other part untouched. */
    /** Reasons written by earlier versions that claimed a likeness nothing had checked. */
    private val UNCHECKED_CLAIM = Regex("^(?:Deep cut in the vein of .+|Rare .+ cuts most listeners miss)$")

    fun scrubSources(text: String): String {
        if (UNCHECKED_CLAIM.matches(text.trim())) return ""
        if (!mentionsService(text)) return text
        val kept = text.split(" \u2022 ").filter { seg ->
            val rest = SERVICE_NAMES.replace(seg, "").replace(Regex("[\\s,;&]|\\band\\b"), "")
            rest.isNotEmpty()
        }
        return kept.joinToString(" \u2022 ").trim()
    }

    fun fansOf(seed: String) = "Fans of $seed"

    /** One factual line for a card: only what the data holds (label, year). Empty when nothing is known, never filler. */
    fun sleeveLine(label: String, year: String): String {
        val l = label.trim(); val y = year.trim()
        return when {
            l.isNotEmpty() && y.isNotEmpty() -> "$y, $l."
            l.isNotEmpty() -> "On $l."
            y.isNotEmpty() -> "$y."
            else -> ""
        }
    }

    /**
     * Reason for a pick drawn from one of the listener's genres. The finer tag is only named when it adds something:
     * "Jazz" + "jazz" reads "Because you play a lot of Jazz", "Alternative" + "alternative rock" reads
     * "From the alternative rock side of your Alternative listening".
     */
    fun becauseYouLove(group: String?, tag: String): String {
        val t = tag.trim()
        val g = group?.trim().orEmpty()
        if (g.isBlank()) return "Because you play a lot of ${titleCase(t)}"
        val same = norm(g).isNotBlank() && (norm(g) == norm(t)) || norm(t).split(' ').all { it in norm(g).split(' ') }
        return if (same) "Because you play a lot of $g" else "From the $t side of your $g listening"
    }

    private fun norm(s: String) = s.lowercase(java.util.Locale.US).replace(Regex("[^\\p{L}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()

    private fun titleCase(s: String) = s.split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.titlecase(java.util.Locale.US) } }

    /**
     * Safety net for every reason line, including picks saved by older versions: drops a tail that only repeats the head.
     * "Because you love Jazz: jazz" -> "Because you love Jazz"; "Similar to X (jazz, jazz)" -> "Similar to X (jazz)".
     */
    fun dedupeReason(reason: String): String {
        var r = reason.trim()
        // "Head: tail" or "Head - tail" where tail words are all already in head.
        Regex("^(.*?\\S)\\s*[\\u2013\\u2014:-]\\s+([^:]+)$").find(r)?.let { m ->
            val head = m.groupValues[1]; val tail = m.groupValues[2]
            val headWords = norm(head).split(' ').toSet()
            if (norm(tail).isNotBlank() && norm(tail).split(' ').all { it in headWords }) r = head
        }
        // "(a, a)" -> "(a)".
        r = Regex("\\(([^()]*)\\)").replace(r) { m ->
            val parts = m.groupValues[1].split(',').map { it.trim() }.filter { it.isNotBlank() }
            val uniq = parts.distinctBy { norm(it).ifBlank { it } }
            if (uniq.isEmpty()) "" else "(" + uniq.joinToString(", ") + ")"
        }.replace(Regex("\\s{2,}"), " ").trim()
        return r
    }

    fun similarTo(seed: String) = "Similar to $seed"

    /** Pieces of a saved editorialDetail, split so the sheet can show prose first and facts after. */
    data class DetailParts(val about: String, val facts: List<String>)

    /**
     * editorialDetail is stored as lines. "Personnel: ..." and "Rating ..." lines are facts; "Notes: ..." and any other line
     * are prose. Legacy "Liner notes:" and "Discogs rating:" lines are understood too, with the service name removed.
     */
    fun parseDetail(detail: String): DetailParts {
        val about = mutableListOf<String>()
        val facts = mutableListOf<String>()
        for (raw in TextFix.clean(detail).split('\n')) {
            val l = raw.trim()
            if (l.isBlank()) continue
            when {
                l.startsWith("Personnel:", true) -> facts.add(l.trimEnd('.'))
                l.startsWith("Label:", true) -> facts.add(l.trimEnd('.'))
                l.startsWith("Rating", true) -> facts.add(l.trimEnd('.'))
                l.startsWith("Discogs rating:", true) -> facts.add("Rating " + l.substringAfter(':').trim().trimEnd('.'))
                l.startsWith("Notes:", true) -> about.add(l.substringAfter(':').trim())
                l.startsWith("Liner notes:", true) -> about.add(l.substringAfter(':').trim())
                else -> about.add(l)
            }
        }
        return DetailParts(about.joinToString(" "), facts)
    }

    /** Month and day of an entry's own "MM-DD" date, or (0, 0) when it has none. Never taken from today's date. */
    fun monthDayOf(eventDate: String): Pair<Int, Int> {
        val m = Regex("^(\\d{2})-(\\d{2})$").find(eventDate.trim()) ?: return 0 to 0
        val mo = m.groupValues[1].toInt()
        val d = m.groupValues[2].toInt()
        return if (mo in 1..12 && d in 1..31) mo to d else 0 to 0
    }

    /**
     * "Born 17 December 1903", "Died 17 December 1999", or "17 December 1999" for events. Month and day are 1-based and come
     * from the entry itself; when they are unknown (0) only the year is shown.
     */
    fun historySubtitle(reason: String, year: String, month: Int, day: Int): String {
        val kind = historyKind(reason)
        val y = year.trim().takeIf { it.isNotBlank() && it != "0" }.orEmpty()
        val date = buildString {
            if (month in 1..12 && day in 1..31) append(day).append(' ').append(MONTHS[month - 1])
            if (y.isNotBlank()) { if (isNotEmpty()) append(' '); append(y) }
        }
        if (date.isBlank()) return ""
        return when (kind) {
            "Birthday" -> "Born $date"
            "Memorial" -> "Died $date"
            else -> date
        }
    }

    /** The label that follows the year in a history reason ("1903 • Birthday: Ray Noble ..."), or "". */
    fun historyKind(reason: String): String {
        val m = Regex("^(?:\\d{1,4}\\s*[•-]\\s*)?([A-Za-z0-9' ]{3,32}):\\s").find(reason.trim()) ?: return ""
        return m.groupValues[1].trim()
    }

    /** The sentence part of a history reason, without the year and label ("Ray Noble, English bandleader ..."). */
    fun historyText(reason: String): String {
        val r = reason.trim()
        val stripped = r.replace(Regex("^(?:\\d{1,4}\\s*[•-]\\s*)?[A-Za-z0-9' ]{3,32}:\\s+"), "")
        return stripped.replace(Regex("\\s*\\(in your [^)]*history\\)"), "").trim()
    }

    /** Genre line under a history card. The badge already says the year and type ("1956 • Birthday"), so they are not repeated here. */
    fun historyCardGenre(genre: String): String = genre.trim()

    /** Card line for a history entry: "Jazz • Born 1903", "Classical • Live Concert". Genre is left out when unknown. */
    fun historyCardMeta(reason: String, year: String, genre: String): String {
        val y = year.trim().takeIf { it.isNotBlank() && it != "0" }
        val what = when (val kind = historyKind(reason)) {
            "Birthday" -> if (y != null) "Born $y" else "Born"
            "Memorial" -> if (y != null) "Died $y" else "Died"
            else -> kind
        }
        return listOf(genre.trim(), what).filter { it.isNotBlank() }.joinToString(" \u2022 ")
    }

    /**
     * The sentence part for a card. For births and deaths the name is dropped ("English bandleader and composer"),
     * because the name is already the card title. Events keep their full text.
     */
    fun historyBlurb(reason: String, title: String): String {
        val text = historyText(reason)
        val kind = historyKind(reason)
        if (kind != "Birthday" && kind != "Memorial") return text
        val t = TextFix.line(title)
        val rest = if (t.isNotBlank() && text.startsWith(t, ignoreCase = true)) text.substring(t.length).trimStart(',', ' ')
        else text.substringAfter(", ", "")
        return rest.replace(Regex("\\s*\\([^)]*\\d{3,4}[^)]*\\)\\.?\\s*$"), "").trim()
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
    }

    /** A line that reads as a sentence: ends with . ! or ? (adds a full stop when it does not, but never after an ellipsis). */
    fun asSentence(text: String): String {
        val t = TextFix.line(text).trim()
        if (t.isBlank()) return ""
        return if (t.last() in ".!?\u2026") t else "$t."
    }

    /** Subtitle under the sheet title: artist (when different from the title), then the date or year, then one genre. */
    fun sheetSubtitle(
        title: String,
        artist: String,
        entityType: String,
        reason: String,
        year: String,
        genre: String,
        month: Int,
        day: Int,
    ): String {
        val parts = mutableListOf<String>()
        val a = TextFix.line(artist)
        if (a.isNotBlank() && !a.equals(TextFix.line(title), ignoreCase = true)) parts.add(a)
        if (entityType == "history") {
            historySubtitle(reason, year, month, day).takeIf { it.isNotBlank() }?.let { parts.add(it) }
        } else if (year.isNotBlank()) {
            parts.add(year.trim())
        }
        if (genre.isNotBlank()) parts.add(genre.trim())
        return parts.joinToString(" • ")
    }

    /** "Updated just now • 86 picks", "Updated 5 min ago • 86 picks", "Updated 3 h ago • 86 picks". */
    fun updatedStatus(ageMs: Long, picks: Int): String {
        val mins = (ageMs / 60_000L).coerceAtLeast(0L)
        val whenText = when {
            mins < 1L -> "just now"
            mins < 60L -> "$mins min ago"
            else -> "${mins / 60L} h ago"
        }
        return "Updated $whenText • $picks picks"
    }

    const val NEW_PLAYS_REFRESH = 20

    /** True when picks saved at [savedAt] should be refreshed on opening Discover: older than 2 h, or from an earlier calendar day. */
    fun needsAutoRefresh(savedAt: Long, now: Long, zone: java.util.TimeZone = java.util.TimeZone.getDefault(), newPlays: Int = 0): Boolean {
        if (savedAt <= 0L) return true
        if (now - savedAt > 2L * 3_600_000L) return true
        // New listening should reach the picks sooner than the 2 h timer: 20 or more plays since they were made, and at least 15 min old.
        if (newPlays >= NEW_PLAYS_REFRESH && now - savedAt > 15L * 60_000L) return true
        return !sameDay(savedAt, now, zone)
    }

    /** "2026-12-03" to "3 December 2026"; "2026-12" to "December 2026"; "2026" to "2026"; anything else to "". */
    fun longDate(iso: String): String {
        val m = Regex("^(\\d{4})(?:-(\\d{2})(?:-(\\d{2}))?)?").find(iso.trim()) ?: return ""
        val y = m.groupValues[1]
        val mo = m.groupValues[2].toIntOrNull()
        val d = m.groupValues[3].toIntOrNull()
        if (mo == null) return y
        if (mo !in 1..12) return y
        if (d == null || d !in 1..31) return "${MONTHS[mo - 1]} $y"
        return "$d ${MONTHS[mo - 1]} $y"
    }

    private val NOISE_RELEASE = Regex("\\b(rough mix|demos?|alternate take|remaster\\w*|instrumental version|radio edit)\\b", RegexOption.IGNORE_CASE)

    /** Demos, alternate takes, remasters and radio edits are not new releases. */
    fun isNoiseRelease(title: String): Boolean = NOISE_RELEASE.containsMatchIn(title)

    private val COMPILATION_RELEASE = Regex("\\b(greatest hits|best of|the very best|bootleg|anthology|essential collection|hits collection)\\b", RegexOption.IGNORE_CASE)
    /** Compilations and bootlegs are not discoveries. Live albums are kept on purpose: a good live record is a real find. */
    fun isCompilationRelease(title: String): Boolean = COMPILATION_RELEASE.containsMatchIn(title)

    fun yearsAgoText(years: Int): String = if (years == 1) "1 year ago" else "$years years ago"

    fun sameDay(a: Long, b: Long, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): Boolean {
        val ca = java.util.Calendar.getInstance(zone, Locale.US).apply { timeInMillis = a }
        val cb = java.util.Calendar.getInstance(zone, Locale.US).apply { timeInMillis = b }
        return ca.get(java.util.Calendar.YEAR) == cb.get(java.util.Calendar.YEAR) &&
            ca.get(java.util.Calendar.DAY_OF_YEAR) == cb.get(java.util.Calendar.DAY_OF_YEAR)
    }
}

/** Decides whether a refresh result may replace the picks on screen. Pure so it can be tested. */
object RefreshPolicy {
    const val HISTORY_LANE = "Today History"

    /**
     * A row whose service did not answer this time keeps the cards it had, so one slow server never takes a section off the page.
     * The date row is never kept: yesterday's birthdays are wrong today.
     */
    fun keepRows(fresh: List<DiscoveryPick>, previous: List<DiscoveryPick>): List<DiscoveryPick> {
        val have = fresh.mapTo(HashSet()) { it.lane }
        val keys = fresh.mapTo(HashSet()) { TrackNormalizer.buildKey(it.artist, it.title) }
        return fresh + previous.filter { it.lane != HISTORY_LANE && it.lane !in have && TrackNormalizer.buildKey(it.artist, it.title) !in keys }
    }

    /**
     * A result is a failure when it is empty, has nothing outside the date-bound history lane (every other lane failed),
     * or holds fewer than half the previous number of picks (most lanes failed). A failure never replaces good picks.
     */
    fun isFailure(fresh: List<DiscoveryPick>, previous: List<DiscoveryPick>): Boolean {
        if (fresh.none { it.lane != HISTORY_LANE }) return true
        if (previous.isNotEmpty() && fresh.size * 2 < previous.size) return true
        return false
    }
}

/** Line counts for Discover cards. The measuring itself is a platform call passed in, so the rule is unit-testable. */
object CardLines {
    /** Lines [text] needs, capped at [max]; 0 for blank text. */
    fun measure(text: String, max: Int, layout: (String, Int) -> Int): Int =
        if (text.isBlank()) 0 else layout(text, max).coerceIn(1, max)
}
