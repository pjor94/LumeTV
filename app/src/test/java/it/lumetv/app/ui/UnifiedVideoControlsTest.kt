package it.lumetv.app.ui

import android.app.Dialog
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import androidx.lifecycle.lifecycleScope
import it.lumetv.app.data.*
import it.lumetv.core.VodKind
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w880dp-h540dp-land")
class UnifiedVideoControlsTest {
    private val controller by lazy { Robolectric.buildActivity(ComponentActivity::class.java).setup() }
    private val activity get() = controller.get()
    private val chosen = mutableListOf<VideoQuery>()

    @After fun close() {
        controller.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun filters(query: VideoQuery, mobile: Boolean = false): Dialog {
        VideoMenu(activity, mobile, activity.lifecycleScope).unifiedFilters(query, listOf("Azione", "Commedia")) {
            chosen += it
        }
        return ShadowDialog.getLatestDialog()
    }

    private fun Dialog.field(name: String) {
        val row = (window!!.decorView as ViewGroup).descendants.filterIsInstance<OptionsRowView>().single { it.label == name }
        assertTrue(isShowing)
        assertTrue(row.performClick())
    }

    private fun choose(vararg names: String) {
        names.forEach { assertTrue(videoOption(it).performClick()) }
    }

    private fun Dialog.confirm() {
        assertTrue(window!!.decorView.findViewWithTag<View>("video_filters_apply").performClick())
    }

    @Test fun tvOrderIsSeparateFromPlaylistsOtherTabsSearchesAndProfiles() {
        val profiles = VideoProfiles.get(activity)
        val menu = VideoMenu(activity, false, activity.lifecycleScope)
        val q = VideoQuery(kind = VodKind.MOVIE, genre = "Azione")
        VideoRules.rememberOrder(profiles.prefs, q.copy(order = VideoOrder.POPULARITY))
        menu.unifiedOrder(q) {
            assertEquals(q.copy(order = VideoOrder.DURATION_DESC), it)
            VideoRules.rememberUnifiedOrder(profiles.prefs, "MOVIE", it.order)
        }
        choose("Durata · più lunghi")
        VideoRules.rememberUnifiedOrder(profiles.prefs, "MOVIE", VideoOrder.YEAR_ASC, "stella")
        VideoRules.rememberUnifiedOrder(profiles.prefs, "MOVIE", VideoOrder.CUSTOM)
        assertEquals(VideoOrder.DURATION_DESC, VideoRules.unifiedOrder(profiles.prefs, "MOVIE"))
        assertEquals(VideoOrder.PLAYLIST, VideoRules.unifiedOrder(profiles.prefs, "TV"))
        assertEquals(VideoOrder.POPULARITY, VideoRules.preferred(profiles.prefs, q).order)
        val guest = profiles.save("Ospite", kids = false)
        runBlocking { assertTrue(profiles.select(guest.id)) }
        assertEquals(VideoOrder.PLAYLIST, VideoRules.unifiedOrder(profiles.prefs, "MOVIE"))
        runBlocking { assertTrue(profiles.select(VideoProfiles.DEFAULT)) }
        assertEquals(VideoOrder.DURATION_DESC, VideoRules.unifiedOrder(profiles.prefs, "MOVIE"))
        VideoRules.rememberUnifiedOrder(profiles.prefs, "MOVIE", VideoOrder.PLAYLIST)
        assertEquals(VideoOrder.PLAYLIST, VideoRules.unifiedOrder(profiles.prefs, "MOVIE"))
    }

    @Test fun tvIntervalAndDurationReplaceMissingDataSelectionsAndResetKeepsOrder() {
        val initial = VideoQuery(order = VideoOrder.YEAR_DESC, unknownYear = true, unknownDuration = true, details = false)
        assertEquals("Senza anno · Senza durata", initial.unifiedSummary)
        assertEquals(initial, VideoRules.decode(VideoRules.encode(initial)))
        filters(initial).run {
            field("Anno di uscita")
            choose("Intervallo di anni", "1990–1999", "1998", "2000–2009", "2001")
            field("Durata")
            choose("Da 91 a 120 minuti")
            field("Genere")
            choose("Commedia")
            assertTrue(chosen.isEmpty())
            confirm()
        }
        val selection = chosen.single()
        assertTrue(selection.hasUnifiedFilters)
        assertFalse(selection.unknownYear || selection.unknownDuration)
        assertEquals("Commedia · 1998–2001 · 91–120 min", selection.unifiedSummary)
        filters(selection).run {
            field("Azzera filtri")
            confirm()
        }
        assertFalse(chosen.last().hasUnifiedFilters)
        assertEquals(VideoQuery(order = VideoOrder.YEAR_DESC, details = false), chosen.last())
    }

    @Test fun tvExtendedFiltersRetainSourceBoundsAndRespectContextualOrders() {
        val scope = VideoQuery(unified = true, details = false, sources = setOf("one", "two"),
            services = setOf("personal:one", "personal:two", "NEXO"), text = "Onda")
        filters(scope).run {
            field("Tipo di video")
            choose("Film")
            field("Anno di uscita")
            choose("Dal 2020")
            field("Visione")
            choose("Da iniziare")
            field("Preferiti")
            field("Valutazione minima")
            choose("Almeno 7,5 / 10")
            confirm()
        }
        val q = chosen.single()
        assertEquals(scope.copy(kind = VodKind.MOVIE, yearFrom = 2020, minRating = 7.5,
            watchState = VideoWatchState.UNWATCHED, savedOnly = true), q)
        assertTrue(q.hasUnifiedFilters)
        assertTrue(q.unifiedSummary.contains("Voto da 7,5"))
        VideoMenu(activity, false, activity.lifecycleScope).unifiedOrder(q) { chosen += it }
        choose("Ordine personale")
        assertEquals(VideoOrder.CUSTOM, chosen.last().order)
        filters(chosen.last()).run {
            field("Preferiti")
            confirm()
        }
        assertFalse(chosen.last().savedOnly)
        assertEquals(VideoOrder.PLAYLIST, chosen.last().order)
        filters(chosen.last().copy(group = "Cinema", groupAliases = listOf("Cinéma"), personId = 123)).run {
            field("Azzera filtri")
            confirm()
        }
        assertEquals(scope, chosen.last())
    }

    @Test @Config(qualifiers = "w360dp-h640dp-port")
    fun phoneRemainingTimeCoexistsWithRuntimeWithoutChangingTheShelf() {
        val initial = VideoQuery(shelf = VideoShelf.CONTINUE, collapseSeries = false, details = false)
        filters(initial, true).run {
            field("Tempo residuo")
            choose("Entro 30 minuti")
            field("Durata")
            choose("Entro 90 minuti")
            confirm()
        }
        assertEquals(initial.copy(maxRemainingMinutes = 30, maxMinutes = 90), chosen.single())
        filters(chosen.single(), true).run {
            field("Azzera filtri")
            confirm()
        }
        assertEquals(initial, chosen.last())
    }

    @Test fun tvCountAndFacetsMatchOnlyTheRequestedCopyInsideSelectedLists() {
        val repo = PersonalPlaylistRepository(activity)
        repo.configureVideoMetadataForTests(TmdbClient(""))
        val catalog = OnlineCatalog { error("Unexpected connection") }
        val menu = VideoMenu(activity, false, activity.lifecycleScope)
        try {
            val source = runBlocking {
                val text = """#EXTM3U
                    |#EXTINF:-1 type="movie" tmdb-id="12" year="1995" language="it" quality="HD",Onda
                    |https://example.invalid/a.mp4
                    |#EXTINF:-1 type="movie" tmdb-id="12" year="1995" language="en" quality="4K",Onda UHD
                    |https://example.invalid/b.mp4""".trimMargin()
                repo.prepareFile(text.toByteArray()).use { repo.save("Prima", it) }
                val id = repo.videoSources.value.single()
                val other = """#EXTM3U
                    |#EXTINF:-1 type="movie" year="2012" language="fr" quality="FHD",Nebbia
                    |https://example.invalid/c.mp4""".trimMargin()
                repo.prepareFile(other.toByteArray()).use { repo.save("Seconda", it) }
                id
            }
            val scope = VideoQuery(unified = true, sources = setOf(source), details = false,
                services = setOf(VideoRules.personalKey(source)))
            val facets = UnifiedVideoFacets(activity, repo, emptySet(), catalog)
            runBlocking {
                assertEquals(listOf("en", "it"), facets.versions(scope, true))
                assertEquals(listOf("en", "it"), facets.versions(scope.copy(sources = null), true))
                assertEquals(emptyList<String>(), facets.versions(scope.copy(services = setOf("PLUTO")), true))
                assertEquals(listOf("HD"), facets.versions(scope.copy(language = "it"), false))
                assertEquals(listOf(1995), facets.years(scope).map { it.year })
                assertEquals(0, facets.count(scope.copy(language = "it", quality = "4K")))
                assertEquals(0, facets.count(scope.copy(sources = emptySet())))
            }
            menu.unifiedFilters(scope, { emptyList() }, repo, emptySet(), catalog) { chosen += it }
            val dialog = ShadowDialog.getLatestDialog()
            dialog.field("Lingua")
            choose("IT")
            dialog.field("Qualità")
            choose("HD")
            dialog.field("Anno di uscita")
            choose("Anni disponibili", "1995 · 1 titolo")
            val confirm = dialog.window!!.decorView.findViewWithTag<TextView>("video_filters_apply")
            awaitVideoUi { confirm.text.toString() == "Mostra 1 titolo" }
            dialog.confirm()
            assertEquals(scope.copy(language = "it", quality = "HD", yearFrom = 1995, yearTo = 1995), chosen.single())
        } finally {
            menu.close()
            repo.videoMetadata.close()
        }
    }

    @Test fun genresAreLoadedOnlyOnRequestAndCancelledOnDismiss() {
        var started = false
        var cancelled = false
        val menu = VideoMenu(activity, false, activity.lifecycleScope)
        menu.unifiedFilters(VideoQuery(), {
            started = true
            try { awaitCancellation() } finally { cancelled = true }
        }) { chosen += it }
        assertFalse(started)
        val filters = ShadowDialog.getLatestDialog()
        filters.field("Genere")
        awaitVideoUi { started }
        ShadowDialog.getLatestDialog().cancel()
        awaitVideoUi { cancelled }
        assertTrue(filters.isShowing)
        assertTrue(chosen.isEmpty())
        menu.close()
    }

    @Test @Config(qualifiers = "w320dp-h568dp-port")
    fun phoneDraftCanBeCancelledAndExactYearPersonAndUnknownDurationCanBeCombined() {
        val q = VideoQuery(minMinutes = 121, details = false)
        filters(q, true).run {
            field("Anno di uscita")
            choose("Decennio", "1990–1999")
            cancel()
        }
        assertTrue(chosen.isEmpty())
        filters(q, true).run {
            field("Anno di uscita")
            choose("Anno preciso", "1990–1999", "1997")
            field("Durata")
            choose("Senza durata")
            field("Cast e regia")
            val prompt = ShadowDialog.getLatestDialog()
            (prompt.window!!.decorView as ViewGroup).descendants.filterIsInstance<EditText>().single().setText(" Anna Rossi ")
            prompt.field("Cerca")
            confirm()
        }
        assertEquals(VideoQuery(yearFrom = 1997, yearTo = 1997, unknownDuration = true, person = "Anna Rossi",
            details = false), chosen.single())
        filters(chosen.single(), true).run {
            field("Anno di uscita")
            choose("Senza anno")
            field("Cast e regia")
            choose("Rimuovi persona")
            confirm()
        }
        assertEquals(VideoQuery(unknownYear = true, unknownDuration = true, details = false), chosen.last())
    }
}
