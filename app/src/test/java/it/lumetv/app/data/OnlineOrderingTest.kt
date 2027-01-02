// SPDX-License-Identifier: GPL-3.0-or-later
package it.lumetv.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import it.lumetv.core.VodKind
import it.lumetv.core.VodLookupQuery
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleCandidate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
class OnlineOrderingTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val movie = VodMediaType.MOVIE
    private val tv = VodMediaType.TV
    private val pluto = OnlineSource.PLUTO
    private val nexo = OnlineSource.NEXO
    private val sources = setOf(pluto, nexo)
    private var now = 5_000L
    private val store by lazy { OnlineIndexStore(app) { now } }
    private val settings by lazy { OnlineSettings.get(app) }
    private val index by lazy { OnlineIndex(app, settings, store, now = { now }) }
    private val catalog by lazy { OnlineCatalog(index) { error("Expected only local data") } }
    private val film = NativeTitle("one", movie, "Una città", 2021, "Trama", genres = listOf("Commedia"))
    private var calls = 0
    private val api = object : TmdbService {
        override val configured = true
        override suspend fun search(query: VodLookupQuery): List<VodTitleCandidate> {
            calls++
            return listOf(VodTitleCandidate(42, query.type, query.title, year = 2021))
        }
        override suspend fun details(type: VodMediaType, id: Int): TmdbMetadata {
            calls++
            return TmdbMetadata(id, type, "Una città", 2021, "Scheda", genres = listOf("Thriller"),
                cast = listOf("Anna Bianchi"), runtimeMinutes = 92)
        }
    }
    private val metadata by lazy { VideoMetadataRepository(app, PersonalPlaylistRepository(app), api, now = { now }) }
    private suspend fun ordered(query: VideoQuery = VideoQuery(), selected: Set<OnlineSource> = sources) =
        catalog.ordered(selected, query, null, metadata)

    @After fun close() { store.close(); metadata.close() }

    @Test fun extendedFiltersUseOnlyEligibleEditionsAndNeverInventUnknownScoresLanguageOrWatchState() = runBlocking {
        val italian = film.copy(facts = NativeFacts(score = 6.0, scoreSource = "IMDb", languages = listOf("it")))
        val english = film.copy(id = "alt", facts = NativeFacts(score = 8.0, scoreSource = "IMDb", languages = listOf("en")))
        val unknown = film.copy(id = "blank", title = "Senza voto")
        val middle = film.copy(id = "other", title = "Secondo", facts = NativeFacts(score = 7.0, scoreSource = "IMDb"))
        assertTrue(store.publish(pluto, null, listOf(unknown, italian, middle), true))
        assertTrue(store.publish(nexo, null, listOf(english), true))
        assertEquals(listOf(8.0,7.0,null), ordered(VideoQuery(order = VideoOrder.RATING)).map { it.catalogRating })
        assertEquals(listOf("en","it"), catalog.languages(sources, VideoQuery(language = "it"), metadata))
        assertEquals(listOf("en"), catalog.languages(sources, VideoQuery(minRating = 7.0), metadata))
        assertTrue(ordered(VideoQuery(language = "it", minRating = 7.0)).isEmpty())
        assertEquals(mapOf(nexo to "alt"), ordered(VideoQuery(minRating = 8.0)).single().nativeIds)
        assertTrue(ordered(VideoQuery(language = "it", quality = "4K")).isEmpty())
        assertTrue(ordered(VideoQuery(watchState = VideoWatchState.UNWATCHED)).isEmpty())
        assertTrue(ordered(VideoQuery(group = "Famiglia")).isEmpty())
        assertTrue(ordered(VideoQuery(savedOnly = true)).isEmpty())
        assertEquals(0,calls)
    }

    @Test fun selectedServicesApplyToSearchAlternativesSavedAndDiscoveryWithoutDiscardingTheBookmark() = runBlocking {
        assertTrue(store.publish(pluto, null, listOf(film), true))
        assertTrue(store.publish(nexo, null, listOf(film.copy(id = "other")), true))
        val merged = ordered().single()
        assertTrue(OnlineFavorites.toggle(app, merged))
        val selected = setOf(pluto)
        assertEquals(selected, catalog.alternatives(merged, selected).sources)
        assertEquals(selected, OnlineFavorites.list(app, selected).single().sources)
        assertTrue(OnlineFavorites.list(app, emptySet()).isEmpty())
        assertTrue(catalog.matchedTitles(metadata, emptySet()).isEmpty())
        val choices = OnlineFavorites.list(app, sources)
        val q = VideoQuery(unified = true, services = setOf(pluto.name), savedOnly = true, order = VideoOrder.SAVED_AT)
        val single = catalog.ordered(sources,q,null,metadata,choices).single()
        assertEquals(mapOf(pluto to film.id),single.nativeIds)
        assertTrue(requireNotNull(single.catalogSavedAt) > 0L)
        assertEquals(sources,OnlineFavorites.list(app).single().sources)
        assertTrue(ordered(q.copy(savedOnly = false, services = emptySet())).isEmpty())
        assertEquals(0,calls)
    }

    @Test fun progressMatchesExactEditionAndHonoursResidualRuntimeAndTimestamp() = runBlocking {
        val source = OnlineSource.RAKUTEN
        val second = film.copy(id = "two", title = "Secondo")
        assertTrue(store.publish(source,null,listOf(film,second),true))
        val titles = ordered(selected = setOf(source))
        val progress = titles.mapIndexed { i, t ->
            t to RakutenProgress.Entry(t.nativeIds.getValue(source), 60_000L + i * 30_000L,150_000L, i + 1L)
        }
        val q = VideoQuery(shelf = VideoShelf.CONTINUE, order = VideoOrder.LAST_WATCHED)
        suspend fun read(query:VideoQuery) = catalog.ordered(setOf(source),query,null,metadata,progress = progress)
        assertEquals(listOf(second.title, film.title), read(q).map { it.title })
        assertEquals("two",read(q.copy(maxRemainingMinutes = 1)).single().catalogProgress?.id)
        assertTrue(catalog.ordered(sources,q,null,metadata,progress = progress).isEmpty())
        assertTrue(store.publish(source,null,listOf(film.copy(title="Riciclato")),true))
        assertTrue(read(q).isEmpty())
        assertEquals(0,calls)
    }

    @Test fun searchPreservesLiteralNumbersAndRecognisesReleaseYears() = runBlocking {
        assertTrue(store.publish(pluto,null,listOf(film, film.copy(id="other",year=1990),
            film.copy(id="literal", title="1917", year=2019),film.copy(id="br",title="Blade Runner 2049",year=2017)),true))
        for (order in listOf(VideoOrder.PLAYLIST, VideoOrder.YEAR_DESC)) {
            assertEquals(1990,ordered(VideoQuery(text="una citta 1990",order=order)).single().year)
            assertEquals("1917", ordered(VideoQuery(text="1917",order=order)).single().title)
            assertEquals(2017,ordered(VideoQuery(text="blade runner 2049",order=order)).single().year)
        }
        assertEquals(0,calls)
    }

    @Test fun previousIndexMigratesInPlaceWithItsKeysAndSnapshotIntact() = runBlocking {
        val file = File(app.noBackupFilesDir, OnlineIndexStore.FILE_NAME)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("""CREATE TABLE snapshots(source TEXT,shelf TEXT,updated INTEGER,count INTEGER,
                PRIMARY KEY(source,shelf)) WITHOUT ROWID""")
            db.execSQL("""CREATE TABLE titles(source TEXT,shelf TEXT,position INTEGER,native_id TEXT,kind TEXT,
                title TEXT,year INTEGER,description TEXT,poster TEXT,backdrop TEXT,search_key TEXT,genres TEXT,
                genre_keys TEXT,expires INTEGER,identity TEXT,fingerprint TEXT,
                PRIMARY KEY(source,shelf,position)) WITHOUT ROWID""")
            db.execSQL("INSERT INTO snapshots VALUES('PLUTO','',998,1)")
            db.execSQL("""INSERT INTO titles VALUES('PLUTO','',0,'one','MOVIE','Una città',2021,'Trama','','',
                'una citta','Commedia','',9223372036854775807,'MOVIE/2021/una città','fingerprint')""")
            db.version = 1
        }
        assertEquals(OnlineIndexStamp(998L, 1, legacy = true), store.stamp(pluto))
        assertEquals(film, store.page(pluto, movie, "citta", 1)!!.items.single())
        assertEquals("one", store.references(sources, setOf("fingerprint")).single().nativeIds[pluto])
        assertEquals(mapOf(pluto to "one"), store.alternatives(sources, movie, film.title, 2021))
        var offline = true
        var reads = 0
        val fake = object : NativeVod {
            override suspend fun browse(type: VodMediaType?, query: String, page: Int): NativePage {
                reads++
                if (offline) throw SourceException("Offline")
                return NativePage(listOf(film, film.copy(facts = NativeFacts(seconds = 77))))
            }
            override suspend fun catalogFacts() = mapOf((movie to film.id) to NativeFacts(people = listOf("Rossi")))
            override suspend fun seasons(seriesId: String): Nothing = error("No seasons")
            override suspend fun episodes(seriesId: String, seasonId: String): Nothing = error("No episodes")
            override suspend fun resolve(id: String): Nothing = error("No playback")
        }
        val refresh = OnlineIndex(app, settings, store, { fake }, { now }, pauseMs = 0)
        suspend fun sync() = refresh.request(sources = setOf(pluto)).single().join()
        sync()
        assertEquals(1, reads)
        assertEquals(OnlineIndexStamp(998L, 1, legacy = true), store.stamp(pluto))
        assertEquals(film, store.page(pluto, null, "", 1)!!.items.single())
        offline = false
        now += 16 * 60_000L // Retry interval elapsed, still well under the normal 6-hour interval.
        sync()
        assertEquals(OnlineIndexStamp(now, 1), store.stamp(pluto))
        assertEquals(77, store.page(pluto, null, "rossi", 1)!!.items.single().facts.seconds)
        sync()
        assertEquals(2, reads)
    }

    @Test fun nativeFactsRoundTripFromIndexThroughSearchAndDetailButSecretsNeverReachDisk() = runBlocking {
        val facts = NativeFacts(5400, listOf("Renée Rossi"), listOf("Italia"), listOf("it"), listOf("fr"),
            "T", 7.8, "IMDb", 134, 2020)
        val item = film.copy(facts = facts)
        val unsafe = facts.copy(people = facts.people + "Bearer private123", languages = listOf("it", "token=private123"),
            countries = listOf("https://example.it/private123", "Italia"), subtitles = listOf("fr", "private123@user.it"))
        assertTrue(store.publish(pluto, null, listOf(item.copy(facts = unsafe)), true))
        store.close()
        assertFalse("private123" in File(app.noBackupFilesDir, OnlineIndexStore.FILE_NAME).readBytes().decodeToString())
        assertEquals(item, store.page(pluto, movie, "citta renee", 1)!!.items.single())
        val search = catalog.search(sources, movie, "Rossi").items.single()
        assertEquals(facts, search.facts)
        assertEquals(item.genres, search.genres)
        val row = ordered(VideoQuery(text = "Città Renée", maxMinutes = 90, genre = "commedia")).single()
        assertEquals(5_400_000L, row.catalogDuration)
        assertEquals(2021, row.catalogYear)
        assertTrue(row.description.isEmpty())
        assertEquals(search, catalog.hydrate(row))
        assertEquals(row.key, ordered(VideoQuery(person = "Renee")).single().key)
        assertTrue(ordered(VideoQuery(person = "Città")).isEmpty())
        assertEquals(0, calls)
    }

    @Test fun orderingPrecedesPagingAndHonoursExactSecondsTypeShelfExpiryAndActiveSources() = runBlocking {
        val extras = (1..80).map { film.copy(id = "f-$it", title = "Zulu $it", year = null) }
        val first = film.copy(title = "aBaco", facts = NativeFacts(seconds = 5401))
        val older = film.copy(id = "dos", title = "Zeno", year = 1990, facts = NativeFacts(seconds = 5400))
        val series = film.copy(type = tv, title = "È sera", year = null, facts = NativeFacts(startYear = 2024))
        val expired = film.copy(id = "retired", expiresAt = now)
        assertTrue(store.publish(pluto, null, extras + first + older + series + expired, true))
        assertTrue(store.publish(nexo, null, listOf(first.copy(id = "other", facts = NativeFacts())), true))
        assertTrue(store.publish(nexo, VodCollection.RECENT, listOf(older), true))
        val all = ordered(VideoQuery(order = VideoOrder.TITLE, offset = 50, limit = 1))
        assertEquals(83, all.size)
        assertEquals(first.title, all.first().title)
        assertEquals(sources, all.first().sources)
        assertEquals(series.title, ordered(VideoQuery(order = VideoOrder.TITLE_DESC)).first().title)
        assertEquals(listOf(1990, 2021, 2024, null), ordered(VideoQuery(order = VideoOrder.YEAR_ASC)).take(4).map { it.catalogYear })
        assertEquals(listOf(2024, 2021, 1990, null), ordered(VideoQuery(order = VideoOrder.YEAR_DESC)).take(4).map { it.catalogYear })
        assertEquals(listOf(5400L, 5401L, 0L), ordered(VideoQuery(order = VideoOrder.DURATION_ASC)).take(3).map { it.catalogDuration / 1000 })
        assertEquals(listOf(5401L, 5400L, 0L), ordered(VideoQuery(order = VideoOrder.DURATION_DESC)).take(3).map { it.catalogDuration / 1000 })
        assertEquals(older.title, ordered(VideoQuery(minMinutes = 90, maxMinutes = 90)).single().title)
        assertEquals(80, ordered(VideoQuery(unknownYear = true)).size)
        assertEquals(81, ordered(VideoQuery(unknownDuration = true, kind = VodKind.MOVIE), setOf(pluto, nexo)).size)
        val onlySeries = ordered(VideoQuery(yearFrom = 2020, yearTo = 2024, kind = VodKind.EPISODE)).single()
        assertNull(onlySeries.year)
        assertEquals(2024, onlySeries.catalogYear)
        assertEquals(older.id, catalog.ordered(sources, VideoQuery(), VodCollection.RECENT, metadata).single().nativeIds[nexo])
        settings.setEnabled(pluto, false)
        assertEquals(setOf(nexo), ordered().single().sources)
        assertEquals(0, calls)
    }

    @Test fun editionFiltersCannotCombineAttributesAcrossServicesOrConfuseSavedItems() = runBlocking {
        val a = film.copy(facts = NativeFacts(seconds = 5400))
        val b = film.copy(id = "b", genres = listOf("Dramma"), facts = NativeFacts(seconds = 7000))
        assertTrue(store.publish(pluto, null, listOf(a), true))
        assertTrue(store.publish(nexo, null, listOf(b), true))
        assertTrue(ordered(VideoQuery(genre = "Dramma", maxMinutes = 90)).isEmpty())
        val saved = listOf(ordered(selected = setOf(pluto)).single())
        assertEquals(5_400_000L, catalog.ordered(sources, VideoQuery(), null, metadata, saved).single().catalogDuration)
        assertTrue(catalog.ordered(sources, VideoQuery(genre = "Dramma"), null, metadata, saved).isEmpty())
        assertTrue(store.publish(pluto, null, listOf(a, a.copy(id = "cut")), true))
        assertEquals(3, ordered().size)
        assertEquals(2, ordered(selected = setOf(pluto)).size)
        assertTrue(store.publish(pluto, null, listOf(a.copy(title = "Altro")), true))
        assertTrue(catalog.ordered(sources, VideoQuery(), null, metadata, saved).isEmpty())
    }

    @Test fun onlyOpeningDetailsFetchesMetadataAndCacheHonoursProfilesOverridesAndSeriesSemantics() = runBlocking {
        val undated = film.copy(year = null)
        assertTrue(store.publish(pluto, null, listOf(undated, undated.copy(type = tv)), true))
        val item = ordered(VideoQuery(kind = VodKind.MOVIE)).single()
        assertTrue(ordered(VideoQuery(genre = "Thriller")).isEmpty())
        assertEquals(0, calls)
        suspend fun open(title: OnlineTitle) = withTimeout(5_000) {
            metadata.observe(title).first { it.status == VideoMetadataStatus.READY }
        }
        open(item)
        assertEquals(2, calls)
        now += 45L * VideoMetadataStore.DAY
        val cached = ordered(VideoQuery(person = "Bianchi", genre = "Thriller", minMinutes = 92, yearFrom = 2021)).single()
        assertNull(cached.year)
        assertEquals(item.key, cached.key)
        assertEquals(2021, cached.catalogYear)
        assertEquals(5_520_000L, cached.catalogDuration)
        assertEquals(cached.key, ordered(VideoQuery(text = "Anna città")).single().key)
        assertTrue("Thriller" in catalog.genres(sources, metadata))
        metadata.choose(item, null)
        assertTrue(ordered(VideoQuery(yearFrom = 2021)).isEmpty())
        assertFalse("Thriller" in catalog.genres(sources, metadata))
        val profiles = VideoProfiles.get(app)
        assertTrue(profiles.select(profiles.save("Altro", false).id))
        assertEquals(1, ordered(VideoQuery(genre = "Thriller")).size)
        assertTrue(profiles.select(VideoProfiles.DEFAULT))
        metadata.choose(item, VodTitleCandidate(42, movie, film.title, year = 2021))
        assertEquals(1, ordered(VideoQuery(person = "Anna")).size)
        metadata.setEnabled(false)
        assertEquals(2, ordered(VideoQuery(unknownYear = true)).size)
        metadata.setEnabled(true)
        assertEquals(2, calls)
        val series = ordered(VideoQuery(kind = VodKind.EPISODE)).single()
        open(series)
        val result = ordered(VideoQuery(kind = VodKind.EPISODE, unknownDuration = true)).single()
        assertEquals(2021, result.catalogYear)
        assertEquals(0L, result.catalogDuration)
        assertEquals(4, calls)
    }

    @Test fun coldScanAndStandaloneProviderSupportOrderingWithoutAnotherProviderReadDuringSync() = runBlocking {
        var requests = 0
        val waiting = CompletableDeferred<Unit>()
        val fake = object : NativeVod {
            override suspend fun browse(type: VodMediaType?, query: String, page: Int): NativePage {
                requests++
                if (page == 1) return NativePage(listOf(film.copy(facts = NativeFacts(people = listOf("Rossi")))), true)
                waiting.complete(Unit)
                awaitCancellation()
            }
            override suspend fun seasons(seriesId: String): Nothing = error("No seasons")
            override suspend fun episodes(seriesId: String, seasonId: String): Nothing = error("No episodes")
            override suspend fun resolve(id: String): Nothing = error("No playback")
        }
        val cold = OnlineIndex(app, settings, store, { fake }, { now }, pauseMs = 0)
        val job = cold.request(sources = setOf(pluto)).single()
        try {
            withTimeout(5_000) { waiting.await() }
            val remote = OnlineCatalog(cold) { error("No new provider request") }
            assertEquals(film.title, remote.ordered(sources, VideoQuery(text = "Rossi"), null, metadata).single().title)
            assertEquals(2, requests)
        } finally { job.cancelAndJoin() }
        val other = film.copy(id = "two", title = "Alba")
        val standalone = OnlineCatalog { object : NativeVod by fake {
            override suspend fun browse(type: VodMediaType?, query: String, page: Int) =
                if (page == 1) NativePage(listOf(film), true) else NativePage(listOf(other))
        } }
        assertEquals(listOf(other.title, film.title), standalone.ordered(setOf(pluto),
            VideoQuery(order = VideoOrder.TITLE), null, metadata).map { it.title })
        assertEquals(0, calls)
    }
}
