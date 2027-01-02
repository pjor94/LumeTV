package it.lumetv.app.data

import it.lumetv.app.playback.PlaybackFailure
import it.lumetv.core.DrmScheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal object JustWatchSample {
    const val MOVIE = "tm151348"
    const val EPISODE = "tse553496"
    const val OFFER = "fake-offer-H1"
    const val HOST = "https://apis.justwatch.com"
    const val VIDEO = "$HOST/test/media.m3u8?example=sample-private"
    const val LICENSE = "$HOST/test/drm?example=license-private"

    fun offer() = JSONObject("""
        {"id":"$OFFER","presentationType":"HD","monetizationType":"FREE","package":{"shortName":"jwt"},
         "country":"IT","audioLanguages":["it"],"subtitleLanguages":["it"],"availableTo":null}
    """)

    fun payload() = JSONObject("""
        {"errorCode":null,
         "streams":[{"manifestUrlSignedVariants":"$VIDEO","drmConfigs":[
           {"drmType":"fairplay","laURL":"$HOST/test/other"},{"drmType":"widevine","laURL":"$LICENSE"}]}]}
    """).put("offer", offer())

    fun response(payload: JSONObject) = JSONObject().put("data", JSONObject().put("getPlayInformation", payload))
}

class JustWatchPlaybackTest {
    private class Guest(
        val id: String = JustWatchSample.MOVIE,
        val offer: JSONObject = JustWatchSample.offer(),
        val session: suspend () -> JSONObject = { JustWatchSample.response(JustWatchSample.payload()) }
    ) : Transport {
        val calls = mutableListOf<String>()
        override suspend fun get(url: String, headers: Map<String, String>): String = error("Unexpected GET")

        override suspend fun post(url: String, data: JSONObject, headers: Map<String, String>): String {
            assertEquals("${JustWatchSample.HOST}/graphql", url)
            assertFalse(headers.keys.any { it.lowercase() in setOf("cookie", "authorization", "referer") })
            assertFalse(data.toString().contains("private"))
            val query = data.getString("query")
            if ("getPlayInformation" in query) {
                calls.add("session")
                assertTrue(data.toString().contains(JustWatchSample.OFFER))
                return session().toString()
            }
            calls.add("offer")
            assertTrue(id in data.toString())
            val node = JSONObject().put("id", id).put("offers", JSONArray().put(offer))
                .put("__typename", if (id == JustWatchSample.EPISODE) "Episode" else "Movie")
            return JSONObject().put("data", JSONObject().put("node", node)).toString()
        }
    }

    private fun assertSafe(error: Throwable?) {
        assertTrue(error is SourceException)
        assertFalse(error.toString().contains("private"))
        assertFalse(error.toString().contains("https://"))
    }

    private fun blocked(change: (JSONObject) -> Unit) {
        val payload = JustWatchSample.payload().apply(change)
        val failure = assertThrows(SourceException::class.java) {
            JustWatchVod(Guest()).evaluate(JustWatchSample.response(payload), JustWatchSample.OFFER)
        }
        assertSafe(failure)
        assertFalse(PlaybackFailure.fromSource(failure, onDemand = true).recoverable)
    }

    @Test fun filmAndEpisodeEachGetANewGuestSessionAtPlayTime() = runBlocking {
        for (id in listOf(JustWatchSample.MOVIE, JustWatchSample.EPISODE)) {
            val guest = Guest(id)
            val vod = JustWatchVod(guest)
            repeat(2) {
                val stream = vod.resolve(id)
                val drm = requireNotNull(stream.drm)
                assertEquals(DrmScheme.WIDEVINE, drm.scheme)
                assertEquals(JustWatchSample.LICENSE, drm.licenseUrl)
                assertEquals(JustWatchSample.VIDEO, stream.url)
                assertTrue(drm.headers.isEmpty() && stream.headers.isEmpty())
                assertEquals("application/x-mpegURL", stream.mimeType)
                assertFalse(stream.toString().contains("private"))
                assertFalse(drm.toString().contains("private"))
            }
            assertEquals(listOf("offer", "session", "offer", "session"), guest.calls)
        }
    }

