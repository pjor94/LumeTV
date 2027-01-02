package it.lumetv.app.data

import it.lumetv.core.VodMediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/** No device codes, user accounts or networking outside the fixtures. */
class MediasetVodTest {
    private class Service : Transport {
        var clock = 1_000L
        var polls = 0
        var visitors = 0
        var profiles = 0
        var checks = 0
        var selectors = 0
        var refuse = 0
        var selector = "https://link.theplatform.eu/s/test"
        var smil = """<smil><ref src="https://video.mediaset.net/movie.m3u8"/></smil>"""
        var feed: (HttpUrl) -> String = {
            """{"entries":[{"guid":"film","programType":"movie","mediasetprogram${'$'}channelsRights":["MediasetPlay_AVOD"]}]}"""
        }
        var duringLogin: () -> Unit = {}
        var duringPoll: () -> Unit = {}
        private var client = ""
        val vod = MediasetVod(this, { clock }) { clock += 4_000 }

        suspend fun link() {
            val code = vod.beginLogin()
            assertEquals(listOf("Uno", "Due"), vod.awaitProfiles(code))
            vod.selectProfile(code, 1)
        }

        override suspend fun get(url: String, headers: Map<String, String>): String {
            val address = url.toHttpUrl()
            assertFalse(headers.containsKey("Authorization"))
            return when (address.host) {
                "mediasetinfinity.mediaset.it" -> """<meta name="app-name" content="fixture"></head>"""
                "feed.entertainment.tv.theplatform.eu" -> {
                    assertTrue(address.queryParameter("byCustomValue").orEmpty().contains("{channelsRights}{MediasetPlay_AVOD}"))
                    assertFalse(url.contains("secret"))
                    feed(address)
                }
                "link.theplatform.eu" -> {
                    selectors++
                    assertEquals("profile-secret-$profiles", address.queryParameter("auth"))
                    assertEquals("smil", address.queryParameter("format"))
                    smil
                }
                else -> error("Unrecognised destination")
            }
        }

        override suspend fun post(url: String, data: JSONObject, headers: Map<String, String>): String {
            val address = url.toHttpUrl()
            assertEquals("services-ott-prod-fe.mediaset.net", address.host)
            val bearer = headers["Authorization"]
            val sid = address.queryParameter("sid")
            val result = when (address.encodedPath.removePrefix("/ita/")) {
                "idm/v3.0/anonymous/login" -> {
                    visitors++
                    assertNull(sid)
                    assertNull(bearer)
                    assertEquals("fixture", data.getString("appName"))
                    client = data.getString("client_id")
                    """{"sid":"sid-$visitors","beToken":"visitor-secret"}"""
                }
                "idm/v3.0/action/create" -> {
                    assertEquals("sid-$visitors", sid)
                    assertEquals("Bearer visitor-secret", bearer)
                    assertEquals("LOGIN", data.getString("action_name"))
                    assertEquals("https://account.mediasetinfinity.mediaset.it/tv?pin={action_pin}", data.getString("action_url"))
                    assertEquals(client, data.getJSONObject("action_data").getString("client_id"))
                    """{"action_id":"action-secret","action_pin":"009321"}"""
                }
                "idm/v3.0/action/pair" -> {
                    assertEquals("Bearer visitor-secret", bearer)
                    assertEquals("action-secret", data.getString("action_id"))
                    duringPoll()
                    polls++
                    if (polls == 1) """{"action_complete":false}""" else
                        """{"action_complete":true,"action_result":{"login":{"caToken":"account-secret",
                           "account":{"personas":[{"id":"a","name":"Uno"},{"id":"b","name":"Due"}]}}}}"""
                }
                "idm/v3.0/persona/login" -> {
                    assertNull(bearer)
                    assertEquals("sid-$visitors", sid)
                    assertEquals("b", data.getString("id"))
                    assertEquals("account-secret", data.getString("caToken"))
                    profiles++
                    duringLogin()
                    """{"beToken":"profile-secret-$profiles"}"""
                }
                "playback/v3.0/check" -> {
                    checks++
                    assertEquals("sid-$visitors", sid)
                    assertEquals("Bearer profile-secret-$profiles", bearer)
                    assertEquals("VOD", data.getString("streamType"))
                    assertEquals("Streaming", data.getString("delivery"))
                    assertEquals("fixture", data.getString("overrideAppName"))
                    assertTrue(data.getString("contentId") in setOf("film", "episode"))
                    if (checks <= refuse) return """{"error":{"code":"AG005"}}"""
                    """{"mediaSelector":{"url":"$selector","auth":"ignore","format":"smil"}}"""
                }
                else -> error("Unexpected request")
            }
            return """{"response":$result}"""
        }
    }

