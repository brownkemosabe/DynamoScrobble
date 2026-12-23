package io.github.brownkemosabe.dynamoscrobble

/**
 * Pure helpers for the ListenBrainz / Discogs connect flows (no Android types, unit tested).
 * The UI lives in OnboardingSheets.kt.
 */
object OnboardingLogic {
    enum class Service { LISTENBRAINZ, DISCOGS }

    /** What the single primary button on the paste step should do. */
    enum class PasteAction { VERIFY_FIELD, USE_CLIPBOARD, READ_CLIPBOARD }

    /** Result of checking a token with the service, reduced to what the UI needs. */
    enum class VerifyKind { OK, REJECTED, NETWORK }

    const val WEEK_MS: Long = 7L * 24 * 60 * 60 * 1000

    private val LB_TOKEN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    private val DISCOGS_TOKEN = Regex("^[A-Za-z0-9]{40}$")
    private val INVISIBLE = Regex("[\\s\\u200B-\\u200D\\u2060\\uFEFF]")

    /** Removes surrounding quotes, a leading "Token " label, and every space, newline and invisible character. */
    fun cleanToken(raw: String): String {
        var s = raw.trim()
        s = s.replace(Regex("^(?i)token\\s*[:=]?\\s+"), "")
        s = s.trim('"', '\'', '`', '“', '”', '‘', '’')
        return INVISIBLE.replace(s, "")
    }

    /** True when the text is exactly the shape of the service's token (after cleaning). */
    fun looksLikeToken(service: Service, raw: String): Boolean {
        val t = cleanToken(raw)
        return when (service) {
            Service.LISTENBRAINZ -> LB_TOKEN.matches(t)
            Service.DISCOGS -> DISCOGS_TOKEN.matches(t)
        }
    }

    /** Short, safe preview such as "1a2b3c4d...f9ab". Never shows the whole token. */
    fun maskToken(token: String): String =
        if (token.length <= 12) "••••" else token.take(4) + "…" + token.takeLast(4)

    /** Decides the label and action of the paste step's primary button. */
    fun pasteAction(service: Service, fieldText: String, clipboardText: String): PasteAction = when {
        cleanToken(fieldText).isNotEmpty() -> PasteAction.VERIFY_FIELD
        looksLikeToken(service, clipboardText) -> PasteAction.USE_CLIPBOARD
        else -> PasteAction.READ_CLIPBOARD
    }

    fun classifyListenBrainz(valid: Boolean, message: String): VerifyKind = when {
        valid -> VerifyKind.OK
        message.contains("Network error", true) || message.contains("unavailable", true) ||
            Regex("HTTP 5\\d\\d").containsMatchIn(message) -> VerifyKind.NETWORK
        else -> VerifyKind.REJECTED
    }

    fun classifyDiscogs(ok: Boolean, message: String): VerifyKind = when {
        ok -> VerifyKind.OK
        message.startsWith("Invalid", true) || message.contains("HTTP 401") || message.contains("HTTP 403") ||
            message.contains("is empty", true) -> VerifyKind.REJECTED
        // Anything else (timeouts, DNS, HTTP 429/5xx) is not the token's fault.
        else -> VerifyKind.NETWORK
    }

    /**
     * Discover banner "Add Discogs for richer picks".
     * Shown only when ListenBrainz is connected and Discogs is not, never after "Not now",
     * and at most once a week. [visibleNow] keeps an already-showing banner on screen
     * for the rest of the session so it does not vanish while the user scrolls.
     */
    fun shouldShowDiscogsBanner(
        lbConnected: Boolean,
        discogsConnected: Boolean,
        dismissed: Boolean,
        lastShownAt: Long,
        now: Long,
        visibleNow: Boolean = false,
    ): Boolean {
        if (!lbConnected || discogsConnected || dismissed) return false
        if (visibleNow) return true
        return lastShownAt <= 0L || now - lastShownAt >= WEEK_MS || now < lastShownAt
    }
}

/**
 * Step state machine for a 3-step connect sheet. Steps are 1-based.
 * Each step remembers whether its "open the website" action was used, so the primary
 * button can change from "Open ..." to "Next: ...".
 */
class OnboardingFlow(val total: Int = 3, start: Int = 1) {
    var step: Int = start.coerceIn(1, total)
        private set
    private val opened = BooleanArray(total + 1)

    val isFirst: Boolean get() = step == 1
    val isLast: Boolean get() = step == total

    fun hasOpened(): Boolean = opened[step]
    fun markOpened() { opened[step] = true }

    fun next(): Boolean = if (step < total) { step++; true } else false
    fun back(): Boolean = if (step > 1) { step--; true } else false
    fun goTo(n: Int) { step = n.coerceIn(1, total) }
}
