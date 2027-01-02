package it.lumetv.app.ui

import android.content.Context
import it.lumetv.app.data.OnlineSource
import it.lumetv.app.data.OnlineTitle
import it.lumetv.app.data.PersonalPlaylistRepository
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleCandidate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OnlineLibraryCopyTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var repository: PersonalPlaylistRepository
    private val film = OnlineTitle(42, VodMediaType.MOVIE, "Orizzonte", 2023, "", "", "", setOf(OnlineSource.PLUTO))

    @Before fun setup() {
        app.getSharedPreferences("lume", 0).edit().clear().commit()
        app.deleteDatabase("video-metadata.sqlite")
        File(app.filesDir, "personal-playlists").deleteRecursively()
        repository = PersonalPlaylistRepository(app)
    }

    @After fun close() { repository.videoMetadata.close() }

    private suspend fun importVideos(vararg entries: String): String {
        val input = buildString {
            appendLine("#EXTM3U")
            entries.forEachIndexed { index, entry ->
                appendLine("#EXTINF:-1 $entry")
                appendLine("https://example.org/$index.mp4")
            }
        }
        return repository.prepareFile(input.toByteArray()).use { repository.save("Prova", it) }
    }

    @Test fun matchingIdTakesPriorityAndFilmAndSeriesIdsAreSeparate() = runBlocking {
        val source = importVideos(
            """type="movie" year="2023",Orizzonte""",
            """type="movie" tmdb-id="42",Titolo originale""",
            """type="series" tmdb-id="42",Orbita S01E01"""
        )
        val local = requireNotNull(repository.libraryCopy(film))
        assertTrue(local.matchedById)
        assertEquals("Titolo originale", local.video.displayTitle)
        val series = requireNotNull(repository.libraryCopy(film.copy(type = VodMediaType.TV)))
        assertTrue(series.video.isSeries)
        assertEquals("Orbita", series.video.displayTitle)
        repository.setEnabled(source, false)
        assertNull(repository.libraryCopy(film))
    }

    @Test fun onlyExactTitleAndYearCanSuggestAnUnconfirmedCopy() = runBlocking {
        importVideos("""type="movie" year="2023",Orizzonte (2023)""")
        val local = requireNotNull(repository.libraryCopy(film))
        assertFalse(local.matchedById)
        assertNull(repository.libraryCopy(film.copy(title = "Orizzon")))
        assertNull(repository.libraryCopy(film.copy(year = 2022)))
        assertNull(repository.libraryCopy(film.copy(year = null)))
        assertNull(repository.libraryCopy(film.copy(type = VodMediaType.TV)))
        app.getSharedPreferences("lume", 0).edit()
            .putStringSet("vod14.hiddenTitles", setOf(local.video.key)).commit()
        assertNull(repository.libraryCopy(film))
    }

    @Test fun explicitOrManuallyCorrectedIdsAndExclusionsBlockNamesakes() = runBlocking {
        importVideos(
            """type="movie" year="2023" tmdb-id="77",Orizzonte""",
            """type="movie" year="2023",Orizzonte (2023)"""
        )
        val local = requireNotNull(repository.libraryCopy(film))
        assertEquals("Orizzonte (2023)", local.video.title)
        val input = requireNotNull(repository.videoLookup(local.video))
        val metadata = repository.videoMetadata
        metadata.choose(input, VodTitleCandidate(78, VodMediaType.MOVIE, film.title, year = film.year))
        assertNull(repository.libraryCopy(film))
        assertTrue(requireNotNull(repository.libraryCopy(film.copy(id = 78))).matchedById)
        metadata.choose(input, null)
        assertNull(repository.libraryCopy(film))
    }
}
