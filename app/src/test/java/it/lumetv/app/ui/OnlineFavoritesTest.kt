package it.lumetv.app.ui

import android.content.Context
import it.lumetv.app.data.OnlineSettings
import it.lumetv.app.data.OnlineFavorites
import it.lumetv.app.data.OnlineSource
import it.lumetv.app.data.OnlineTitle
import it.lumetv.app.data.VideoProfiles
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OnlineFavoritesTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val pluto = OnlineSource.PLUTO
    private val la7 = OnlineSource.LA7
    private val movie = OnlineTitle(0, VodMediaType.MOVIE, "Cinema", 2019, "Trama",
        "https://images.pluto.tv/art.jpg", "", setOf(pluto), mapOf(pluto to "movie-12"))
    private val series = OnlineTitle(0, VodMediaType.TV, "Serie", null, "", "", "",
        setOf(la7), mapOf(la7 to "program~serie"))

    @Test fun savesAreScopedToProfileAndFilteredByAvailableSources() = runBlocking {
        val settings = OnlineSettings.get(app)
        val profiles = VideoProfiles.get(app)
        assertTrue(OnlineFavorites.toggle(app, movie))
        assertTrue(OnlineFavorites.toggle(app, series))
        assertEquals(listOf(series, movie), OnlineFavorites.list(app))
        assertFalse(OnlineFavorites.toggle(app, series))
        assertFalse(OnlineFavorites.contains(app, series))
        settings.setEnabled(pluto, false)
        assertTrue(OnlineFavorites.list(app).isEmpty())
        assertFalse(OnlineFavorites.toggle(app, movie))
        settings.setEnabled(pluto, true)
        assertTrue(OnlineFavorites.contains(app, movie))
        assertTrue(profiles.select(profiles.save("Adulto", false).id))
        assertTrue(OnlineFavorites.list(app).isEmpty())
        profiles.setPin("7481")
        assertTrue(profiles.select(profiles.save("Bambini", true).id))
        assertFalse(OnlineFavorites.toggle(app, movie))
        assertTrue(OnlineFavorites.list(app).isEmpty())
        assertTrue(profiles.select(VideoProfiles.DEFAULT, "7481"))
        assertEquals(movie, OnlineFavorites.list(app).single())
    }

    @Test fun episodesAreReachedThroughTheStableSeriesReference() {
        val other = series.copy(title = "Altro", nativeIds = mapOf(la7 to "program~altro"))
        assertTrue(OnlineFavorites.toggle(app, series))
        assertTrue(OnlineFavorites.toggle(app, other))
        assertEquals(listOf(other, series), OnlineFavorites.list(app))
        assertEquals("program~serie", OnlineFavorites.list(app).last().nativeIds[la7])
        OnlineSettings.get(app).setEnabled(la7, false)
        assertTrue(OnlineFavorites.list(app).isEmpty())
    }

    @Test fun sameYearEditionsDoNotOverwriteOrRemoveEachOther() {
        val other = movie.copy(nativeIds = mapOf(pluto to "movie-34"))
        assertEquals(movie.key, other.key)
        assertTrue(OnlineFavorites.toggle(app, movie))
        assertFalse(OnlineFavorites.contains(app, other))
        assertTrue(OnlineFavorites.toggle(app, other))
        assertTrue(OnlineFavorites.contains(app, movie))
        assertTrue(OnlineFavorites.contains(app, other))
        assertEquals(listOf(other, movie), OnlineFavorites.list(app))
        assertFalse(OnlineFavorites.toggle(app, movie))
        assertFalse(OnlineFavorites.contains(app, movie))
        assertEquals(listOf(other), OnlineFavorites.list(app))
        assertFalse(OnlineFavorites.toggle(app, other))
        assertTrue(OnlineFavorites.list(app).isEmpty())
    }

    @Test fun filteredMergedEditionUsesTheSharedServiceId() {
        val merged = movie.copy(sources = setOf(pluto, la7), nativeIds = movie.nativeIds + (la7 to "72"))
        val other = movie.copy(nativeIds = mapOf(pluto to "movie-34"))
        assertTrue(OnlineFavorites.toggle(app, merged))
        assertTrue(OnlineFavorites.toggle(app, other))
        val settings = OnlineSettings.get(app)
        settings.setEnabled(pluto, false)
        val filtered = OnlineFavorites.list(app).single()
        assertEquals(mapOf(la7 to "72"), filtered.nativeIds)
        assertTrue(OnlineFavorites.contains(app, filtered))
        assertFalse(OnlineFavorites.toggle(app, filtered))
        assertFalse(OnlineFavorites.contains(app, filtered))
        settings.setEnabled(pluto, true)
        assertEquals(listOf(other), OnlineFavorites.list(app))
    }

    @Test fun aMergedCardCanRemoveFavoritesSavedThroughSeparateServiceFilters() {
        val other = movie.copy(sources = setOf(la7), nativeIds = mapOf(la7 to "72"))
        val merged = movie.copy(sources = setOf(pluto, la7), nativeIds = movie.nativeIds + other.nativeIds)
        assertTrue(OnlineFavorites.toggle(app, movie))
        assertFalse(OnlineFavorites.contains(app, other))
        assertTrue(OnlineFavorites.toggle(app, other))
        assertTrue(OnlineFavorites.contains(app, merged))
        assertFalse(OnlineFavorites.toggle(app, merged))
        assertTrue(OnlineFavorites.list(app).isEmpty())
    }

    @Test fun existingTmdbFavoritesRetainTheirOwnIdsAndOrder() {
        val original = movie.copy(id = 123, nativeIds = emptyMap(), description = "", posterPath = "")
        val second = original.copy(id = 456)
        val prefs = VideoProfiles.get(app).prefs
        prefs.edit().putString("online.saved." + original.key,
            """{"id":123,"type":"MOVIE","title":"Cinema","year":2019,"sources":["PLUTO"],"order":1}""")
            .putLong("online.saveSequence", 1L).apply()
        assertTrue(OnlineFavorites.contains(app, original))
        assertTrue(OnlineFavorites.toggle(app, second))
        assertEquals(listOf(second, original), OnlineFavorites.list(app))
        assertFalse(OnlineFavorites.toggle(app, original))
        assertEquals(listOf(second), OnlineFavorites.list(app))
    }

    @Test fun aMergedCardKeepsOnlyEnabledServiceReferencesWithoutLosingItsIdentity() {
        val settings = OnlineSettings.get(app)
        val merged = movie.copy(sources = setOf(pluto, la7), nativeIds = movie.nativeIds + (la7 to "72"))
        assertTrue(OnlineFavorites.toggle(app, merged))
        settings.setEnabled(pluto, false)
        val available = OnlineFavorites.list(app).single()
        assertEquals(merged.key, available.key)
        assertEquals(setOf(la7), available.sources)
        assertEquals(mapOf(la7 to "72"), available.nativeIds)
        settings.setEnabled(pluto, true)
        assertEquals(merged, OnlineFavorites.list(app).single())
    }

    @Test fun favoritesRejectUnsafeOrMissingIdsAndStripArtworkQueries() {
        for (invalid in listOf("https://invalid.example/film", "movie?session=secret", "../video", "")) {
            assertFalse(OnlineFavorites.toggle(app, movie.copy(nativeIds = mapOf(pluto to invalid))))
        }
        assertFalse(OnlineFavorites.toggle(app, movie.copy(nativeIds = mapOf(la7 to "72"))))
        assertFalse(OnlineFavorites.toggle(app, movie.copy(nativeIds = emptyMap())))
        assertTrue(OnlineFavorites.toggle(app, movie.copy(posterPath = movie.posterPath + "?session=secret",
            backdropPath = "https://images.pluto.tv/b.jpg?token=secret")))
        val restored = OnlineFavorites.list(app).single()
        assertEquals(movie.nativeIds, restored.nativeIds)
        assertEquals(movie.posterPath, restored.posterPath)
        assertEquals("https://images.pluto.tv/b.jpg", restored.backdropPath)
        val stored = VideoProfiles.get(app).prefs.all.filterKeys { it.startsWith("online.saved.") }
        assertFalse("secret" in stored.toString())
    }
}
