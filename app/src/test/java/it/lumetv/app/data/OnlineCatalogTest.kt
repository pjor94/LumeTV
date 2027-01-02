package it.lumetv.app.data

import it.lumetv.core.ResolvedStream
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Test

class OnlineCatalogTest {
    private val movie = VodMediaType.MOVIE
    private val pluto = OnlineSource.PLUTO
    private val la7 = OnlineSource.LA7
    private val film = NativeTitle("clip-1", movie, "Una città", 1992, "Storia",
        "https://images.pluto.tv/cover.jpg", "https://images.pluto.tv/bg.jpg")

    private class Fake(
        val listing: suspend (VodMediaType?, String, Int) -> NativePage
    ) : NativeVod {
        override suspend fun browse(type: VodMediaType?, query: String, page: Int) = listing(type, query, page)
        override suspend fun seasons(seriesId: String) = listOf(NativeSeason("2", "Stagione 2"))
        override suspend fun episodes(seriesId: String, seasonId: String) =
            listOf(NativeEpisode("$seriesId~$seasonId~ep", "Puntata"))
        override suspend fun resolve(id: String): ResolvedStream = error("Browsing must not resolve a stream")
    }

    @Test fun onlyActiveServicesReceiveSearchWithFiltersAndPage() = runBlocking {
        var requests = 0
        val catalog = OnlineCatalog { source ->
            assertEquals(pluto, source)
            Fake { type, query, page ->
                requests++
                assertEquals(movie, type)
                assertEquals("Città", query)
                assertEquals(2, page)
                NativePage(listOf(film, film.copy(title = "Duplicate"), film.copy(type = VodMediaType.TV),
                    film.copy(id = "https://example.invalid/video?token=x"), film.copy(id = "other", title = " ")), true)
            }
        }
        val rows = catalog.search(setOf(pluto), movie, "  Città  ", 2)
        assertTrue(rows.more)
        assertTrue(rows.failed.isEmpty())
        val item = rows.items.single()
        assertEquals(mapOf(pluto to film.id), item.nativeIds)
        assertEquals(setOf(pluto), item.sources)
        assertEquals(film.poster, item.posterPath)
        assertEquals(film.backdrop, item.backdropPath)
        assertEquals(film.id, catalog.identify(item, pluto))
        assertEquals(1, requests)
    }

    @Test fun collectionsKeepNativeIdsAndSkipSourcesWithoutRecentAdditions() = runBlocking {
        val unsupported = Fake { _, _, _ -> error("Collections must not scan the full catalogue") }
        val supported = setOf(pluto, OnlineSource.RAKUTEN, OnlineSource.NEXO)
        val catalog = OnlineCatalog { source ->
            assertTrue(source in supported)
            object : NativeVod by unsupported {
                override suspend fun collection(collection: VodCollection, query: String, page: Int): NativePage {
                    assertEquals(VodCollection.RECENT, collection)
                    assertEquals("Città", query)
                    assertEquals(2, page)
                    return NativePage(listOf(film, film.copy(id = "https://invalid")), true)
                }
            }
        }
        val updates = mutableListOf<OnlinePage>()
        val sources = OnlineSource.entries.toSet()
        val result = catalog.collection(sources, VodCollection.RECENT, "  Città  ", 2) { updates += it }
        assertEquals(supported.size, updates.size)
        assertEquals(result, updates.last())
        assertEquals(supported.map { mapOf(it to film.id) }.toSet(), result.items.map { it.nativeIds }.toSet())
        assertEquals(supported.size, result.items.size)
        assertTrue(result.more)
        assertTrue(result.failed.isEmpty())
    }

