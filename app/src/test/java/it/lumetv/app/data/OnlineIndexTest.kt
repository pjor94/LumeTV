package it.lumetv.app.data

import android.app.job.JobScheduler
import android.content.Context
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OnlineIndexTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val settings by lazy { OnlineSettings.get(app) }
    private var time = Instant.parse("2026-02-01T22:59:00Z").toEpochMilli()
    private val store by lazy { OnlineIndexStore(app) { time } }
    private val movie = VodMediaType.MOVIE
    private val nexo = OnlineSource.NEXO
    private val pluto = OnlineSource.PLUTO
    private val film = NativeTitle("one", movie, "Una città", 2024)
    private val extra = film.copy(id = "two", title = "In arrivo")
    private val reads = CopyOnWriteArrayList<Triple<OnlineSource, VodCollection?, Int>>()
    private var read: suspend (OnlineSource, Int) -> NativePage = { _, _ -> NativePage(listOf(film)) }

    private fun provider(source: OnlineSource) = object : NativeVod {
        override suspend fun browse(type: VodMediaType?, query: String, page: Int): NativePage {
            check(type == null && query.isEmpty())
            reads.add(Triple(source, null, page))
            return read(source, page)
        }
        override suspend fun collection(collection: VodCollection, query: String, page: Int): NativePage {
            check(query.isEmpty())
            reads.add(Triple(source, collection, page))
            return NativePage(listOf(extra))
        }
        override suspend fun catalogGenres() = mapOf((movie to "one") to listOf("Commedia"))
        override suspend fun seasons(seriesId: String): Nothing = error("Unexpected season request")
        override suspend fun episodes(seriesId: String, seasonId: String): Nothing = error("Unexpected episode request")
        override suspend fun resolve(id: String): Nothing = error("Unexpected playback")
    }

    private val index by lazy { OnlineIndex(app, settings, store, ::provider, { time }, pauseMs = 0) }
    private val catalog by lazy { OnlineCatalog(index, ::provider) }
    private suspend fun sync(vararg sources: OnlineSource, force: Boolean = false) =
        index.request(force, sources.toSet()).joinAll()

    @After fun close() { store.close() }

    @Test fun backgroundSyncDiscoversFarPagesAndOffersBeforeOpeningTheGrid() = runBlocking {
        val records = (1..430).map { film.copy(id = "item-$it", title = "Film $it") } + film
        read = { source, page ->
            when {
                source == pluto -> NativePage(listOf(film.copy(id = "third")))
                page == 1 -> NativePage(emptyList(), more = true)
                else -> NativePage(records.drop((page - 2) * 24).take(24), more = (page - 1) * 24 < records.size)
            }
        }
        sync(nexo, pluto)
        assertEquals(431, store.stamp(nexo)?.count)
        val count = reads.size
        val found = catalog.search(setOf(nexo), movie, "citta").items.single()
        assertEquals(setOf(nexo), found.sources)
        assertEquals(mapOf(nexo to "one", pluto to "third"), catalog.alternatives(found).nativeIds)
        assertEquals(listOf("Commedia"), catalog.genres(setOf(nexo)))
        assertEquals(listOf(found), catalog.byGenre(setOf(nexo), "Commedia", "", 1).items)
        assertEquals(extra.title, catalog.collection(setOf(nexo), VodCollection.RECENT, "", 1).items.single().title)
        sync(nexo, pluto)
        assertEquals(count, reads.size)
        reads.clear()
        read = { _, _ -> NativePage(listOf(extra)) }
        time += 120_000L // Only Nexo's Italian date has changed.
        sync(nexo, pluto)
        assertEquals(setOf(nexo), reads.map { it.first }.toSet())
        assertTrue(catalog.search(setOf(nexo), null, "citta").items.isEmpty())
        time += OnlineIndex.INTERVAL
        sync(pluto)
        assertEquals(extra, store.page(pluto, null, "", 1)!!.items.single())
    }

    @Test fun oneScanPublishesProgressAndCancellationCannotCommit() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        read = { _, page ->
            if (page == 1) NativePage(listOf(film), more = true)
            else { waiting.complete(Unit); awaitCancellation() }
        }
        val first = index.request(sources = setOf(pluto)).single()
        try {
            withTimeout(5_000) { waiting.await() }
            assertSame(first, index.request(force = true, sources = setOf(pluto)).single())
            assertEquals(film.title, catalog.search(setOf(pluto), null, "citta").items.single().title)
            assertNull(store.stamp(pluto))
            settings.setEnabled(pluto, false)
            index.disable(pluto)
            first.join()
            assertTrue(first.isCancelled)
            assertTrue(index.indexing.value.isEmpty())
            assertTrue(catalog.search(setOf(pluto), null, "").items.isEmpty())
            assertNull(store.stamp(pluto))
        } finally { first.cancelAndJoin() }
    }

    @Test fun truncatedSnapshotOnlyAddsAndMixedRevisionsNeverRetireTitles() = runBlocking {
        sync(pluto)
        val old = time
        time += 1_000
        read = { _, _ -> NativePage(listOf(extra), complete = false) }
        sync(pluto, force = true)
        assertEquals(OnlineIndexStamp(old, 2), store.stamp(pluto))
        assertEquals(setOf(pluto), catalog.page(setOf(pluto), null, 1).failed)
        val count = reads.size
        sync(pluto)
        assertEquals(count, reads.size)
        read = { _, page -> NativePage(listOf(extra), more = page == 1, revision = page.toLong()) }
        sync(pluto, force = true)
        assertEquals(OnlineIndexStamp(old, 2), store.stamp(pluto))
        read = { _, _ -> NativePage(listOf(extra)) }
        sync(pluto, force = true)
        assertEquals(OnlineIndexStamp(time, 1), store.stamp(pluto))
        assertTrue(catalog.page(setOf(pluto), null, 1).failed.isEmpty())
    }

    @Test fun oneRateLimitedServiceDoesNotBlockOthersOrRetryOnEachScroll() = runBlocking {
        read = { source, _ ->
            if (source == pluto) throw SourceException("Pausa", 429)
            NativePage(listOf(film))
        }
        index.request().joinAll()
        assertEquals(settings.enabled.value, reads.map { it.first }.toSet())
        assertEquals(1, reads.count { it.first == pluto })
        assertFalse(reads.any { it.first == OnlineSource.LA7 && it.second == VodCollection.RECENT })
        assertNotNull(store.stamp(nexo))
        assertNull(store.stamp(pluto))
        sync(pluto, force = true)
        catalog.search(setOf(pluto), null, "test")
        assertEquals(1, reads.count { it.first == pluto })
        time += 30 * 60_000L
        sync(pluto)
        assertEquals(2, reads.count { it.first == pluto })
    }

    @Test fun cachedPublicDataStaysBehindAccountAndProfileChecks() = runBlocking {
        val rai = OnlineSource.RAI
        store.publish(rai, null, listOf(film), complete = true)
        store.publish(pluto, null, listOf(film), complete = true)
        assertEquals(setOf(pluto), catalog.page(setOf(rai, pluto), null, 1).items.single().sources)
        val profiles = VideoProfiles.get(app)
        profiles.setPin("3792")
        val child = profiles.save("Junior", kids = true)
        assertTrue(profiles.select(child.id))
        assertTrue(index.request(force = true).isEmpty())
        assertTrue(catalog.page(setOf(rai, pluto), null, 1).items.isEmpty())
        assertTrue(reads.isEmpty())
    }

    @Test fun clearingStorageStopsTheWriterAndRemovesBothLibrariesAndCollections() = runBlocking {
        sync(nexo)
        val waiting = CompletableDeferred<Unit>()
        read = { _, _ -> waiting.complete(Unit); awaitCancellation() }
        val task = index.request(force = true, sources = setOf(nexo)).single()
        try {
            withTimeout(5_000) { waiting.await() }
            assertTrue(index.clearCache())
            assertTrue(task.isCancelled)
            assertNull(store.stamp(nexo))
            assertNull(store.stamp(nexo, VodCollection.RECENT))
            assertTrue(index.page(nexo, null, "", 1, null).items.isEmpty())
            assertTrue(settings.active(nexo))
        } finally { task.cancelAndJoin() }
    }

    @Test fun bothActivitiesCanScheduleTheSameUnmeteredJob() {
        OnlineIndexJob.schedule(app)
        OnlineIndexJob.schedule(app)
        val scheduler = app.getSystemService(JobScheduler::class.java)!!
        val job = scheduler.allPendingJobs.single { it.id == OnlineIndexJob.JOB_ID }
        assertTrue(job.isPersisted)
        assertTrue(job.isPeriodic)
        assertEquals(OnlineIndex.INTERVAL, job.intervalMillis)
        assertTrue(job.requiredNetwork!!.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }
}
