package it.lumetv.app.ui

import android.view.View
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

    @Test fun homeCarouselIncludesTwoPersonalListsAndOneServiceWithoutFetchingTmdb() {
        loadLibrary()
        val text = buildString {
            appendLine("#EXTM3U")
            for (i in 1..500) {
                appendLine("#EXTINF:5400 type=\"movie\" year=\"2020\",Archivio $i")
                appendLine("https://example.org/archivio/$i.mp4")
            }
        }
        runBlocking { library.prepareFile(text.toByteArray()).use { library.save("Archivio", it) } }
        val opened = mutableListOf<VideoEntry.Card>()
        val p = UnifiedVideoPanel(activity, activity.lifecycleScope, false, library,
            VideoArtworkRepository(activity, library, HttpClient(), activity.lifecycleScope),
            null, {}, {}, {}, { card, autoplay -> assertFalse(autoplay); opened += card }, catalog, {})
        panel = p
        activity.setContentView(p.view)
        p.resume()
        val grid = p.view.findViewWithTag<RecyclerView>("online_grid")
        val adapter = grid.adapter as UnifiedVideoGrid
        fun slides() = (adapter.currentList.firstOrNull() as? VideoEntry.Carousel)?.slides.orEmpty()
        awaitVideoUi { slides().size == 3 && grid.findViewWithTag<View>("video_featured_pages")?.isShown == true }
        val cards = slides().map { it.card }
        assertEquals(setOf(source), cards.mapNotNull { it.online }.single().nativeIds.keys)
        assertEquals(library.videoSources.value, cards.filter { it.online == null }.map { it.personal.single().source }.toSet())
        repeat(cards.size) {
            grid.findViewWithTag<View>("video_featured_info").performClick()
            grid.findViewWithTag<View>("video_featured_pages").performClick()
        }
        assertEquals(cards.map { it.key }.sorted(), opened.map { it.key }.sorted())
        assertEquals(0, calls.get())
    }

    @Test fun tvOnlyPlaylistsApplySubsetToEveryRowAndRule() = scopedHome(mobile = false, kids = false)

    @Test @Config(qualifiers = "w393dp-h850dp-port")
    fun phoneOnlyPlaylistsApplySubsetToEveryRowAndRule() = scopedHome(mobile = true, kids = false)

    @Test fun tvKidsNeverSeeAnotherListOrAnotherGroup() = scopedHome(mobile = false, kids = true)

    @Test @Config(qualifiers = "w393dp-h850dp-port")
    fun phoneKidsNeverSeeAnotherListOrAnotherGroup() = scopedHome(mobile = true, kids = true)

    private fun scopedHome(mobile: Boolean, kids: Boolean) {
        loadLibrary()
        val profiles = VideoProfiles.get(activity)
        val allowed = runBlocking {
            suspend fun add(name: String): String {
                val text = buildString {
                    appendLine("#EXTM3U")
                    for (i in 1..18) {
                        val group = if (kids && i > 12) "Escluso" else "Famiglia"
                        appendLine("""#EXTINF:3550 type="movie" group-title="$group" year="2020",$name $group $i""")
                        appendLine("https://example.org/$name/$i.mp4")
                    }
                }
                return library.prepareFile(text.toByteArray()).use { library.save(name, it) }
            }
            val list = add("Incluso")
            add("Esterno")
            if (kids) {
                profiles.setPin("8642")
                val child = profiles.save("Junior", true, mapOf(list to setOf("Famiglia")))
                assertTrue(profiles.select(child.id))
            } else {
                VideoRules.setServices(profiles.prefs, setOf(VideoRules.personalKey(list)))
            }
            list
        }
        VideoRules.save(profiles.prefs, listOf(VideoRule("Storica", VideoQuery(group = "Famiglia"))))
        VideoRules.setLayout(profiles.prefs, listOf("rule:Storica", "movies"), setOf("recent"))
        val p = UnifiedVideoPanel(activity, activity.lifecycleScope, mobile, library,
            VideoArtworkRepository(activity, library, HttpClient(), activity.lifecycleScope),
            null, {}, {}, {}, { _, _ -> error("No playback") }, catalog, {})
        panel = p
        activity.setContentView(p.view)
        p.resume()
        val grid = p.view.findViewWithTag<RecyclerView>("online_grid")
        val adapter = grid.adapter as UnifiedVideoGrid
        fun slides() = (adapter.currentList.firstOrNull() as? VideoEntry.Carousel)?.slides.orEmpty()
        fun shelf() = adapter.currentList.filterIsInstance<VideoEntry.Shelf>().find { it.id == "rule:Storica" }
        awaitVideoUi { slides().size == 6 && shelf()?.items?.size == 12 }
        assertEquals(setOf(allowed), p.allowedLists())
        assertTrue(p.allowedServices().isEmpty())
        fun check(card: VideoEntry.Card) {
            assertNull(card.online)
            assertTrue(card.personal.isNotEmpty())
            for (item in card.personal) {
                assertEquals(allowed, item.source)
                assertTrue(item.title.startsWith("Incluso Famiglia"))
            }
        }
        slides().forEach { check(it.card) }
        adapter.currentList.filterIsInstance<VideoEntry.Card>().forEach(::check)
        adapter.currentList.filterIsInstance<VideoEntry.Shelf>().flatMap { it.items }.forEach(::check)
        assertFalse(adapter.currentList.filterIsInstance<VideoEntry.Heading>().any { it.destination == "RECENT" })
        val rule = adapter.currentList.filterIsInstance<VideoEntry.Heading>().single { it.rowKey == "rule:Storica" }
        val q = requireNotNull(rule.query)
        assertEquals(setOf(allowed), q.sources)
        p.openRule(q, rule.title)
        awaitVideoUi { adapter.currentList.filterIsInstance<VideoEntry.Card>().size == if (kids) 12 else 18 }
        adapter.currentList.filterIsInstance<VideoEntry.Card>().forEach(::check)
        assertTrue(p.back())
        awaitVideoUi { slides().size == 6 && shelf() != null }
        assertEquals(0, calls.get())
    }

    @Test fun tvOKResumesAndOptionsAddressTheFocusedEpisode() = quickActions(mobile = false)

    @Test @Config(qualifiers = "w393dp-h850dp-port")
    fun phonePlayAndOptionsAreDistinctFromThePosterTap() = quickActions(mobile = true)

    private fun quickActions(mobile: Boolean) {
        val actions = mutableListOf<String>()
        val work = activity.lifecycleScope
        val art = VideoArtworkRepository(activity, library, HttpClient(), work)
        val adapter = UnifiedVideoGrid(activity, mobile, work, art,
            choose = { actions += "open ${it.key}" }, save = {}, need = {},
            quick = { actions += "quick ${it.key}" }, play = { actions += "play ${it.key}" })
        val grid = RecyclerView(activity).apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity)
            this.adapter = adapter
        }
        try {
            activity.setContentView(grid)
            val episodes = (1..2).map {
                val item = VideoItem("e$it", "catalog", "Puntata $it", VodKind.EPISODE,
                    season = 1, episode = it, duration = 1_800_000L)
                VideoEntry.Card(personal = listOf(item), continuing = true)
            }
            val q = VideoQuery(shelf = VideoShelf.NEXT, collapseSeries = false)
            adapter.submitList(listOf(VideoEntry.Heading("Prossima puntata", rowKey = "next", query = q),
                VideoEntry.Shelf("next", episodes, true)))
            val key = episodes[if (mobile) 0 else 1].key
            fun item() = grid.findViewWithTag<View>("online_item_" + key)
            awaitVideoUi { item()?.isShown == true }
            val card = requireNotNull(item())
            if (mobile) {
                card.performClick()
                assertEquals(listOf("open $key"), actions)
                actions.clear()
                card.findViewWithTag<View>("video_card_play").performClick()
                card.findViewWithTag<View>("video_card_options").performClick()
            } else {
                assertTrue(card.requestFocusFromTouch())
                card.performClick()
                val options = grid.findViewWithTag<View>("video_options_next")
                assertTrue(options.isShown)
                options.performClick()
            }
            assertTrue(card.performLongClick())
            assertEquals(listOf("play $key", "quick $key", "quick $key"), actions)
            grid.findViewWithTag<View>("video_more_next").performClick()
            assertEquals("open heading/next", actions.last())
        } finally {
            grid.adapter = null
            art.close()
        }
    }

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
