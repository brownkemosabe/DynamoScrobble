package io.github.brownkemosabe.dynamoscrobble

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
            "lyricist|rock band|band member|jazz|blues|opera singer|banjo player|tenor|soprano|mezzo-soprano|baritone|bass-baritone|contralto|keyboardist|recording artist|violist|harpist|accordionist|pop star)\\b",
        RegexOption.IGNORE_CASE,
    )
    // Case-sensitive on purpose: "George Band" and "Tour de France" must not count as music. Proper nouns are listed capitalised.
    // STRONG signals name music on their own. WEAK words are also ordinary English ("single blow", "band of warriors", "soap opera",
    // "Song dynasty"), so they count only when the entry is not about war, politics, accidents or other non-music subjects (v0.439).
    private val STRONG_TEXT = Regex(
        "\\b(albums?|concerts?|symphony|singer|musician|record label|recording studio|debut album|record company|first performance|" +
            "Grammy|Grammys|Grammy Awards|Mercury Prize|Billboard|Live Aid|Woodstock|Monterey Pop|Rock and Roll Hall of Fame|" +
            "(?:music|jazz|rock|folk|blues|pop) festival|(?:world|concert|reunion|farewell) tour|" +
            "(?:debut|hit|first|second|lead|chart-topping|number-one|number one) single(?!-)|singles? chart|" +
            "(?:releases?|released|releasing) (?:the |a |their |his |her )?single(?!-)|(?:rock|jazz|pop|punk|metal|folk|blues|funk|soul|indie|boy|girl|big) band|" +
            "bandleader|supergroup|oratorio|cantata)\\b",
    )
    private val WEAK_TEXT = Regex("\\b(songs?|band(?! of\\b)|(?<!soap )operas?)\\b")
    // A page description names a kind of thing ("English rock band", "1995 aviation accident"). Case-sensitive: "Song dynasty" is not a song.
    private val PAGE_ANCHOR = Regex(
        "\\b(album|song|band|singer|musician|record label|opera|symphony|orchestra|concert|music festival|music venue|composer|rapper|" +
            "music video|musical group|music genre|recording studio|record producer)\\b|^(?:Song|Album|Single|Opera|Symphony|Concert|Band|Musical group)\\b",
    )
    // Words that mark a different subject entirely.
    private val NOT_MUSIC_SUBJECT = Regex(
        "\\b(airliner|aircraft|airline|aviation|flight|plane|spacecraft|space shuttle|rocket|missile|submarine|warship|battleship|" +
            "locomotive|railway|automobile|treaty|election|elected|parliament|referendum|earthquake|hurricane|tsunami|tornado|epidemic|" +
            "pandemic|(?:world|civil|cold|gulf|vietnam|korean) war|wars|invasion|massacre|coup|accident|disaster|stock market|currency|" +
            "olympic|olympics|world cup|government|prime minister|emperor|dynasty|empire|revolt|uprising|army|troops|" +
            "television|sitcom|soap|deadly|walk-off)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val SCREEN_OR_STAGE = Regex("\\b(starring|sitcom|television|TV|series|film|movie|episode|season|sketch)\\b")

    /** Births and deaths: the page description must name a musical role (a cyclist or climber has none). */
    fun isMusicPerson(pageDescription: String, text: String): Boolean =
        PERSON_ROLE.containsMatchIn(pageDescription) || (pageDescription.isBlank() && PERSON_ROLE.containsMatchIn(text))

    /**
     * Events. Strong music wording in the entry's own text passes. Weak wording passes only when nothing in the entry or its page
     * marks a non-music subject. A page description can vouch for an entry only when the entry names that page, and never for
     * a person known mainly as an actor, politician or similar.
     */
    fun isMusicEvent(text: String, pageDescription: String, pageTitle: String = ""): Boolean {
        if (STRONG_TEXT.containsMatchIn(text)) return true
        val subjectBlocked = NOT_MUSIC_SUBJECT.containsMatchIn("$text $pageDescription")
        if (WEAK_TEXT.containsMatchIn(text) && !subjectBlocked) return true
        val desc = pageDescription.replace("soap opera", "", ignoreCase = true)
        val named = pageTitle.isNotBlank() && text.contains(pageTitle, ignoreCase = true)
        if (SCREEN_OR_STAGE.containsMatchIn(text)) return false // a TV, film or theatre premiere is not music history even when a singer stars in it
        return named && PAGE_ANCHOR.containsMatchIn(desc) && !subjectBlocked && !isLowSignalPerson(desc)
    }

    fun has(text: String, vararg words: String): Boolean =
        words.any { Regex("\\b${Regex.escape(it)}\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) }

    private val SENSITIVE = Regex("\\b(suicide|massacre|bomb|bombing|explod\\w*|explosion|stampede|shooting|murdered|terrorist|genocide|assassinat\\w*|(?:plane|air|airplane|airliner|bus|train) crash(?:es)?|crash(?:es|ed) into|killing \\d+|killed \\d+|gunman|mass shooting|tornado|collapse[sd]?)\\b", RegexOption.IGNORE_CASE)

    /** A discovery card is not the place for atrocity or self-harm stories, even when a song came out of them. */
    fun isSensitiveEvent(text: String): Boolean = SENSITIVE.containsMatchIn(text)

    /** For events the first linked page is often a city or company; prefer the page that is musical. */
    fun pickPage(descriptions: List<String>): Int {
        val idx = descriptions.indexOfFirst { PERSON_ROLE.containsMatchIn(it) || PAGE_ANCHOR.containsMatchIn(it) }
        return if (idx >= 0) idx else 0
    }
    // ---- B2: people who are famous for something else ----
    private val NON_MUSIC_ROLE = Regex(
        "\\b(actor|actress|television presenter|tv presenter|presenter|youtuber|comedian|model|politician|footballer|" +
            "athlete|businessman|businesswoman|television personality|socialite|influencer|chef|journalist|" +
            "wrestler|painter|sculptor|novelist|boxer|racing driver|cricketer|golfer|tennis player|astronaut|scientist|physicist|economist|model)\\b",
        RegexOption.IGNORE_CASE,
    )

    /** "American actor and singer": the musical role comes second, so the person is famous for something else. */
    fun isLowSignalPerson(pageDescription: String): Boolean {
        val nonMusic = NON_MUSIC_ROLE.find(pageDescription) ?: return false
        val music = PERSON_ROLE.find(pageDescription) ?: return true
        return nonMusic.range.first < music.range.first
    }
}

/**
 * One universal genre vocabulary for cards, sheets, history and the daily picks. Conservative on purpose:
 * when nothing clear says what the music is, the answer is blank and the card hides the line.
 */
object GenreVocab {
    val UNIVERSAL = listOf(
        "Jazz", "Blues", "Rock", "Pop", "Soul & R&B", "Funk", "Hip-hop", "Country", "Folk", "Classical",
        "Electronic", "Metal", "Reggae", "Latin", "Gospel", "Film & Stage", "World",
    )

    private fun rx(p: String) = Regex(p, RegexOption.IGNORE_CASE)

    private const val ROLES = "(?:singer|musician|band|group|guitarist|bassist|drummer|vocalist|artist|duo|songwriter|" +
        "keyboardist|pianist|star|producer|trio|player|frontman|frontwoman|performer)"

    /**
     * Checked in order, most specific first. A pattern needs a musical word, so "rock climber" never counts.
     * Jazz is checked before Blues and Gospel: "jazz and blues singer" is Jazz. "bandleader" and "swing" say nothing on
     * their own; they count only next to the word "jazz".
     */
    private val RULES: List<Pair<String, Regex>> = listOf(
        "Metal" to rx("\\b(heavy metal|death metal|black metal|thrash metal|doom metal|metal $ROLES|metalcore)\\b"),
        "Hip-hop" to rx("\\b(rapper|hip[- ]hop|rap $ROLES)\\b"),
        "Reggae" to rx("\\b(reggae|ska|dancehall|rocksteady|dub)\\b"),
        "Jazz" to rx("\\b(jazz|bebop|(?:hard|post|cool)[- ]bop|big band)\\b"),
        "Gospel" to rx("\\b(gospel)\\b"),
        "Blues" to rx("\\b(blues)\\b"),
        "Funk" to rx("\\b(funk|disco)\\b"),
        "Soul & R&B" to rx("\\b(soul $ROLES|neo[- ]soul|rhythm and blues|r&b|r and b|motown|northern soul|doo[- ]wop)\\b"),
        "Country" to rx("\\b(country $ROLES|country music|bluegrass|honky[- ]tonk|country and western)\\b"),
        "Folk" to rx("\\b(folk $ROLES|folk music|folk[- ]rock|folk revival)\\b"),
        "Latin" to rx("\\b(salsa|bossa nova|mariachi|tango|bolero|cumbia|latin (?:music|pop|jazz|singer|artist|musician)|ranchera)\\b"),
        "World" to rx("\\b(hindustani|carnatic|qawwali|ghazal|fado|afrobeat|highlife|sitarist|sitar player|tabla|sarod|flamenco|bhangra)\\b"),
        "Electronic" to rx("\\b(electronic $ROLES|electronic music|techno|electronica|house (?:music|dj|producer)|synth-?pop|edm|ambient)\\b"),
        "Film & Stage" to rx("\\b(film composer|film score|soundtrack|musical theat(?:re|er)|broadway|playback singer|movie composer|bollywood|musical(?! (?:group|duo|trio|instrument|ensemble|career)))\\b"),
        "Classical" to rx("\\b(classical|opera|operatic|symphon\\w*|conductor|baroque|concert pianist|chamber music|choral)\\b"),
        "Rock" to rx("\\b(rock (?:and|&|n) roll|rock'n'roll|rockabilly|punk|grunge|rock $ROLES|rock music|hard rock|progressive rock|psychedelic rock|glam rock|classic rock|new wave|shoegaze|dream pop|indie[- ](?:rock|pop|folk|band|$ROLES)|hardcore (?:punk|$ROLES)|post-hardcore)\\b"),
        "Pop" to rx("\\b(pop $ROLES|pop music|boy band|girl group|teen idol)\\b"),
    )

    private val COMPOSER = rx("\\bcomposer\\b")
    private val COMPOSER_BLOCKERS = rx("\\b(songwriter|producer|film|television|musical|record|singer|bandleader|arranger|lyricist|video game|jingle)\\b")

    /**
     * Genre from a Wikipedia page description (and, only for strong words, the sentence text). [year] is the year of
     * the entry: a bare "composer" before 1900 is classical music, after that it is left blank.
     * "singer-songwriter" and "bandleader" alone are blank on purpose: they span too many kinds of music.
     */
    fun infer(pageDescription: String, text: String = "", year: Int = 0): String {
        for ((genre, r) in RULES) if (r.containsMatchIn(pageDescription)) return genre
        if (pageDescription.isBlank()) {
            for ((genre, r) in RULES) if (r.containsMatchIn(text)) return genre
        }
        if (year in 1..1899 && COMPOSER.containsMatchIn(pageDescription) && !COMPOSER_BLOCKERS.containsMatchIn(pageDescription)) return "Classical"
        return ""
    }

    private val TAG_MAP = mapOf(
        "rock" to "Rock", "alternative" to "Rock", "indie" to "Rock", "punk" to "Rock",
        "jazz" to "Jazz", "blues" to "Blues", "soul" to "Soul & R&B", "r&b" to "Soul & R&B", "rnb" to "Soul & R&B",
        "funk" to "Funk", "electronic" to "Electronic", "ambient" to "Electronic", "folk" to "Folk",
        "pop" to "Pop", "hip-hop" to "Hip-hop", "hip hop" to "Hip-hop", "rap" to "Hip-hop",
        "classical" to "Classical", "metal" to "Metal", "reggae" to "Reggae", "country" to "Country",
        "indian" to "World", "world" to "World", "latin" to "Latin", "gospel" to "Gospel",
        "soundtrack" to "Film & Stage", "disco" to "Funk", "new wave" to "Rock", "shoegaze" to "Rock", "dub" to "Reggae", "doo-wop" to "Soul & R&B", "bhangra" to "World", "bollywood" to "Film & Stage",
    )

    /** One tag (a genre name or a style such as "hard bop") to the universal vocabulary, or "" when unknown. */
    fun fromTag(tag: String): String {
        val t = tag.trim().lowercase(java.util.Locale.US)
        if (t.isEmpty()) return ""
        UNIVERSAL.firstOrNull { it.equals(tag.trim(), ignoreCase = true) }?.let { return it }
        TAG_MAP[t]?.let { return it }
        for ((genre, r) in RULES) if (r.containsMatchIn(t)) return genre
        TAG_MAP.entries.firstOrNull { (k, _) -> Regex("\\b${Regex.escape(k)}\\b").containsMatchIn(t) }?.let { return it.value }
        return ""
    }

    /** First tag that maps to a universal genre. */
    fun fromTags(tags: List<String>): String {
        for (t in tags) fromTag(t).takeIf { it.isNotBlank() }?.let { return it }
        return ""
    }

    private val ADJACENT_BASE: Map<String, List<String>> = mapOf(
        "Jazz" to listOf("Blues", "Soul & R&B", "Funk", "Latin", "Classical", "World"),
        "Blues" to listOf("Jazz", "Rock", "Soul & R&B", "Folk", "Country", "Gospel"),
        "Rock" to listOf("Blues", "Folk", "Metal", "Pop", "Country", "Electronic"),
        "Pop" to listOf("Rock", "Soul & R&B", "Electronic", "Film & Stage", "Hip-hop"),
        "Soul & R&B" to listOf("Funk", "Jazz", "Gospel", "Blues", "Pop", "Hip-hop"),
        "Funk" to listOf("Soul & R&B", "Jazz", "Hip-hop", "Rock", "Electronic"),
        "Hip-hop" to listOf("Funk", "Soul & R&B", "Electronic", "Pop", "Reggae"),
        "Country" to listOf("Folk", "Blues", "Rock", "Gospel"),
        "Folk" to listOf("Country", "Blues", "Rock", "World", "Classical"),
        "Classical" to listOf("Jazz", "Film & Stage", "Electronic", "World", "Folk"),
        "Electronic" to listOf("Pop", "Hip-hop", "Funk", "Rock", "Classical", "Reggae"),
        "Metal" to listOf("Rock", "Classical", "Electronic"),
        "Reggae" to listOf("Soul & R&B", "Hip-hop", "Rock", "World", "Electronic", "Latin"),
        "Latin" to listOf("Jazz", "World", "Pop", "Reggae", "Folk"),
        "Gospel" to listOf("Soul & R&B", "Blues", "Country", "Folk"),
        "Film & Stage" to listOf("Classical", "Pop", "Jazz"),
        "World" to listOf("Folk", "Latin", "Jazz", "Reggae", "Classical"),
    )

    private val ADJACENT_EXTRA = listOf(
        "Jazz" to "Hip-hop", "Jazz" to "Electronic", "Jazz" to "Rock", "Folk" to "Pop",
        "Country" to "Pop", "Blues" to "Funk", "Funk" to "Rock",
    )

    /** Neighbouring genres: close enough to enjoy, different enough to be a step outwards. Symmetric: if A lists B, B lists A. */
    val ADJACENT: Map<String, List<String>> = run {
        val m = LinkedHashMap<String, LinkedHashSet<String>>()
        fun link(a: String, b: String) {
            if (a == b) return
            m.getOrPut(a) { LinkedHashSet() }.add(b)
            m.getOrPut(b) { LinkedHashSet() }.add(a)
        }
        // Base order first (closest neighbours lead), then the added links, so each list keeps its original order.
        for ((g, ns) in ADJACENT_BASE) m.getOrPut(g) { LinkedHashSet() }.addAll(ns)
        for ((g, ns) in ADJACENT_BASE) for (n in ns) link(g, n)
        for ((a, b) in ADJACENT_EXTRA) link(a, b)
        m.mapValues { it.value.toList() }
    }

    /** Genres next to the user's favourites, minus the favourites themselves. Order: closest to the top genre first. */
    fun adjacentTo(topGenres: List<String>): List<String> {
        val top = topGenres.take(3).filter { it in ADJACENT }
        val out = LinkedHashSet<String>()
        for (g in top) ADJACENT[g]?.let { out.addAll(it) }
        out.removeAll(top.toSet())
        return out.toList()
    }
}

/** Genre line for an artist card: the artist's own tags first, then the bundled list by name, else blank (the card hides the line). */
object ArtistGenre {
    fun resolve(artist: String, tagsOf: (String) -> List<String>?, canonGenreByKey: Map<String, String>): String {
        val keys = listOf(TrackNormalizer.normalizeArtist(artist), TrackNormalizer.normalizeArtist(TrackNormalizer.primaryArtist(artist)))
            .filter { it.isNotBlank() }.distinct()
        for (k in keys) GenreVocab.fromTags(tagsOf(k).orEmpty()).takeIf { it.isNotBlank() }?.let { return it }
        for (k in keys) canonGenreByKey[k]?.takeIf { it.isNotBlank() }?.let { return it }
        return ""
    }
}

/** The genre on a Discover card: the artist's own, never that of the artist it was recommended from. Blank when it is not known. */
object CardGenre {
    fun artist(p: DiscoveryPick): String = if (p.entityType == "history") HistoryKinds.personName(p.artist) else p.artist

    fun of(p: DiscoveryPick, tagsOf: (String) -> List<String>?, canonGenreByKey: Map<String, String>): String =
        // An event's headline is not an artist: "Kiss" the single is not the band.
        if (p.entityType == "history" && p.kind != "Birthday" && p.kind != "Death" && p.artist == p.title) ""
        else ArtistGenre.resolve(artist(p), tagsOf, canonGenreByKey).ifBlank { GenreVocab.fromTags(p.styles) }

    /** Worth a lookup: it has no genre of its own, and it is about a musician rather than an event. */
    fun wanted(p: DiscoveryPick): Boolean = p.genres.isEmpty() && (p.entityType != "history" || p.kind == "Birthday" || p.kind == "Death")
}

/** Mix rule for Today in Music History. */
object HistoryMix {
    /** If the capped list would hold fewer than this many entries, people (births and deaths) may fill it up to [PEOPLE_FILL_MAX]. */
    const val MIN_FULL = 5
    const val PEOPLE_FILL_MAX = 6

    /**
     * Best-first items, at most [limit]. People (births and deaths) may take [maxPeople] places in total when any other kind
     * of entry exists; when that leaves fewer than [MIN_FULL] entries, people may fill the list up to [PEOPLE_FILL_MAX].
     * With nothing but people available the cap is lifted. No bucket takes more than [maxPerBucket].
     */
    fun <T> select(
        ranked: List<T>,
        isPerson: (T) -> Boolean,
        bucketOf: (T) -> String,
        limit: Int = 8,
        maxPeople: Int = 3,
        maxPerBucket: Int = 3,
    ): List<T> {
        val anyOther = ranked.any { !isPerson(it) }
        fun pass(peopleCap: Int): List<T> {
            val counts = HashMap<String, Int>()
            val out = mutableListOf<T>()
            var people = 0
            for (item in ranked) {
                if (out.size >= limit) break
                val person = isPerson(item)
                if (person && anyOther && people >= peopleCap) continue
                val b = bucketOf(item)
                if ((counts[b] ?: 0) >= maxPerBucket && !(person && !anyOther)) continue
                counts[b] = (counts[b] ?: 0) + 1
                if (person) people++
                out.add(item)
            }
            return out
        }
        val first = pass(maxPeople)
        return if (anyOther && first.size < MIN_FULL && maxPeople < PEOPLE_FILL_MAX) pass(PEOPLE_FILL_MAX) else first
    }
}
