package io.github.brownkemosabe.dynamoscrobble

/** One colour theme: [main] marks what is the listener's own, live or selected; [fresh] only what is new to them, always beside a word. */
internal data class Accent(val key: String, val label: String, val main: Int, val fresh: Int, val style: Int)

/** Every accent, in one place. The first is used when a saved key is not known, for example from a newer backup. */
internal object Accents {
    val all = listOf(
        Accent("amber", "Dynamo Amber", 0xFFF0834B.toInt(), 0xFF7CC4E8.toInt(), R.style.ThemeOverlay_Dynamo_Amber),
        Accent("emerald", "Vinyl Emerald", 0xFF1DB954.toInt(), 0xFFF0C987.toInt(), R.style.ThemeOverlay_Dynamo_Emerald),
        Accent("cyan", "Electric Cyan", 0xFF38BDF8.toInt(), 0xFFFFB08A.toInt(), R.style.ThemeOverlay_Dynamo_Cyan),
        Accent("crimson", "Studio Crimson", 0xFFFB7185.toInt(), 0xFF7FD6CB.toInt(), R.style.ThemeOverlay_Dynamo_Crimson),
        Accent("violet", "Midnight Violet", 0xFFA78BFA.toInt(), 0xFFF2C14E.toInt(), R.style.ThemeOverlay_Dynamo_Violet),
        Accent("gold", "Brass Gold", 0xFFE8B93C.toInt(), 0xFF8FB8FF.toInt(), R.style.ThemeOverlay_Dynamo_Gold),
        Accent("magenta", "Neon Magenta", 0xFFF06BD6.toInt(), 0xFF9BE3A8.toInt(), R.style.ThemeOverlay_Dynamo_Magenta),
        Accent("cobalt", "Cobalt Groove", 0xFF7C97FF.toInt(), 0xFFFFC48A.toInt(), R.style.ThemeOverlay_Dynamo_Cobalt),
        Accent("lime", "Acid Lime", 0xFFB8E04A.toInt(), 0xFFCDAEFF.toInt(), R.style.ThemeOverlay_Dynamo_Lime),
        Accent("white", "White Label", 0xFFE9ECF3.toInt(), 0xFFFFB35C.toInt(), R.style.ThemeOverlay_Dynamo_White),
        // At least 7:1 throughout, with a stronger highlight behind what is selected.
        Accent("hc_yellow", "High Contrast Yellow", 0xFFFFEB00.toInt(), 0xFF00E5FF.toInt(), R.style.ThemeOverlay_Dynamo_HcYellow),
        Accent("hc_aqua", "High Contrast Aqua", 0xFF00FFF0.toInt(), 0xFFFFD21F.toInt(), R.style.ThemeOverlay_Dynamo_HcAqua),
        Accent("hc_green", "High Contrast Green", 0xFF39FF14.toInt(), 0xFFFF9CF0.toInt(), R.style.ThemeOverlay_Dynamo_HcGreen),
    )

    fun of(key: String?): Accent = all.firstOrNull { it.key == key } ?: all.first()
}
