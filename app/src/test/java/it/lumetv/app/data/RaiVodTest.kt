package it.lumetv.app.data

import it.lumetv.core.VodMediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class RaiVodTest {
    private val loginPath = "/atomatic/raisso-service/login/site"
    private val relinkerPath = "/relinker/relinkerServlet.htm"
    private val relinker = "http://mediapolis.rai.it$relinkerPath?cont=42&output=7"
    private val ok = Reply("""{"response":"OK","raisso":{"ua":"fake-session"}}""")
    private val programme = Reply("""{"first_item_path":"/video/title.json"}""")
    private val video = Reply("""{"video":{"content_url":"$relinker"}}""")
    private val stream = Reply("""{"video":["https://cdn.example/video.m3u8"]}""")
    private val requests = CopyOnWriteArrayList<Request>()
    private var now = 1L
    private class Reply(val json: String, val status: Int = 200)

    // Intercept before DNS. No credentials or requests ever leave this test process.
    private fun service(reply: (String) -> Reply): RaiVod {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val response = reply(request.url.encodedPath)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(response.status).message("Fixture").body(response.json.toResponseBody())
                .apply { if (response.status == 302) header("Location", "https://other.example/target") }
                .build()
        }.build()
        return RaiVod(client) { now }
    }

    private suspend fun errorFrom(action: suspend () -> Any): SourceException {
        try {
            action()
            throw AssertionError("Expected RaiPlay to reject the request")
        } catch (e: SourceException) {
            return e
        }
    }

    @Test fun browsePaginatesDistinctTitlesAndSearchesCachedGenrePages() = runBlocking {
        val movies = (1..25).joinToString(",") {
            """{"type":"RaiPlay Programma Item","layout":"single","name":"Città $it",
               "path_id":"/programmi/film$it.json","images":{"portrait43":"/poster.jpg","landscape":"//other.example/bad"}}"""
        }
        val rai = service { path ->
            when (path) {
                "/tipologia/film/index.json" -> Reply("""{"contents":[{"type":"RaiPlay Slider Generi Block","contents":[
                    {"name":"Tutti","path_id":"/genere/tutti.json"},{"name":"Dramma","path_id":"/genere/dramma.json"},
                    {"name":"Errore","path_id":"/genere/errore.json"}]}]}""")
                "/genere/dramma.json" -> Reply("""{"contents":{"C":[$movies,$movies],
                    "S":[{"type":"RaiPlay Programma Item","layout":"multi","name":"Serie","path_id":"/programmi/serie.json"}]}}""")
                "/genere/errore.json" -> Reply("{}", 500)
                else -> Reply("""{"contents":[]}""")
            }
        }
        val first = rai.browse(VodMediaType.MOVIE, "", 1)
        assertFalse(first.complete)
        assertEquals(listOf("Dramma"), first.items.first().genres)
        assertEquals(24, first.items.size)
        assertTrue(first.more)
        assertEquals("https://www.raiplay.it/poster.jpg", first.items.first().poster)
        assertEquals("", first.items.first().backdrop)
        val second = rai.browse(VodMediaType.MOVIE, "", 2)
        assertFalse(second.complete)
        assertEquals("film25", second.items.single().id)
        assertFalse(rai.browse(VodMediaType.MOVIE, "", 3).more)
        assertEquals("film20", rai.browse(null, "CITTA 20", 1).items.single().id)
        assertEquals("serie", rai.browse(VodMediaType.TV, "", 1).items.single().id)
        assertEquals(1, requests.count { it.url.encodedPath == "/genere/dramma.json" })
        assertFalse(requests.any { "tutti" in it.url.encodedPath || it.header("x-ua-token") != null })
    }

    @Test fun readsFeaturedDetailsOnlyForMatchingProgrammesWithoutLoadingTheirPages() = runBlocking {
        val rai = service { path ->
            when (path) {
                "/tipologia/documentari/index.json" -> Reply("""{"contents":[
                    {"type":"RaiPlay Slider Generi Block","contents":[{"name":"Arte","path_id":"/genere/arte.json"}]},
                    {"contents":[{"type":"RaiPlay Programma Item","path_id":"/programmi/uno.json",
                      "details":[{"key":"genre","value":"Storia"},{"key":"year","value":"2021"},
                        {"key":"country","value":"Italia"},{"key":"parental_control","value":"BA"}]}]}]}""")
                "/genere/arte.json" -> Reply("""{"contents":{"A":[
                    {"type":"RaiPlay Programma Item","layout":"single","name":"Arte","path_id":"/programmi/uno.json"},
                    {"type":"RaiPlay Programma Item","layout":"single","name":"Arte","path_id":"/programmi/due.json"}
                ]}}""")
                else -> error("Unexpected route")
            }
        }
        val items = rai.collection(VodCollection.DOCUMENTARIES, "", 1).items
        assertEquals(2, requests.size)
        assertNull(items.first().year)
        assertEquals(listOf("Arte", "Storia"), items.first().genres)
        assertEquals(NativeFacts(startYear = 2021, countries = listOf("Italia"), certificate = "BA"), items.first().facts)
        assertEquals(NativeFacts(), items.last().facts)
    }

    @Test fun rebuildingTheIndexKeepsTheSessionAndMarksMissingGenresAsPartial() = runBlocking {
        var missing = true
        val rai = service { path ->
            when (path) {
                loginPath -> ok
                "/tipologia/documentari/index.json" -> Reply("""{"contents":[{"type":"RaiPlay Slider Generi Block",
                    "contents":[{"name":"Arte","path_id":"/genere/arte.json"}]}]}""")
                "/genere/arte.json" -> if (missing) Reply("{}", 404) else Reply("""{"contents":{"A":[
                    {"type":"RaiPlay Programma Item","layout":"single","name":"Arte","path_id":"/programmi/arte.json"}]}}""")
                else -> error("Unexpected request")
            }
        }
        rai.login("example@test.invalid", "fake")
        assertFalse(rai.scanPage(VodCollection.DOCUMENTARIES, 1).complete)
        missing = false
        rai.invalidateCatalog()
        val page = rai.scanPage(VodCollection.DOCUMENTARIES, 1)
        assertTrue(page.complete)
        assertEquals(listOf("Arte"), page.items.single().genres)
        assertTrue(rai.signedIn)
    }

    @Test fun disabledGenreInBambiniDoesNotInvalidateTheOtherGenreFeeds() = runBlocking {
        val rai = service { path ->
            when (path) {
                "/tipologia/bambini/index.json" -> Reply("""{"contents":[{"type":"RaiPlay Slider Generi Block","contents":[
                    {"type":"RaiPlay Genere Item","name":"Scoprili    tutti","path_id":"/genere/tutti.json"},
                    {"type":"RaiPlay Genere Item","name":"Per imparare","path_id":"","weblink":""},
                    {"type":"RaiPlay Genere Item","name":"Programmi","path_id":"/genere/programmi.json"}]}]}""")
                "/genere/tutti.json", "/genere/programmi.json" -> {
                    val id = if (path == "/genere/tutti.json") "uno" else "due"
                    Reply("""{"contents":{"A":[{"type":"RaiPlay Programma Item","layout":"multi",
                        "name":"Serie $id","path_id":"/programmi/$id.json"}]}}""")
                }
                else -> {
                    check(path.startsWith("/tipologia/"))
                    Reply("""{"contents":[]}""")
                }
            }
        }
        val first = rai.scanPage(null, 1)
        assertTrue(first.more && first.complete)
        val last = rai.scanPage(null, 2)
        assertTrue(last.complete)
        assertFalse(last.more)
        assertEquals(listOf("uno", "due"), last.items.map { it.id })
        assertEquals(listOf("Programmi"), last.items.last().genres)
        assertEquals(2, requests.count { it.url.encodedPath.startsWith("/genere/") })
    }

    @Test fun malformedGenreTargetsAndEntirelyDisabledSlidersRemainPartial() = runBlocking {
        val valid = """{"name":"Storia","path_id":"/genere/storia.json"}"""
        val tile = """"type":"RaiPlay Genere Item","name":"Arte""""
        for (contents in listOf(
            """{$tile,"path_id":"","weblink":""}""",
            """$valid,{$tile,"weblink":""}""",
            """$valid,{$tile,"path_id":null,"weblink":""}""",
            """$valid,{$tile,"path_id":""}""",
            """$valid,{$tile,"path_id":"","weblink":"/genere/arte.html"}""",
            """$valid,{$tile,"path_id":"/genere/arte","weblink":""}""",
            """$valid,null"""
        )) {
            val rai = service { path ->
                when (path) {
                    "/tipologia/documentari/index.json" -> Reply("""{"contents":[
                        {"type":"RaiPlay Slider Generi Block","contents":[$contents]}]}""")
                    "/genere/storia.json" -> Reply("""{"contents":{}}""")
                    else -> error("Unexpected request")
                }
            }
            assertFalse(contents, rai.scanPage(VodCollection.DOCUMENTARIES, 1).complete)
        }
    }

    @Test fun documentaryCollectionReadsOnlyItsExplicitGenrePaths() = runBlocking {
        val rai = service { path ->
            when (path) {
                "/tipologia/documentari/index.json" -> Reply("""{"contents":[{"type":"RaiPlay Slider Generi Block",
                    "contents":[{"name":"Storia","path_id":"/genere/storia.json"}]}]}""")
                "/genere/storia.json" -> Reply("""{"contents":{"C":[{"type":"RaiPlay Programma Item",
                    "layout":"multi","name":"Città","path_id":"/programmi/serie.json"}]}}""")
                else -> Reply("{}", 404)
            }
        }
        assertTrue(rai.collection(VodCollection.RECENT, "", 1).items.isEmpty())
        assertTrue(requests.isEmpty())
        val result = rai.collection(VodCollection.DOCUMENTARIES, "citta", 1)
        assertEquals("serie", result.items.single().id)
        assertEquals(VodMediaType.TV, result.items.single().type)
        assertEquals(listOf("/tipologia/documentari/index.json", "/genere/storia.json"), requests.map { it.url.encodedPath })
        assertFalse(requests.any { it.header("x-ua-token") != null })
    }

    @Test fun sparseSearchContinuesPastEmptyPagesWithAtMostNineRequestsPerPage() = runBlocking {
        val rai = service { path ->
            if (path.startsWith("/tipologia/")) {
                val section = path.split('/')[2]
                val genres = (1..4).joinToString(",") {
                    """{"name":"Genere $it","path_id":"/genere/$section-$it.json"}"""
                }
                Reply("""{"contents":[{"type":"RaiPlay Slider Generi Block","contents":[$genres]}]}""")
            } else {
                val slug = path.substringAfterLast('/').removeSuffix(".json")
                val title = if (slug.endsWith("-4")) "Città lontana" else "Altro titolo"
                Reply("""{"contents":{"C":[{"type":"RaiPlay Programma Item","layout":"single",
                    "name":"$title","path_id":"/programmi/$slug.json"}]}}""")
            }
        }
        val ids = mutableListOf<String>()
        for (page in 1..4) {
            val before = requests.size
            val result = rai.browse(VodMediaType.MOVIE, "citta", page)
            assertTrue(requests.size - before in 1..9)
            assertEquals(page < 4, result.more)
            if (page <= 2) assertTrue(result.items.isEmpty())
            ids += result.items.map { it.id }
        }
        assertEquals(6, ids.distinct().size)
        assertEquals(6, ids.size)
        assertEquals(30, requests.size)
        assertEquals(30, requests.distinctBy { it.url }.size)
        val other = rai.browse(null, "nessuna corrispondenza", 1)
        assertTrue(other.items.isEmpty())
        assertFalse(other.more)
        assertEquals(30, requests.size)
    }

    @Test fun filmUsesFreshRelinkerAndSeparatesAccountFromLicenseAndMedia() = runBlocking {
        val rai = service {
            when (it) {
                loginPath -> ok
                "/programmi/film.json" -> programme
                "/video/title.json" -> video
                relinkerPath -> Reply("""{"video":["https://cdn.example/film.mpd?sig=ok"],
                    "licence_server_map":{"drmLicenseUrlValues":[{"drm":"OTHER"},{"drm":"WIDEVINE",
                    "licenceUrl":"https://license.example/license?Authorization=t%2B1"}]}}""")
                else -> Reply("{}", 404)
            }
        }
        errorFrom { rai.resolve("film") }
        assertTrue(requests.isEmpty())
        rai.login(" viewer@example.invalid ", " pass+word &")
        val login = requests.single()
        assertEquals("https://www.raiplay.it$loginPath", login.url.toString())
        assertEquals("POST", login.method)
        val form = login.body as FormBody
        val fields = (0 until form.size).associate { form.name(it) to form.value(it) }
        assertEquals("viewer@example.invalid", fields["email"])
        assertEquals(" pass+word &", fields["password"])
        assertTrue(fields["domainApiKey"].orEmpty().isNotBlank())
        repeat(2) {
            val resolved = rai.resolve("film")
            assertEquals("application/dash+xml", resolved.mimeType)
            assertEquals("https://license.example/license", resolved.drm?.licenseUrl)
            assertEquals("t+1", resolved.drm?.headers?.get("nv-authorizations"))
            assertNull(resolved.drm?.headers?.get("x-ua-token"))
            assertNull(resolved.headers["x-ua-token"])
            assertNull(resolved.headers["nv-authorizations"])
        }
        assertEquals(2, requests.count { it.url.encodedPath == "/video/title.json" })
        val auth = requests.filter { it.header("x-ua-token") != null }
        assertEquals(2, auth.size)
        assertTrue(auth.all { it.url.toString() == "https://mediapolis.rai.it$relinkerPath?cont=42&output=62" &&
            it.header("x-ua-token") == "fake-session" })
    }

    @Test fun firstProgrammeBlockAndFullEpisodesOnlyWithRevalidation() = runBlocking {
        var available = true
        val rai = service {
            when (it) {
                loginPath -> ok
                "/programmi/serie.json" -> Reply("""{"blocks":[{},{"sets":[{"id":"s1","name":"Stagione 1"}]},
                    {"sets":[{"id":"extra","name":"Extra"}]}]}""")
                "/programmi/serie/s1.json" -> if (!available) Reply("""{"items":[]}""") else Reply("""{"items":[
                    {"id":"clip","forma":"Clip","video_url":"$relinker"},
                    {"id":"e1","forma":"Integrale","episode":"1","episode_title":"Inizio","video_url":"$relinker"}]}""")
                relinkerPath -> stream
                else -> Reply("{}", 404)
            }
        }
        rai.login("viewer@example.invalid", "fake")
        assertEquals("s1", rai.seasons("serie").single().id)
        val episode = rai.episodes("serie", "s1").single()
        assertEquals("serie~s1~e1", episode.id)
        assertEquals("1. Inizio", episode.title)
        errorFrom { rai.resolve("serie~s1~clip") }
        assertEquals("application/x-mpegURL", rai.resolve(episode.id).mimeType)
        available = false
        errorFrom { rai.resolve(episode.id) }
        assertEquals(1, requests.count { it.url.encodedPath == relinkerPath })
    }

    @Test fun blocksUntrustedEndpointsAndNeverFollowsRedirects() = runBlocking {
        var url = "https://mediapolis.rai.it.bad.example$relinkerPath"
        val rai = service {
            when (it) {
                loginPath -> ok
                "/programmi/film.json" -> programme
                "/video/title.json" -> Reply("""{"video":{"content_url":"$url"}}""")
                else -> Reply("", 302)
            }
        }
        rai.login("viewer@example.invalid", "fake")
        errorFrom { rai.resolve("../film") }
        errorFrom { rai.resolve("film") }
        assertTrue(requests.all { it.url.host == "www.raiplay.it" })
        url = relinker
        assertEquals(302, errorFrom { rai.resolve("film") }.status)
        assertTrue(requests.none { it.url.host == "other.example" })
        assertEquals(1, requests.count { it.header("x-ua-token") != null })
    }

    @Test fun refusesUnavailableVideoAndUnsupportedOrIncompleteLicenses() = runBlocking {
        var playback = stream
        val rai = service {
            when (it) {
                loginPath -> ok
                "/programmi/film.json" -> programme
                "/video/title.json" -> video
                else -> playback
            }
        }
        val unsupported = """{"drm":"OTHER","licenceUrl":"https://license.example/other"}"""
        val incomplete = """{"drm":"WIDEVINE","licenceUrl":"https://license.example/no-token"}"""
        rai.login("viewer@example.invalid", "fake")
        for (license in listOf(unsupported, incomplete)) {
            playback = Reply("""{"video":["https://cdn.example/film.mpd"],
                "licence_server_map":{"drmLicenseUrlValues":[$license]}}""")
            errorFrom { rai.resolve("film") }
        }
        playback = Reply("""{"video":["https://cdn.example/video_no_available.mp4"]}""")
        errorFrom { rai.resolve("film") }
        assertTrue(rai.signedIn)
        assertTrue(requests.none { it.url.host == "cdn.example" || it.url.host == "license.example" })
    }

    @Test fun privateLoginResponsesAreDiscardedAndLogoutWinsDuringLogin() = runBlocking {
        var response = Reply("""{"response":"KO","detail":"private-value","raisso":{"ua":"secret"}}""")
        val rai = service { response }
        listOf(response, Reply("private-value"), Reply("", 302), Reply("", 401)).forEach {
            response = it
            val error = errorFrom { rai.login("viewer@example.invalid", "fake") }
            assertFalse("private-value" in error.toString())
            assertFalse(rai.signedIn)
        }
        assertEquals(4, requests.size)
        lateinit var changing: RaiVod
        changing = service { changing.logout(); ok }
        val error = runCatching { changing.login("viewer@example.invalid", "fake") }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertFalse(changing.signedIn)
    }

    @Test fun expiresAndRejectsSessionWithoutAutomaticallyReplayingCredentials() = runBlocking {
        val rai = service {
            when (it) {
                loginPath -> ok
                "/programmi/film.json" -> programme
                "/video/title.json" -> video
                else -> Reply("{}", 401)
            }
        }
        rai.login("viewer@example.invalid", "fake")
        assertTrue(rai.signedIn)
        now += 12 * 60 * 60 * 1000L
        assertFalse(rai.signedIn)
        errorFrom { rai.resolve("film") }
        assertEquals(1, requests.size)
        rai.login("viewer@example.invalid", "fake")
        assertEquals(401, errorFrom { rai.resolve("film") }.status)
        assertFalse(rai.signedIn)
        assertEquals(2, requests.count { it.method == "POST" })
    }
}
