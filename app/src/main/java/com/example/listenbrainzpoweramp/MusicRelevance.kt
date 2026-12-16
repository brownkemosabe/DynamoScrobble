package com.example.listenbrainzpoweramp

/**
 * Decides whether a Wikipedia "On This Day" entry is about music. Whole-word matching only: substring matching let
 * "Tournant" pass as "tour", "olive" as "live" and "husband" as "band", which put cyclists, climbers and volcanoes
 * into Today in Music History.
 */
object MusicRelevance {
    private val PERSON_ROLE = Regex(
        "\\b(musician|singer|songwriter|singer-songwriter|guitarist|bassist|pianist|drummer|saxophonist|trumpeter|" +
            "trombonist|violinist|cellist|organist|vocalist|composer|conductor|rapper|record producer|music producer|" +
            "disc jockey|dj|bandleader|multi-instrumentalist|percussionist|clarinetist|flautist|flutist|harmonica player|" +
            "lyricist|rock band|band member|jazz|blues|opera singer|banjo player)\\b",
        RegexOption.IGNORE_CASE,
    )
    // Case-sensitive on purpose: "George Band" and "Tour de France" must not count as music. Proper nouns are listed capitalised.
    private val EVENT_ANCHOR = Regex(
        "\\b(album|albums|song|songs|single|concert|concerts|opera|symphony|band|singer|musician|record label|" +
            "recording studio|debut album|record company|first performance|Grammy|Grammys|Grammy Awards|Mercury Prize|" +
            "Billboard|Live Aid|Woodstock|Monterey Pop|Rock and Roll Hall of Fame|" +
            "(?:music|jazz|rock|folk|blues|pop) festival|(?:world|concert|reunion|farewell) tour)\\b",
    )

    /** Births and deaths: the page description must name a musical role (a cyclist or climber has none). */
    fun isMusicPerson(pageDescription: String, text: String): Boolean =
        PERSON_ROLE.containsMatchIn(pageDescription) || (pageDescription.isBlank() && PERSON_ROLE.containsMatchIn(text))

    /** Events: the text or page description needs an explicit musical anchor. */
    fun isMusicEvent(text: String, pageDescription: String): Boolean =
        EVENT_ANCHOR.containsMatchIn(text) || EVENT_ANCHOR.containsMatchIn(pageDescription)

    fun has(text: String, vararg words: String): Boolean =
        words.any { Regex("\\b${Regex.escape(it)}\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) }

    private val SENSITIVE = Regex("\\b(suicide|massacre|bomb|bombing|explod\\w*|explosion|stampede|shooting|murdered|terrorist|genocide|assassinat\\w*)\\b", RegexOption.IGNORE_CASE)

    /** A discovery card is not the place for atrocity or self-harm stories, even when a song came out of them. */
    fun isSensitiveEvent(text: String): Boolean = SENSITIVE.containsMatchIn(text)

    /** For events the first linked page is often a city or company; prefer the page that is musical. */
    fun pickPage(descriptions: List<String>): Int {
        val idx = descriptions.indexOfFirst { PERSON_ROLE.containsMatchIn(it) || Regex("\\b(album|song|single|band|opera|symphony|record label)\\b", RegexOption.IGNORE_CASE).containsMatchIn(it) }
        return if (idx >= 0) idx else 0
    }
}
