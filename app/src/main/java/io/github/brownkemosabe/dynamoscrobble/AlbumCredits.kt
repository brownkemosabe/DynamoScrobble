package io.github.brownkemosabe.dynamoscrobble

import org.json.JSONObject

/** Who plays on an album, from MusicBrainz. Used when there is no Discogs token, so everyone sees the musicians. */
object AlbumCredits {
    private val STUDIO = Regex("produc|engineer|mix|record|technician|manage|arrang|program|supervis|a&r|executive", RegexOption.IGNORE_CASE)

    fun isPlayer(role: String): Boolean = role.isNotBlank() && !STUDIO.containsMatchIn(role)

    /** Best official album release for the names asked for, or blank. */
    fun releaseId(json: String, artist: String, album: String): String = runCatching {
        val arr = JSONObject(json).optJSONArray("releases") ?: return ""
        val wantA = TrackNormalizer.normalizeArtist(TrackNormalizer.primaryArtist(artist)); val wantT = TrackNormalizer.normalizeTitle(album)
        (0 until arr.length()).map { arr.getJSONObject(it) }.firstOrNull { r ->
            val credit = r.optJSONArray("artist-credit")?.optJSONObject(0)
            val name = credit?.optJSONObject("artist")?.optString("name").orEmpty().ifBlank { credit?.optString("name").orEmpty() }
            TrackNormalizer.normalizeTitle(r.optString("title")) == wantT && TrackNormalizer.normalizeArtist(TrackNormalizer.primaryArtist(name)) == wantA
        }?.optString("id").orEmpty()
    }.getOrDefault("")

    /** "Name (instrument)", most-heard musicians first, then the producer. Empty when MusicBrainz holds no credits. */
    fun line(json: String, max: Int = 6): String = runCatching {
        val root = JSONObject(json)
        val count = LinkedHashMap<String, Int>(); val roles = HashMap<String, String>(); val producers = LinkedHashSet<String>()
        fun read(o: JSONObject?) {
            val rels = o?.optJSONArray("relations") ?: return
            for (i in 0 until rels.length()) {
                val r = rels.optJSONObject(i) ?: continue
                val name = TextFix.line(r.optJSONObject("artist")?.optString("name"))
                if (name.isBlank()) continue
                when (r.optString("type")) {
                    "instrument", "vocal" -> {
                        val a = r.optJSONArray("attributes")
                        val role = (0 until (a?.length() ?: 0)).map { a!!.optString(it) }.firstOrNull { it.isNotBlank() && it !in setOf("guest", "additional", "solo") }
                            ?: if (r.optString("type") == "vocal") "vocals" else continue
                        count.merge(name, 1, Int::plus); roles.putIfAbsent(name, role.lowercase(java.util.Locale.US))
                    }
                    "producer" -> producers.add(name)
                }
            }
        }
        read(root)
        val media = root.optJSONArray("media")
        for (m in 0 until (media?.length() ?: 0)) {
            val tracks = media!!.optJSONObject(m)?.optJSONArray("tracks") ?: continue
            for (t in 0 until tracks.length()) read(tracks.optJSONObject(t)?.optJSONObject("recording"))
        }
        val players = count.entries.sortedByDescending { it.value }.map { "${it.key} (${roles[it.key]})" }
        (players + producers.filter { it !in count }.map { "$it (producer)" }).take(max).joinToString(", ")
    }.getOrDefault("")
}