    private suspend fun failure(action: suspend () -> Any) {
        val error = runCatching { action() }.exceptionOrNull()
        assertTrue("Expected a source error", error is SourceException)
        assertFalse(error.toString().contains("secret"))
        assertNull(error?.cause)
    }

    @Test fun noAnonymousPlaybackOrAnonymousCatalogue() = runBlocking {
        val service = Service()
        failure { service.vod.browse(null, "", 1) }
        failure { service.vod.resolve("film") }
        val code = service.vod.beginLogin()
        assertEquals("https://account.mediasetinfinity.mediaset.it/tv?pin=009321", code.url)
        assertFalse(code.toString().contains(code.pin))
        assertEquals(listOf("Uno", "Due"), service.vod.awaitProfiles(code))
        assertEquals(2, service.polls)
        assertFalse(service.vod.signedIn)
        failure { service.vod.selectProfile(code, 12) }
        service.vod.selectProfile(code, 1)
        assertEquals(2, service.visitors)
        assertEquals("Due", service.vod.profileName)
        assertTrue(service.vod.signedIn)
        assertEquals("application/x-mpegURL", service.vod.resolve("film").mimeType)
        service.vod.logout()
        assertNull(service.vod.profileName)
        failure { service.vod.resolve("film") }
        assertEquals(1, service.checks)
    }

    @Test fun expiryRelinkingAndLogoutInvalidateOldResults() = runBlocking {
        val service = Service()
        val previous = service.vod.beginLogin()
        val code = service.vod.beginLogin()
        failure { service.vod.awaitProfiles(previous) }
        service.clock = code.expiresAt
        failure { service.vod.awaitProfiles(code) }
        assertEquals(0, service.polls)
        service.duringLogin = { service.vod.logout() }
        failure { service.link() }
        assertFalse(service.vod.signedIn)
        service.duringLogin = {}
        service.link()
        service.clock += 86_400_000
        assertFalse(service.vod.signedIn)
        failure { service.vod.resolve("film") }
        assertEquals(0, service.checks)
    }

    @Test fun pollFailuresAreSanitizedAndCancellationPropagates() = runBlocking {
        val service = Service()
        service.duringPoll = { throw IOException("secret sid and token") }
        failure { service.link() }
        service.duringPoll = { throw CancellationException() }
        assertTrue(runCatching { service.link() }.exceptionOrNull() is CancellationException)
        assertFalse(service.vod.signedIn)
    }

    @Test fun aMissingFeedIsEmptyAndNetworkFailuresDoNotExposeTokens() = runBlocking {
        val service = Service()
        service.link()
        service.feed = { throw SourceException("secret error", 404) }
        assertTrue(service.vod.browse(null, "", 1).items.isEmpty())
        assertFalse(service.vod.scanPage(null, 1).complete)
        service.feed = { throw SourceException("secret error", 503) }
        failure { service.vod.browse(null, "", 1) }
        assertTrue(service.vod.signedIn)
    }

