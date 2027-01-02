// SPDX-License-Identifier: GPL-3.0-or-later
package it.lumetv.app.data

import it.lumetv.core.VodMediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class NexoVodTest {
    private var now = Instant.parse("2027-01-02T12:00:00Z").toEpochMilli()

    private class Fake(vararg rows: JSONObject) : Transport {
        private val library = JSONArray(rows.toList())
        var libraryReads = 0
        val plays = mutableListOf<String>()
        var pages: () -> String = { """{"hero_items":[],"sections":[]}""" }
        var playback: (String) -> String = { throw AssertionError("Unexpected playback") }

        override suspend fun get(url: String, headers: Map<String, String>): String {
            assertFalse(headers.keys.any { it.equals("Authorization", true) || it.equals("Cookie", true) })
            val base = "https://play.nexotv.it/api/"
            return when (url) {
                base + "library" -> { libraryReads++; library.toString() }
                base + "pages?page=playeravod" -> pages()
                else -> {
                    val slug = url.removePrefix(base + "playback/")
                    assertTrue("Unexpected request", slug != url && slug.matches(Regex("[a-z0-9_-]+")))
                    plays += slug
                    playback(slug)
                }
            }
        }

        override suspend fun post(url: String, data: JSONObject, headers: Map<String, String>): String =
            throw AssertionError("Unexpected POST")
    }

    private fun row(slug: String, title: String = "Film $slug", type: String = "movie") = JSONObject(
        """{"availability":{"status":"ready","is_public":true,"requires_login":false,
            "platforms":["ios","android","web"],"allowed_channels":[],
            "monetization":{"is_vod":true,"is_avod":true,"is_svod":false,"is_free":true},
            "geo":{"mode":"allowlist","countries":[]},"schedule":{"publish_at":null,"unpublish_at":null}},
            "license":{"start_date":null,"end_date":null},"release":{"year":null,"release_date":null},
            "vod_available":true,"series":null,"genres":[],"description":"Trama",
            "poster_url":"https://streamer.nexotv.it/i/poster.jpg",
            "backdrop_url":"https://streamer.d-dr.com/i/back.jpg",
            "source_url":"https://streamer.nexotv.it/stale.m3u8?private=stale"}"""
    ).put("slug", slug).put("asset_id", "ASSET-$slug").put("title", title).put("content_type", type)

    private val JSONObject.availability get() = getJSONObject("availability")
    private val JSONObject.money get() = availability.getJSONObject("monetization")

    private fun offer(id: String, url: String) = """{"playId":"session-only",
        "asset":{"assetId":"$id","title":{"it":"Film"},"hlsMasterUrl":"$url","duration":1800,"subtitles":[]},
        "ads":{"tag":"https://ads.invalid/ad"},"telemetry":{"url":"https://stats.invalid/play"}}"""

    private suspend fun failure(request: suspend () -> Unit): SourceException = try {
        request()
        throw AssertionError("Expected SourceException")
    } catch (e: SourceException) { e }

    @Test fun searchesAndPagesTheFullLibraryLocallyUntilCacheExpiry() = runBlocking {
        val rows = (1..25).map { row("film-$it", "Una città $it") }
        rows.first().getJSONObject("release").put("year", 2021)
        val http = Fake(*rows.toTypedArray(), rows.first())
        val vod = NexoVod(http) { now }
        val first = vod.browse(null, "", 1)
        assertEquals(24, first.items.size)
        assertTrue(first.more)
        assertFalse("stale" in first.toString())
        val last = vod.browse(null, "", 2)
        assertFalse(last.more)
        assertEquals(rows.map { it.getString("slug") }.toSet(), (first.items + last.items).map { it.id }.toSet())
        assertEquals(1, last.items.size)
        val film = vod.browse(VodMediaType.MOVIE, "citta UNA 25", 1).items.single()
        assertEquals("film-25", film.id)
        assertEquals("Trama", film.description)
        assertEquals("https://streamer.nexotv.it/i/poster.jpg", film.poster)
        assertEquals(2021, (first.items + last.items).single { it.id == "film-1" }.year)
        assertTrue(vod.browse(VodMediaType.TV, "", 1).items.isEmpty())
        now += 14 * 60_000L
        assertEquals(1, vod.browse(null, "25", 1).items.size)
        assertEquals(1, http.libraryReads)
        now += 2 * 60_000L
        vod.browse(null, "", 1)
        assertEquals(2, http.libraryReads)
        assertTrue(http.plays.isEmpty())
    }

    @Test fun romeMidnightExpiresTheLicenseEvenWithinTheCacheWindow() = runBlocking {
        now = Instant.parse("2027-01-02T22:59:00Z").toEpochMilli()
        val film = row("last-day").apply { getJSONObject("license").put("end_date", "2027-01-02") }
        val http = Fake(film, row("other"))
        val vod = NexoVod(http) { now }
        assertEquals("last-day", vod.browse(null, "last", 1).items.single().id)
        now += 2 * 60_000L
        failure { vod.resolve("last-day") }
        assertTrue(http.plays.isEmpty())
        assertEquals("other", vod.browse(null, "", 1).items.single().id)
    }

    @Test fun checksGuestRightsBeforeDisplayingOrResolvingEvenWithDirectIds() = runBlocking {
        val denied = listOf(
            row("blocked").apply { availability.put("status", "blocked") },
            row("draft").apply { availability.put("status", "draft") },
            row("private").apply { availability.put("is_public", false) },
            row("login").apply { availability.put("requires_login", true) },
            row("web").apply { availability.put("platforms", JSONArray("""["web"]""")) },
            row("unavailable").put("vod_available", false),
            row("linear").apply { money.put("is_vod", false) },
            row("not-avod").apply { money.put("is_avod", false) },
            row("paid").apply { money.put("is_free", false) },
            row("subscription").apply { money.put("is_svod", true) },
            row("unknown").apply { remove("availability") },
            row("territory").apply { availability.getJSONObject("geo").put("countries", JSONArray("""["US"]""")) },
            row("scheduled").apply { availability.getJSONObject("schedule").put("publish_at", "2030-01-01T00:00:00Z") },
            row("expired").apply { getJSONObject("license").put("end_date", "2027-01-01") },
            row("future").apply { getJSONObject("license").put("start_date", "02/01/2027") },
            row("invalid-date").apply { getJSONObject("license").put("end_date", "unknown") },
            row("blank", "  "), row("missing", "ASSET-missing"), row("test_filler"), row("../bad")
        )
        val open = row("open").apply {
            availability.put("status", "published")
            money.remove("is_free")
            getJSONObject("license").put("start_date", "2027-01-02").put("end_date", "04/30/2027")
        }
        val http = Fake(open, *denied.toTypedArray())
        val vod = NexoVod(http) { now }
        assertEquals(listOf("open"), vod.browse(null, "", 1).items.map { it.id })
        for (id in denied.map { it.getString("slug") } + listOf("absent", "open?x=1", "open%2Fpath", "https://invalid")) {
            failure { vod.resolve(id) }
        }
        assertTrue(http.plays.isEmpty())
    }

    @Test fun collectionsUseEditorialReferencesAndDocumentaryMetadataOnly() = runBlocking {
        val http = Fake(row("doc", "Città di notte", "documentary"), row("new", "Città di giorno"),
            row("extra", "Documentario sui nuovi arrivi"), row("blocked").put("vod_available", false))
        http.pages = { """{"hero_items":[{"type":"movie","id":"extra"}],"sections":[
            {"type":"playlist","title":"Nuovi Arrivi","items":[{"type":"movie","id":"new"},
                {"type":"movie","id":"new"},{"type":"channel","id":"extra"},{"type":"movie","id":"blocked"},
                {"type":"movie","id":"missing"},{"type":"movie","id":"doc"}]},
            {"type":"playlist","title":"Altro","items":[{"type":"movie","id":"extra"}]}]}""" }
        val vod = NexoVod(http) { now }
        assertEquals(listOf("doc"), vod.collection(VodCollection.DOCUMENTARIES, "", 1).items.map { it.id })
        assertEquals(listOf("new", "doc"), vod.collection(VodCollection.RECENT, "", 1).items.map { it.id })
        assertEquals("new", vod.collection(VodCollection.RECENT, "giorno citta", 1).items.single().id)
        assertEquals(1, http.libraryReads)
    }

    @Test fun absentEditorialPageDoesNotHideTheLibrary() = runBlocking {
        val http = Fake(row("standalone", type = "series")
            .put("poster_url", "/public/posters/sample.png?session=private")
            .put("backdrop_url", "https://streamer.nexotv.it.invalid/image.jpg"))
        http.pages = { throw SourceException("unavailable", 503) }
        val vod = NexoVod(http) { now }
        val single = vod.browse(VodMediaType.MOVIE, "", 1).items.single()
        assertEquals("standalone", single.id)
        assertEquals("https://play.nexotv.it/public/posters/sample.png", single.poster)
        assertTrue(single.backdrop.isEmpty())
        assertTrue(vod.scanPage(null, 1).complete)
        assertFalse(vod.scanPage(VodCollection.RECENT, 1).complete)
        http.pages = { """{"sections":[{"title":"Nuovi Arrivi","items":[]}]}""" }
        vod.invalidateCatalog()
        assertTrue(vod.scanPage(VodCollection.RECENT, 1).complete)
        assertEquals(2, http.libraryReads)
    }

    @Test fun readsFilmCreditsAndRuntimeFromLibraryWithoutInferringTracksFromOriginalLanguage() = runBlocking {
        val film = row("uno").apply {
            put("people", JSONObject("""{"directors":["Regista"],"cast":["Regista","Attore","https://bad"]}"""))
            put("rating", JSONObject("""{"value":"T"}"""))
            put("media", JSONObject("""{"runtime":{"duration_sec":5150}}"""))
            put("language", JSONObject("""{"original":"it","available_audio":[],"available_subtitles":["ITA"]}"""))
            put("createdAt", "2026-07-07")
        }
        val fake = Fake(film)
        val title = NexoVod(fake) { now }.scanPage(null, 1).items.single()
        assertNull(title.year)
        assertEquals(NativeFacts(seconds = 5150, people = listOf("Regista", "Attore"),
            subtitles = listOf("it"), certificate = "T"), title.facts)
        assertEquals(1, fake.libraryReads)
        assertTrue(fake.plays.isEmpty())
    }

    @Test fun nativeGenresAndRightsSurviveIndexingAcrossAnItalianDayChange() = runBlocking {
        val film = row("uno").apply {
            put("genres", JSONArray("""["Arte",{"name":"Storia"},"Arte","https://example.invalid/a"]"""))
            getJSONObject("license").put("end_date", "2027-01-02")
        }
        val parent = row("serie", type = "series").put("series", JSONObject(
            """{"seasons":[{"season_number":1,"episodes":[{"asset_id":"ASSET-ep1","episode_number":1},
               {"asset_id":"ASSET-ep2","episode_number":2}]}]}"""))
        fun ep(id: String, end: String) = row(id).apply { getJSONObject("license").put("end_date", end) }
        val vod = NexoVod(Fake(film, parent, ep("ep1", "2027-01-02"), ep("ep2", "07/01/2027"))) { now }
        val current = vod.scanPage(null, 1)
        val solo = current.items.single { it.id == "uno" }
        assertEquals(listOf("Arte", "Storia"), solo.genres)
        assertEquals(Instant.parse("2027-01-02T23:00:00Z").toEpochMilli(), solo.expiresAt)
        val series = current.items.single { it.id == "serie" }
        assertEquals(Instant.parse("2027-07-01T22:00:00Z").toEpochMilli(), series.expiresAt)
        now += 16 * 60_000
        val mixed = vod.scanPage(null, 2)
        assertNotEquals(current.revision, mixed.revision)
        assertFalse(mixed.complete)
        assertTrue(vod.scanPage(null, 1).complete)
    }

    @Test fun keepsOnlyThePublicPosterPathForLegacyThumbnails() = runBlocking {
        val thumb = "https://nexostudios.tv.it/nexo-app/thumb.php?w=400&src="
        val http = Fake(row("art")
            .put("poster_url", thumb + "public%2Fposters%2Ffilm-1_23.png&session=private")
            .put("backdrop_url", thumb + "https://other.invalid/file.png"))
        val title = NexoVod(http) { now }.browse(null, "", 1).items.single()
        assertEquals("https://nexostudios.tv.it/nexo-app/public/posters/film-1_23.png", title.poster)
        assertTrue(title.backdrop.isEmpty())
    }

    @Test fun episodeReferencesUseAssetIdsButPlaybackUsesTheEligibleLibrarySlug() = runBlocking {
        val parent = row("racconti", "Racconti", "series").put("series", JSONObject(
            """{"series_title":"Racconti","seasons":[
                {"season_number":2,"episodes":[{"episode_number":1,"asset_id":"ALT-B","title":"Finale"}]},
                {"season_number":1,"episodes":[{"episode_number":1,"asset_id":"ALT-A","title":"Inizio"},
                    {"episode_number":2,"asset_id":"ALT-X","title":"Scaduto"},
                    {"episode_number":3,"asset_id":"ALT-Y","title":"Assente"}]}]}"""))
        val http = Fake(row("pilot", "Inizio").put("asset_id", "ALT-A"),
            row("last", "Finale").put("asset_id", "ALT-B"), parent,
            row("disabled", "Scaduto").put("asset_id", "ALT-X").put("vod_available", false))
        val master = "https://streamer.d-dr.com/episode/index.m3u8"
        http.playback = { slug -> assertEquals("pilot", slug); offer("ALT-A", master) }
        val vod = NexoVod(http) { now }
        val series = vod.browse(null, "", 1).items.single()
        assertEquals(VodMediaType.TV, series.type)
        assertEquals(listOf("1", "2"), vod.seasons(series.id).map { it.id })
        val episode = vod.episodes(series.id, "1").single()
        assertEquals("pilot", episode.id)
        assertEquals("last", vod.episodes(series.id, "2").single().id)
        failure { vod.resolve(series.id) }
        assertEquals(master, vod.resolve(episode.id).url)
        assertEquals(listOf("pilot"), http.plays)
    }

    @Test fun supplementsIncompleteHannibalSeasonsAndPrefersEditorialEpisodeEditions() = runBlocking {
        val parent = row("nuova-serie", "HANNIBAL - La serie", "series").put("series", JSONObject(
            """{"seasons":[{"season_number":1,"episodes":[
                {"asset_id":"ASSET-original","episode_number":1,"title":"Prima"}]}]}"""))
        val http = Fake(parent, row("original", "Hannibal I - ep. 1 - Prima"),
            row("edition", "Hannibal I - ep. 1 - Prima"), row("third", "Hannibal III - Ultima Ep13"))
        http.pages = { """{"hero_items":[],"sections":[{"type":"playlist","title":"Stagione 1",
            "items":[{"type":"movie","id":"edition"}]}]}""" }
        val vod = NexoVod(http) { now }
        val series = vod.browse(null, "", 1).items.single()
        assertEquals(listOf("1", "3"), vod.seasons(series.id).map { it.id })
        assertEquals("edition", vod.episodes(series.id, "1").single().id)
        assertEquals("third", vod.episodes(series.id, "3").single().id)
    }

    @Test fun refreshesEachOfferAndPreservesTheExactSignedHlsQuery() = runBlocking {
        val http = Fake(row("film").put("source_url", ""))
        val vod = NexoVod(http) { now }
        for (host in listOf("streamer.nexotv.it", "streamer.d-dr.com", "nexostudios.tv.it")) {
            val url = "https://$host/v/master.m3u8?sig=private%2Fvalue%2B1&part=1&part=2"
            http.playback = { offer("film", url) }
            val stream = vod.resolve("film")
            assertEquals(url, stream.url)
            assertEquals("application/x-mpegURL", stream.mimeType)
            assertNull(stream.drm)
            assertFalse("private" in stream.toString() || "session-only" in stream.headers.toString())
        }
        assertEquals(listOf("film", "film", "film"), http.plays)
    }

    @Test fun rejectsMismatchedAssetsAndUnsafeMastersWithoutUsingLibraryFallbacks() = runBlocking {
        val http = Fake(row("film"))
        val vod = NexoVod(http) { now }
        val root = "https://streamer.nexotv.it"
        http.playback = { offer("other", "$root/master.m3u8") }
        failure { vod.resolve("film") }
        val invalid = listOf("http://streamer.nexotv.it/a.m3u8", "$root.invalid/a.m3u8",
            "https://other.streamer.nexotv.it/a.m3u8", "https://user@streamer.nexotv.it/a.m3u8",
            "$root:8443/a.m3u8", "$root/video.mpd?name=master.m3u8", "/relative.m3u8", "")
        for (url in invalid) {
            http.playback = { offer("film", url) }
            failure { vod.resolve("film") }
        }
        assertEquals(1 + invalid.size, http.plays.size)
    }

    @Test fun redactsDeniedResponsesWithoutRetryAndPropagatesCancellation() = runBlocking {
        val http = Fake(row("film"))
        val vod = NexoVod(http) { now }
        http.playback = { throw SourceException("private-session", 403) }
        val denied = failure { vod.resolve("film") }
        assertEquals(403, denied.status)
        assertFalse("private-session" in denied.toString())
        assertEquals(listOf("film"), http.plays)
        http.playback = { throw CancellationException() }
        assertTrue(runCatching { vod.resolve("film") }.exceptionOrNull() is CancellationException)
    }
}
