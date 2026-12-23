package io.github.brownkemosabe.dynamoscrobble

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test

class HttpLimitsTest {
    private fun resp(code: Int, body: String) = Response.Builder()
        .request(Request.Builder().url("https://example.test/").build()).protocol(Protocol.HTTP_1_1)
        .code(code).message("m").body(body.toResponseBody("text/html".toMediaType())).build()

    @Test fun normalBodiesPassThrough() = assertEquals("hello", HttpLimits.textOrEmpty(resp(200, "hello")))
    @Test fun failedRepliesAreEmpty() = assertEquals("", HttpLimits.textOrEmpty(resp(500, "oops")))
    @Test fun oversizedBodiesAreRefused() = assertEquals("", HttpLimits.textOrEmpty(resp(200, "x".repeat(5_000)), max = 1_000))
    @Test fun aBodyExactlyAtTheLimitIsKept() = assertEquals(1_000, HttpLimits.textOrEmpty(resp(200, "x".repeat(1_000)), max = 1_000).length)
}
