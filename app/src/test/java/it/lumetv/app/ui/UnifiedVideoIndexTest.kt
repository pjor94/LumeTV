package it.lumetv.app.ui

import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.data.*
import it.lumetv.core.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** Real index, playlist database and recycler. The service and TMDB transports are local fakes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w880dp-h540dp-land")
class UnifiedVideoIndexTest {
    private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val activity = controller.get()
    private val settings = OnlineSettings.get(activity)
    private val source = OnlineSource.PLUTO
    private val calls = AtomicInteger()
    private val api = object : TmdbService {
        override val configured = true
        override suspend fun search(query: VodLookupQuery): List<VodTitleCandidate> {
            calls.incrementAndGet()
            return listOf(VodTitleCandidate(42, VodMediaType.MOVIE, "Orizzonte", year = 2023))
        }
        override suspend fun details(type: VodMediaType, id: Int): TmdbMetadata {
            calls.incrementAndGet()
            return TmdbMetadata(id, type, "Orizzonte", 2023, "Una storia", runtimeMinutes = 120)
        }
    }
    private val library = PersonalPlaylistRepository(activity).apply { configureVideoMetadataForTests(api) }
    private val provider = object : NativeVod {
        override suspend fun browse(type: VodMediaType?, query: String, page: Int): NativePage {
            val titles = (1..80).map {
                NativeTitle("film-$it", VodMediaType.MOVIE, "Film $it", 1900 + it,
                    facts = NativeFacts(seconds = it * 60))
            } + NativeTitle("last", VodMediaType.MOVIE, "Film recente", 2024, "Trama del servizio")
            return NativePage(titles.drop((page - 1) * 24).take(24), page * 24 < titles.size)
        }
        override suspend fun seasons(seriesId: String): Nothing = error("No seasons")
        override suspend fun episodes(seriesId: String, seasonId: String): Nothing = error("No episodes")
        override suspend fun resolve(id: String): Nothing = error("No playback")
    }
    private val index = OnlineIndex(activity, settings, provider = { provider }, pauseMs = 0)
    private val catalog = OnlineCatalog(index) { provider }
    private var panel: UnifiedVideoPanel? = null

    @After fun close() {
        panel?.close()
        index.disable(source)
        library.videoMetadata.close()
        controller.pause().stop().destroy()
    }

    private fun loadLibrary() = runBlocking {
        settings.enabled.value.filterNot { it == source }.forEach { settings.setEnabled(it, false) }
        val text = buildString {
            appendLine("#EXTM3U")
            for (i in 1..70) {
                appendLine("#EXTINF:${i * 60} type=\"movie\" year=\"${1889 + i}\" genre=\"Commedia\",Locale $i")
                appendLine("https://example.org/$i.mp4")
            }
            appendLine("#EXTINF:-1 type=\"movie\" year=\"2023\",Orizzonte")
            appendLine("https://example.org/orizzonte.mp4")
            appendLine("#EXTINF:2900 type=\"series\",Serie S01E01")
            appendLine("https://example.org/episodio.mp4")
        }
        library.prepareFile(text.toByteArray()).use { library.save("Cinema", it) }
        index.request(force = true).joinAll()
    }

    @Test fun tvMergesBeforePagingWithoutFetchingTmdb() = exercise(false)
    @Test @Config(qualifiers = "w393dp-h850dp-port")
    fun phoneMergesBeforePagingWithoutFetchingTmdb() = exercise(true)

    private fun exercise(mobile: Boolean) {
        loadLibrary()
        val p = UnifiedVideoPanel(activity, activity.lifecycleScope, mobile, library,
            VideoArtworkRepository(activity, library, HttpClient(), activity.lifecycleScope),
            android.os.Bundle().apply { putString("online_tab", "MOVIE") },
            {}, {}, {}, { _, _ -> error("No details") }, catalog, {})
        panel = p
        val prefs = VideoProfiles.get(activity).prefs
        VideoRules.rememberUnifiedOrder(prefs, "MOVIE", VideoOrder.YEAR_DESC)
        activity.setContentView(p.view)
        p.resume()
        val grid = p.view.findViewWithTag<RecyclerView>("online_grid")
        val adapter = grid.adapter as UnifiedVideoGrid
        fun titles() = adapter.currentList.filterIsInstance<VideoEntry.Card>().map { it.name }
        awaitVideoUi { adapter.itemCount >= 18 }
        p.view.findViewWithTag<android.view.View>("online_tab_TV").performClick()
        p.view.findViewWithTag<android.view.View>("online_tab_MOVIE").performClick()
        awaitVideoUi { titles().take(2) == listOf("Film recente", "Orizzonte") }
        val size = adapter.itemCount
        grid.scrollToPosition(size - 1)
        awaitVideoUi { adapter.itemCount > size }
        val years = adapter.currentList.filterIsInstance<VideoEntry.Card>().map {
            it.online?.catalogYear ?: it.personal.first().year!!
        }
        assertEquals(years.sortedDescending(), years)
        p.openSearch("Orizzonte")
        awaitVideoUi { titles() == listOf("Orizzonte") }
        assertEquals(0, calls.get())
    }

    @Test fun groupedSeriesHaveNoEpisodeRuntimeAndPlaylistSortReusesOnlyOpenedDetails() = runBlocking {
        loadLibrary()
        val base = VideoQuery(unified = true, details = false, order = VideoOrder.DURATION_DESC)
        val missing = library.videos(base.copy(unknownDuration = true)).rows
        assertTrue(missing.single { it.isSeries }.duration == 0L)
        val title = missing.single { it.kind == VodKind.MOVIE }
        assertEquals("Orizzonte", title.title)
        assertEquals(70, library.videos(base.copy(genre = "commedia")).total)
        assertEquals(0, library.videos(base.copy(minMinutes = 100)).total)
        assertEquals(0, calls.get())
        val lookup = library.videoLookup(title)!!
        val state = withTimeout(5_000) {
            library.videoMetadata.observe(lookup).first { it.status != VideoMetadataStatus.LOADING }
        }
        assertEquals(VideoMetadataStatus.READY, state.status)
        assertEquals(2, calls.get())
        assertEquals(7_200_000L, library.videos(base).rows.first().duration)
        assertEquals(title.id, library.videos(base.copy(minMinutes = 100)).rows.single().id)
        assertEquals(2, calls.get())
    }
}
