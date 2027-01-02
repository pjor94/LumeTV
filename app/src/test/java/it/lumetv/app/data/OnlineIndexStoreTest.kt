package it.lumetv.app.data

import android.content.Context
import it.lumetv.core.VodLookupQuery
import it.lumetv.core.VodMediaType
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OnlineIndexStoreTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private var time = 2_000L
    private val store by lazy { OnlineIndexStore(app) { time } }
    private val pluto = OnlineSource.PLUTO
    private val nexo = OnlineSource.NEXO
    private val rakuten = OnlineSource.RAKUTEN
    private val movie = VodMediaType.MOVIE
    private val tv = VodMediaType.TV
    private val film = NativeTitle("film", movie, "Una città", 2021, "Trama", genres = listOf("Commedia"))

    @After fun close() { store.close() }

    @Test fun allSourcesPersistInServiceOrderAndSearchOutsideFirstBlockBeforeOpeningTheGrid() {
        val titles = (1..49).map { film.copy(id = "film-$it", title = "Una città $it") }
        val series = film.copy(type = tv, id = "film-1", title = "Serie")
        for (source in OnlineSource.entries) {
            assertNull(store.page(source, null, "", 1))
            assertTrue(store.publish(source, null, titles + titles.first() + series, true))
        }
        store.close()
        assertTrue(File(app.noBackupFilesDir, OnlineIndexStore.FILE_NAME).isFile)
        OnlineIndexStore(app) { time }.use { reader ->
            for (source in OnlineSource.entries) {
                assertEquals(OnlineIndexStamp(time, 50), reader.stamp(source))
                assertEquals(titles.last(), reader.page(source, movie, "49 CITTA", 1)!!.items.single())
                val first = reader.page(source, null, "", 1)!!
                assertEquals(titles.take(24), first.items)
                assertTrue(first.more)
                assertEquals(titles.drop(24).take(24), reader.page(source, null, "", 2)!!.items)
                val last = reader.page(source, null, "", 3)!!
                assertEquals(listOf(titles.last(), series), last.items)
                assertFalse(last.more)
                assertEquals(series, reader.page(source, tv, "", 1)!!.items.single())
                assertTrue(reader.page(source, movie, "", 4)!!.items.isEmpty())
            }
        }
    }

    @Test fun failedOrCancelledRefreshCannotRetireGoodDataAndSuccessfulReplacementsAreScoped() {
        val recent = VodCollection.RECENT
        val updated = film.copy(id = "new", title = "Nuovo")
        assertFalse(store.publish(pluto, null, listOf(film), false))
        assertNull(store.stamp(pluto))
        assertTrue(store.publish(pluto, null, listOf(film), true))
        assertTrue(store.publish(pluto, recent, listOf(film), true))
        assertTrue(store.publish(nexo, null, listOf(film), true))
        assertNull(store.page(pluto, null, "", 1, VodCollection.DOCUMENTARIES))
        time++
        assertFalse(store.publish(pluto, null, emptyList(), true))
        assertFalse(store.publish(pluto, null, listOf(updated), false))
        // Invalidate the visit just after writing the new stamp. Both stamp and rows roll back.
        assertFalse(store.publish(pluto, null, listOf(updated), true) { store.stamp(pluto)?.updated != time })
        assertEquals(OnlineIndexStamp(time - 1, 1), store.stamp(pluto))
        assertEquals(film, store.page(pluto, null, "", 1)!!.items.single())
        assertTrue(store.publish(pluto, null, listOf(updated), true))
        assertEquals(updated, store.page(pluto, null, "", 1)!!.items.single())
        assertEquals(film, store.page(pluto, null, "", 1, recent)!!.items.single())
        assertTrue(store.publish(pluto, recent, emptyList(), true))
        assertTrue(store.page(pluto, null, "", 1, recent)!!.items.isEmpty())
        store.clear(pluto)
        assertNull(store.stamp(pluto))
        assertNull(store.stamp(pluto, recent))
        assertEquals(film, store.page(nexo, null, "", 1)!!.items.single())
        store.clear()
        assertNull(store.stamp(nexo))
    }

    @Test fun partialScanAddsNewEditionsWithoutChangingTheOrderContentOrTimestampOfTheLastGoodSnapshot() {
        val second = film.copy(id = "2", title = "Due")
        val third = film.copy(id = "3", title = "Tre")
        val series = film.copy(type = tv)
        val recent = VodCollection.RECENT
        val complete = listOf(second, film)
        val firstUpdate = time
        assertTrue(store.publish(pluto, null, complete, true))
        time++
        assertTrue(store.supplement(pluto, null, listOf(third, film.copy(title = "Changed"), third, series)))
        assertEquals(OnlineIndexStamp(firstUpdate, 4), store.stamp(pluto))
        assertEquals(complete + third + series, store.page(pluto, null, "", 1)!!.items)
        assertFalse(store.supplement(pluto, null, listOf(third, second)))
        assertTrue(store.supplement(pluto, recent, listOf(third)))
        assertEquals(OnlineIndexStamp(0, 1), store.stamp(pluto, recent))
        assertFalse(store.supplement(pluto, recent, listOf(film)) { store.stamp(pluto, recent)?.count == 1 })
        assertNull(store.stamp(rakuten))
        assertTrue(store.supplement(rakuten, null, listOf(film)))
        store.close()
        OnlineIndexStore(app) { time }.use { reader ->
            assertEquals(OnlineIndexStamp(0, 1), reader.stamp(rakuten))
            assertEquals(film, reader.page(rakuten, null, "", 1)!!.items.single())
            assertEquals(third, reader.page(pluto, null, "", 1, recent)!!.items.single())
            assertEquals(complete + third + series, reader.page(pluto, null, "", 1)!!.items)
            assertTrue(reader.publish(pluto, null, listOf(third), true))
            assertEquals(OnlineIndexStamp(time, 1), reader.stamp(pluto))
            assertEquals(third, reader.page(pluto, null, "", 1)!!.items.single())
        }
    }

    @Test fun genresAreMergedForRepeatIdsAndFilteredByExactLabelAndSource() {
        val other = film.copy(id = "second", genres = listOf("Commedia romantica"))
        assertTrue(store.publish(pluto, null, listOf(film, other, film.copy(genres = listOf("commedia", "Thriller"))), true))
        assertTrue(store.publish(nexo, null, listOf(film.copy(genres = listOf("Dramma"))), true))
        assertTrue(store.publish(pluto, VodCollection.RECENT, listOf(film.copy(genres = listOf("Extra"))), true))
        assertEquals(listOf("Commedia", "Commedia romantica", "Thriller"), store.genres(setOf(pluto)))
        assertEquals(listOf("Dramma"), store.genres(setOf(nexo)))
        assertTrue(store.genres(emptySet()).isEmpty())
        val result = store.page(pluto, movie, "citta", 1, genre = "COMMEDIA")!!.items.single()
        assertEquals(listOf("Commedia", "Thriller"), result.genres)
        assertTrue(store.page(pluto, movie, "", 1, genre = "Romantica")!!.items.isEmpty())
        assertTrue(store.page(pluto, tv, "", 1, genre = "Thriller")!!.items.isEmpty())
    }

    @Test fun onlyExactDatedUnambiguousOffersFromSelectedServicesAreJoined() {
        val sources = setOf(pluto, rakuten, nexo)
        val duplicate = film.copy(id = "edition")
        assertTrue(store.publish(pluto, null, listOf(film, duplicate), true))
        val version = film.copy(id = "show", type = tv)
        assertTrue(store.publish(nexo, null, listOf(film.copy(year = null), version, film.copy(id = "no-accent", title = "Una citta")), true))
        assertTrue(store.publish(rakuten, null, listOf(film.copy(id = "r", title = "UNA  CITTÀ")), true))
        assertTrue(store.publish(nexo, VodCollection.RECENT, listOf(film), true))
        assertEquals(mapOf(rakuten to "r"), store.alternatives(sources, movie, "  Una città", 2021))
        assertTrue(store.alternatives(sources - rakuten, movie, film.title, 2021).isEmpty())
        assertTrue(store.alternatives(sources, movie, film.title, 2020).isEmpty())
        val batch = store.alternatives(sources, listOf(film, version))
        assertEquals(mapOf(rakuten to "r"), batch[film])
        assertEquals(mapOf(nexo to "show"), batch[version])
    }

    @Test fun expiryAppliesToBrowsingSearchGenresDiscoveryAndMatchingEvenOffline() {
        val active = setOf(nexo)
        val item = film.copy(expiresAt = time + 1)
        assertTrue(store.publish(nexo, null, listOf(item), true))
        assertEquals(1, store.references(active).size)
        assertEquals(item, store.page(nexo, null, "", 1)!!.items.single())
        val fingerprint = VodLookupQuery(film.title, movie, film.year).fingerprint
        val keys = (1..520).mapTo(linkedSetOf()) { "other-$it" }
        assertTrue(store.references(active, keys).isEmpty())
        val matched = store.references(active, keys + fingerprint).single()
        assertEquals(film.id, matched.nativeIds[nexo])
        assertTrue(matched.description.isEmpty())
        time++
        assertTrue(store.page(nexo, null, "citta", 1)!!.items.isEmpty())
        assertTrue(store.genres(active).isEmpty())
        assertTrue(store.references(active, keys + fingerprint).isEmpty())
        assertTrue(store.alternatives(active, movie, film.title, 2021).isEmpty())
    }

    @Test fun publicMetadataOnlyNoQueryFragmentsUntrustedHostsOrPlaybackReferencesOnDisk() {
        val public = "https://images.pluto.tv/cover.jpg"
        val rows = listOf(
            film.copy(poster = "$public?token=private#secret", backdrop = "https://evil.pluto.tv.invalid/example"),
            film.copy(id = "b", poster = "https://user:private@images.pluto.tv/p.jpg", backdrop = "https://vod.pluto.tv/secret.m3u8"),
            film.copy(id = "c", description = "https://example.invalid/path?token=private",
                genres = listOf("https://example.invalid/secret"), poster = "http://images.pluto.tv/secret.jpg"),
            film.copy(id = "https://example.invalid/media?token=private")
        )
        assertTrue(store.publish(pluto, null, rows, true))
        val items = store.page(pluto, null, "", 1)!!.items
        assertEquals(3, items.size)
        assertEquals(public, items.first().poster)
        assertTrue(items.all { it.backdrop.isEmpty() })
        assertTrue(items.drop(1).all { it.poster.isEmpty() })
        assertTrue(items.last().description.isEmpty() && items.last().genres.isEmpty())
        store.close()
        val contents = File(app.noBackupFilesDir, OnlineIndexStore.FILE_NAME).readBytes().toString(Charsets.ISO_8859_1)
        assertFalse("private" in contents || "secret" in contents)
    }
}
