package it.lumetv.app.ui

import android.content.Context
import it.lumetv.app.data.*
import it.lumetv.core.VodLookupQuery
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleCandidate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VideoDiscoveryCatalogTest {
    private val movie = VodMediaType.MOVIE
    private val person = TmdbPerson(87, "Anna Rossi", "Regia")
    private val current = TmdbMetadata(1, movie, "Il ritorno", 2024, "", genres = listOf("Commedia"),
        collectionId = 30, relatedIds = listOf(2, 4, 3, 5), people = listOf(person))

    private fun title(id: Int, type: VodMediaType = movie, source: OnlineSource = OnlineSource.PLUTO) =
        OnlineTitle(0, type, "Titolo $id", 2024, "", "", "", setOf(source), mapOf(source to "film-$id"))

    @Test fun collectionsRelatedAndGenresAreOrderedAndDoNotRepeatTheCurrentWork() {
        val known = listOf(
            DiscoveredTitle(title(1), 1, current),
            DiscoveredTitle(title(2), 2, current.copy(id = 2, year = 2022)),
            DiscoveredTitle(title(3), 3, current.copy(id = 3, collectionId = null)),
            DiscoveredTitle(title(4), 4, null),
            DiscoveredTitle(title(5, VodMediaType.TV), 5, current.copy(type = VodMediaType.TV, id = 5)),
            DiscoveredTitle(title(6), 6, current.copy(id = 6, year = 2018)),
            DiscoveredTitle(title(7), 7, current.copy(id = 7, collectionId = null))
        )
        val rows = VideoDiscoveryCatalog(current, known).suggestions()
        assertEquals(listOf(listOf(6, 2), listOf(4, 3), listOf(7)), rows.map { it.second.map { title -> title.id } })
        assertTrue(VideoDiscoveryCatalog(current, emptyList()).suggestions().isEmpty())
    }

    @Test fun filmographyMatchesPersonIdsAcrossFilmAndSeriesAndSkipsNamesakes() {
        val known = listOf(
            DiscoveredTitle(title(1), 1, current),
            DiscoveredTitle(title(1, VodMediaType.TV), 1, current.copy(type = VodMediaType.TV)),
            DiscoveredTitle(title(2), 2, current.copy(id = 2, people = listOf(person.copy(role = "Cast")))),
            DiscoveredTitle(title(3), 3, current.copy(id = 3, people = listOf(person.copy(id = 88))))
        )
        val index = VideoDiscoveryCatalog(current, known)
        assertEquals(listOf(VodMediaType.TV to 1, movie to 2), index.withPerson(person).map { it.identity })
        assertTrue(index.withPerson(person.copy(id = null)).isEmpty())
    }

    @Test fun serviceRowsUseOnlyConfirmedCachedAssociationsAndRetainBothPlaybackReferences() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val api = object : TmdbService {
            override val configured = true
            override suspend fun search(query: VodLookupQuery): List<VodTitleCandidate> = error("Unexpected TMDB search")
            override suspend fun details(type: VodMediaType, id: Int): TmdbMetadata = error("Unexpected TMDB details")
        }
        val metadata = VideoMetadataRepository(context, PersonalPlaylistRepository(context), api)
        try {
            val pluto = title(2)
            val rakuten = title(22, source = OnlineSource.RAKUTEN)
            val la7 = title(3, source = OnlineSource.LA7)
            val excluded = title(4)
            val unknown = title(5)
            val known = listOf(pluto, rakuten, la7, excluded, unknown)
            for (row in listOf(pluto, rakuten)) metadata.choose(row, VodTitleCandidate(2, movie, "Titolo 2"))
            metadata.choose(la7, VodTitleCandidate(3, movie, "Titolo 3"))
            metadata.choose(excluded, null)
            val index = VideoDiscoveryCatalog.load(current, known, metadata) { OnlineSource.LA7 !in it.sources }
            val result = index.suggestions().single().second.single()
            assertEquals(2, result.id)
            assertEquals(pluto.nativeIds + rakuten.nativeIds, result.title.nativeIds)
            assertTrue(result.title.validEntry())
        } finally { metadata.close() }
    }
}
