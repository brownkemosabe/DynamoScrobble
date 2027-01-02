package io.github.brownkemosabe.dynamoscrobble

import java.util.Locale

/**
 * Where genres come from. Each genre lists the genres it grew out of, strongest first, as its Wikipedia page states them ("stylistic
 * origins", read 2 Jan 2027). A card may say one genre draws on another only when this list says so: closeness on a chart of sound
 * is not kinship. The few pages without that field are in [FROM_TEXT] and follow the page's opening text.
 */
object GenreRoots {
    private const val TABLE = """
americana=country,folk,blues,r&b,rock
blues rock=blues,rock
folk rock=folk,rock
country rock=rock,country
southern rock=rock and roll,blues,country
alternative country=country,alternative rock,country rock
indie folk=folk,alternative rock,indie rock
chamber folk=folk,jazz,blues
psychedelic folk=folk,psychedelic rock
freak folk=psychedelic folk
celtic rock=rock,folk rock
rock=rock and roll,blues,folk,country,r&b,jazz
rock and roll=r&b,country,gospel,electric blues,folk,jazz
garage rock=rock and roll,blues,rockabilly,r&b,soul
hard rock=blues rock,psychedelic rock,garage rock
psychedelic rock=rock,folk,garage rock,jazz,blues
progressive rock=rock,psychedelic rock,jazz,folk,classical
art rock=folk,jazz,classical
glam rock=rock and roll,art rock,hard rock
space rock=progressive rock,psychedelic rock
stoner rock=doom metal,psychedelic rock
krautrock=electronic,funk,progressive rock,free jazz
punk=garage rock,rock and roll,glam rock
post-punk=punk,krautrock,funk,reggae,dub
hardcore punk=punk
alternative rock=punk,post-punk,new wave
indie rock=punk,jangle pop,post-punk
grunge=alternative rock,punk,heavy metal
post-grunge=grunge,hard rock,alternative rock
noise rock=punk,garage rock,krautrock
jangle pop=pop,post-punk,folk rock
indie pop=pop,indie rock,post-punk
dream pop=alternative rock,indie pop
shoegaze=indie rock,alternative rock,dream pop,post-punk
britpop=alternative rock,glam rock,indie pop
slowcore=indie rock,folk rock,dream pop
math rock=progressive rock,indie rock,post-hardcore
post-hardcore=hardcore punk,post-punk,noise rock
emo=hardcore punk,indie rock
pop punk=punk,pop
post-rock=krautrock,progressive rock,ambient,indie rock,dub,cool jazz
post-metal=sludge metal,doom metal,post-rock,progressive rock
heavy metal=blues rock,psychedelic rock,hard rock
progressive metal=heavy metal,progressive rock
doom metal=heavy metal,blues
folk metal=heavy metal,folk
jazz=blues,folk,classical
bebop=swing
cool jazz=bebop,swing,classical
hard bop=jazz,blues,bebop,r&b,gospel
free jazz=jazz
spiritual jazz=jazz,post-bop,modal jazz,free jazz,folk
soul jazz=hard bop,jazz,soul,blues,gospel
jazz fusion=jazz,rock,funk
jazz-funk=jazz,funk,soul
acid jazz=jazz fusion,soul,disco,hip hop,funk
nu jazz=jazz,acid jazz,jazz fusion,soul,house
ethio-jazz=soul,latin
afrobeat=highlife,funk,jazz,soul
tishoumaren=blues,rock
bossa nova=samba,jazz,classical
salsa=jazz,r&b
electric blues=blues
delta blues=blues
chicago blues=delta blues,electric blues
boogie-woogie=blues
jump blues=blues,jazz,swing,boogie-woogie
r&b=jazz,blues,gospel
soul=r&b,gospel
funk=soul,r&b,jazz
disco=philly soul,funk
doo-wop=r&b
philly soul=soul,funk,r&b
neo soul=soul,contemporary r&b,hip hop,funk,jazz
hip hop=disco,funk,jazz,blues,soul
jazz rap=hip hop,jazz
trip hop=electronic,hip hop,downtempo,ambient,soul,dub
ska=jazz
rocksteady=ska,soul
reggae=r&b,jazz,ska,rocksteady
roots reggae=reggae,ska,rocksteady
dub=reggae,electronic,ska,rocksteady
dancehall=reggae,dub
ambient=electronic,krautrock
downtempo=electronic,ambient,hip hop
idm=techno,ambient,breakbeat
house=disco,electronic,synth-pop,dub
techno=house,synth-pop,krautrock
trance=house,techno
jungle=reggae,dub,dancehall,hip hop
drum and bass=jungle,techno,dub,house
dubstep=uk garage,dub,reggae,jungle
uk garage=jungle,breakbeat,contemporary r&b
synth-pop=electronic,pop,disco,new wave
synthwave=electronic,synth-pop,new wave
chillwave=dream pop,electronic,synth-pop,indie pop
city pop=pop,funk,r&b,disco,jazz fusion
pop=rock and roll
art pop=pop
baroque pop=rock,classical,pop
bhangra=pop
"""
    private const val FROM_TEXT = """
bluegrass=country,folk
modal jazz=jazz
post-bop=hard bop,modal jazz,free jazz
latin jazz=jazz,latin
swing=jazz
modern classical=classical
thrash metal=heavy metal,hardcore punk
qawwali=sufi
ghazal=hindustani
hindustani=indian classical
carnatic=indian classical
"""
    /** Labels for a shelf or a mood, not a music with roots. They are never suggested and prove nothing. */
    private val UMBRELLA = setOf("world", "acoustic", "alternative", "soundtrack", "latin", "classicrock", "instrumental", "indie", "indianindie", "lofi")

