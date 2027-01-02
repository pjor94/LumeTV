package it.lumetv.app.ui

import it.lumetv.app.data.*
import it.lumetv.app.ui.VideoEntry.Card
import it.lumetv.core.VodKind
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class VideoHighlightsTest {
    private val sources = OnlineSource.entries
    private fun movie(name: String, source: OnlineSource = OnlineSource.PLUTO) =
        OnlineTitle(0, VodMediaType.MOVIE, name, 2020, "", "", "", setOf(source), mapOf(source to name))

    private fun local(name: String, list: String = "Uno") =
        VideoItem(name, list, name, VodKind.MOVIE, year = 2020)

    private fun choose(
        online: List<OnlineTitle>, personal: List<VideoItem> = emptyList(), total: Int = personal.size,
        profile: String = "profilo", day: Long = 123L, signals: List<Card> = emptyList(),
        recent: List<Card> = emptyList(), cached: Map<OnlineTitle, TmdbMetadata> = emptyMap(),
        previous: Set<String> = emptySet(), check: () -> Unit = {}
    ) = chooseVideoHighlights(online, personal, total, profile, day, signals, recent, cached, previous, check)

    @Test fun personalQuotaUsesTheCombinedNumberOfGroupedTitles() {
        val totals = listOf(0, 1, 499, 500, 1999, 2000, 4999, 5000, 100000)
        assertEquals(listOf(0, 1, 1, 2, 2, 3, 3, 4, 4), totals.map(::personalHighlightCount))
    }

    @Test fun everyServiceAndFourListsShareTheCarouselEvenlyAndDeterministically() {
        val movies = sources.mapIndexed { i, source -> movie("Film $i", source) }
        val library = List(12) { local("Locale $it", "Lista ${it % 4}") }
        val result = choose(movies, library, 5000)
        assertEquals(sources.size + 4, result.size)
        assertEquals(sources.toSet(), result.mapNotNull { it.online?.sources?.single() }.toSet())
        assertEquals(4, result.flatMap { it.personal }.map { it.source }.distinct().size)
        val positions = result.indices.filter { result[it].personal.isNotEmpty() }
        assertTrue(positions.zipWithNext().all { (a, b) -> b - a == 3 })
        assertEquals(result, choose(movies.reversed(), library.reversed(), 5000))
        assertTrue((1L..8L).map { choose(movies, library, 5000, day = it) }.distinct().size > 1)
        assertTrue((1..8).map { choose(movies, library, 5000, profile = "p$it") }.distinct().size > 1)
    }

    @Test fun diversityAcrossServicesIncludesMoviesSeriesAndDocumentaries() {
        val options = sources.take(3).flatMap {
            listOf(movie("Film $it", it), movie("Serie $it", it).copy(type = VodMediaType.TV),
                movie("Doc $it", it).copy(genres = listOf("Documentario")))
        }
        assertEquals(setOf("Film", "Serie", "Doc"), choose(options).map { it.name.substringBefore(' ') }.toSet())
    }

    @Test fun sameFilmAcrossServicesAndPersonalListsOnlyAppearsOnceWithOnePlayableSource() {
        val one = movie("Una città")
        val two = movie("Una città", OnlineSource.NEXO)
        val different = movie("Orizzonte", OnlineSource.NEXO)
        val result = choose(listOf(one, two, different), listOf(local("Una città"), local("Altro")), 5000)
        assertEquals(setOf("Una città", "Orizzonte", "Altro"), result.map { it.name }.toSet())
        assertEquals(3, result.size)
        assertEquals(one, result.single { it.name == one.title }.online)
        assertEquals(different, result.single { it.name == different.title }.online)
        assertTrue(choose(listOf(one.copy(nativeIds = emptyMap()), one.copy(sources = sources.toSet()))).isEmpty())
    }

    @Test fun aServiceWithAlternativesLeavesTheOnlyPersonalTitleForThePlaylist() {
        val shared = movie("Unico")
        val alternative = movie("Alternativa")
        val result = choose(listOf(shared, alternative), listOf(local("Unico")),
            previous = setOf(Card(alternative).key))
        assertEquals(alternative, result.single { it.online != null }.online)
        assertEquals("Unico", result.single { it.online == null }.name)
        assertEquals(1, choose(listOf(shared), listOf(local("Unico")), 5000).size)
    }

    @Test fun cachedArtworkAndPlotRatingsRecentAndAffinityRaiseARankWithoutAnotherLookup() {
        val plain = movie("Primo")
        val rich = movie("Secondo")
        val extra = TmdbMetadata(1, rich.type, rich.title, rich.year, "Trama", genres = listOf("Satira"),
            posterPath = "poster", backdropPath = "backdrop", rating = 9.0, votes = 234)
        val liked = Card(movie("Preferito").copy(genres = listOf("satira")))
        val merged = rich.copy(sources = sources.toSet())
        val result = choose(listOf(plain, rich), signals = listOf(liked), recent = listOf(Card(merged)),
            cached = mapOf(merged to extra))
        assertEquals(rich, result.single().online)
    }

    @Test fun preferFreshTitlesToWatchedInProgressAndYesterdaysSelections() {
        val yesterday = movie("Ieri")
        val seen = movie("Già visto")
        val fresh = movie("Inedito")
        val personal = listOf(local("Già concluso").copy(completed = true),
            local("Riprendi").copy(position = 10_000), local("Nuovo"))
        val result = choose(listOf(yesterday, seen, fresh), personal, signals = listOf(Card(seen)),
            previous = setOf(Card(yesterday).key))
        assertEquals(setOf("Inedito", "Nuovo"), result.map { it.name }.toSet())
    }

    @Test(expected = CancellationException::class)
    fun cancellationInterruptsRanking() {
        choose(listOf(movie("Film"))) { throw CancellationException() }
    }

    @Test fun expandedSourceSelectionUsesDistinctProposalsAndOnlyAvailableSlots() {
        fun expanded(services: List<OnlineTitle>, personal: List<VideoItem>, total: Int) =
            chooseVideoHighlights(services, personal, total, "profile", 22, emptyList(), emptyList(),
                emptyMap(), emptySet(), expand = true)
        val library = List(16) { local("Titolo $it", "Lista ${it % 4}") }
        val movies = List(20) { movie("Film $it") }
        val other = List(20) { movie("Secondo $it", OnlineSource.WEDOTV) }
        assertEquals(6, expanded(movies, emptyList(), 0).size)
        val two = expanded(movies + other, emptyList(), 0)
        assertEquals(8, two.size)
        assertEquals(8, two.map { it.name }.toSet().size)
        assertTrue(two.zipWithNext().all { (a, b) -> a.online?.sources != b.online?.sources })
        val quotas = listOf(1, 499, 500, 1999, 2000, 4999, 5000)
        assertEquals(listOf(1, 6, 8, 8, 9, 9, 10), quotas.map { expanded(emptyList(), library.take(it), it).size })
        val distinct = expanded(emptyList(), library + library, 5000)
        assertEquals(10, distinct.map { it.name }.toSet().size)
        assertEquals(4, distinct.flatMap { it.personal }.map { it.source }.toSet().size)
        assertTrue(expanded(emptyList(), emptyList(), 0).isEmpty())
    }
}
