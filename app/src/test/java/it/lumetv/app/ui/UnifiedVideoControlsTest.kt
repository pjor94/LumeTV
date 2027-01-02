package it.lumetv.app.ui

import android.app.Dialog
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import androidx.lifecycle.lifecycleScope
import it.lumetv.app.data.VideoOrder
import it.lumetv.app.data.VideoProfiles
import it.lumetv.app.data.VideoQuery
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