    @Test fun selectsOnlySupportedMetadataFieldsForEachFeedAndSeparatesAgeRatings() = runBlocking {
        val service = Service()
        service.link()
        val prefix = "mediasetprogram\$"
        var calls = 0
        service.feed = { url ->
            calls++
            val film = url.queryParameter("byProgramType") == "movie"
            val fields = requireNotNull(url.queryParameter("fields")).split(',')
            assertTrue(fields.containsAll(listOf(":genres", ":countryProduction", "ratings")))
            assertEquals(film, ":duration" in fields)
            assertEquals(film, "languages" in fields)
            """{"entries":[{"guid":"film","id":"123","title":"Titolo",
                "${prefix}channelsRights":["MediasetPlay_AVOD"],"${prefix}genres":["Storia"],
                "${prefix}countryProduction":["ITALIA"],"${prefix}duration":5050,
                "languages":["ita","eng"],"ratings":[{"scheme":"urn.ita","rating":"giallo"}]}],
                "totalResults":1,"startIndex":1}"""
        }
        val items = service.vod.scanPage(null, 1).items
        assertEquals(2, calls)
        val movie = items.single { it.type == VodMediaType.MOVIE }
        val series = items.single { it.type == VodMediaType.TV }
        assertEquals(listOf("Storia"), movie.genres)
        assertEquals(NativeFacts(seconds = 5050, countries = listOf("ITALIA"),
            languages = listOf("it", "en"), certificate = "giallo"), movie.facts)
        assertEquals(NativeFacts(countries = listOf("ITALIA"), certificate = "giallo"), series.facts)
    }

    @Test fun scanUsesRawBatchLengthsAndDoesNotRereadAnExhaustedFeed() = runBlocking {
        val service = Service()
        service.link()
        val ranges = mutableListOf<String>()
        service.feed = { url ->
            val film = url.queryParameter("byProgramType") == "movie"
            val range = requireNotNull(url.queryParameter("range"))
            ranges += (if (film) "film " else "series ") + range
            val first = range.substringBefore("-").toInt()
            val total = if (film) 5 else 1
            val rows = (first..minOf(first + 1, total)).joinToString(",") { n ->
                val right = if (n == 2) "SVOD" else "MediasetPlay_AVOD"
                """{"guid":"film$n","id":"$n","title":"Titolo $n","mediasetprogram${'$'}channelsRights":["$right"]}"""
            }
            """{"entries":[$rows],"totalResults":$total,"startIndex":$first}"""
        }
        val pages = (1..3).map { service.vod.scanPage(null, it) }
        assertEquals(listOf(true, true, false), pages.map { it.more })
        assertTrue(pages.all { it.complete && it.revision == pages.first().revision })
        assertEquals(setOf("film1", "film3", "film4", "film5", "1"), pages.flatMap { it.items }.map { it.id }.toSet())
        assertEquals(listOf("film 1-100", "series 1-100", "film 3-102", "film 5-104"), ranges)
        val old = service.vod.scanPage(null, 1)
        service.vod.invalidateCatalog()
        assertTrue(service.vod.signedIn)
        assertFalse(service.vod.scanPage(null, 2).complete)
        assertNotEquals(old.revision, service.vod.scanPage(null, 1).revision)
        assertEquals(0, service.checks)
    }

    @Test fun missingRowsOrChangingTotalsCannotCommitTruncatedScan() = runBlocking {
        val service = Service()
        service.link()
        service.feed = { """{"entries":[],"totalResults":2}""" }
        val missing = service.vod.scanPage(null, 1)
        assertFalse(missing.more)
        assertFalse(missing.complete)
        service.feed = { url ->
            if (url.queryParameter("byProgramType") == null) """{"entries":[],"totalResults":0}"""
            else {
                val n = requireNotNull(url.queryParameter("range")).substringBefore("-").toInt()
                """{"totalResults":${n+1},"entries":[{"guid":"f$n","title":"Film $n",
                    "mediasetprogram${'$'}channelsRights":["MediasetPlay_AVOD"]}]}"""
            }
        }
        assertTrue(service.vod.scanPage(null, 1).more)
        assertFalse(service.vod.scanPage(null, 2).complete)
        service.feed = { url ->
            if (url.queryParameter("byProgramType") == null) """{"entries":[],"totalResults":0}"""
            else """{"totalResults":2,"entries":[{"guid":"same","title":"Film",
                 "mediasetprogram${'$'}channelsRights":["MediasetPlay_AVOD"]}]}"""
        }
        assertTrue(service.vod.scanPage(null, 1).more)
        assertFalse(service.vod.scanPage(null, 2).complete)
    }

