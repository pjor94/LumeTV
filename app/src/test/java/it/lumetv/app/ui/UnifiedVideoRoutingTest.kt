package it.lumetv.app.ui

import android.app.Dialog
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import it.lumetv.app.data.*
import it.lumetv.core.VodKind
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w880dp-h540dp-land")
class UnifiedVideoRoutingTest {
    private val controller by lazy { Robolectric.buildActivity(ComponentActivity::class.java).setup() }
    private val activity get() = controller.get()
    private val prefs get() = VideoProfiles.get(activity).prefs
    private val library by lazy {
        PersonalPlaylistRepository(activity).apply { configureVideoMetadataForTests(TmdbClient("")) }
    }
    private val catalog = OnlineCatalog {
        object : NativeVod {
            override suspend fun browse(type: VodMediaType?, query: String, page: Int) = NativePage(emptyList())
            override suspend fun seasons(seriesId: String): Nothing = error("Unexpected season request")
            override suspend fun episodes(seriesId: String, seasonId: String): Nothing = error("Unexpected episodes")
            override suspend fun resolve(id: String): Nothing = error("Unexpected playback")
        }
    }

    @After fun close() {
        controller.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
        library.videoMetadata.close()
    }

    private fun mount(mobile: Boolean, onlyPersonal: Boolean = false, state: Bundle? = null): VideoCatalogPanel {
        runBlocking {
            val text = "#EXTM3U\n#EXTINF:-1 type=\"movie\" year=\"2024\",Cinema locale\nhttps://example.invalid/1.mp4"
            library.prepareFile(text.toByteArray()).use { library.save("Cinema", it) }
        }
        if (onlyPersonal) VideoRules.setServices(prefs, setOf(VideoRules.PERSONAL))
        val host = CatalogPanelHost.get(activity)
        val panel = VideoCatalogPanel(
            activity, activity.lifecycleScope, library,
            VideoArtworkRepository(activity, library, HttpClient(), activity.lifecycleScope),
            toggleFavorite = {}, choose = { _, _ -> error("Unexpected playback") }, mobile = mobile,
            host = host, saved = state, catalog = catalog
        )
        host.push(panel.view, panel::close)
        return panel
    }

    private fun VideoCatalogPanel.control(tag: String): View {
        awaitVideoUi { view.findViewWithTag<View>(tag)?.isShown == true }
        return requireNotNull(view.findViewWithTag(tag))
    }

    private fun VideoCatalogPanel.services(tag: String): Dialog {
        assertTrue(control(tag).performClick())
        awaitVideoUi { ShadowDialog.getLatestDialog()?.isShowing == true }
        return ShadowDialog.getLatestDialog()
    }

    private fun Dialog.box(key: String) = window!!.decorView.findViewWithTag<CheckBox>("video_service_$key")
    private fun Dialog.applyServices() {
        assertTrue(window!!.decorView.findViewWithTag<View>("video_services_apply").performClick())
        awaitVideoUi { !isShowing }
    }

    @Test fun tvUsesOneCatalogueAcrossPersonalAndMixedSelections() {
        val panel = mount(mobile = false, onlyPersonal = true)
        val root = panel.control("online_catalog")
        assertNull(panel.view.findViewWithTag<View>("video_home"))
        assertEquals("Profili", (panel.control("online_profiles") as TextView).text.toString())
        panel.control("online_categories")
        panel.control("online_collections")
        panel.services("online_settings").run {
            assertTrue(box(VideoRules.PERSONAL).isChecked)
            assertFalse(box("all").isChecked)
            applyServices()
        }
        assertFalse(panel.back())
        assertSame(root, panel.control("online_catalog"))
        panel.services("online_settings").run {
            box("all").performClick()
            applyServices()
        }
        panel.control("online_catalog")
        assertNull(VideoRules.services(prefs))
        assertFalse(panel.back())
    }

    @Test @Config(qualifiers = "w320dp-h568dp-port")
    fun phoneFilmTabUsesFullPlaylistControlsAndCanReturnToMixedSources() {
        val panel = mount(mobile = true)
        VideoRules.rememberOrder(prefs, VideoQuery(kind = VodKind.MOVIE, order = VideoOrder.ADDED))
        val root = panel.control("online_catalog")
        panel.control("online_tab_MOVIE").performClick()
        panel.services("online_settings").run {
            box("all").performClick()
            box(VideoRules.PERSONAL).performClick()
            applyServices()
        }
        panel.control("online_grid")
        assertTrue(panel.control("online_sort").contentDescription.toString().contains("Aggiunti di recente"))
        assertEquals(setOf(VideoRules.PERSONAL), VideoRules.services(prefs))
        assertSame(root, panel.control("online_catalog"))
        panel.services("online_settings").run {
            box(OnlineSource.PLUTO.name).performClick()
            applyServices()
        }
        assertTrue(panel.control("online_tab_MOVIE").isSelected)
        assertEquals(setOf(VideoRules.PERSONAL, OnlineSource.PLUTO.name), VideoRules.services(prefs))
        assertNull(panel.view.findViewWithTag<View>("video_grid"))
    }

    @Test fun previousPersonalHomeRestoresAsUnifiedHomeEvenWithAListOnlyProfile() {
        val state = Bundle().apply {
            putBoolean("video_personal_home", true)
            putString("video_profile", VideoProfiles.DEFAULT)
            putBundle("video_home", Bundle().apply { putInt("anchor_position", 0) })
        }
        val panel = mount(mobile = false, onlyPersonal = true, state = state)
        panel.control("video_featured")
        panel.control("online_collections")
        assertNull(panel.view.findViewWithTag<View>("video_home"))
        assertNull(panel.view.findViewWithTag<View>("video_grid"))
    }