    @Test fun rejectsChangedOrExpiredOffersBeforeAndAfterRequestingTheSession() = runBlocking {
        val changes = listOf<(JSONObject) -> Unit>(
            { it.put("country", "DE") },
            { it.put("monetizationType", "RENT") },
            { it.getJSONObject("package").put("shortName", "plus") },
            { it.put("availableTo", "2020-01-01T00:00:00Z") },
            { it.put("audioLanguages", JSONArray().put("en")) }
        )
        for (change in changes) {
            val guest = Guest(offer = JustWatchSample.offer().apply(change))
            assertSafe(runCatching { JustWatchVod(guest).resolve(guest.id) }.exceptionOrNull())
            assertEquals(listOf("offer"), guest.calls)
            blocked { change(it.getJSONObject("offer")) }
        }
        blocked { it.getJSONObject("offer").put("id", "other") }
        blocked { it.put("errorCode", "private") }
    }

    @Test fun optionalScheduleMetadataDoesNotChangeTheOfferedStream() {
        val vod = JustWatchVod(Guest())
        val original = vod.evaluate(JustWatchSample.response(JustWatchSample.payload()), JustWatchSample.OFFER)
        for (payload in listOf(
            JustWatchSample.payload().put("vastTag", "https://ads.invalid/test"),
            JustWatchSample.payload().put("adBreaks", JSONArray().put(JSONObject().put("start", 0))),
            JustWatchSample.payload().put("availableAdBreaks", JSONArray().put(1800))
        )) {
            assertEquals(original, vod.evaluate(JustWatchSample.response(payload), JustWatchSample.OFFER))
        }
    }

    @Test fun aGuestSessionWithAvailableBreaksResolvesOnce() = runBlocking {
        val guest = Guest {
            JustWatchSample.response(JustWatchSample.payload()
                .put("availableAdBreaks", JSONArray().put(300).put(600))
                .put("adBreaks", JSONArray()).put("vastTag", JSONObject.NULL))
        }
        val stream = JustWatchVod(guest).resolve(guest.id)
        assertEquals(JustWatchSample.VIDEO, stream.url)
        assertEquals(JustWatchSample.LICENSE, stream.drm?.licenseUrl)
        assertEquals(listOf("offer", "session"), guest.calls)
    }

    @Test fun missingSessionStatusOfferOrManifestStopsPlayback() {
        blocked { it.remove("errorCode") }
        blocked { it.remove("offer") }
        blocked { it.getJSONArray("streams").getJSONObject(0).remove("manifestUrlSignedVariants") }
    }

    @Test fun refusesAmbiguousOrUntrustedMediaAndNoDowngradeToClear() {
        fun stream(p: JSONObject) = p.getJSONArray("streams").getJSONObject(0)
        fun drm(p: JSONObject) = stream(p).getJSONArray("drmConfigs").getJSONObject(1)
        blocked { stream(it).remove("drmConfigs") }
        blocked { drm(it).put("drmType", "fairplay") }
        blocked { drm(it).remove("laURL") }
        blocked { stream(it).getJSONArray("drmConfigs").put(drm(it)) }
        blocked { it.getJSONArray("streams").put(stream(it)) }
        blocked { drm(it).put("laURL", JustWatchSample.VIDEO) }
        for (bad in listOf("https://example.invalid/path", "https://apis.justwatch.com:8080/a",
            "http://apis.justwatch.com/foo", "https://user:pass@apis.justwatch.com/test",
            "https://apis.justwatch.com/test#x")) {
            blocked { drm(it).put("laURL", bad) }
            blocked { stream(it).put("manifestUrlSignedVariants", bad) }
        }
    }

    @Test fun rejectedSessionDoesNotRetryOrLeak() = runBlocking {
        for (code in listOf(401, 403, 429, 500)) {
            val guest = Guest { throw SourceException("private", code) }
            val error = runCatching { JustWatchVod(guest).resolve(guest.id) }.exceptionOrNull()
            assertSafe(error)
            assertFalse(PlaybackFailure.fromSource(error as SourceException, onDemand = true).recoverable)
            assertEquals(listOf("offer", "session"), guest.calls)
        }
    }

    @Test fun graphQlErrorHasPriorityOverPartialData() = runBlocking {
        val guest = Guest {
            JustWatchSample.response(JustWatchSample.payload()).put("errors", JSONArray().put("private"))
        }
        assertSafe(runCatching { JustWatchVod(guest).resolve(guest.id) }.exceptionOrNull())
        assertEquals(listOf("offer", "session"), guest.calls)
    }

    @Test fun lateGuestResponseCannotReviveAnEndedProfile() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val guest = Guest {
            entered.complete(Unit)
            release.await()
            JustWatchSample.response(JustWatchSample.payload())
        }
        val vod = JustWatchVod(guest)
        withTimeout(5_000) {
            val call = async { runCatching { vod.resolve(guest.id) } }
            entered.await()
            vod.endVisit()
            release.complete(Unit)
            assertSafe(call.await().exceptionOrNull())
        }
    }
}