    private fun parse(t: String) = t.trim().lines().associate { l -> l.substringBefore('=') to l.substringAfter('=').split(',') }

    private val origins: Map<String, List<String>> = parse(TABLE) + parse(FROM_TEXT)

    private val ALIAS = mapOf("rnb" to "r&b", "rhythmandblues" to "r&b", "rap" to "hiphop", "metal" to "heavymetal", "desertblues" to "tishoumaren",
        "altcountry" to "alternativecountry", "punkrock" to "punk", "progrock" to "progressiverock", "electronica" to "electronic", "sufimusic" to "sufi", "fusion" to "jazzfusion")

    /** "Hip-Hop", "hip hop" and "hiphop" are one genre. */
    fun key(name: String): String {
        val k = buildString(name.length) { for (c in name.lowercase(Locale.US)) if (c.isLetterOrDigit() || c == '&') append(c) }
        return ALIAS[k] ?: k
    }

    /** Every genre named here, by [key], in the spelling MusicBrainz and ListenBrainz use. */
    val names: Map<String, String> = (origins.keys + origins.values.flatten()).associateBy(::key)

    private val parents: Map<String, List<String>> = origins.entries.associate { (g, r) -> key(g) to r.map(::key) }
    private val children: Map<String, List<String>> = HashMap<String, MutableList<String>>().also { m ->
        for ((g, r) in parents) for (p in r) m.getOrPut(p) { ArrayList() }.add(g)
    }

    /** Genres [name] grew out of, strongest first, as keys. */
    fun of(name: String): List<String> = parents[key(name)].orEmpty()

    fun suggestable(key: String): Boolean = key in names && key !in UMBRELLA

    /** The direct relatives of a genre: where it comes from, then what came out of it. Empty when none is on record. */
    fun relatives(name: String, limit: Int = 4): List<String> {
        val k = key(name)
        val up = parents[k].orEmpty(); val down = children[k].orEmpty().sortedBy { parents.getValue(it).indexOf(k) }
        val out = LinkedHashSet<String>()
        for (i in 0 until maxOf(up.size, down.size)) { up.getOrNull(i)?.let(out::add); down.getOrNull(i)?.let(out::add) }
        return out.filter { it != k && suggestable(it) }.take(limit).map { names.getValue(it) }
    }

    internal fun entries(): Map<String, List<String>> = parents
}