    @Test @Config(qualifiers = "w360dp-h720dp-port")
    fun restoredTextRuleDoesNotLeaveAHiddenSearchAfterChangingTab() {
        val row = Bundle().apply {
            putString("kind", "online")
            putString("online_rule", "Classici")
            putString("online_search", "Mai presente")
            putBoolean("online_editing", false)
            putStringArrayList("online_scope", arrayListOf(VideoRules.PERSONAL))
        }
        val state = Bundle().apply { putParcelableArrayList("video_routes", arrayListOf(row)) }
        val panel = mount(mobile = true, onlyPersonal = true, state = state)
        val search = panel.view.findViewWithTag<TextView>("online_search")
        assertFalse(search.isShown)
        panel.control("online_tab_MOVIE").performClick()
        awaitVideoUi { search.text.isEmpty() }
        val save = Bundle().also(panel::save)
        @Suppress("DEPRECATION")
        val nested = requireNotNull(save.getParcelableArrayList<Bundle>("video_routes")).single()
        assertTrue(nested.getString("online_search").isNullOrEmpty())
        assertNull(nested.getString("online_rule"))
        assertEquals("MOVIE", nested.getString("online_tab"))
    }

    @Test fun detailsShowNativeFactsWithTmdbDisabledAndRetainThemOnRestore() {
        val source = OnlineSource.RAKUTEN
        val facts = NativeFacts(seconds = 5400, people = listOf("Anna Rossi"), countries = listOf("Italia"),
            languages = listOf("it"), subtitles = listOf("en"), certificate = "12+",
            score = 7.5, scoreSource = "IMDb", votes = 104)
        val title = OnlineTitle(0, VodMediaType.MOVIE, "Orizzonte", 2021, "", "", "",
            setOf(source), mapOf(source to "orizzonte"), facts = facts, genres = listOf("Azione"))
        val page = DetailPanelFixture(activity, library, catalog)
        page.open(VideoEntry.Card(online = title))
        val labels = page.text("video_service_facts").orEmpty()
        for (text in listOf("12+", "Anna Rossi", "Italia", "Audio", "Sottotitoli", "IMDb", "7,5/10", "104 voti")) {
            assertTrue(labels, labels.contains(text))
        }
        val selection = TitleSelection(title, emptyList(), source.name)
        val state = Bundle().also(selection::save)
        val restored = runBlocking { TitleSelection.restore(state, library, OnlineSettings.get(activity)) }
        assertEquals(selection, restored)
        val row = requireNotNull(restored).display()
        assertEquals(5_400_000L, row.duration)
        assertEquals(title.genres, row.genres)
        assertTrue(page.selected.isEmpty())
    }

    @Test fun justWatchKeepsAlternativeEditionsAndOnlyPlaysWhenSelected() {
        val settings = OnlineSettings.get(activity)
        val jw = OnlineSource.JUSTWATCH
        val other = OnlineSource.WEDOTV
        settings.setEnabled(jw, true)
        val title = OnlineTitle(0, VodMediaType.MOVIE, "Orizzonte", 2021, "", "", "",
            setOf(jw, other), mapOf(jw to "tm123", other to "orizzonte"))
        val local = VideoItem("1", "list", title.title, VodKind.MOVIE)
        val sole = title.copy(sources = setOf(jw), nativeIds = mapOf(jw to "tm123"))
        assertEquals(local, TitleSelection.create(sole, listOf(local), settings)?.local)
        assertEquals(jw, TitleSelection.create(sole, emptyList(), settings)?.service)
        val initial = requireNotNull(TitleSelection.create(title, listOf(local), settings))
        assertEquals(other, initial.service)
        assertEquals(jw, initial.online?.nativeIds?.keys?.first())
        assertNull(initial.nativeDetails)
        val page = DetailPanelFixture(activity, library, catalog)
        page.open(VideoEntry.Card(online = title))
        awaitVideoUi { page.text("video_play") == "Guarda" }
        page.click("video_sources")
        videoOption(jw.label).performClick()
        awaitVideoUi { page.current()?.findViewWithTag<View>("video_play")?.contentDescription?.toString() ==
            "Guarda, Orizzonte, JustWatch TV Free" }
        assertEquals("Guarda", page.text("video_play"))
        assertTrue(page.selected.isEmpty())
        page.click("video_play")
        awaitVideoUi { page.selected.size == 1 }
        assertEquals("vod:JUSTWATCH:tm123", page.selected.single().first.id)
    }

    @Test fun changingServiceNeverClaimsAudioOrRuntimeFromAnotherEdition() {
        val first = OnlineSource.RAKUTEN
        val other = OnlineSource.PLUTO
        val title = OnlineTitle(0, VodMediaType.MOVIE, "Orizzonte", 2021, "", "", "",
            setOf(first, other), mapOf(first to "orizzonte", other to "orizzonte2"),
            facts = NativeFacts(seconds = 5400, languages = listOf("it")))
        val selection = TitleSelection(title, emptyList(), other.name)
        val state = Bundle().also(selection::save)
        val restored = requireNotNull(runBlocking { TitleSelection.restore(state, library, OnlineSettings.get(activity)) })
        assertNull(restored.nativeDetails)
        assertEquals(0L, restored.display().duration)
        assertEquals(5_400_000L, restored.copy(selected = first.name).display().duration)
    }
}
