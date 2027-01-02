package it.lumetv.app.ui

import it.lumetv.app.data.*
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VideoHighlightsIndexTest {
    private val context = RuntimeEnvironment.getApplication()
    private val store = OnlineIndexStore(context) { 123L }
    private val library = PersonalPlaylistRepository(context)
    private val index = OnlineIndex(context, OnlineSettings.get(context), store, provider = { error("Offline") })
    private val catalog = OnlineCatalog(index) { error("Offline") }
    private val source = OnlineSource.PLUTO
    private val movie = NativeTitle("film", VodMediaType.MOVIE, "Film", 2021)

    @After fun close() {
        library.videoMetadata.close()
        store.close()
    }

    private suspend fun select(client: OnlineCatalog = catalog, personal: Boolean = false) =
        videoHighlights(client, library, setOf(source, OnlineSource.RAI), personal, "profilo", 13L,
            emptyList(), emptyList(), emptyMap(), emptySet())

    @Test fun onlyAvailableRequestedServicesAndUnexpiredEditionsFromTheLocalIndex() = runBlocking {
        assertTrue(store.publish(source, null, listOf(movie, movie.copy(id = "old", title = "Scaduto", expiresAt = 123)), true))
        assertTrue(store.publish(OnlineSource.RAI, null, listOf(movie.copy(title = "Disattivato")), true))
        assertTrue(store.publish(OnlineSource.NEXO, null, listOf(movie.copy(title = "Non richiesto")), true))
        val selected = select().single()
        assertEquals(movie.title, selected.name)
        assertEquals(mapOf(source to movie.id), selected.online?.nativeIds)
        assertTrue(select(OnlineCatalog { error("Offline") }).isEmpty())
    }

    @Test fun largeSamplesAreBoundedAndReachTheWholeIndexOverSuccessiveDays() {
        val movies = List(451) { movie.copy(id = "id-$it", title = "Film $it") }
        assertTrue(store.publish(source, null, movies, true))
        val samples = (-1L..1L).map { day -> store.highlightCandidates(source, day) {} }
        assertTrue(samples.all { it.size in 1..192 })
        assertEquals(movies.map { it.id }.toSet(), samples.flatten().map { it.id }.toSet())
    }

    @Test fun episodesCountAsOneSeriesAndTheThresholdCombinesLists() = runBlocking {
        val text = buildString {
            appendLine("#EXTM3U")
            for (i in 1..498) {
                appendLine("#EXTINF:3000 type=\"movie\" year=\"2020\",Locale $i")
                appendLine("https://example.org/$i.mp4")
            }
            for (i in 1..6) {
                appendLine("#EXTINF:2100 type=\"series\",Serie S01E0$i")
                appendLine("https://example.org/episodio-$i.mp4")
            }
        }
        library.prepareFile(text.toByteArray()).use { library.save("Cinema", it) }
        assertEquals(1, select(personal = true).size)
        val second = "#EXTM3U\n#EXTINF:3000 type=\"movie\",Altro\nhttps://example.org/altro.mp4\n"
        library.prepareFile(second.toByteArray()).use { library.save("Altri film", it) }
        assertEquals(2, select(personal = true).map { it.personal.single().source }.distinct().size)
        assertTrue(select(personal = false).isEmpty())
    }
}
