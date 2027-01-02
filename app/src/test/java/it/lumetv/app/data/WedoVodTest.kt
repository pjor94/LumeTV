// SPDX-License-Identifier: GPL-3.0-or-later
package it.lumetv.app.data

import it.lumetv.core.VodMediaType
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WedoVodTest {
    private val base = "https://www.wedotv.com"
    private val catalogRoot = "$base/it-it"
    private val api = "$base/api-v2.0.2"
    private val country = "var W4_COUNTRY_CF = 'it';"
    private val art = "https://cdn-images.watch4.com/600/2/41.webp"
    private val stream = "https://cdn-2-it.wedo.tv/movie/index.m3u8"
    private var time = Instant.parse("2027-01-02T12:00:00Z").toEpochMilli()

    private fun assets(name: String): String = when (name) {
        "wedotv-it.json" -> """[
            {"type":"MOVIE","slug":"uno","catalogId":"41","title":"Città nuova","year":2024,
             "videoId":"71","poster":"$art?session=discard","genres":["Azione"],"seconds":4972,"subtitlesIt":true},
            {"type":"MOVIE","slug":"notte","catalogId":"42","title":"Notte","videoId":"","night":true},
            {"type":"TV","slug":"serie","catalogId":"43","title":"Una serie","videoId":""}
        ]"""
        "wedotv-known.json" -> """["MOVIE:41:uno","MOVIE:42:notte","TV:43:serie","MOVIE:44:inglese","TV:54:vecchia"]"""
        "wedotv-series.json" -> """{"serie":1,"vecchia":2}"""
        else -> throw AssertionError("Unexpected asset")
    }

    private fun listing(kind: String, page: Int = 1) =
        "$api/$kind.php?genre=all&page=$page&limit=25&poster_format=portrait"

    private fun row(id: Int, slug: String, title: String = slug, tv: Boolean = false) =
        JSONObject().put(if (tv) "media_catalog_id" else "id", id.toString())
            .put("link", "/it-it/$slug").put("title", title).put("description", "Trama")
            .put("image_placeholder", "$art?discard=1")

    private fun page(rows: List<JSONObject>, tv: Boolean = false, number: Int = 1, total: Int = rows.size) =
        JSONObject().put(if (tv) "currentPage" else "page", number).put("movies", JSONArray(rows))
            .put("total", total).put("hasMore", number * 25 < total).toString()

    private fun html(slug: String, video: String = "71", audio: String = "Italiano", cards: String? = null) =
        """<script>$country window.geoRestricted = false;</script>
            <link rel="canonical" href="$catalogRoot/$slug" />
            <main class="${if (cards == null) "movie" else "series"}-detail-page">
            <h1 class="hero-title">Scheda $slug</h1>
            <a id="start-trailer-button" data-video-id="999"></a>
            ${if (video.isEmpty()) "" else """<a id="start-player-button" data-start="0" data-video-id="$video"></a>"""}
            <p><strong>Lingue audio:</strong> $audio </p>
            <p><strong>Lingue dei sottotitoli:</strong> Italiano </p>
            <p><strong>Anno:</strong> 2020 </p>${cards.orEmpty()}</main>"""

    private fun card(season: Int, ep: Int, id: Int) =
        """<a data-season="$season" data-episode="$ep" class="episode-card">
            <div class="episode-thumbnail watch-button " data-start="0" data-video-id="$id"></div></a>"""

    private fun details(season: Int, ep: Int, audio: String = "IT") =
        """{"season":$season,"episode_number":$ep,"language":"$audio","title":"Puntata $ep","description":"Test"}"""

    private fun session(url: String = stream, label: String = "Movie") =
        JSONObject().put("video_source", url).put("duration", 5400)
            .put("labels", JSONArray("""[{"text":"$label"}]"""))
            .put("vast_tag", "https://ads.invalid/start").put("pause_vast_tag", "https://ads.invalid/pause")
            .put("ad_cue_points", JSONArray("[30,60]")).put("tracking", "https://stats.invalid/event")

    // Every permitted GET must be declared in a test. Any ad, tracking, artwork or media request fails.
    private inner class Fake : Transport {
        val calls = mutableListOf<String>()
        val routes = mutableMapOf<String, () -> String>()
        fun reply(url: String, value: String) { routes[url] = { value } }
        fun sessionUrl(id: Int) = "$api/player_video.php?video_id=$id&_cb=$time"
        fun detail(id: Int) = "$api/episode.php?video_id=$id"
        init {
            reply("$catalogRoot/movies/all", country)
            reply(listing("movies"), page(listOf(row(41, "Uno"), row(44, "inglese"))))
            reply(listing("series"), page(listOf(row(43, "serie", tv = true)), tv = true))
        }
        override suspend fun get(url: String, headers: Map<String, String>): String {
            assertFalse(headers.keys.any { it.equals("Cookie", true) || it.equals("Authorization", true) })
            calls += url
            val response = routes[url] ?: throw AssertionError("Unexpected request to ${url.substringBefore('?')}")
            return response()
        }
        override suspend fun post(url: String, data: JSONObject, headers: Map<String, String>): String =
            throw AssertionError("Unexpected POST")
    }

    private fun provider(http: Fake) = WedoVod(::assets, http) { time }

    private suspend fun denied(request: suspend () -> Unit): SourceException = try {
        request()
        throw AssertionError("Expected SourceException")
    } catch (e: SourceException) { e }

    @Test fun liveCatalogJoinsVerifiedIdsAndCachesLocalSearchUntilInvalidated() = runTest {
        val http = Fake()
        val credits = row(41, "Uno").put("cast", "Attore, Regista").put("director", "Regista").put("rating", "FSK6")
        http.reply(listing("movies"), page(listOf(credits, row(44, "inglese"))))
        val vod = provider(http)
        val all = vod.browse(null, "", 1)
        assertTrue(all.complete)
        assertEquals(listOf("uno", "serie"), all.items.map { it.id })
        val film = vod.browse(VodMediaType.MOVIE, "nuova citta", 1).items.single()
        assertEquals("Città nuova", film.title)
        assertEquals(2024, film.year)
        assertEquals(art, film.poster)
        assertEquals(listOf("Azione"), film.genres)
        assertEquals(NativeFacts(seconds = 4972, languages = listOf("it"), subtitles = listOf("it"),
            people = listOf("Regista", "Attore"), certificate = "FSK6"), film.facts)
        assertTrue(film.description.contains("Trama"))
        assertEquals("serie", vod.browse(VodMediaType.TV, "", 1).items.single().id)
        assertEquals(listOf("$catalogRoot/movies/all", listing("movies"), listing("series")), http.calls)
        http.reply(listing("movies"), page(listOf(row(42, "notte"))))
        vod.invalidateCatalog()
        val updated = vod.browse(VodMediaType.MOVIE, "", 1).items.single()
        assertEquals("notte", updated.id)
        assertTrue(updated.description.contains("22"))
    }

    @Test fun discoveriesReuseMovieDataButNeverInferReleaseYearFromPublicationOrTrailer() = runTest {
        val http = Fake()
        http.reply(listing("movies"), page(listOf(row(56, "scoperta").put("rating", "Unrated"))))
        val page = html("scoperta").replace("<p><strong>Anno:</strong> 2020 </p>", "")
        http.reply("$catalogRoot/scoperta", page + """
            <p><strong>Paese:</strong> US </p><p><strong>Genere:</strong> Thriller </p>
            <p><strong>Punteggio IMDB:</strong> 6.3 </p>
            <script type="application/ld+json">broken</script>
            <script type="application/ld+json">{"@graph":[{"@type":"VideoObject","duration":"PT30S"},
              {"@type":"Movie","duration":"PT1H23M35S","copyrightYear":"2025","datePublished":"2025-01-01"}]}</script>
        """)
        val title = provider(http).browse(VodMediaType.MOVIE, "", 1).items.single()
        assertNull(title.year)
        assertEquals(listOf("Thriller"), title.genres)
        assertEquals(NativeFacts(seconds = 5015, countries = listOf("US"), languages = listOf("it"),
            subtitles = listOf("it"), score = 6.3, scoreSource = "IMDb"), title.facts)
        assertEquals(4, http.calls.size)
    }

    @Test fun discoveriesNeedAnItalianMainFeatureOrAnItalianEpisode() = runTest {
        val http = Fake()
        http.reply(listing("movies"), page(listOf(
            row(41, "uno"), row(44, "inglese"), row(45, "nuovo"), row(46, "sub"),
            row(47, "trailer"), row(48, "replica", "Notizie S01:E02"), row(49, "sparito")
        )))
        http.reply("$catalogRoot/nuovo", html("nuovo", "91", "English, Italiano"))
        http.reply("$catalogRoot/sub", html("sub", audio = "English"))
        http.reply("$catalogRoot/trailer", html("trailer", video = ""))
        http.reply("$catalogRoot/replica", html("replica"))
        http.routes["$catalogRoot/sparito"] = { throw SourceException("Gone", 404) }
        http.reply(listing("series"), page(listOf(row(51, "nuova", tv = true), row(52, "altra", tv = true)), true))
        http.reply("$catalogRoot/nuova", html("nuova", cards = card(1, 1, 81) + card(1, 2, 82), audio = ""))
        http.reply("$catalogRoot/altra", html("altra", cards = card(1, 1, 83)))
        http.reply(http.detail(81), details(1, 1, "EN"))
        http.reply(http.detail(82), details(1, 2, "ITA"))
        http.reply(http.detail(83), details(1, 1, "ES"))
        val result = provider(http).browse(null, "", 1)
        assertTrue(result.complete)
        assertEquals(listOf("uno", "nuovo", "nuova"), result.items.map { it.id })
        val newFilm = result.items[1]
        assertEquals("Scheda nuovo", newFilm.title)
        assertEquals(listOf("it", "en"), newFilm.facts.languages)
        assertEquals(2020, newFilm.year)
        assertEquals(art, newFilm.poster)
        assertEquals(VodMediaType.TV, result.items.last().type)
    }

    @Test fun newItalianEpisodesCanQualifyAnExistingForeignSeries() = runTest {
        val http = Fake()
        val vod = provider(http)
        val series = row(54, "vecchia", tv = true)
        http.reply(listing("series"), page(listOf(series.put("episodes", 2)), true))
        assertTrue(vod.browse(VodMediaType.TV, "", 1).items.isEmpty())
        vod.invalidateCatalog()
        http.reply(listing("series"), page(listOf(series.put("episodes", 4)), true))
        val cards = card(1,1,81) + card(1,2,82) + card(2,1,83) + card(2,2,84)
        http.reply("$catalogRoot/vecchia", html("vecchia", cards = cards))
        http.reply(http.detail(81), details(1,1,"EN"))
        http.reply(http.detail(82), "malformed")
        http.reply(http.detail(83), details(2,1))
        http.routes[http.detail(84)] = { throw SourceException("Missing", 404) }
        val result = vod.browse(VodMediaType.TV, "", 1)
        assertTrue(result.complete)
        assertEquals("vecchia", result.items.single().id)
        assertEquals(listOf("2"), vod.seasons("vecchia").map { it.id })
        assertEquals("vecchia~83", vod.episodes("vecchia", "2").single().id)
        denied { vod.resolve("vecchia~84") }
    }

    @Test fun incompleteEpisodeDataCannotRetireAnItalianSeriesOrPoisonTheSeasonCache() = runTest {
        val http = Fake()
        val vod = provider(http)
        val row = row(43, "serie", tv = true).put("episodes", 2)
        http.reply(listing("series"), page(listOf(row), tv = true))
        http.reply("$catalogRoot/serie", html("serie", cards = card(1, 1, 81) + card(1, 2, 82)))
        http.reply(http.detail(81), "broken")
        http.reply(http.detail(82), details(1, 2, "EN"))
        val page = vod.browse(null, "", 1)
        assertFalse(page.complete)
        assertEquals(listOf("uno"), page.items.map { it.id })
        assertTrue(vod.seasons("serie").isEmpty())
        http.reply(http.detail(81), details(1, 1))
        assertEquals("serie~81", vod.episodes("serie", "1").single().id)
        vod.invalidateCatalog()
        val refreshed = vod.browse(VodMediaType.TV, "", 1)
        assertTrue(refreshed.complete)
        assertEquals("serie", refreshed.items.single().id)
    }

    @Test fun acceptsNumericCatalogIdsAndValidatesTypedEpisodeIdsBeforeAnyRequest() = runTest {
        val http = Fake()
        val vod = provider(http)
        for (invalid in listOf("serie~", "serie~81~82", "serie~1?next", "serie~-1")) {
            denied { vod.resolve(invalid) }
        }
        assertTrue(http.calls.isEmpty())
        http.reply(listing("movies"), page(listOf(row(41, "uno").put("id", 41))))
        http.reply(listing("series"), page(listOf(row(43, "serie", tv = true).put("media_catalog_id", 43)), true))
        val result = vod.browse(null, "", 1)
        assertTrue(result.complete)
        assertEquals(listOf("uno", "serie"), result.items.map { it.id })
    }

    @Test fun incompleteOrInvalidPagesCannotCauseWithdrawalsAndDenialsPropagate() = runTest {
        val http = Fake()
        val vod = provider(http)
        for (page in listOf(page(listOf(row(41, "uno")), total = 2),
            page(listOf(row(41, "uno"), row(41, "uno"))), page(listOf(row(41, "../other"))))) {
            http.reply(listing("movies"), page)
            vod.invalidateCatalog()
            val result = vod.browse(null, "", 1)
            assertFalse(result.complete)
            assertEquals(setOf("uno", "notte", "serie"), result.items.map { it.id }.toSet())
        }
        for (status in listOf(403, 429, 451)) {
            http.routes[listing("movies")] = { throw SourceException("Denied", status) }
            vod.invalidateCatalog()
            assertEquals(status, denied { vod.browse(null, "", 1) }.status)
        }
        http.routes[listing("movies")] = { throw CancellationException() }
        vod.invalidateCatalog()
        try {
            vod.browse(null, "", 1)
            fail("Cancellation must propagate")
        } catch (_: CancellationException) { }
    }

    @Test fun geoDeniedHomeDoesNotExposeTheFallbackIndex() = runTest {
        val http = Fake()
        http.reply("$catalogRoot/movies/all", "var W4_COUNTRY_CF = 'gb';")
        val vod = provider(http)
        assertEquals(451, denied { vod.browse(null, "", 1) }.status)
        assertEquals(1, http.calls.size)
    }

    @Test fun rechecksTheMovieAndRequestsANewSessionAtEachStart() = runTest {
        val http = Fake()
        val vod = provider(http)
        http.reply("$catalogRoot/uno", html("uno"))
        val first = http.sessionUrl(71)
        http.reply(first, session("$stream?token=first").toString())
        val result = vod.resolve("uno")
        assertEquals("$stream?token=first", result.url)
        assertEquals("application/x-mpegURL", result.mimeType)
        assertFalse(result.toString().contains("token"))
        assertFalse(result.headers.keys.any { it.equals("Cookie", true) || it.equals("Authorization", true) })
        time += 1000
        val second = http.sessionUrl(71)
        http.reply(second, session("$stream?token=second").toString())
        assertEquals("$stream?token=second", vod.resolve("uno").url)
        assertEquals(listOf("$catalogRoot/uno", first, "$catalogRoot/uno", second), http.calls)
    }

    @Test fun playerRejectsChangedFeatureLanguageRegionAndWrongCanonicalBeforeSession() = runTest {
        val http = Fake()
        val vod = provider(http)
        val normal = html("uno")
        for (invalid in listOf(
            html("uno", video = ""), html("uno", video = "72"), html("uno", audio = "English"),
            html("uno", audio = ""), html("altro"), html("uno", cards = ""),
            normal.replace(country, "var W4_COUNTRY_CF = 'fr';"),
            normal.replace("window.geoRestricted = false;", ""), normal + "window.geoRestricted=true;",
            normal + """<div data-geo-restricted="1"></div>""", normal + "adult-content-gate-title"
        )) {
            http.reply("$catalogRoot/uno", invalid)
            denied { vod.resolve("uno") }
        }
        assertTrue(http.calls.all { it == "$catalogRoot/uno" })
    }

    @Test fun localNightWindowHonoursRomeDaylightSavingAndTheServerGate() = runTest {
        val http = Fake()
        val vod = provider(http)
        time = Instant.parse("2027-07-01T19:59:59Z").toEpochMilli()
        denied { vod.resolve("notte") }
        assertTrue(http.calls.isEmpty())
        time += 1000
        http.reply("$catalogRoot/notte", html("notte", "72") + "adult-content-gate-title")
        denied { vod.resolve("notte") }
        http.reply("$catalogRoot/notte", html("notte", "72"))
        http.reply(http.sessionUrl(72), session().toString())
        assertEquals(stream, vod.resolve("notte").url)
        time = Instant.parse("2027-07-02T04:00:00Z").toEpochMilli()
        val calls = http.calls.size
        denied { vod.resolve("notte") }
        assertEquals(calls, http.calls.size)
    }

    @Test fun episodesAreOrderedDeduplicatedAndRevalidatedBeforePlay() = runTest {
        val http = Fake()
        val vod = provider(http)
        val cards = card(2, 1, 84) + card(1, 3, 83) + card(1, 2, 82) + card(1, 1, 81) + card(1, 1, 81)
        http.reply("$catalogRoot/serie", html("serie", cards = cards, audio = ""))
        http.reply(http.detail(81), details(1, 1, "IT,"))
        http.reply(http.detail(82), details(1, 2, "EN"))
        http.reply(http.detail(83), details(1, 7, "IT"))
        http.reply(http.detail(84), details(2, 1, "IT-IT"))
        assertEquals(listOf("1", "2"), vod.seasons("serie").map { it.id })
        assertEquals("serie~81", vod.episodes("serie", "1").single().id)
        assertEquals("serie~84", vod.episodes("serie", "2").single().id)
        assertEquals(1, http.calls.count { it == http.detail(81) })
        assertEquals(1, http.calls.count { it == "$catalogRoot/serie" })
        http.reply(http.sessionUrl(81), session(label = "Episode").toString())
        assertEquals(stream, vod.resolve("serie~81").url)
        http.reply(http.detail(81), details(1, 1, "EN"))
        denied { vod.resolve("serie~81") }
        denied { vod.resolve("serie~777") }
        assertEquals(1, http.calls.count { it == http.sessionUrl(81) })
        vod.invalidateCatalog()
        assertTrue(vod.episodes("serie", "1").isEmpty())
    }

    @Test fun invalidIdsAndUntrustedOrNonFeatureSessionsFailClosed() = runTest {
        val http = Fake()
        val vod = provider(http)
        for (id in listOf("uno~71", "serie", "../uno", "https://example.invalid", "uno?token", "abc%2Fdef", "")) {
            denied { vod.resolve(id) }
        }
        assertTrue(http.calls.isEmpty())
        http.reply("$catalogRoot/uno", html("uno"))
        val invalid = listOf("http://cdn-2.wedo.tv/movie.m3u8", "https://cdn-2.wedo.tv.invalid/movie.m3u8",
            "https://name@cdn-2.wedo.tv/movie.m3u8", "https://cdn-2.wedo.tv:8080/movie.m3u8",
            "$stream#anchor", "https://cdn-2.wedo.tv/movie.mp4", "$stream bad").map { session(it) }
        for (body in invalid + listOf(session(label = "Trailer"), session(label = "Episode"),
            session().put("duration", 0), session().put("error", "private-value"))) {
            http.reply(http.sessionUrl(71), body.toString())
            val error = denied { vod.resolve("uno") }
            assertFalse(error.message.orEmpty().contains("private-value"))
        }
    }
}
