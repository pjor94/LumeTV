package it.lumetv.app.ui

import it.lumetv.app.data.*
import it.lumetv.core.VodKind
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class UnifiedTitlesTest {
    private val movie = VideoItem("l1", "list", "Domani", VodKind.MOVIE, year = 2020)
    private val rakuten = OnlineTitle(0, VodMediaType.MOVIE, "Domani", 2020, "", "", "",
        setOf(OnlineSource.RAKUTEN), mapOf(OnlineSource.RAKUTEN to "r1"))
    private val pluto = rakuten.copy(sources = setOf(OnlineSource.PLUTO),
        nativeIds = mapOf(OnlineSource.PLUTO to "p2"), posterPath = "https://images.pluto.tv/poster.jpg")

    @Test fun matchingTitlesKeepAllSourcesAndMissingArtworkIsReplaced() {
        val titles = UnifiedTitles()
        val key = titles.add(VideoEntry.Card(personal = listOf(movie)))
        for (next in listOf(rakuten, pluto, rakuten)) assertEquals(key, titles.add(VideoEntry.Card(next)))
        val combined = titles.values.single()
        assertEquals(listOf(movie), combined.personal)
        assertEquals(rakuten.nativeIds + pluto.nativeIds, combined.online!!.nativeIds)
        assertTrue(combined.online.validEntry())
        assertEquals(pluto.posterPath, combined.online.posterPath)
    }

    @Test fun ambiguousEditionsRemakesAndEpisodeIdsRemainSeparate() {
        val titles = UnifiedTitles()
        listOf(rakuten, rakuten.copy(nativeIds = mapOf(OnlineSource.RAKUTEN to "r2")),
            rakuten.copy(type = VodMediaType.TV), pluto.copy(year = 1990), pluto.copy(year = null,
                nativeIds = mapOf(OnlineSource.PLUTO to "no-year"))).forEach { titles.add(VideoEntry.Card(it)) }
        titles.add(VideoEntry.Card(personal = listOf(movie.copy(kind = VodKind.EPISODE))))
        assertEquals(6, titles.values.size)
    }

    @Test fun missingYearRequiresTheSameUnambiguousPoster() = runBlocking {
        val series = movie.copy(kind = VodKind.EPISODE, series = "s", seriesTitle = "Domani")
        val image = "https://images-0.rakuten.tv/series/domani-c4e7a98.jpg"
        val remote = rakuten.copy(type = VodMediaType.TV, year = null, posterPath = image)
        val cards = mixSources(listOf(remote), listOf(series))
        assertEquals(2, groupUndated(cards) { null }.size)
        assertEquals(2, groupUndated(cards) { "https://example.org/series/domani-c4e7a98.jpg" }.size)
        val mixed = groupUndated(cards) { image }.single()
        assertEquals(series, mixed.personal.single())
        assertEquals(remote, mixed.online)
    }

    @Test fun mixingDoesNotDependOnWhichServiceFinishedFirst() {
        val servicePage = listOf(pluto, pluto.copy(title = "Altro"), rakuten)
        val first = mixSources(servicePage, listOf(movie))
        assertEquals(first, mixSources(servicePage.takeLast(1) + servicePage.dropLast(1), listOf(movie)))
        assertEquals(listOf("Le mie liste", "Pluto TV", "Rakuten TV", "Pluto TV"), first.map { it.sources })
    }

    @Test fun progressSurvivesDeduplicationAndUpdatesLocally() {
        val titles = UnifiedTitles()
        val point = RakutenProgress.Entry("r1", 1500, 6000, 12)
        titles.add(VideoEntry.Card(online = rakuten, point = point))
        titles.add(VideoEntry.Card(personal = listOf(movie)))
        titles.updatePositions { it.copy(rows = listOf(movie.copy(position = 6100))) }
        assertEquals(0.25f, titles.values.single().progress, 0.0001f)
        assertEquals(6100L, titles.values.single().personal.single().resume)
    }

    @Test fun resumeShelfAndFullCollectionKeepTheProgressSourceWithoutChangingOtherCards() {
        val titles = UnifiedTitles()
        val key = titles.add(VideoEntry.Card(online = pluto))
        titles.add(VideoEntry.Card(personal = listOf(movie, movie.copy(source = "second", position = 12_500))))
        val preview = titles.rows(listOf(key), continuing = true).single()
        assertTrue(preview.continuing)
        assertEquals("second", preview.personal.single { it.resume > 0 }.source)
        assertEquals(pluto, preview.online)
        assertEquals(preview, titles.rows(continuing = true).single())
        assertFalse(titles.rows(listOf(key)).single().continuing)
        assertFalse(titles.values.single().continuing)
        val point = RakutenProgress.Entry("r1", 15_000, 60_000, 100)
        titles.add(VideoEntry.Card(online = rakuten, point = point))
        val refreshed = titles.rows(continuing = true).single()
        assertEquals(point, refreshed.point)
        assertEquals(setOf(OnlineSource.PLUTO, OnlineSource.RAKUTEN), refreshed.online?.sources)
        assertFalse(titles[key]!!.continuing)
    }
}
