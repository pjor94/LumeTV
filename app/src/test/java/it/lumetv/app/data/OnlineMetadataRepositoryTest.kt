package it.lumetv.app.data

import android.content.Context
import it.lumetv.core.VodLookupQuery
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleCandidate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OnlineMetadataRepositoryTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val movie = VodMediaType.MOVIE
    private val one = VodTitleCandidate(42, movie, "Orizzonte", year = 2023)
    private val two = one.copy(id = 77)
    private val rakuten = OnlineSource.RAKUTEN
    private val pluto = OnlineSource.PLUTO
    private val film = OnlineTitle(0, movie, "Orizzonte", 2023, "Sinossi privata",
        "https://example.org/poster?token=hidden", "", setOf(rakuten), mapOf(rakuten to "film-one"))
    private val other = film.copy(sources = setOf(pluto), nativeIds = mapOf(pluto to "pluto-film"))
    private val mixed = film.copy(sources = film.sources + other.sources, nativeIds = film.nativeIds + other.nativeIds)
    private lateinit var metadata: VideoMetadataRepository
    private lateinit var store: VideoMetadataStore
    private val queries = mutableListOf<VodLookupQuery>()
    private val downloads = mutableListOf<Int>()
    private var results = listOf(one)
    private var blockDownload = false
    private val started = CompletableDeferred<Unit>()
    private val cancelled = CompletableDeferred<Unit>()
    private val api = object : TmdbService {
        override val configured = true
        override suspend fun search(query: VodLookupQuery): List<VodTitleCandidate> {
            queries += query
            return results
        }
        override suspend fun details(type: VodMediaType, id: Int): TmdbMetadata {
            downloads += id
            if (blockDownload) {
                started.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
            return TmdbMetadata(id, type, "Orizzonte", 2023, "Trama", cast = listOf("Anna"),
                trailers = listOf(TmdbTrailer("AAAAAAAAAAA", "YouTube", "it", official = true)))
        }
    }

    @Before fun setup() {
        context.deleteDatabase("video-metadata.sqlite")
        store = VideoMetadataStore(context)
        metadata = VideoMetadataRepository(context, PersonalPlaylistRepository(context), api, store)
    }

    @After fun close() { metadata.close() }

    private suspend fun resolve(title: OnlineTitle) = withTimeout(5_000) {
        metadata.observe(title).first { it.status != VideoMetadataStatus.LOADING }
    }

    @Test fun onlyPublicFieldsReachTmdbAndDetailsAreSharedWithoutAPlaylist() = runBlocking {
        assertNull(metadata.cached(film))
        assertEquals(42, resolve(mixed).details?.id)
        assertEquals("YouTube", metadata.cached(other)?.trailers?.single()?.site)
        assertEquals(listOf("Anna"), resolve(film).details?.cast)
        assertEquals(listOf(VodLookupQuery("Orizzonte", movie, 2023)), queries)
        assertEquals(listOf(42), downloads)
        assertTrue(metadata.suggestions(film, "https://example.org/?token=hidden").isEmpty())
        assertEquals(VideoMetadataStatus.UNAVAILABLE, resolve(film.copy(title = "Bearer hidden")).status)
        assertEquals(1, queries.size)
    }

    @Test fun noYearAndNamesakesRequireAnUnambiguousMatchOfTheCorrectKind() = runBlocking {
        results = listOf(one, two.copy(year = 1985))
        assertEquals(VideoMetadataStatus.AMBIGUOUS, resolve(film.copy(year = null)).status)
        results = listOf(one, two)
        assertEquals(VideoMetadataStatus.AMBIGUOUS, resolve(film).status)
        results = listOf(one)
        assertEquals(VideoMetadataStatus.AMBIGUOUS, resolve(film.copy(year = 2024)).status)
        assertTrue(downloads.isEmpty())
        val series = film.copy(type = VodMediaType.TV, year = null)
        results = listOf(one, two.copy(type = VodMediaType.TV))
        assertEquals(77, resolve(series).details?.id)
        assertTrue(runCatching { metadata.choose(series, one) }.isFailure)
    }

    @Test fun correctionsArePerEditionAndACombinedSelectionRepairsBothReferences() = runBlocking {
        val edition = film.copy(nativeIds = mapOf(rakuten to "film-two"))
        metadata.choose(film, one)
        metadata.choose(other, two)
        assertNull(metadata.storedMatch(edition))
        assertNull(metadata.storedMatch(film.copy(title = "Nuovo titolo")))
        assertEquals(VideoMetadataStatus.AMBIGUOUS, resolve(mixed).status)
        metadata.choose(mixed, null)
        assertEquals(VideoMetadataStatus.EXCLUDED, resolve(other).status)
        assertNull(metadata.cached(film))
        assertTrue(queries.isEmpty())
        assertEquals(listOf(one), metadata.suggestions(mixed, "Orizzonte"))
        metadata.choose(mixed, one)
        assertEquals(42, resolve(other).details?.id)
        assertEquals(42, metadata.cached(film)?.id)
        assertEquals(0, store.manualChoices().length())
        metadata.clearCache()
        assertEquals(42, metadata.storedMatch(film)?.id)
        assertNull(metadata.cached(film))
        assertEquals(42, resolve(mixed).details?.id)
        assertEquals(1, queries.size)
    }

    @Test fun profileSwitchesAndSettingsGateReadsSearchAndManualEdits() = runBlocking {
        val profiles = VideoProfiles.get(context)
        metadata.choose(film, two)
        val old = metadata.observe(film)
        assertTrue(profiles.select(profiles.save("Altro", false).id))
        assertEquals(VideoMetadataStatus.DISABLED, old.first().status)
        assertNull(metadata.storedMatch(film))
        metadata.setEnabled(false)
        assertEquals(VideoMetadataStatus.DISABLED, resolve(film).status)
        assertTrue(metadata.suggestions(film, "Test").isEmpty())
        metadata.setEnabled(true)
        profiles.setPin("4981")
        assertTrue(profiles.select(profiles.save("Piccoli", true).id))
        assertEquals(VideoMetadataStatus.DISABLED, resolve(film).status)
        assertTrue(metadata.suggestions(film, "Test").isEmpty())
        assertTrue(runCatching { metadata.choose(film, null) }.isFailure)
        assertTrue(profiles.select(VideoProfiles.DEFAULT, "4981"))
        assertEquals(77, metadata.storedMatch(film)?.id)
        assertTrue(queries.isEmpty())
        assertTrue(downloads.isEmpty())
    }

    @Test fun disablingASourceCancelsAnInFlightDownloadAndCannotPopulateTheCache() = runBlocking {
        blockDownload = true
        withTimeout(5_000) {
            val disabled = async { metadata.observe(mixed).first { it.status == VideoMetadataStatus.DISABLED } }
            started.await()
            OnlineSettings.get(context).setEnabled(pluto, false)
            disabled.await()
            cancelled.await()
        }
        assertNull(metadata.cached(film))
        assertNull(metadata.storedMatch(film))
    }
}
