package it.lumetv.app.data

import it.lumetv.core.VodMediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class La7VodTest {
    private class Fake(private val reply: suspend (HttpUrl) -> String) : Transport {
        override suspend fun get(url: String, headers: Map<String, String>): String {
            val request = url.toHttpUrl()
            assertEquals("www.la7play.it", request.host)
            assertTrue(request.isHttps)
            return reply(request)
        }
        override suspend fun post(url: String, data: JSONObject, headers: Map<String, String>): String =
            error("Unexpected POST")
    }

    private fun page(body: String) = body.chunked(63).joinToString("") {
        "<script>self.__next_f.push([1," + JSONObject.quote(it) + "])</script>"
    }

    private fun variables(url: HttpUrl) =
        JSONObject(Base64.getUrlDecoder().decode(url.pathSegments.last()).toString(Charsets.UTF_8))

    private val paths = """{"data":{"nodesByIds":[{"path":"/video/view"}]}}"""
    private val video = """{"__typename":"NodeEventoSingolo","id":"77","title":"Città",
        "sinossibreve":"Una } città","uploadVideo":{"cf_thumbnail_cover":{"url":"/images/f.jpg"},
        "cf_remote_url":"first/a.mp4,/nk/second/b.mp4"}}"""

    @Test fun browsesFilmProgramAndDocumentaryWithoutSavingOffers() = runBlocking {
        var requests = 0
        val vod = La7Vod(Fake { url ->
            requests++
            when {
                url.encodedPath == "/film" -> page("1:[$video,$video]")
                "/75b0227f0361abcf/" in url.encodedPath ->
                    """{"data":{"graphqlTuttiProgrammi":{"results":[{"pathname":"/programma/",
                        "titolo":"Programma","img":"https://img.la7.it/a.jpg"}]}}}"""
                "/2fba5736c0e6ffd7/" in url.encodedPath ->
                    """{"data":{"route":{"entity":{"contentSlots":[{"path":"/raccolta/doc"}]}}}}"""
                "/73a68e1be2b7279c/" in url.encodedPath ->
                    """{"data":{"route":{"entity":{"paginatedItems":{"totalPages":1,"items":[
                        {"title":"Documentario","id":"88","dataMessaInOnda":"2026-03-24",
                        "uploadVideo":{"cf_duration":1865,"cf_remote_url":"hidden"}}]}}}}}"""
                else -> error("Unexpected route")
            }
        })
        val first = vod.browse(null, "", 1)
        assertTrue(first.more)
        assertEquals(listOf("77", "program~programma"), first.items.map { it.id })
        assertEquals("https://www.la7play.it/images/f.jpg", first.items.first().poster)
        assertEquals("https://img.la7.it/a.jpg", first.items.last().poster)
        assertFalse("a.mp4" in first.toString())
        val documentary = vod.browse(null, "", 2).items.single()
        assertEquals("88", documentary.id)
        assertEquals(listOf("Documentari"), documentary.genres)
        assertEquals(NativeFacts(seconds = 1865), documentary.facts)
        assertEquals("77", vod.browse(VodMediaType.MOVIE, "citta", 1).items.single().id)
        assertEquals(4, requests)
    }

    @Test fun documentaryCollectionReadsOnlyItsOwnRootAndLists() = runBlocking {
        val paths = mutableListOf<String>()
        val vod = La7Vod(Fake { url ->
            val path = variables(url).getString("path")
            paths += path
            when (path) {
                "/documentari" -> """{"data":{"route":{"entity":{"contentSlots":[{"path":"/raccolta/natura"},{"path":"/film"}]}}}}"""
                "/raccolta/natura" -> """{"data":{"route":{"entity":{"paginatedItems":{"totalPages":1,"items":[$video]}}}}}"""
                else -> error("Unexpected route")
            }
        })
        assertTrue(vod.collection(VodCollection.RECENT, "", 1).items.isEmpty())
        assertTrue(paths.isEmpty())
        val page = vod.collection(VodCollection.DOCUMENTARIES, "citta", 1)
        assertEquals(listOf("/documentari", "/raccolta/natura"), paths)
        assertEquals("77", page.items.single().id)
        assertFalse(page.more)
    }

    @Test fun incompleteDocumentarySectionCannotWipeTheLastCollection() = runBlocking {
        var broken = true
        val vod = La7Vod(Fake {
            if (broken) """{"data":{"route":{}}}"""
            else """{"data":{"route":{"entity":{"contentSlots":[]}}}}"""
        })
        val missing = vod.scanPage(VodCollection.DOCUMENTARIES, 1)
        assertFalse(missing.more)
        assertFalse(missing.complete)
        broken = false
        vod.invalidateCatalog()
        assertTrue(vod.scanPage(VodCollection.DOCUMENTARIES, 1).complete)
    }

    @Test fun programArtworkLoadsOnlyOnDemandAndSharesRequestsAcrossVisibleCards() = runBlocking {
        var details = 0
        val release = CompletableDeferred<Unit>()
        val vod = La7Vod(Fake { url ->
            when {
                url.encodedPath == "/film" -> page("1:[]")
                "/75b0227f0361abcf/" in url.encodedPath ->
                    """{"data":{"graphqlTuttiProgrammi":{"results":[
                        {"pathname":"/show","titolo":"Serie","img":"","imgRettangolare":""},
                        {"pathname":"/other","titolo":"Seconda serie","imgRettangolare":"/images/wide.jpg||"}]}}}"""
                "/2fba5736c0e6ffd7/" in url.encodedPath -> """{"data":{}}"""
                "/a49a4e9d0e8b3bde/" in url.encodedPath -> {
                    details++
                    assertEquals("/show", variables(url).getString("path"))
                    release.await()
                    """{"data":{"route":{"entity":{"path":"/show",
                        "coverImage":{"url":"https://images.la7play.it/cover.webp?itok=private"},
                        "scenaImage":{"url":"/images/bg.webp"}}}}}"""
                }
                else -> error("Unexpected route")
            }
        })
        val rows = vod.browse(VodMediaType.TV, "serie", 1).items
        assertEquals(0, details)
        assertTrue(rows.first().poster.isEmpty() && rows.first().backdrop.isEmpty())
        assertEquals("https://www.la7play.it/images/wide.jpg", rows.last().backdrop)
        val id = rows.first().id
        val first = async(start = CoroutineStart.UNDISPATCHED) { vod.artwork(id) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { vod.artwork(id) }
        assertEquals(1, details)
        release.complete(Unit)
        val expected = "https://images.la7play.it/cover.webp" to "https://www.la7play.it/images/bg.webp"
        assertEquals(expected, first.await())
        assertEquals(expected, second.await())
        assertEquals(expected, vod.artwork(id))
        assertEquals(1, details)
    }

    @Test fun programArtworkValidatesIdsPathsAndImageOriginsAndCachesMisses() = runBlocking {
        var calls = 0
        val vod = La7Vod(Fake { url ->
            calls++
            when (variables(url).getString("path")) {
                "/unsafe" -> """{"data":{"route":{"entity":{"coverImage":{"url":"https://la7.it.example/test.jpg"},
                    "scenaImage":{"url":"http://images.la7play.it/bg.jpg"}}}}}"""
                "/mismatch" -> """{"data":{"route":{"entity":{"path":"/other","coverImage":{"url":"/wrong.jpg"}}}}}"""
                "/news/show" -> """{"data":{"route":{"entity":{"programmaImage":{"url":"https://img.la7.it/bg.webp"}}}}}"""
                else -> throw SourceException("private", 503)
            }
        })
        for (invalid in listOf("77", "program~", "program~../bad", "program~a~b~c", "program~foo?key=private"))
            assertNull(vod.artwork(invalid))
        assertEquals(0, calls)
        repeat(2) {
            assertNull(vod.artwork("program~unsafe"))
            assertNull(vod.artwork("program~mismatch"))
            assertNull(vod.artwork("program~missing"))
            assertEquals("" to "https://img.la7.it/bg.webp", vod.artwork("program~news~show"))
        }
        assertEquals(4, calls)
    }

    @Test fun cancelledProgramArtworkIsNotCachedAsMissing() = runBlocking {
        var calls = 0
        val vod = La7Vod(Fake {
            if (++calls == 1) throw CancellationException()
            """{"data":{"route":{"entity":{"coverNologoImage":{"url":"/cover.webp"}}}}}"""
        })
        assertTrue(runCatching { vod.artwork("program~show") }.exceptionOrNull() is CancellationException)
        assertEquals("https://www.la7play.it/cover.webp" to "", vod.artwork("program~show"))
        assertEquals(2, calls)
    }

    @Test fun groupsFullEpisodesAndFallsBackToClipsOnlyWithZeroEpisodes() = runBlocking {
        var count = 51
        var clips = 0
        val vod = La7Vod(Fake { url ->
            val args = variables(url)
            when {
                "/a49a4e9d0e8b3bde/" in url.encodedPath -> {
                    assertEquals("/show", args.getString("path"))
                    """{"data":{"route":{"entity":{"name":" La Città "}}}}"""
                }
                "/6efab682c9aacc6f/" in url.encodedPath -> {
                    assertEquals("la città", args.getString("property"))
                    assertEquals(50, args.getInt("pageSize"))
                    assertTrue(args.has("stagione") && args.isNull("stagione"))
                    val number = args.getInt("page")
                    """{"data":{"filteredNodeReplicasListing":{"pageInfo":{"totalCount":$count},
                        "nodes":[{"id":"40","uploadVideo":null},{"id":"4$number","title":"Puntata","uploadVideo":{}}]}}}"""
                }
                "/04ca171a1c9b9643/" in url.encodedPath -> {
                    clips++
                    """{"data":{"filteredNodeVideosListing":{"pageInfo":{"totalCount":1},
                        "nodes":[{"id":"10","title":"Clip","uploadVideo":{}}]}}}"""
                }
                else -> error("Unexpected route")
            }
        })
        val seasons = vod.seasons("program~show")
        assertEquals(listOf("1", "2"), seasons.map { it.id })
        assertEquals("42", vod.episodes("program~show", "2").single().id)
        assertEquals(0, clips)
        count = 0
        assertEquals("10", vod.episodes("program~show", "1").single().id)
        assertEquals(1, clips)
    }

    @Test fun clearOfferRequiresTheCurrentNodeOnEveryPlay() = runBlocking {
        var pages = 0
        val vod = La7Vod(Fake { url ->
            when {
                "/9a20dafb9c52e4c2/" in url.encodedPath -> {
                    assertEquals("77", variables(url).getJSONArray("ids").getString(0))
                    paths
                }
                url.encodedPath == "/video/view" -> {
                    val current = if (++pages == 1) video else video.replace("77", "88")
                    page("""0:{"hostnameCdn":"https://vod.la7.it/","item":$current}""")
                }
                else -> error("Unexpected route")
            }
        })
        val stream = vod.resolve("77")
        assertNull(stream.drm)
        assertEquals("https://vod.la7.it/local/hls/,/nk/first/a,/nk/second/b,.mp4.urlset/master.m3u8", stream.url)
        assertTrue(runCatching { vod.resolve("77") }.exceptionOrNull() is SourceException)
        assertEquals(2, pages)
    }

    @Test fun numericRightsFlagsAndOldArchiveFoldersAreRespected() = runBlocking {
        var drm = "0"
        val vod = La7Vod(Fake { url ->
            when {
                "/9a20dafb9c52e4c2/" in url.encodedPath -> paths
                url.encodedPath == "/video/view" -> page("""{"hostnameCdn":"https://vod.la7.it","item":{
                    "__typename":"NodeVideo","id":"77","drm":$drm,"uploadVideo":{
                    "cf_old_entry_id":"archive","cf_remote_url":"/old/film.mp4"}}}""")
                else -> error("Unexpected route")
            }
        })
        assertEquals("https://vod.la7.it/local/hls/,/old/film,.mp4.urlset/master.m3u8", vod.resolve("77").url)
        // Even when a clear CDN is advertised, protected or unknown flags must fail closed.
        for (flag in listOf("1", "99")) {
            drm = flag
            assertTrue(runCatching { vod.resolve("77") }.exceptionOrNull() is SourceException)
        }
    }

    @Test fun widevineRequiresAuthorizationAndRespectsGeoRefusal() = runBlocking {
        var geo = false
        var licenses = 0
        var geoCalls = 0
        val vod = La7Vod(Fake { url ->
            when {
                "/9a20dafb9c52e4c2/" in url.encodedPath -> paths
                url.encodedPath == "/video/view" -> page("""{"hostnameCdnDrm":"https://vod.la7.it",
                    "drmTokenEndpoint":"/svc/token","episode":{"__typename":"NodeReplica","id":"42",
                    "drm":true,"geolockItalia":$geo,"uploadVideo":{"cf_remote_url":"archive/asset"}}}""")
                url.encodedPath == "/svc/token" -> {
                    licenses++
                    assertEquals("VOD", url.queryParameter("contentType"))
                    assertEquals("667", url.queryParameter("id"))
                    """{"preAuthToken":"private-token"}"""
                }
                url.encodedPath == "/svc/geo/v1/access" -> {
                    geoCalls++
                    assertEquals("42", url.queryParameter("nid"))
                    throw SourceException("private-token", 403)
                }
                else -> error("Unexpected route")
            }
        })
        val stream = vod.resolve("42")
        assertEquals("https://vod.la7.it/asset/DASH/asset.mpd", stream.url)
        val drm = requireNotNull(stream.drm)
        assertEquals("la7.prod.conax.cloud", drm.licenseUrl.toHttpUrl().host)
        assertEquals("private-token", drm.headers["preAuthorization"])
        assertFalse("private-token" in stream.toString() || "preAuthorization" in stream.headers)
        geo = true
        val failure = runCatching { vod.resolve("42") }.exceptionOrNull() as SourceException
        assertEquals(403, failure.status)
        assertFalse("private-token" in failure.toString())
        assertEquals(1, licenses)
        assertEquals(1, geoCalls)
    }

    @Test fun currentExternalDistributionsAreScopedToTheirExactMediaPurpose() = runBlocking {
        val clear = "awsvodpkg.iltrovatore.it"
        val protected = "d3iki3eydrtvsa.cloudfront.net"
        var host = clear
        var drm = false
        var geo = false
        var tokenHost = "www.la7play.it"
        val vod = La7Vod(Fake { url ->
            when {
                "/9a20dafb9c52e4c2/" in url.encodedPath -> paths
                url.encodedPath == "/video/view" -> page("""{"hostnameCdn":"https://$host/",
                    "hostnameCdnDrm":"https://$host/","drmTokenEndpoint":"https://$tokenHost/svc/token",
                    "episode":{"__typename":"NodeEventoSingolo","id":"77","drm":$drm,"geolockItalia":$geo,
                    "uploadVideo":{"cf_remote_url":"archive/asset"}}}""")
                url.encodedPath == "/svc/geo/v1/access" -> """{"preAuthToken":"test-token"}"""
                else -> error("Unexpected route")
            }
        })
        assertEquals(clear, vod.resolve("77").url.toHttpUrl().host)
        host = protected
        assertTrue(runCatching { vod.resolve("77") }.exceptionOrNull() is SourceException)
        drm = true
        geo = true
        val movie = vod.resolve("77")
        assertEquals(protected, movie.url.toHttpUrl().host)
        assertEquals("test-token", movie.drm?.headers?.get("preAuthorization"))
        assertFalse("preAuthorization" in movie.headers)
        for (invalid in listOf(clear, "other.cloudfront.net", "other.$protected", "$protected.example")) {
            host = invalid
            assertTrue(runCatching { vod.resolve("77") }.exceptionOrNull() is SourceException)
        }
        host = protected
        geo = false
        tokenHost = protected
        assertTrue(runCatching { vod.resolve("77") }.exceptionOrNull() is SourceException)
    }

    @Test fun rejectsUnsafePageAndManifestUrls() = runBlocking {
        var unsafePath = true
        val vod = La7Vod(Fake { url ->
            when {
                "/9a20dafb9c52e4c2/" in url.encodedPath ->
                    if (unsafePath) paths.replace("/video/view", "//malicious.invalid") else paths
                url.encodedPath == "/video/view" -> page("""{"hostnameCdn":"http://vod.la7.it","item":$video}""")
                else -> error("Unexpected route")
            }
        })
        assertTrue(runCatching { vod.resolve("77") }.exceptionOrNull() is SourceException)
        unsafePath = false
        assertTrue(runCatching { vod.resolve("77") }.exceptionOrNull() is SourceException)
    }
}