    @Test fun oneServiceCanFailOrReturnSparsePagesWithoutLosingSuccesses() = runBlocking {
        val firstVisible = CompletableDeferred<Unit>()
        val catalog = OnlineCatalog { source ->
            Fake { _, query, _ ->
                assertEquals("", query)
                when (source) {
                    pluto -> NativePage(listOf(film))
                    la7 -> { firstVisible.await(); throw SourceException("service offline") }
                    OnlineSource.RAKUTEN -> { firstVisible.await(); NativePage(emptyList(), true) }
                    else -> error("Disabled source")
                }
            }
        }
        val snapshots = mutableListOf<OnlinePage>()
        val result = withTimeout(5_000) {
            catalog.page(setOf(pluto, la7, OnlineSource.RAKUTEN), null, 1) { update ->
                snapshots.add(update)
                if (update.items.isNotEmpty()) firstVisible.complete(Unit)
            }
        }
        assertEquals(film.id, snapshots.first().items.single().nativeIds[pluto])
        assertTrue(snapshots.first().failed.isEmpty())
        assertFalse(snapshots.first().more)
        assertEquals(setOf(la7), result.failed)
        assertEquals(snapshots.first().items, result.items)
        assertTrue(result.more)
    }

    @Test fun cancellationReachesEveryInFlightService() = runBlocking {
        val started = listOf(pluto, la7).associateWith { CompletableDeferred<Unit>() }
        val stopped = started.keys.associateWith { CompletableDeferred<Unit>() }
        val catalog = OnlineCatalog { source ->
            Fake { _, _, _ ->
                started.getValue(source).complete(Unit)
                try { awaitCancellation() } finally { stopped.getValue(source).complete(Unit) }
            }
        }
        val job = launch { catalog.page(started.keys, null, 1) { fail("Unexpected partial result") } }
        withTimeout(5_000) { started.values.forEach { it.await() } }
        job.cancelAndJoin()
        assertTrue(stopped.values.all { it.isCompleted })
    }

    @Test fun seasonsAndEpisodesStayWithTheSelectedService() = runBlocking {
        val catalog = OnlineCatalog { source ->
            assertEquals(pluto, source)
            Fake { _, _, _ -> error("Series navigation does not search") }
        }
        val season = catalog.seasons(pluto, "serie").single()
        assertEquals("serie~2~ep", catalog.episodes(pluto, "serie", season.id).single().id)
    }

    @Test fun legacyBookmarksRequireAnUnambiguousExactOffer() = runBlocking {
        val old = OnlineTitle(22, movie, "Una Città", 1992, "", "", "", setOf(pluto))
        var titles = listOf(film.copy(year = 1995), film.copy(title = "Una città diversa"))
        val catalog = OnlineCatalog { Fake { _, _, _ -> NativePage(titles) } }
        assertTrue(runCatching { catalog.identify(old, pluto) }.exceptionOrNull() is SourceException)
        titles = titles + film
        assertEquals("clip-1", catalog.identify(old, pluto))
        titles = titles + film.copy(id = "remake")
        assertTrue(runCatching { catalog.identify(old, pluto) }.exceptionOrNull() is SourceException)
    }

    @Test fun onlineMediaAndLicencesRequireAnHttpsOrigin() {
        assertTrue(safeVodUrl("https://media.example/stream.mpd?signature=temporary".toHttpUrl()))
        for (invalid in listOf("http://media.example/video", "https://127.0.0.1/a", "https://[::1]/a",
            "https://user:pass@media.example/license", "https://tv.local/video", "https://media.example:8443/video")) {
            assertFalse(invalid, safeVodUrl(invalid.toHttpUrl()))
        }
    }

    @Test fun invalidRequestsAreRejectedBeforeAnyServiceAccess() = runBlocking {
        val catalog = OnlineCatalog { error("Unexpected service request") }
        assertEquals(OnlinePage(emptyList(), false, emptySet()), catalog.page(emptySet(), null, 1))
        assertTrue(runCatching { catalog.page(setOf(pluto), null, 0) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(validVodId("serie~1~ep-44"))
        for (invalid in listOf("", "../episode", "https://invalid", "id?jwt=x", "id\nheader", "x".repeat(513))) {
            assertFalse(invalid, validVodId(invalid))
        }
    }
}
