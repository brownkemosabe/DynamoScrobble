package com.example.listenbrainzpoweramp

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class DiscogsLookupResult(
    val tags: List<String>,
    val ok: Boolean,
    val rateLimited: Boolean = false,
)

class DiscogsClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build(),
) {

    suspend fun verifyToken(rawToken: String): Pair<Boolean, String> {
        val token = rawToken.trim()
        if (token.isEmpty()) return false to "Discogs token is empty"
        val req = Request.Builder()
            .url("https://api.discogs.com/oauth/identity")
            .header("Authorization", "Discogs token=$token")
            .header("User-Agent", "DynamoScrobble/3.2 +https://github.com/brownkemosabe/DynamoScrobble")
            .get()
            .build()
        return runCatching {
            executeCancellable(req) { resp ->
                if (!resp.isSuccessful) {
                    false to "HTTP ${resp.code}"
                } else {
                    val user = JSONObject(resp.body?.string().orEmpty()).optString("username", "").trim()
                    if (user.isNotBlank()) true to "Connected as $user"
                    else false to "Invalid Discogs token"
                }
            }
        }.getOrElse { false to (it.message ?: "Network error") }
    }

    suspend fun lookupGenresAndStyles(rawToken: String, artist: String, titleOrAlbum: String = ""): List<String> =
        lookupGenresAndStylesWithStatus(rawToken, artist, titleOrAlbum).tags

    suspend fun lookupGenresAndStylesWithStatus(rawToken: String, artist: String, titleOrAlbum: String = ""): DiscogsLookupResult {
        val token = rawToken.trim()
        if (token.isEmpty() || artist.isBlank()) return DiscogsLookupResult(emptyList(), ok = true)
        val url = buildString {
            append("https://api.discogs.com/database/search?artist=")
            append(URLEncoder.encode(artist, "UTF-8"))
            if (titleOrAlbum.isNotBlank()) {
                append("&release_title=").append(URLEncoder.encode(titleOrAlbum, "UTF-8"))
            }
            append("&type=release&per_page=3")
        }
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Discogs token=$token")
            .header("User-Agent", "DynamoScrobble/3.2 +https://github.com/brownkemosabe/DynamoScrobble")
            .get()
            .build()
        return runCatching {
            executeCancellable(req) { resp ->
                if (resp.code == 429) {
                    return@executeCancellable DiscogsLookupResult(emptyList(), ok = false, rateLimited = true)
                }
                if (!resp.isSuccessful) {
                    return@executeCancellable DiscogsLookupResult(emptyList(), ok = false)
                }
                val results = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results")
                    ?: return@executeCancellable DiscogsLookupResult(emptyList(), ok = true)
                val tags = LinkedHashSet<String>()
                for (i in 0 until results.length()) {
                    val item = results.optJSONObject(i) ?: continue
                    val genres = item.optJSONArray("genre")
                    if (genres != null) {
                        for (g in 0 until genres.length()) {
                            genres.optString(g).trim().takeIf { it.isNotBlank() }?.let { tags.add(it) }
                        }
                    }
                    val styles = item.optJSONArray("style")
                    if (styles != null) {
                        for (s in 0 until styles.length()) {
                            styles.optString(s).trim().takeIf { it.isNotBlank() }?.let { tags.add(it) }
                        }
                    }
                }
                DiscogsLookupResult(tags.toList(), ok = true)
            }
        }.getOrElse { DiscogsLookupResult(emptyList(), ok = false) }
    }

    private suspend fun <T> executeCancellable(req: Request, parser: (Response) -> T): T =
        suspendCancellableCoroutine { cont ->
            val call = httpClient.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { r ->
                        if (cont.isActive) {
                            runCatching { parser(r) }
                                .onSuccess { cont.resume(it) }
                                .onFailure { cont.resumeWith(Result.failure(it)) }
                        }
                    }
                }
            })
        }
}
