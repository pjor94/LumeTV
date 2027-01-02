package it.lumetv.app.data

import it.lumetv.core.VodMediaType
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class JustWatchCatalogTest {
    private val now = 1_800_000_000_000L
    private fun offer(audio: String = "it") = JustWatchSample.offer().apply {
        remove("id")
        put("audioLanguages", JSONArray().put(audio))
    }

    private fun node(id: String, title: String, vararg offers: JSONObject) = JSONObject("""
        {"content":{"originalReleaseYear":2009,"runtime":87,"genres":[{"name":"Documentario"}],
         "credits":[{"name":"Regista"}],"productionCountries":["IT"],"ageCertification":"T",
         "posterUrl":"/poster/456/{profile}/titolo.{format}","scoring":{"imdbScore":7.4,"imdbVotes":125}}}
    """).apply {
        put("id", id)
        put("objectType", if (id.startsWith("tm")) "MOVIE" else "SHOW")
        getJSONObject("content").put("title", title)
        put("offers", JSONArray(offers.toList()))
    }

    private class Feed(val nodes: List<JSONObject>, val seasons: JSONArray = JSONArray()) : Transport {
        val offsets = mutableListOf<Int>()
        var seriesRequests = 0
        var changed = false
        override suspend fun get(url: String, headers: Map<String, String>): String = error("Unexpected GET")
        override suspend fun post(url: String, data: JSONObject, headers: Map<String, String>): String {
            val query = data.getString("query")
            assertFalse("getPlayInformation" in query || "mutation" in query)
            assertFalse("ricerca privata" in data.toString())
            assertTrue("audioLanguages" in query && "jwt" in query)
            val reply = JSONObject()
            val args = data.getJSONObject("variables")
            if ("popularTitles" in query) {
                val offset = args.getInt("offset")
                offsets += offset
                val edges = nodes.drop(offset).take(100).map { JSONObject().put("node", it) }
                reply.put("popularTitles", JSONObject()
                    .put("edges", JSONArray(edges))
                    .put("pageInfo", JSONObject().put("hasNextPage", offset + edges.size < nodes.size))
                    .put("totalCount", if (changed && offset > 0) nodes.size + 1 else nodes.size))
            } else {
                seriesRequests++
                reply.put("node", JSONObject().put("id", args.getString("id")).put("seasons", seasons))
            }
            return JSONObject().put("data", reply).toString()
        }
    }

    @Test fun onlyItalianFreeEditionsAndMetadataAreIndexed() = runBlocking {
        val feed = Feed(listOf(
            node("tm1", "Città", offer("en"), offer().put("presentationType","SD")),
            node("tm2", "Sottotitoli", offer("en")),
            node("tm3", "Plus", offer().put("package",JSONObject().put("shortName","plus"))),
            node("tm4", "Noleggio", offer().put("monetizationType","RENT")),
            node("tm5", "Scaduto", offer().put("availableTo","2020-01-01T00:00:00Z")),
            node("tm6", "Data incerta", offer().put("availableTo","bad")),
            node("tm7", "Offerta ambigua", offer(), offer())
        ))
        val vod = JustWatchVod(feed) { now }
        val movie = vod.browse(null, "Citta", 1).items.single()
        assertEquals("tm1", movie.id)
        assertEquals(5220, movie.facts.seconds)
        assertEquals(2009, movie.year)
        assertEquals(listOf("it"), movie.facts.languages)
        assertEquals(listOf("it"), movie.facts.subtitles)
        assertEquals(listOf("Regista"), movie.facts.people)
        assertEquals(listOf("IT"), movie.facts.countries)
        assertEquals("IMDb", movie.facts.scoreSource)
        assertEquals(125, movie.facts.votes)
        assertEquals("https://images.justwatch.com/poster/456/s332/titolo.jpg", movie.poster)
        assertEquals(listOf(movie), vod.collection(VodCollection.DOCUMENTARIES, "", 1).items)
        assertTrue(vod.browse(VodMediaType.TV, "", 1).items.isEmpty())
        assertTrue(vod.browse(null, "ricerca privata", 1).items.isEmpty())
        assertEquals(listOf(0), feed.offsets)
    }

    @Test fun seasonWithNoItalianEpisodesIsExcludedAndEpisodeNumbersStayOriginal() = runBlocking {
        fun episode(n: Int, season: Int, audio: String) = JSONObject()
            .put("id", "tse$season$n").put("offers", JSONArray().put(offer(audio)))
            .put("content", JSONObject().put("episodeNumber", n).put("seasonNumber", season).put("title", "Puntata"))
        fun season(number: Int, vararg episodes: JSONObject) = JSONObject().put("id", "tss$number")
            .put("content", JSONObject().put("seasonNumber", number)).put("episodes", JSONArray(episodes.toList()))
        val shows = listOf(node("ts1", "Serie", offer()))
        val feed = Feed(shows, JSONArray()
            .put(season(1, episode(1, 1, "en")))
            .put(season(2, episode(3, 2, "it"), episode(1, 2, "it"), episode(2, 2, "en"))))
        val vod = JustWatchVod(feed)
        assertNull(vod.browse(null, "", 1).items.single().facts.seconds)
        assertEquals(listOf(NativeSeason("tss2", "Stagione 2")), vod.seasons("ts1"))
        assertTrue(vod.episodes("ts1", "tss1").isEmpty())
        assertEquals(listOf("1 · Puntata","3 · Puntata"), vod.episodes("ts1","tss2").map { it.title })
        assertEquals(2, feed.seriesRequests)
        val empty = Feed(shows + node("tm1", "Film", offer()))
        assertTrue(JustWatchVod(empty).browse(VodMediaType.TV, "", 1).items.isEmpty())
    }

    @Test fun paginationUsesRemoteOffsetsAndStableLocalRevision() = runBlocking {
        val feed = Feed((1..101).map { node("tm$it", "Film $it", offer()) })
        val vod = JustWatchVod(feed)
        val pages = (1..5).map { vod.browse(null, "", it) }
        assertEquals(listOf(0,100), feed.offsets)
        assertEquals(1, pages.map { it.revision }.distinct().size)
        assertEquals(101, pages.flatMap { it.items }.distinctBy { it.id }.size)
        assertTrue(pages.dropLast(1).all { it.more && it.complete })
        assertFalse(pages.last().more)
        vod.invalidateCatalog()
        val refreshed = vod.browse(null, "", 1)
        assertNotEquals(pages.first().revision, refreshed.revision)
        assertEquals(listOf(0,100,0,100), feed.offsets)
    }

    @Test fun neverCommitARepeatedPageOrMixedSnapshot() = runBlocking {
        val rows = (1..101).map { node("tm$it", "Film $it", offer()) }
        for (feed in listOf(Feed(rows).apply { changed = true }, Feed(rows.dropLast(1) + rows.first()))) {
            val result = runCatching { JustWatchVod(feed).browse(null, "", 1) }
            assertTrue(result.exceptionOrNull() is SourceException)
        }
    }
}
