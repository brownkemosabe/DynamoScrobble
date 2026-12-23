package io.github.brownkemosabe.dynamoscrobble

/** What to use when a listener's own taste is not known yet, or a list has to be built around it. No genre is favoured. */
object StarterTaste {
    val GENRES = listOf("Rock", "Electronic", "Hip-hop", "Jazz", "Pop", "Classical", "Soul", "Metal", "Folk", "Latin", "Reggae", "Country", "Blues", "Funk")

    val STYLES = listOf(
        "Shoegaze", "Post-Punk", "Krautrock", "Progressive Rock", "Deep House", "Ambient", "Trip Hop", "Boom Bap", "Modal Jazz", "Spiritual Jazz",
        "Neo Soul", "Doom Metal", "Thrash", "Indie Pop", "Synth-pop", "Afrobeat", "Bossa Nova", "Salsa", "Dub", "Bluegrass", "Delta Blues", "Minimalism",
        "Hindustani", "Flamenco",
    )

    private val LABELS = mapOf(
        "Jazz" to listOf("Blue Note", "Impulse!", "ECM Records", "Prestige"),
        "Rock" to listOf("4AD", "Sub Pop", "Factory", "Matador", "Creation Records"),
        "Pop" to listOf("Rough Trade", "Mute", "Domino", "Sarah Records"),
        "Electronic" to listOf("Warp Records", "Ninja Tune", "Kompakt", "Hyperdub"),
        "Hip-hop" to listOf("Def Jam Recordings", "Stones Throw Records", "Rawkus", "Definitive Jux"),
        "Metal" to listOf("Relapse Records", "Earache", "Roadrunner Records", "Metal Blade Records"),
        "Soul & R&B" to listOf("Stax", "Motown", "Hi Records", "Daptone Records"),
        "Funk" to listOf("Stax", "Westbound Records", "Daptone Records"),
        "Reggae" to listOf("Studio One", "Trojan Records", "Greensleeves Records"),
        "Folk" to listOf("Topic Records", "Vanguard", "Folkways Records"),
        "Country" to listOf("Rounder Records", "Sugar Hill Records", "Bloodshot Records"),
        "Blues" to listOf("Chess", "Alligator Records", "Arhoolie Records"),
        "Classical" to listOf("Deutsche Grammophon", "Nonesuch", "Harmonia Mundi"),
        "Latin" to listOf("Fania Records", "Elenco"),
        "World" to listOf("Real World Records", "Strut", "Ocora"),
    )

    fun genre(day: Long): String = GENRES[Math.floorMod(day, GENRES.size.toLong()).toInt()]

    /** Labels known for the listener's own genres, or for every genre when none is known. */
    fun labels(genres: Collection<String>): List<String> =
        genres.flatMap { LABELS[it].orEmpty() }.distinct().ifEmpty { LABELS.values.flatten().distinct() }

    /** Years worth digging in for a style. */
    fun era(style: String): String {
        val s = style.lowercase(java.util.Locale.US)
        fun has(vararg w: String) = w.any { it in s }
        return when {
            has("hip", "rap", "boom bap") -> "1986-2004"
            has("house", "techno", "electronic", "trip hop", "jungle") -> "1985-2008"
            has("metal", "thrash") -> "1980-2005"
            has("jazz", "blues", "soul", "bop", "modal") -> "1958-1974"
            has("funk", "reggae", "dub", "afrobeat", "disco") -> "1968-1984"
            else -> "1970-1998"
        }
    }
}
