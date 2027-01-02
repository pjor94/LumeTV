package it.lumetv.app.data

import it.lumetv.core.Channel
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MediasetPageTest {
    private val host = "https://mediasetinfinity.mediaset.it"
    private val channel = Channel("id", "Canale 5", 5, "", "", "", "", "mediaset", "\$C5")
    private val meta = """<meta name="app-name" content="fixture">"""

    // Simulate the decoded page with a large tail, without allocating a multi-MiB fixture.
    private class Page(prefix: String) : Source {
        private val start = Buffer().writeUtf8(prefix)
        private val padding = ByteArray(8192) { ' '.code.toByte() }
        var bytes = 0L
        var closed = false
        override fun timeout() = Timeout.NONE
        override fun close() { closed = true }
        override fun read(sink: Buffer, byteCount: Long): Long {
            val remaining = 9L * 1024 * 1024 - bytes
            if (remaining <= 0) return -1
            if (!start.exhausted()) return start.read(sink, byteCount).also { bytes += it }
            val count = minOf(padding.size.toLong(), remaining, byteCount)
            sink.write(padding, 0, count.toInt())
            bytes += count
            return count
        }
        fun body(): ResponseBody = buffer().asResponseBody("text/html; charset=utf-8".toMediaType())
    }

    private fun client(page: Page, login: (String) -> Unit = {}) = HttpClient(
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = when {
                request.url.host == "mediasetinfinity.mediaset.it" -> page.body()
                request.url.encodedPath == "/ita/idm/v3.0/anonymous/login" -> {
                    val json = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                    login(JSONObject(json).getString("appName"))
                    """{"response":{"sid":"test","beToken":"test"}}""".toResponseBody()
                }
                request.url.encodedPath == "/ita/playback/v3.0/check" ->
                    """{"response":{"mediaSelector":{"url":"https://selector.example.theplatform.eu/smil"}}}""".toResponseBody()
                else -> """<smil><ref src="https://example.test/live.m3u8"/></smil>""".toResponseBody()
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build()
        }.build()
    )

    @Test fun largeHomepageClosesBeforeLoginAndDoesNotReadTheBody() = runBlocking {
        val page = Page("<head>".padEnd(4090) + meta + "</head><body>")
        var loginName: String? = null
        var closedAtLogin = false
        val resolver = MediasetResolver(client(page) { loginName = it; closedAtLogin = page.closed })
        assertEquals("https://example.test/live.m3u8", resolver.resolve(channel).url)
        assertEquals("fixture", loginName)
        assertTrue(closedAtLogin)
        assertTrue(page.bytes in 1..16384L)
    }

    @Test fun splitClosingTagExcludesMetadataInTheBody() = runBlocking {
        val page = Page("<head>".padEnd(4094) + "</HeAd><body>" + meta)
        val failure = runCatching { MediasetResolver(client(page)).resolve(channel) }.exceptionOrNull()
        assertTrue(failure is SourceException && failure.message.orEmpty().contains("accesso Mediaset"))
        assertTrue(page.closed)
        assertTrue(page.bytes <= 16384)
    }

    @Test fun unclosedHeadStopsAtTheLimitAndDoesNotAcceptTruncatedValues() = runBlocking {
        val page = Page("<head>".padEnd(65536 - meta.length + 2) + meta)
        val failure = runCatching { MediasetResolver(client(page)).resolve(channel) }.exceptionOrNull()
        assertTrue(failure is SourceException && failure.message.orEmpty().contains("accesso Mediaset"))
        assertTrue(page.bytes in 65536..73728L)
        assertTrue(page.closed)
    }

    @Test fun ordinaryGetStillRejectsLargeResponses() = runBlocking {
        val page = Page("<head>$meta</head>")
        val failure = runCatching { client(page).get(host) }.exceptionOrNull()
        assertTrue(failure is SourceException)
        assertEquals("Risposta del servizio troppo grande.", failure?.message)
        assertTrue(page.closed)
    }
}
