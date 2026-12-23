package io.github.brownkemosabe.dynamoscrobble

import okhttp3.Response
import okio.Buffer

/** Response bodies are text from public pages and APIs. A body over [max] bytes is refused, so a bad or hostile reply cannot exhaust memory. */
object HttpLimits {
    const val MAX_TEXT_BYTES = 2_000_000L

    /** The body as text, or "" when the reply failed or is larger than [max] bytes. */
    fun textOrEmpty(r: Response, max: Long = MAX_TEXT_BYTES): String {
        if (!r.isSuccessful) return ""
        val src = r.body?.source() ?: return ""
        val buf = Buffer()
        var total = 0L
        while (true) {
            val n = src.read(buf, 8_192)
            if (n < 0) break
            total += n
            if (total > max) return ""
        }
        return buf.readString(r.body?.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8)
    }
}