    @Test fun pagingAccentInsensitiveSearchAndFreeRights() = runBlocking {
        val service = Service()
        service.link()
        val ranges = mutableListOf<String?>()
        service.feed = { url ->
            ranges += url.queryParameter("range")
            assertEquals("movie", url.queryParameter("byProgramType"))
            """{"totalResults":49,"entries":[
                {"guid":"film","title":"Caffè","year":2024,"mediasetprogram${'$'}channelsRights":["MediasetPlay_AVOD"],
                "thumbnails":{"image_vertical-264x396":{"url":"https://static.mediaset.it/one.jpg"},
                "image_keyframe_poster-1280x720":{"url":"https://other.invalid/private"}}},
                {"guid":"unavailable","title":"Caffè a pagamento","mediasetprogram${'$'}channelsRights":["SVOD"]},
                {"guid":"https://bad.invalid","title":"Caffè due","mediasetprogram${'$'}channelsRights":["MediasetPlay_AVOD"]}]}"""
        }
        val page = service.vod.browse(VodMediaType.MOVIE, "", 2)
        assertTrue(page.more)
        assertEquals("film", page.items.single().id)
        assertEquals(2024, page.items.single().year)
        assertEquals("https://static.mediaset.it/one.jpg", page.items.single().poster)
        assertEquals("", page.items.single().backdrop)
        assertEquals("Caffè", service.vod.browse(VodMediaType.MOVIE, "caffe", 1).items.single().title)
        assertEquals(listOf("25-48", "1-5000", null), ranges)
        assertTrue(service.vod.browse(VodMediaType.MOVIE, "altro", 1).items.isEmpty())
        assertEquals(3, ranges.size)
        service.vod.logout()
        failure { service.vod.browse(VodMediaType.MOVIE, "caffe", 1) }
    }

    @Test fun documentarySearchKeepsItsOwnAvodIndexForMoviesAndSeries() = runBlocking {
        val service = Service()
        assertTrue(service.vod.collection(VodCollection.RECENT, "", 1).items.isEmpty())
        failure { service.vod.collection(VodCollection.DOCUMENTARIES, "", 1) }
        service.link()
        val tags = mutableListOf<String?>()
        service.feed = { url ->
            val tag = url.queryParameter("byTags")
            tags += tag
            val key = when {
                tag != "category:Documentari" -> """"guid":"film""""
                url.encodedPath.endsWith("series-v2") -> """"id":"https://example.test/34""""
                else -> """"guid":"doc""""
            }
            """{"entries":[{$key,"title":"Città","mediasetprogram${'$'}channelsRights":["MediasetPlay_AVOD"]},
                {"guid":"paid","title":"Città a pagamento","mediasetprogram${'$'}channelsRights":["SVOD"]}]}"""
        }
        assertEquals("film", service.vod.browse(VodMediaType.MOVIE, "citta", 1).items.single().id)
        tags.clear()
        val rows = service.vod.collection(VodCollection.DOCUMENTARIES, "citta", 1)
        assertEquals(setOf("doc", "34"), rows.items.map { it.id }.toSet())
        assertEquals(List(4) { "category:Documentari" }, tags)
        service.vod.logout()
        failure { service.vod.collection(VodCollection.DOCUMENTARIES, "citta", 1) }
    }

