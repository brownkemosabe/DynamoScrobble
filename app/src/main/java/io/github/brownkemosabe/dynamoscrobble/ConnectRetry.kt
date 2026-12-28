package io.github.brownkemosabe.dynamoscrobble

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Some servers now and then ignore an attempt to connect. The phone repeats it ever more slowly, so waiting costs up to twelve
 * seconds, while a new attempt usually succeeds in a fraction of one. Give up early, then allow more time for a slow network.
 * Only attempts that never connected are repeated: nothing has been sent, so nothing can be sent twice.
 */
class ConnectRetry(private val waitsMs: IntArray = intArrayOf(2_500, 4_000, 8_000)) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        for (i in waitsMs.indices) {
            try {
                return chain.withConnectTimeout(waitsMs[i], TimeUnit.MILLISECONDS).proceed(chain.request())
            } catch (e: IOException) {
                if (i == waitsMs.lastIndex || chain.call().isCanceled() || !neverConnected(e)) throw e
            }
        }
        throw IOException("not reached")
    }

    companion object {
        fun neverConnected(e: IOException) = e is SocketTimeoutException && e.message.orEmpty().let { it.startsWith("failed to connect", ignoreCase = true) || it.startsWith("connect timed out", ignoreCase = true) }
    }
}
