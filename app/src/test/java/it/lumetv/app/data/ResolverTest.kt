package it.lumetv.app.data

import it.lumetv.core.Channel
import it.lumetv.core.M3uParser
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ResolverTest {
    @Test fun `SMIL namespaced references preserve DRM PID and unescape URL`() {
        val smil = """<smil xmlns="http://www.w3.org/2005/SMIL21/Language"><body><seq><switch>
            <ref src="https://cdn.example/live.mpd?a=1&amp;b=2" security="commonEncryption">
            <param name="trackingData" value="foo|pid=channel-pid|bar"/></ref>
            </switch></seq></body></smil>"""
        val (url, pid) = parseSmil(smil)
        assertEquals("https://cdn.example/live.mpd?a=1&b=2", url)
        assertEquals("channel-pid", pid)
    }

    @Test(expected = SourceException::class) fun `encrypted SMIL without PID fails before playback`() {
        parseSmil("""<smil><ref src="https://example.org/live.mpd" security="commonEncryption"/></smil>""")
    }

    @Test(expected = SourceException::class) fun `SMIL never resolves external entities`() {
        parseSmil("""<!DOCTYPE smil [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><smil>&xxe;</smil>""")
    }

    @Test fun `Rai 4K selects nested 4K service and Radio 2 selects visual feed`() {
        val json = JSONObject("""{"Configuration":{"Editors":{"Editor":[{"Services":[{"delivery":"3","Service":[
            {"name":"Rai 1","url":"https://example/rai1"},{"name":"Rai 4K","url":"https://example/4k"},
            {"name":"Rai Radio 2","url":"https://example/audio"},{"name":"Rai Radio 2 Visual","url":"https://example/visual"}
            ]}]}]}}}""")
        assertEquals("https://example/4k", RaiServices.find(json, channel("rai", "Rai 4K")))
        assertEquals("https://example/visual", RaiServices.find(json, channel("rai", "Rai Radio 2")))
    }

    @Test fun `TGR uses region identifier instead of first Rai 3 service`() {
        val json = JSONObject("""{"Configuration":{"Editors":{"Editor":[{"Services":[{"delivery":"3","Service":[
            {"name":"Rai 3","dvbTriplet":"0.0.300","url":"https://example/general"},
            {"name":"Rai 3 TGR Lombardia","dvbTriplet":"0.0.304","url":"https://example/lombardia"}
            ]}]}]}}}""")
        assertEquals("https://example/lombardia", RaiServices.find(json, channel("rainewsrg", "lombardia")))
        assertNull(RaiServices.find(json, channel("rainewsrg", "missing")))
    }

    @Test fun `Mediaset resolves M3U channel codes with one anonymous v3 session`() = runTest {
        val stations = listOf("C5" to "Canale 5", "I1" to "Italia 1", "R4" to "Rete 4", "LB" to "Mediaset 20",
            "KB" to "Boing", "2K" to "K2", "FK" to "Frisbee", "LA" to "Cartoonito")
        val playlist = stations.joinToString("\n", prefix = "#EXTM3U\n") { (code, name) ->
            "#EXTINF:-1,$name\nplugin://plugin.video.wltvhelper/play/mediaset/$$code"
        }
        val transport = MediasetTransport()
        val resolver = StreamResolver(transport)
        for (station in M3uParser.parse(playlist)) {
            val stream = resolver.resolve(station)
            assertEquals("https://example/live.mpd", stream.url)
            assertTrue(stream.drm!!.licenseUrl.contains("releasePid=PID"))
        }
        assertEquals(stations.map { it.first }, transport.requestedCodes)
        assertEquals(1, transport.logins)
    }

    @Test fun `Mediaset renews a rejected anonymous session on v3 errors in HTTP 200 responses`() = runTest {
        for (error in listOf("AG005", "AG006", "MX401", "MX403")) {
            val transport = MediasetTransport(error)
            val stream = MediasetResolver(transport).resolve(channel("mediaset", "\$2K"))
            assertEquals("https://example/live.mpd", stream.url)
            assertEquals(listOf("2K", "2K"), transport.requestedCodes)
            assertEquals(2, transport.logins)
        }
    }

    @Test fun `Mediaset stops after the second rejected session`() = runTest {
        val transport = MediasetTransport("AG005", "MX403")
        val resolver = MediasetResolver(transport)
        val failure = runCatching { resolver.resolve(channel("mediaset", "\$FK")) }.exceptionOrNull()
        assertTrue(failure is SourceException)
        assertEquals(listOf("FK", "FK"), transport.requestedCodes)
        assertEquals(2, transport.logins)
    }

    @Test fun `Mediaset PL048 without a selector fails without retrying`() = runTest {
        val transport = MediasetTransport("PL048")
        val resolver = MediasetResolver(transport)
        val failure = runCatching { resolver.resolve(channel("mediaset", "\$2K")) }.exceptionOrNull()
        assertTrue(failure is SourceException)
        assertEquals(listOf("2K"), transport.requestedCodes)
        assertEquals(1, transport.logins)
    }

    private class MediasetTransport(private vararg val playbackErrors: String) : Transport {
        val requestedCodes = mutableListOf<String>()
        var logins = 0

        override suspend fun get(url: String, headers: Map<String, String>): String =
            if (url == "https://mediasetinfinity.mediaset.it") {
                """<meta name="app-name" content="mediaset-test">"""
            } else {
                assertTrue(url.startsWith("https://selector.example.theplatform.eu/smil?"))
                """<smil><body><ref src="https://example/live.mpd" security="commonEncryption"><param value="a|pid=PID|z"/></ref></body></smil>"""
            }

        override suspend fun post(url: String, data: JSONObject, headers: Map<String, String>): String {
            val api = "https://services-ott-prod-fe.mediaset.net/ita"
            assertEquals("application/json", headers["Accept"])
            if (url == "$api/idm/v3.0/anonymous/login") {
                logins++
                assertEquals("mediaset-test", data.getString("appName"))
                assertFalse(headers.containsKey("Authorization"))
                return """{"response":{"sid":"SID-$logins","beToken":"TOKEN-$logins"}}"""
            }
            assertEquals("$api/playback/v3.0/check?sid=SID-$logins", url)
            assertEquals("Bearer TOKEN-$logins", headers["Authorization"])
            assertEquals("LIVE", data.getString("streamType"))
            requestedCodes += data.getString("channelCode")
            val error = playbackErrors.getOrNull(requestedCodes.lastIndex)
            if (error != null) return """{"isOk":false,"error":{"code":"$error"}}"""
            return """{"response":{"mediaSelector":{"url":"https://selector.example.theplatform.eu/smil","format":"SMIL"}}}"""
        }
    }

    private fun channel(broadcaster: String, key: String) = Channel("id", key, 1, "", "", "", "", broadcaster, key)
}
