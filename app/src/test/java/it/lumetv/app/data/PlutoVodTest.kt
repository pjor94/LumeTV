package it.lumetv.app.data

import it.lumetv.core.VodMediaType
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlutoVodTest {
    private class Fake(private val reply: (HttpUrl) -> String) : Transport {
        var vod = "https://vod.pluto.tv"
        var boots = 0
        var drm: String? = null
        override suspend fun get(url: String, headers: Map<String, String>): String {
            val request = url.toHttpUrl()
            if (request.host == "boot.pluto.tv") {
                boots++
                drm = request.queryParameter("drmCapabilities")
                assertEquals("true", request.queryParameter("serverSideAds"))
                assertFalse("Authorization" in headers)
                return """{"servers":{"vod":"$vod","stitcher":"https://stitcher.pluto.tv",
                    "concierge":"https://license.pluto.tv"},"sessionToken":"anonymous-token",
                    "stitcherParams":"ads=enabled&sessionId=fake%2Fsession"}"""
            }
            assertEquals("vod.pluto.tv", request.host)
            assertEquals("Bearer anonymous-token", headers["Authorization"])
            return reply(request)
        }
        override suspend fun post(url: String, data: JSONObject, headers: Map<String, String>): String =
            error("Unexpected POST")
    }

    @Test fun sendsOnlySupportedCapabilitiesWithAdsEnabled() = runBlocking {
        val http = Fake { """{"categories":[]}""" }
        PlutoVod(http, supportsWidevine = true).browse(null, "", 1)
        assertEquals("widevine:L3", http.drm)
        PlutoVod(http, supportsWidevine = false).browse(null, "", 1)
        assertNull(http.drm)
    }

    @Test fun browsesFilteredTitlesAndSearchesAlreadyLoadedMetadata() = runBlocking {
        var requests = 0
        val http = Fake { url ->
            requests++
            when (url.encodedPath) {
                "/v4/vod/categories" -> """{"categories":[{"_id":"a","hero_carousel":true},
                    {"_id":"b"},{"_id":"c"},{"_id":"https://bad"}]}"""
                "/v4/vod/categories/b/items" -> """{"items":[{"_id":"1","name":"Una città","type":"movie",
                    "genre":"Dramma","duration":6620000,"originalContentDuration":5901000,"rating":"14+",
                    "clip":{"originalReleaseDate":"2021-08-01","directors":["Regista"],"actors":["Attore","Regista"]},
                    "covers":[{"aspectRatio":"347:500",
                    "url":"https://images.pluto.tv/p.jpg?token=drop"}]},{"_id":"2","name":"Altro","type":"series"},
                    {"_id":"3","name":"Altro","type":"live"}],"totalItemsCount":3}"""
                "/v4/vod/categories/c/items" -> """{"items":[{"_id":"1","name":"Una città","type":"movie"}]}"""
                else -> error("Unexpected route")
            }
        }
        val catalog = PlutoVod(http)
        val rows = catalog.browse(null, "", 1)
        assertEquals(listOf("1", "2"), rows.items.map { it.id })
        assertFalse(rows.more)
        val movie = catalog.browse(VodMediaType.MOVIE, "citta UNA", 1).items.single()
        assertEquals("https://images.pluto.tv/p.jpg", movie.poster)
        assertEquals(2021, movie.year)
        assertEquals(listOf("Dramma"), movie.genres)
        assertEquals(NativeFacts(seconds = 5901, people = listOf("Regista", "Attore"), certificate = "14+"), movie.facts)
        assertEquals("2", catalog.browse(VodMediaType.TV, "", 1).items.single().id)
        assertEquals(3, requests)
        assertEquals(1, http.boots)
    }

    @Test fun sparsePagesContinueWithoutSkippingHits() = runBlocking {
        val service = PlutoVod(Fake { url ->
            when (url.encodedPath) {
                "/v4/vod/categories" -> """{"categories":[{"_id":"a"},{"_id":"b"},{"_id":"c"}]}"""
                "/v4/vod/categories/c/items" -> """{"items":[{"_id":"video","name":"Serie","type":"series"}]}"""
                else -> """{"items":[]}"""
            }
        })
        val first = service.browse(VodMediaType.TV, "serie", 1)
        assertTrue(first.more)
        assertTrue(first.items.isEmpty())
        val next = service.browse(VodMediaType.TV, "serie", 2)
        assertEquals("video", next.items.single().id)
        assertFalse(next.more)
    }

    @Test fun scanRetainsLaterCategoriesAndRefreshDoesNotRebootTheSession() = runBlocking {
        val rows = (1..24).joinToString(",") { """{"_id":"$it","name":"Film $it","type":"movie"}""" }
        val http = Fake { uri ->
            when (uri.encodedPath) {
                "/v4/vod/categories" -> """{"categories":[{"_id":"a","name":"Cinema"},{"_id":"b","name":"Avventura"}]}"""
                "/v4/vod/categories/a/items" -> """{"items":[$rows],"totalItemsCount":24}"""
                "/v4/vod/categories/b/items" -> """{"items":[{"_id":"1","name":"Film 1","type":"movie",
                    "originalContentDuration":5555000}],"totalItemsCount":1}"""
                else -> error("Unexpected category")
            }
        }
        val vod = PlutoVod(http)
        val first = vod.scanPage(null, 1)
        assertEquals(24, first.items.size)
        assertTrue(first.more)
        val end = vod.scanPage(null, 2)
        assertFalse(end.more)
        assertTrue(end.complete)
        assertEquals(first.revision, end.revision)
        assertEquals(listOf("Cinema", "Avventura"), vod.catalogGenres()[VodMediaType.MOVIE to "1"])
        assertEquals(NativeFacts(seconds = 5555), vod.catalogFacts()[VodMediaType.MOVIE to "1"])
        vod.invalidateCatalog()
        assertTrue(vod.catalogGenres().isEmpty())
        assertTrue(vod.catalogFacts().isEmpty())
        assertNotEquals(first.revision, vod.scanPage(null, 1).revision)
        assertEquals(1, http.boots)
    }

    @Test fun collectionsUseOnlyExplicitCategoriesAndKeepTheirOwnPagingAndSearch() = runBlocking {
        val feeds = mutableListOf<String>()
        val vod = PlutoVod(Fake { url ->
            if (url.encodedPath == "/v4/vod/categories") """{"categories":[
                {"_id":"unrelated","name":"Film del 2027"},{"_id":"docs","name":"Documentari · Natura"},
                {"_id":"featured","name":"Documentari","hero_carousel":true},
                {"_id":"recent","name":"Aggiunti di recente"}]}"""
            else {
                val category = url.pathSegments[3]
                feeds += category
                val items = (1..25).joinToString(",") {
                    """{"_id":"$category-$it","type":"movie","name":"Città $it","clip":{"originalReleaseDate":"1950-01-01"}}"""
                }
                """{"items":[$items],"totalItemsCount":25}"""
            }
        })
        val docs = vod.collection(VodCollection.DOCUMENTARIES, "", 1)
        assertEquals(24, docs.items.size)
        assertTrue(docs.more)
        val recent = vod.collection(VodCollection.RECENT, "citta 25", 1).items.single()
        assertEquals("recent-25", recent.id)
        assertEquals(1950, recent.year)
        assertEquals("docs-25", vod.collection(VodCollection.DOCUMENTARIES, "", 2).items.single().id)
        assertEquals(listOf("docs", "recent"), feeds)
    }

    @Test fun refreshesOffersOnEveryPlayAndKeepsAdsAndTokensPrivate() = runBlocking {
        var reads = 0
        val service = PlutoVod(Fake { url ->
            assertEquals("/v4/vod/items", url.encodedPath)
            assertEquals("film", url.queryParameter("ids"))
            if (++reads == 1) """[{"_id":"film","stitched":{"paths":[{"type":"mpd","path":"/f.mpd"},
                  {"type":"hls","path":"/f.m3u8"}]}}]"""
            else """[{"_id":"different","stitched":{"paths":[{"type":"hls","path":"/other.m3u8"}]}}]"""
        })
        val stream = service.resolve("film")
        assertNull(stream.drm)
        val url = stream.url.toHttpUrl()
        assertEquals("/v2/f.m3u8", url.encodedPath)
        assertEquals("enabled", url.queryParameter("ads"))
        assertEquals("fake/session", url.queryParameter("sessionId"))
        assertEquals("anonymous-token", url.queryParameter("jwt"))
        assertFalse("Authorization" in stream.headers)
        assertFalse(stream.toString().contains("anonymous-token"))
        assertTrue(runCatching { service.resolve("film") }.exceptionOrNull() is SourceException)
        assertEquals(2, reads)
    }

    @Test fun acceptsSingleGuestHlsOfferForFilmAndEpisodeWithAds() = runBlocking {
        val path = "/stitch/hls/episode/abc123/master.m3u8"
        val http = Fake { request ->
            if (request.encodedPath.endsWith("/items"))
                """[{"_id":"film","type":"movie","stitched":{"path":"$path"}}]"""
            else """{"seasons":[{"number":1,"episodes":[{"_id":"ep","stitched":{"path":"$path"}}]}]}"""
        }
        val service = PlutoVod(http, supportsWidevine = false)
        for (id in listOf("film", "serie~1~ep")) {
            val stream = service.resolve(id)
            assertNull(http.drm)
            assertNull(stream.drm)
            assertEquals("application/x-mpegURL", stream.mimeType)
            val url = stream.url.toHttpUrl()
            assertEquals("/v2$path", url.encodedPath)
            assertEquals("enabled", url.queryParameter("ads"))
            assertEquals("anonymous-token", url.queryParameter("jwt"))
        }
    }

    @Test fun rejectsUnknownAndExternalSingleOffers() = runBlocking {
        for (path in listOf("//other.invalid/master.m3u8", "/stitch/hls/episode/../master.m3u8",
            "/stitch/hls/episode/test/master.m3u8?x=1", "/another.mpd")) {
            val http = Fake { """[{"_id":"film","type":"movie","stitched":{"path":"$path"}}]""" }
            assertTrue(runCatching { PlutoVod(http, false).resolve("film") }.exceptionOrNull() is SourceException)
        }
    }

    @Test fun resolvesExactEpisodeAndUsesTheOfferedWidevineLicense() = runBlocking {
        val service = PlutoVod(Fake { url ->
            assertEquals("/v4/vod/series/serie/seasons", url.encodedPath)
            """{"seasons":[{"number":1,"episodes":[]},{"number":2,"episodes":[
                {"number":201,"_id":"ep","name":"Inizio","stitched":{"paths":[{"type":"mpd","path":"/a.mpd"}]}}]}]}"""
        })
        val season = service.seasons("serie").single()
        assertEquals("2", season.id)
        val episode = service.episodes("serie", season.id).single()
        assertEquals("1. Inizio", episode.title)
        assertEquals("serie~2~ep", episode.id)
        val stream = service.resolve(episode.id)
        assertEquals("application/dash+xml", stream.mimeType)
        val license = requireNotNull(stream.drm).licenseUrl.toHttpUrl()
        assertEquals("license.pluto.tv", license.host)
        assertEquals("/v1/wv/alt", license.encodedPath)
        assertEquals("anonymous-token", license.queryParameter("jwt"))
        assertTrue(runCatching { service.resolve("serie~1~ep") }.exceptionOrNull() is SourceException)
    }

    @Test fun refusesUnsafeServersAndDoesNotRetryDeniedRequests() = runBlocking {
        var calls = 0
        val http = Fake {
            calls++
            throw SourceException("private response anonymous-token", 403)
        }
        http.vod = "https://vod.pluto.tv.attacker.invalid"
        val blocked = PlutoVod(http)
        assertTrue(runCatching { blocked.resolve("film") }.exceptionOrNull() is SourceException)
        assertEquals(0, calls)
        http.vod = "https://vod.pluto.tv"
        val fresh = PlutoVod(http)
        val failure = runCatching { fresh.resolve("film") }.exceptionOrNull() as SourceException
        assertEquals(403, failure.status)
        assertFalse(failure.toString().contains("anonymous-token"))
        assertEquals(1, calls)
        assertTrue(runCatching { fresh.resolve("film?token=bad") }.exceptionOrNull() is SourceException)
        assertEquals(1, calls)
    }
}
