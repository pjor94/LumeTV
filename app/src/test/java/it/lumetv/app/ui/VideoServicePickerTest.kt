package it.lumetv.app.ui

import android.app.Dialog
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.core.view.descendants
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.data.*
import it.lumetv.core.VodMediaType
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
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w880dp-h540dp-land")
class VideoServicePickerTest {
    private val controller by lazy { Robolectric.buildActivity(ComponentActivity::class.java).setup() }
    private val activity get() = controller.get()
    private val library by lazy {
        PersonalPlaylistRepository(activity).apply { configureVideoMetadataForTests(TmdbClient("")) }
    }
    private val pair = setOf(OnlineSource.PLUTO, OnlineSource.NEXO)
    private data class Read(val service: OnlineSource, val text: String, val page: Int)
    private val reads = CopyOnWriteArrayList<Read>()
    private lateinit var panel: UnifiedVideoPanel
    private val button get() = panel.view.findViewWithTag<TextView>("online_settings")
    private val grid get() = panel.view.findViewWithTag<RecyclerView>("online_grid")
    private val adapter get() = grid.adapter as UnifiedVideoGrid
    private val cards get() = adapter.currentList.filterIsInstance<VideoEntry.Card>()

    @After fun close() {
        if (::panel.isInitialized) {
            panel.close()
            library.videoMetadata.close()
        }
        controller.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun mount(mobile: Boolean = false, saved: Bundle? = null) {
        val catalog = OnlineCatalog { service ->
            object : NativeVod {
                override suspend fun browse(type: VodMediaType?, query: String, page: Int): NativePage {
                    reads += Read(service, query, page)
                    // Distinct titles for each source. No artwork or La7 programme lookups.
                    val count = when {
                        service in pair -> if (page == 1) 24 else 3
                        service == OnlineSource.RAKUTEN -> 1
                        else -> 0
                    }
                    return NativePage((1..count).map {
                        val id = "${service.name}-$page-$it"
                        NativeTitle(id, VodMediaType.MOVIE, "Stella $id")
                    }, more = service in pair && page == 1)
                }
                override suspend fun seasons(seriesId: String): Nothing = error("Unexpected season request")
                override suspend fun episodes(seriesId: String, seasonId: String): Nothing = error("Unexpected episodes")
                override suspend fun resolve(id: String): Nothing = error("Unexpected playback")
            }
        }
        panel = UnifiedVideoPanel(activity, activity.lifecycleScope, mobile, library,
            VideoArtworkRepository(activity, library, HttpClient(), activity.lifecycleScope),
            saved, {}, {}, {}, { _, _ -> error("Unexpected title selection") }, catalog, {})
        activity.setContentView(panel.view)
        panel.resume()
    }

    private fun latest(): Dialog {
        awaitVideoUi { ShadowDialog.getLatestDialog()?.isShowing == true }
        return ShadowDialog.getLatestDialog()
    }

    private fun picker(): Dialog {
        assertTrue(button.performClick())
        return latest()
    }

    private fun Dialog.box(key: String) =
        requireNotNull(window!!.decorView.findViewWithTag<CheckBox>("video_service_$key"))

    private fun Dialog.toggle(key: String) {
        val item = box(key)
        val before = item.isChecked
        assertTrue(item.performClick())
        assertNotEquals(before, item.isChecked)
        assertTrue(isShowing)
    }

    private val Dialog.confirm get() = window!!.decorView.findViewWithTag<View>("video_services_apply")
    private fun Dialog.applySelection() {
        assertTrue(confirm.isEnabled)
        assertTrue(confirm.performClick())
        awaitVideoUi { !isShowing }
    }

    private fun selectPair() {
        picker().run {
            assertTrue(box("all").isChecked)
            toggle("all")
            assertFalse(confirm.isEnabled)
            pair.forEach { toggle(it.name) }
            assertFalse(box("all").isChecked)
            applySelection()
        }
        awaitVideoUi { button.text.toString() == "Servizi (2)" && cards.size == 48 }
        assertEquals(pair, cards.mapNotNull { it.online?.sources?.singleOrNull() }.toSet())
    }

    @Test fun tvDraftCanBeCancelledAndAllIsDistinctFromAnExplicitSet() {
        val menu = VideoMenu(activity, false, activity.lifecycleScope)
        val options = linkedMapOf("PLUTO" to "Pluto TV", "NEXO" to "Nexo TV", "personal" to "Le mie liste")
        val applied = mutableListOf<Set<String>?>()
        var management = 0
        fun open(): Dialog {
            menu.services(options, setOf("PLUTO"), { management++ }) { applied.add(it) }
            return latest()
        }
        open().run {
            assertTrue(box("NEXO").requestFocusFromTouch())
            toggle("NEXO")
            assertTrue(box("NEXO").hasFocus())
            toggle("PLUTO")
            assertTrue(applied.isEmpty())
            cancel()
        }
        assertTrue(applied.isEmpty())
        open().run {
            assertTrue(box("PLUTO").isChecked)
            assertFalse(box("NEXO").isChecked)
            toggle("NEXO")
            toggle("personal")
            applySelection()
        }
        assertEquals(options.keys, applied.single())
        open().run {
            toggle("all")
            assertTrue(options.keys.all { box(it).isChecked })
            applySelection()
        }
        assertEquals(2, applied.size)
        assertNull(applied.last())
        open().run {
            toggle("NEXO")
            window!!.decorView.findViewWithTag<View>("video_services_manage").performClick()
        }
        assertEquals(1, management)
        assertEquals(2, applied.size)
        menu.close()
    }

    @Test fun tvSelectsSpecificListsAcrossPagesWithoutLosingUnavailableOnes() {
        val menu = VideoMenu(activity, false, activity.lifecycleScope)
        val options = linkedMapOf("PLUTO" to "Pluto TV", VideoRules.PERSONAL to "Le mie liste")
        val names = (1..52).associate { "id$it" to if (it <= 2) "Cinema" else "Lista $it" }
        val applied = mutableListOf<Set<String>?>()
        fun open(current: Set<String>?): Dialog {
            menu.services(options, current, lists = names, manage = {}) { applied += it }
            return latest()
        }
        fun Dialog.children(): Dialog {
            assertTrue(window!!.decorView.findViewWithTag<View>("video_service_lists").performClick())
            return latest()
        }
        fun Dialog.accept() {
            assertTrue(window!!.decorView.findViewWithTag<View>("video_lists_apply").performClick())
        }
        val selected = setOf("PLUTO", "personal:id1", "personal:missing")
        open(selected).run {
            assertFalse(box("all").isChecked)
            assertFalse(box("personal").isChecked)
            children().run {
                assertEquals("Cinema · 1", box("personal:id1").text.toString())
                assertEquals("Cinema · 2", box("personal:id2").text.toString())
                assertTrue(box("personal:id1").isChecked)
                toggle("personal:id2")
                val next = (window!!.decorView as ViewGroup).descendants.filterIsInstance<TextView>()
                    .single { it.text.toString() == "Altre liste · 50 di 53" }
                assertTrue(next.performClick())
                assertTrue(box("personal:missing").isChecked)
                toggle("personal:id52")
                val query = window!!.decorView.findViewWithTag<EditText>("video_lists_search")
                query.setText("cinema")
                assertTrue(box("personal:id2").isChecked)
                accept()
            }
            assertTrue(applied.isEmpty())
            applySelection()
        }
        assertEquals(selected + setOf("personal:id2", "personal:id52"), applied.single())
        open(applied.single()).run {
            children().run {
                toggle("personal:id1")
                cancel()
            }
            applySelection()
        }
        assertEquals(applied.first(), applied.last())
        open(applied.last()).run {
            toggle("personal")
            assertFalse(box("all").isChecked)
            applySelection()
        }
        assertEquals(options.keys, applied.last())
        menu.close()
    }

    @Test fun tvSearchAndInfiniteScrollUseOnlyTheAppliedServices() {
        val settings = OnlineSettings.get(activity)
        val enabled = settings.enabled.value
        mount(saved = Bundle().apply { putString("online_tab", "MOVIE") })
        awaitVideoUi { cards.size == 49 }
        selectPair()
        assertEquals(enabled, settings.enabled.value)
        reads.clear()
        picker().run {
            toggle("NEXO")
            toggle("RAKUTEN")
            cancel()
        }
        assertEquals("Servizi (2)", button.text.toString())
        assertTrue(reads.isEmpty())
        panel.view.findViewWithTag<View>("online_find").performClick()
        panel.view.findViewWithTag<EditText>("online_search").setText("Stella")
        awaitVideoUi { reads.size >= 2 && cards.size == 48 }
        grid.scrollToPosition(47)
        awaitVideoUi { cards.size == 54 }
        assertEquals(4, reads.size)
        assertEquals(pair.flatMap { listOf(Read(it, "Stella", 1), Read(it, "Stella", 2)) }.toSet(), reads.toSet())
        assertEquals(54, cards.distinctBy { it.key }.size)
        settings.setEnabled(OnlineSource.NEXO, false)
        awaitVideoUi { cards.isNotEmpty() && cards.all { it.online?.sources == setOf(OnlineSource.PLUTO) } }
        assertEquals("Stella", panel.view.findViewWithTag<EditText>("online_search").text.toString())
    }

    @Test @Config(qualifiers = "w392dp-h780dp-port")
    fun phoneReopensTheSelectionForItsProfileAndCanMixItWithPersonalTitles() {
        runBlocking {
            val text = "#EXTM3U\n#EXTINF:-1 type=\"movie\" year=\"2024\",Cinema locale\nhttps://example.invalid/1.mp4"
            library.prepareFile(text.toByteArray()).use { library.save("Cinema", it) }
        }
        mount(mobile = true, saved = Bundle().apply { putString("online_tab", "MOVIE") })
        awaitVideoUi { cards.any { it.personal.isNotEmpty() } }
        selectPair()
        assertTrue(cards.none { it.personal.isNotEmpty() })
        panel.close()
        mount(mobile = true)
        // A persistent source filter still lands on the unified home. Use Film for exact page counts.
        awaitVideoUi { adapter.currentList.firstOrNull() is VideoEntry.Carousel }
        panel.view.findViewWithTag<View>("online_tab_MOVIE").performClick()
        awaitVideoUi { button.text.toString() == "Servizi (2)" && cards.size == 48 }
        picker().run {
            assertTrue(pair.all { box(it.name).isChecked })
            assertFalse(box("personal").isChecked)
            toggle("personal")
            applySelection()
        }
        awaitVideoUi { cards.size == 49 && cards.any { it.personal.isNotEmpty() } }
        assertEquals("Cinema locale", cards.single { it.personal.isNotEmpty() }.name)
        val state = Bundle().also(panel::save)
        panel.close()
        mount(mobile = true, saved = state)
        awaitVideoUi { cards.size == 49 && cards.any { it.personal.isNotEmpty() } }
        panel.close()
        val profiles = VideoProfiles.get(activity)
        val next = profiles.save("Ospite", kids = false)
        runBlocking { assertTrue(profiles.select(next.id)) }
        mount(mobile = true)
        panel.view.findViewWithTag<View>("online_tab_MOVIE").performClick()
        picker().run {
            assertTrue(box("all").isChecked)
            toggle("all")
            toggle("RAKUTEN")
            applySelection()
        }
        awaitVideoUi { cards.singleOrNull()?.online?.sources == setOf(OnlineSource.RAKUTEN) }
        // Even a saved screen from another profile must not override this profile's preferences.
        panel.close()
        mount(mobile = true, saved = state)
        panel.view.findViewWithTag<View>("online_tab_MOVIE").performClick()
        awaitVideoUi { cards.singleOrNull()?.online?.sources == setOf(OnlineSource.RAKUTEN) }
        val draft = picker()
        draft.toggle("NEXO")
        runBlocking { assertTrue(profiles.select(VideoProfiles.DEFAULT)) }
        awaitVideoUi { !draft.isShowing }
        panel.view.findViewWithTag<View>("online_tab_MOVIE").performClick()
        awaitVideoUi { cards.size == 49 && cards.any { it.personal.isNotEmpty() } }
        picker().run {
            assertTrue(box("personal").isChecked)
            assertTrue(pair.all { box(it.name).isChecked })
            assertFalse(box("RAKUTEN").isChecked)
            cancel()
        }
    }

    @Test @Config(qualifiers = "w360dp-h720dp-port")
    fun phoneManualListSelectionSurvivesRenameTemporaryDisableAndANewImport() {
        val prefs = VideoProfiles.get(activity).prefs
        fun save(id: Int) = runBlocking {
            val text = "#EXTM3U\n#EXTINF:-1 type=\"movie\" year=\"2024\",Film $id\nhttps://example.invalid/$id.mp4"
            library.prepareFile(text.toByteArray()).use { library.save("Cinema $id", it) }
        }
        val a = save(1)
        val b = save(2)
        val c = save(3)
        VideoRules.setServices(prefs, setOf(VideoRules.PERSONAL))
        mount(mobile = true, saved = Bundle().apply { putString("online_tab", "MOVIE") })
        awaitVideoUi { cards.size == 3 }
        picker().run {
            assertTrue(box("personal").isChecked)
            window!!.decorView.findViewWithTag<View>("video_service_lists").performClick()
            latest().run {
                toggle(VideoRules.personalKey(b))
                window!!.decorView.findViewWithTag<View>("video_lists_apply").performClick()
            }
            applySelection()
        }
        fun visible() = cards.flatMap { it.personal }.mapTo(hashSetOf()) { it.source }
        val scoped = setOf(VideoRules.personalKey(a), VideoRules.personalKey(c))
        awaitVideoUi { visible() == setOf(a, c) }
        assertEquals(scoped, VideoRules.services(prefs))
        runBlocking {
            library.rename(a, "Rinominata")
            library.setEnabled(c, false)
        }
        save(4)
        awaitVideoUi { visible() == setOf(a) }
        assertTrue(button.contentDescription.toString().contains("Rinominata"))
        assertEquals(scoped, VideoRules.services(prefs))
        runBlocking { library.setEnabled(c, true) }
        awaitVideoUi { visible() == setOf(a, c) }
        assertTrue(reads.isEmpty())
    }

    @Test fun anUnavailableSelectionNeverSilentlyExpandsToAllServices() {
        val settings = OnlineSettings.get(activity)
        val profiles = VideoProfiles.get(activity)
        val chosen = setOf(OnlineSource.NEXO.name)
        VideoRules.setServices(profiles.prefs, chosen)
        settings.setEnabled(OnlineSource.NEXO, false)
        mount(saved = Bundle().apply { putString("online_tab", "MOVIE") })
        awaitVideoUi { button.isSelected && panel.view.findViewWithTag<TextView>("online_status").text.isBlank() }
        assertTrue(cards.isEmpty())
        assertTrue(reads.isEmpty())
        assertEquals(chosen, VideoRules.services(profiles.prefs))
        picker().run {
            assertFalse(confirm.isEnabled)
            cancel()
        }
        settings.setEnabled(OnlineSource.NEXO, true)
        awaitVideoUi { cards.isNotEmpty() && cards.all { it.online?.sources == setOf(OnlineSource.NEXO) } }
        assertEquals(setOf(OnlineSource.NEXO), reads.map { it.service }.toSet())
        picker().run {
            toggle("all")
            applySelection()
        }
        assertNull(VideoRules.services(profiles.prefs))
        awaitVideoUi { !button.isSelected && cards.any { it.online?.sources == setOf(OnlineSource.RAKUTEN) } }
    }
}
