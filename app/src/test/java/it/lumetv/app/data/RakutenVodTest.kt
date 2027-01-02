package it.lumetv.app.data

import it.lumetv.app.BuildConfig
import it.lumetv.core.VodMediaType
import it.lumetv.core.DrmScheme
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RakutenVodTest {
    private fun visitor(http: Fixture, systems: Set<DrmScheme> = setOf(DrmScheme.WIDEVINE),
                        profile: RakutenProfile = RakutenProfile(television = false),
                        quality: RakutenQuality = RakutenQuality.FHD) =
        RakutenVod(http) { RakutenDevice(systems.associateWith { RakutenDrmInfo() }, quality, profile) }

    private data class Post(val url: HttpUrl, val headers: Map<String, String>, val json: String)

    private class Fixture(private vararg val postFailures: Exception) : Transport {
        var free = true
        var offer = true
        var lists = """{"id":"free-film","content_type":"Movie"}"""
        var catalog: String? = null
        val sections = mutableListOf<String>()
        var result: String? = null
        lateinit var getRequest: HttpUrl
        lateinit var getHeaders: Map<String, String>
        var getFailure: Exception? = null
        var gets = 0
        val posts = mutableListOf<Post>()
        val identifiers get() = posts.map { it.url.queryParameter("device_identifier") }
        val postRequest get() = posts.last().url
        val postHeaders get() = posts.last().headers
        var following = ""
        val body get() = posts.lastOrNull()?.let { JSONObject(it.json) }
        var query: String? = null
        private val order get() = """"order_options":[{"purchase_type":{"kind":"${if (free) "avod" else "rental"}"}}]"""
        private val options = """"view_options":{"private":{"streams":[
            {"audio_languages":[{"id":"ENG"}],"subtitle_languages":[{"id":"ITA"}]}]}}"""
        override suspend fun get(url: String, headers: Map<String, String>): String {
            val request = url.toHttpUrl()
            gets++
            getRequest = request
            getHeaders = headers
            assertEquals("gizmo.rakuten.tv", request.host)
            assertEquals("visitor", request.queryParameter("user_status"))
            getFailure?.let { throw it }
            return when (request.encodedPath.removePrefix("/v3/")) {
                "gardens/free" -> """{"data":{"lists":[$lists]}}"""
                "lists/free-film/contents", "lists/free-cgtn-docs/contents", "lists/free-recently-added/contents" -> {
                    sections += request.pathSegments[2]
                    query = request.queryParameter("query")
                    catalog?.let { return it }
                    """{"data":[{"type":"movies","id":"a","title":"Città","labels":{"purchase_types":[{"kind":"avod"}]},
                         "images":{"artwork":"original.png","artwork_webp":"cover.webp","snapshot":"frame.jpg"}},
                         {"type":"movies","id":"b","title":"Città 2","labels":{"purchase_types":[{"kind":"rental"}]}}]}"""
                }
                "movies/a" -> """{"data":{"id":"a",$order,$options}}"""
                "tv_shows/series" -> """{"data":{"id":"series","seasons":[{"id":"s1","number":1,$order}]}}"""
                "seasons/s1" -> """{"data":{"id":"s1","number":1,$order,"episodes":[{"id":"ep","number":2,"credits_start_ms":300000,"title":"Titolo",$options}$following]}}"""
                else -> error("Unexpected route")
            }
        }
        override suspend fun post(url: String, data: JSONObject, headers: Map<String, String>): String {
            val request = url.toHttpUrl()
            posts += Post(request, headers.toMap(), data.toString())
            assertEquals("gizmo.rakuten.tv", request.host)
            assertEquals("/v3/avod/streamings", request.encodedPath)
            assertNull(request.queryParameter("user_status"))
            postFailures.getOrNull(posts.lastIndex)?.let { throw it }
            result?.let { return it }
            return if (offer) """{"data":{"stream_infos":[{"url":"https://media.example/test.mpd",
                "license_url":"https://drm.example/wv","subtitle":{"url":"https://media.example/it.vtt"}}]}}"""
            else """{"data":{"stream_infos":[]}}"""
        }
    }

    @Test fun freeGardenOnly() = runBlocking {
        val http = Fixture()
        val vod = visitor(http)
        val movie = vod.browse(VodMediaType.MOVIE, "citta", 1).items.single()
        assertEquals("a", movie.id)
        assertEquals("cover.webp", movie.poster)
        assertEquals("frame.jpg", movie.backdrop)
        assertEquals("citta", http.query)
        assertEquals("web", http.getRequest.queryParameter("device_identifier"))
        assertEquals("https://rakuten.tv", http.getHeaders["Origin"])
        assertTrue(vod.browse(VodMediaType.TV, "", 1).items.isEmpty())
    }

    @Test fun keepsProviderScoreSourceAndSeriesYearsSeparateFromIdentityAndFivePointRatings() = runBlocking {
        val http = Fixture()
        val labels = """"labels":{"purchase_types":[{"kind":"avod"}]}"""
        http.catalog = """{"data":[
            {"type":"movies","id":"film","title":"Film",$labels,"duration":91,"classification":{"name":"T"},
             "rating":{"average":5},"highlighted_score":{"score":6.2,"amount_of_votes":121,
             "site":{"name":"IMDb","scale":10}}},
            {"type":"tv_shows","id":"serie","title":"Serie",$labels,"years":"1997 - 2006","duration":52,
             "highlighted_score":{"score":7.8,"amount_of_votes":25,"site":{"name":"The Movie Database","scale":10}}},
            {"type":"tv_shows","id":"altra","title":"Altra",$labels,"years":"2022",
             "highlighted_score":{"score":4,"site":{"name":"IMDb","scale":5}}},
            {"type":"movies","id":"zero","title":"Zero",$labels,"duration":0,"rating":{"average":4.9}}
        ]}"""
        val items = visitor(http).scanPage(null, 1).items
        assertEquals(NativeFacts(seconds = 5460, score = 6.2, scoreSource = "IMDb", votes = 121, certificate = "T"),
            items[0].facts)
        assertNull(items[1].year)
        assertEquals(NativeFacts(startYear = 1997, score = 7.8, scoreSource = "TMDB", votes = 25), items[1].facts)
        assertEquals(NativeFacts(startYear = 2022), items[2].facts)
        assertEquals(NativeFacts(), items[3].facts)
        val combined = items[0].facts.withFallback(NativeFacts(score = 9.0, scoreSource = "TMDB", votes = 7,
            people = listOf("Regista")))
        assertEquals(items[0].facts.copy(people = listOf("Regista")), combined)
        assertEquals(2, http.gets)
        assertTrue(http.posts.isEmpty())
    }

    @Test fun refreshReadsUpdatedCategoryWithoutConflatingQueriesWithFullScans() = runBlocking {
        val http = Fixture()
        val vod = visitor(http)
        http.lists = """{"id":"free-film","content_type":"Movie","name":"GRATIS | Azione"}"""
        val first = vod.scanPage(null, 1)
        assertEquals(listOf("Azione"), first.items.single().genres)
        repeat(5) { vod.browse(null, "titolo $it", 1) }
        assertEquals(listOf("Azione"), vod.catalogGenres()[VodMediaType.MOVIE to "a"])
        assertEquals(first.revision, vod.scanPage(null, 1).revision)
        http.lists = """{"id":"free-film","content_type":"Movie","name":"Commedie"}"""
        vod.invalidateCatalog()
        val second = vod.scanPage(null, 1)
        assertTrue(second.complete)
        assertNotEquals(first.revision, second.revision)
        assertEquals(listOf("Commedie"), second.items.single().genres)
        assertNull(http.query)
        assertTrue(http.posts.isEmpty())
    }

    @Test fun onlyAdvertisedFreeListsAreRequestedForEachCollection() = runBlocking {
        val http = Fixture().apply {
            lists += """,{"id":"free-cgtn-docs","name":"GRATIS | Documentari","content_type":"Movie"},
                {"id":"free-recently-added","content_type":"Movie"},
                {"id":"invalid","name":"Documentari","content_type":"Live"}"""
        }
        val vod = visitor(http)
        for (collection in listOf(VodCollection.DOCUMENTARIES, VodCollection.RECENT)) {
            val page = vod.collection(collection, "citta", 1)
            assertEquals("a", page.items.single().id)
            assertFalse(page.more)
            assertEquals("citta", http.query)
        }
        assertEquals("a", vod.browse(null, "citta", 1).items.single().id)
        assertEquals(listOf("free-cgtn-docs", "free-recently-added", "free-film", "free-cgtn-docs"), http.sections)
        val absent = Fixture()
        assertTrue(visitor(absent).collection(VodCollection.RECENT, "", 1).items.isEmpty())
        assertTrue(absent.sections.isEmpty())
    }

    @Test fun nativeProfileForOfferManifestAndWidevineLicense() = runBlocking {
        for ((tv, identifier) in listOf(false to "android", true to "andtv")) {
            val http = Fixture()
            val stream = visitor(http, profile = RakutenProfile(tv)).resolve("a")
            assertEquals(identifier, http.getRequest.queryParameter("device_identifier"))
            assertEquals(listOf("andtv"), http.identifiers)
            for (request in listOf(http.getRequest, http.postRequest)) {
                assertTrue(request.isHttps)
                assertEquals(1, request.queryParameterValues("device_identifier").size)
                assertEquals(BuildConfig.VERSION_NAME, request.queryParameter("app_version"))
                assertEquals("36", request.queryParameter("classification_id"))
                assertEquals("it", request.queryParameter("market_code"))
                assertEquals("it", request.queryParameter("locale"))
            }
            assertEquals("FHD", http.postRequest.queryParameter("device_stream_video_quality"))
            val body = requireNotNull(http.body)
            assertEquals("andtv:DASH-CENC:WVM", body.getString("player"))
            assertEquals("36", body.getString("classification_id"))
            assertEquals("""["vtt"]""", body.getJSONArray("subtitle_formats").toString())
            assertEquals(BuildConfig.APPLICATION_ID, body.getString("app_bundle"))
            assertFalse(body.has("app_store_url"))
            val drm = requireNotNull(stream.drm)
            assertEquals(DrmScheme.WIDEVINE, drm.scheme)
            assertEquals("https://drm.example/wv", drm.licenseUrl)
            assertTrue(drm.multiSession)
            assertEquals("https://media.example/test.mpd", stream.url)
            assertEquals("application/dash+xml", stream.mimeType)
            for (headers in listOf(http.getHeaders, http.postHeaders, stream.headers, drm.headers)) {
                assertEquals("LumeTV/${BuildConfig.VERSION_NAME} (Android)", headers["User-Agent"])
                assertFalse(headers.keys.any { it.lowercase() in setOf("origin", "referer", "cookie", "authorization") })
            }
            assertEquals(setOf("User-Agent"), stream.headers.keys)
            assertEquals(setOf("User-Agent", "Content-Type"), drm.headers.keys)
            assertEquals("application/octet-stream", drm.headers["Content-Type"])
            assertEquals("application/json", http.postHeaders["Accept"])
        }
    }

    @Test fun movieWithItalianCaptionsAndWidevine() = runBlocking {
        val http = Fixture()
        val stream = visitor(http).resolve("a")
        assertEquals("not implemented", http.body?.getString("device_serial"))
        assertEquals("https://media.example/it.vtt", stream.subtitleUrl)
        assertEquals("ITA", http.body?.getString("subtitle_language"))
        assertEquals("ENG", http.body?.getString("audio_language"))
        assertEquals("movies", http.body?.getString("content_type"))
    }

    @Test fun clientMetadataCanBeOmittedOrSuppliedByTheDistribution() = runBlocking {
        val http = Fixture()
        visitor(http, profile = RakutenProfile(false, appBundle = null)).resolve("a")
        assertFalse(requireNotNull(http.body).has("app_bundle"))
        assertFalse(requireNotNull(http.body).has("app_store_url"))
        val store = "https://store.example/it.lumetv.app"
        visitor(http, profile = RakutenProfile(true, appVersion = "1.2.3", appStoreUrl = store)).resolve("series~s1~ep")
        assertEquals(store, http.body?.getString("app_store_url"))
        assertEquals("andtv", http.postRequest.queryParameter("device_identifier"))
        assertEquals("1.2.3", http.postRequest.queryParameter("app_version"))
        assertEquals("andtv:DASH-CENC:WVM", http.body?.getString("player"))
    }

    @Test fun offerRejectedWith400RetriesWithMatchingAndroidIdentifierAndPlayer() = runBlocking {
        fun Post.withoutProfile() = copy(
            url = url.newBuilder().removeAllQueryParameters("device_identifier").build(),
            json = JSONObject(json).apply { remove("player") }.toString())
        for (tv in listOf(false, true)) {
            val http = Fixture(SourceException("unsupported", 400)).apply {
                result = """{"data":{"stream_infos":[
                    {"url":"https://media.example/wrong.mpd","player":"andtv:DASH-CENC:WVM","license_url":"https://drm.example/wrong","video_quality":"FHD"},
                    {"url":"https://media.example/test.mpd","player":"android:DASH-CENC:WVM","license_url":"https://drm.example/wv","video_quality":"HD"}]}}"""
            }
            val profile = RakutenProfile(tv, appVersion = "1.2.3", appBundle = "it.example.tv",
                appStoreUrl = "https://store.example/it.example.tv")
            val android = profile.copy(client = RakutenProfile.Client.ANDROID)
            val result = visitor(http, profile = profile, quality = RakutenQuality.UHD).playback("series~s1~ep")
            assertEquals(1, http.gets)
            assertEquals(if (tv) "andtv" else "android", http.getRequest.queryParameter("device_identifier"))
            assertEquals(listOf("andtv", "android"), http.identifiers)
            val (first, retry) = http.posts
            assertEquals("andtv:DASH-CENC:WVM", JSONObject(first.json).getString("player"))
            assertEquals(first.withoutProfile(), retry.withoutProfile())
            assertEquals("FHD", retry.url.queryParameter("device_stream_video_quality"))
            assertEquals("1.2.3", retry.url.queryParameter("app_version"))
            assertEquals(android.apiHeaders, retry.headers)
            val body = requireNotNull(http.body)
            assertEquals("android:DASH-CENC:WVM", body.getString("player"))
            assertEquals(profile.appBundle, body.getString("app_bundle"))
            assertEquals(profile.appStoreUrl, body.getString("app_store_url"))
            assertEquals("ep", body.getString("content_id"))
            assertEquals(RakutenQuality.HD, result.rakuten?.quality)
            assertEquals("https://media.example/test.mpd", result.stream.url)
            assertEquals(android.mediaHeaders, result.stream.headers)
            val drm = requireNotNull(result.stream.drm)
            assertEquals(DrmScheme.WIDEVINE, drm.scheme)
            assertEquals("https://drm.example/wv", drm.licenseUrl)
            assertEquals(android.licenseHeaders, drm.headers)
        }
    }

    @Test fun tvFallbackStopsAtTheSecondFailureAndReportsItsStatus() = runBlocking {
        for ((status, message) in mapOf(400 to "profilo", 403 to "rifiutato", 426 to "requisiti")) {
            val http = Fixture(SourceException("first", 400), SourceException("private", status))
            val error = runCatching { visitor(http, profile = RakutenProfile(true)).resolve("a") }.exceptionOrNull() as SourceException
            assertEquals(1, http.gets)
            assertEquals(listOf("andtv", "android"), http.identifiers)
            assertEquals(status, error.status)
            assertTrue(error.message.orEmpty().contains(message))
            assertFalse(error.message.orEmpty().contains("private"))
        }
    }

    @Test fun otherStreamRejectionsAreSanitizedWithoutRetries() = runBlocking {
        val errors = mapOf(401 to "autorizza", 403 to "rifiutato",
            426 to "requisiti", 429 to "pausa", 503 to "disponibile")
        for (tv in listOf(false, true)) for ((status, message) in errors) {
            val http = Fixture(SourceException("https://api.example/?token=private", status))
            val profile = RakutenProfile(tv)
            val error = runCatching { visitor(http, profile = profile).resolve("a") }.exceptionOrNull() as SourceException
            assertEquals(status, error.status)
            assertTrue(error.message.orEmpty().contains(message))
            assertFalse(error.message.orEmpty().contains("private"))
            assertFalse(error.message.orEmpty().contains("licenza"))
            assertEquals(listOf("andtv"), http.identifiers)
        }
    }

    @Test fun tvTitleValidationFailureDoesNotRetryOrRequestAnOffer() = runBlocking {
        val http = Fixture().apply { getFailure = SourceException("private", 400) }
        val error = runCatching { visitor(http, profile = RakutenProfile(true)).resolve("a") }.exceptionOrNull() as SourceException
        assertEquals(400, error.status)
        assertEquals(1, http.gets)
        assertTrue(http.posts.isEmpty())
    }

    @Test fun malformedUnlicensedOrMismatchedOfferDoesNotTriggerFallback() = runBlocking {
        for (response in listOf("invalid json",
            """{"data":{"stream_infos":[{"url":"https://media.example/test.mpd"}]}}""",
            """{"data":{"stream_infos":[{"url":"https://media.example/test.mpd","license_url":"https://drm.example/wv","player":"android:DASH-CENC:WVM"}]}}""")) {
            val http = Fixture().apply { result = response }
            val error = runCatching { visitor(http, profile = RakutenProfile(true)).resolve("a") }.exceptionOrNull()
            assertTrue(error is SourceException)
            assertEquals(listOf("andtv"), http.identifiers)
        }
    }

    @Test fun numberedTitlesDoNotRepeatTheSeasonIndex() = runBlocking {
        val http = Fixture().also { it.following = """,{"id":"next","number":3,"title":"Ep.23"},{"id":"last","number":4,"title":"Ep.04"}""" }
        val episodes = visitor(http).episodes("series", "s1")
        assertEquals(listOf("2. Titolo", "Episodio 23", "Episodio 4"), episodes.map { it.title })
        assertEquals("series~s1~next", episodes[1].id)
    }

    @Test fun onlyExactEpisodeWithFreeSeason() = runBlocking {
        val http = Fixture()
        val vod = visitor(http)
        val season = vod.seasons("series").single()
        val episode = vod.episodes("series", season.id).single()
        assertEquals("series~s1~ep", episode.id)
        vod.resolve(episode.id)
        assertEquals("episodes", http.body?.getString("content_type"))
        assertEquals("ep", http.body?.getString("content_id"))
        http.posts.clear()
        assertTrue(runCatching { vod.resolve("series~s1~missing") }.exceptionOrNull() is SourceException)
        http.free = false
        assertTrue(runCatching { vod.resolve(episode.id) }.exceptionOrNull() is SourceException)
        assertTrue(runCatching { vod.resolve("a") }.exceptionOrNull() is SourceException)
        assertTrue(vod.seasons("series").isEmpty())
        assertNull(http.body)
    }

    @Test fun noStreamForVisitorFailsClosed() = runBlocking {
        val vod = visitor(Fixture().apply { offer = false })
        assertTrue(runCatching { vod.resolve("a") }.exceptionOrNull() is SourceException)
    }

    @Test fun noDrmDoesNotRequestPlaybackAndUnsupportedOffersAreRejected() = runBlocking {
        val http = Fixture()
        assertTrue(runCatching { visitor(http, emptySet()).resolve("a") }.exceptionOrNull() is SourceException)
        assertTrue(runCatching { visitor(http, setOf(DrmScheme.PLAYREADY)).resolve("a") }.exceptionOrNull() is SourceException)
        assertNull(http.body)
        http.result = """{"data":{"stream_infos":[{"url":"https://media.example/test.mpd","drm":"PR",
            "license_url":"https://drm.example/pr"}]}}"""
        assertTrue(runCatching { visitor(http).resolve("a") }.exceptionOrNull() is SourceException)
        assertTrue(runCatching { visitor(http, DrmScheme.entries.toSet()).resolve("a") }.exceptionOrNull() is SourceException)
    }

    @Test fun filtersInvalidOffersAndUsesTheOfferedVideoLimit() = runBlocking {
        val http = Fixture()
        http.result = """{"data":{"stream_infos":[
            {"url":"http://media.example/unsafe.mpd","license_url":"https://drm.example/wv","video_quality":"FHD"},
            {"url":"https://media.local/unsafe.mpd","license_url":"https://drm.example/wv","video_quality":"FHD"},
            {"url":"https://media.example/unknown.mpd","drm":"UNKNOWN","license_url":"https://drm.example/l","video_quality":"FHD"},
            {"url":"https://media.example/fps.mpd","drm":"FAIRPLAY","license_url":"https://drm.example/l","video_quality":"FHD"},
            {"url":"https://media.example/test.mpd","license_url":"https://drm.example/playready","video_quality":"FHD"},
            {"url":"https://media.example/missing-license.mpd","video_quality":"FHD"},
            {"url":"https://media.example/clear.mpd","drm_type":"NONE","license_url":"https://drm.example/widevine","video_quality":"FHD"},
            {"url":"https://media.example/malformed.mpd","drm_type":["NONE"],"license_url":"https://drm.example/l","video_quality":"FHD"},
            {"url":"https://media.example/malformed2.mpd","player":42,"license_url":"https://drm.example/l","video_quality":"FHD"},
            {"url":"https://media.example/playlist.m3u8","license_url":"https://drm.example/widevine","video_quality":"FHD"},
            {"url":"https://media.example/wrong.mpd","player":"web:DASH-CENC:WVM","license_url":"https://drm.example/widevine","video_quality":"FHD"},
            {"url":"https://media.example/mismatched.mpd","player":"android:DASH-CENC:WVM","license_url":"https://drm.example/widevine","video_quality":"FHD"},
            {"url":"https://media.example/hd.mpd?sig=abc","player":"andtv:DASH-CENC:WVM","license_url":"https://drm.example/widevine?token=abc%2F123","video_quality":"HD"}]}}"""
        val result = visitor(http).playback("a")
        assertEquals(RakutenQuality.HD, result.rakuten?.quality)
        assertEquals("https://media.example/hd.mpd?sig=abc", result.stream.url)
        assertEquals("https://drm.example/widevine?token=abc%2F123", result.stream.drm?.licenseUrl)
    }

    @Test fun selectsBestUsablePackageAndItsLicenseWithinDisplayAndFullHdLimits() = runBlocking {
        val packages = """{"data":{"stream_infos":[
            {"url":"https://media.example/adaptive.mpd","license_url":"https://drm.example/adaptive"},
            {"url":"https://media.example/UHD.mpd","license_url":"https://drm.example/UHD","video_quality":"UHD"},
            {"url":"https://media.example/SD.mpd","license_url":"https://drm.example/SD","video_quality":"SD"},
            {"url":"https://media.example/HD.mpd","license_url":"https://drm.example/HD","video_quality":"HD"},
            {"url":"https://media.example/FHD.mpd","license_url":"https://drm.example/FHD","video_quality":"fhd"}]}}"""
        for (display in RakutenQuality.entries) {
            val http = Fixture().apply { result = packages }
            val playback = visitor(http, quality = display).playback("a")
            val expected = if (display == RakutenQuality.UHD) RakutenQuality.FHD else display
            assertEquals(expected.name, http.postRequest.queryParameter("device_stream_video_quality"))
            assertFalse(requireNotNull(http.body).getBoolean("strict_video_quality"))
            assertEquals(expected, playback.rakuten?.quality)
            assertEquals("https://media.example/$expected.mpd", playback.stream.url)
            assertEquals("https://drm.example/$expected", playback.stream.drm?.licenseUrl)
        }
    }

    @Test fun adaptivePackagesRemainPlayableWithTheLocalCeiling() = runBlocking {
        for (quality in listOf("UHD", "AUTO", null)) {
            val http = Fixture().apply {
                val info = JSONObject().put("url", "https://media.example/adaptive.mpd")
                    .put("license_url", "https://drm.example/wv").put("video_quality", quality)
                result = """{"data":{"stream_infos":[$info]}}"""
            }
            val playback = visitor(http, quality = RakutenQuality.HD).playback("a")
            assertEquals("https://media.example/adaptive.mpd", playback.stream.url)
            assertEquals(RakutenQuality.HD, playback.rakuten?.quality)
            assertEquals(listOf("andtv"), http.identifiers)
        }
    }

    @Test fun adaptivePackagesArePreferredToSdButNotToConfirmedHdOnFullHdScreens() = runBlocking {
        for (explicit in listOf("SD", "HD")) {
            val http = Fixture().apply {
                result = """{"data":{"stream_infos":[
                    {"url":"https://media.example/explicit.mpd","license_url":"https://drm.example/explicit","video_quality":"$explicit"},
                    {"url":"https://media.example/adaptive.mpd","license_url":"https://drm.example/adaptive","video_quality":"AUTO"}]}}"""
            }
            val playback = visitor(http).playback("a")
            val selected = if (explicit == "SD") "adaptive" else "explicit"
            assertEquals("https://media.example/$selected.mpd", playback.stream.url)
            assertEquals("https://drm.example/$selected", playback.stream.drm?.licenseUrl)
        }
    }

    @Test fun episodeReferencesAreStableAndDoNotStartTheNextTitle() = runBlocking {
        val http = Fixture().also { it.following = """,{"id":"next","number":3}""" }
        val media = requireNotNull(visitor(http).playback("series~s1~ep").rakuten)
        assertEquals("series~s1~next", media.nextId)
        assertEquals(1, media.seasonNumber)
        assertEquals(2, media.episodeNumber)
        assertEquals(300000L, media.creditsMs)
        assertEquals("ep", http.body?.getString("content_id"))
    }

    @Test fun screenLimitsIncludePortraitAndUhd() {
        assertEquals(RakutenQuality.SD, RakutenQuality.display(854, 480))
        assertEquals(RakutenQuality.HD, RakutenQuality.display(1280, 720))
        assertEquals(RakutenQuality.FHD, RakutenQuality.display(1080, 2220))
        assertEquals(RakutenQuality.UHD, RakutenQuality.display(3840, 2160))
    }
}