    @Test fun seriesSeasonEpisodeAndAuthorizedWidevine() = runBlocking {
        val service = Service()
        service.link()
        service.feed = { url ->
            val rights = """"mediasetprogram${'$'}channelsRights":["MediasetPlay_AVOD"]"""
            val record = when {
                url.encodedPath.endsWith("series-v2") -> """{"id":"https://example.test/34","title":"Serie",$rights}"""
                url.queryParameter("byGuid") == "episode" -> {
                    assertEquals("34", url.queryParameter("bySeriesId"))
                    assertEquals("56", url.queryParameter("byTvSeasonId"))
                    assertTrue(url.queryParameter("byCustomValue")!!.contains("{editorialType}{Full Episode}"))
                    """{"guid":"episode","programType":"episode","mediasetprogram${'$'}editorialType":"Full Episode",$rights}"""
                }
                else -> {
                    assertEquals("34", url.queryParameter("bySeriesId"))
                    assertEquals("episode", url.queryParameter("byProgramType"))
                    assertTrue(url.queryParameter("byCustomValue")!!.contains("{editorialType}{Full Episode}"))
                    if (url.queryParameter("byTvSeasonId") == "56") """{"guid":"episode","title":"Inizio",$rights}"""
                    else """{"tvSeasonNumber":2,"tvSeasonId":"https://example.test/56",$rights},
                        {"tvSeasonNumber":2,"tvSeasonId":"https://example.test/56",$rights}"""
                }
            }
            """{"entries":[$record]}"""
        }
        val series = service.vod.browse(VodMediaType.TV, "", 1).items.single()
        val season = service.vod.seasons(series.id).single()
        assertEquals("Stagione 2", season.label)
        val episode = service.vod.episodes(series.id, season.id).single()
        assertEquals("Inizio", episode.title)
        assertEquals("34~56~episode", episode.id)
        service.smil = """<smil><body><seq><par><switch>
            <ref security="commonEncryption" src="https://video.mediaset.net/video.mpd?a=1&amp;b=2">
              <param name="trackingData" value="x|pid=release1|z"/>
            </ref></switch></par></seq></body></smil>"""
        val stream = service.vod.resolve(episode.id)
        assertEquals("application/dash+xml", stream.mimeType)
        assertEquals("https://video.mediaset.net/video.mpd?a=1&b=2", stream.url)
        val license = stream.drm!!.licenseUrl.toHttpUrl()
        assertEquals("widevine.entitlement.theplatform.eu", license.host)
        assertEquals("release1", license.queryParameter("releasePid"))
        assertEquals("profile-secret-1", license.queryParameter("token"))
        assertFalse(stream.headers.containsKey("Authorization"))
        assertFalse(stream.toString().contains("secret"))
    }

    @Test fun oneSessionRenewalAndNoAnonymousFallback() = runBlocking {
        val service = Service()
        service.link()
        service.refuse = 1
        assertNull(service.vod.resolve("film").drm)
        assertEquals(2, service.profiles)
        assertEquals(2, service.checks)
        service.refuse = 99
        failure { service.vod.resolve("film") }
        assertEquals(3, service.profiles)
        assertEquals(4, service.checks)
        assertEquals(1, service.selectors)
        assertFalse(service.vod.signedIn)
    }

    @Test fun staleGuidPaidOfferOrClipCannotStartPlayback() = runBlocking {
        val service = Service()
        service.link()
        service.feed = { """{"entries":[
            {"guid":"other","programType":"movie","mediasetprogram${'$'}channelsRights":["MediasetPlay_AVOD"]},
            {"guid":"film","programType":"movie","mediasetprogram${'$'}channelsRights":["SVOD"]},
            {"guid":"film","programType":"episode","mediasetprogram${'$'}editorialType":"Clip",
             "mediasetprogram${'$'}channelsRights":["MediasetPlay_AVOD"]}]}""" }
        failure { service.vod.resolve("film") }
        failure { service.vod.resolve("34~56~film") }
        failure { service.vod.resolve("https://bad.invalid/") }
        assertEquals(0, service.checks)
    }

    @Test fun noBearerForUntrustedSelectorsAndNoPlaybackOnErrorSmil() = runBlocking {
        val service = Service()
        service.link()
        val selector = service.selector
        service.selector = "https://link.theplatform.eu.example.test/"
        failure { service.vod.resolve("film") }
        assertEquals(0, service.selectors)
        service.selector = selector
        service.smil = """<smil><ref src="https://video.mediaset.net/denied"><param value = 'true' name="isException"/></ref></smil>"""
        failure { service.vod.resolve("film") }
        service.smil = """<smil><ref security="commonEncryption" src="https://video.mediaset.net/denied.mpd"/></smil>"""
        failure { service.vod.resolve("film") }
        assertEquals(2, service.selectors)
    }
}
