package it.lumetv.app.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.data.*
import it.lumetv.core.ResolvedStream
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
@Config(sdk = [35], qualifiers = "w960dp-h720dp-land")
class RakutenOnlineUiTest {
    private val controller by lazy { Robolectric.buildActivity(ComponentActivity::class.java).setup() }
    private val activity get() = controller.get()
    private val library by lazy { PersonalPlaylistRepository(activity).apply { configureVideoMetadataForTests(TmdbClient("")) } }
    private val store get() = RakutenProgress.get(activity)
    private lateinit var page: DetailPanelFixture
    private val selected get() = page.selected
    private val source = OnlineSource.RAKUTEN
    private val catalog = OnlineCatalog {
        object : NativeVod {
            override suspend fun browse(type: VodMediaType?, query: String, page: Int): NativePage = NativePage(emptyList())
            override suspend fun seasons(seriesId: String) = buildList {
                add(NativeSeason("one", "Stagione 1"))
                if (seriesId == "anthology") add(NativeSeason("two", "Stagione 2"))
            }
            override suspend fun episodes(seriesId: String, seasonId: String) = listOf(
                NativeEpisode("$seriesId~$seasonId~pilot", "Pilota", "Apertura $seasonId"),
                NativeEpisode("$seriesId~$seasonId~second", "Il ritorno")
            )
            override suspend fun resolve(id: String): ResolvedStream = error("Details must not resolve the stream")
        }
    }

    @After fun close() {
        controller.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
        library.videoMetadata.close()
    }

    private fun show(id: String, type: VodMediaType, autoplay: Boolean = false, mobile: Boolean = false) {
        val item = OnlineTitle(0, type, "Prova", 2024, "", "", "", setOf(source), mapOf(source to id))
        page = DetailPanelFixture(activity, library, catalog, mobile)
        page.open(VideoEntry.Card(online = item), autoplay)
    }

    private fun latest() = ShadowDialog.getLatestDialog().window!!.decorView

    private fun episode(index: Int, title: String, description: String? = null): View {
        fun row() = page.current()?.findViewWithTag<RecyclerView>("online_episodes")
            ?.findViewHolderForAdapterPosition(index)?.itemView
        awaitVideoUi {
            val item = row() ?: return@awaitVideoUi false
            item.isShown && item.findViewWithTag<TextView>("online_episode_title").text.toString() == title &&
                (description == null || item.findViewWithTag<TextView>("online_episode_description").text.toString() == description)
        }
        return requireNotNull(row())
    }

    private fun save(id: String, position: Long = 65_600) {
        val session = requireNotNull(store.session(id))
        store.enqueue(session, position, 900_000, isAd = false,
            seasonNumber = if ('~' in id) 1 else null, episodeNumber = if ('~' in id) 2 else null)
        store.release(session)
        runBlocking { store.flush() }
    }

    private fun assertGuestSelection(id: String, restart: Boolean = false, count: Int = 1) {
        awaitVideoUi { selected.size == count }
        val (channel, fromStart) = selected.last()
        assertTrue(channel.isRakuten)
        assertTrue(OnlineSettings.get(activity).authorized(channel))
        assertEquals(id, channel.key)
        assertTrue(channel.headers.isEmpty())
        assertEquals(restart, fromStart)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun servicesCanDisableAndReenableGuestPlaybackWithoutLogin() {
        val settings = OnlineSettings.get(activity)
        assertFalse(OnlineSettings.needsAccount(source))
        assertTrue(settings.active(source))
        OnlineServices.show(activity) { fail("Unexpected login") }
        val menu = latest()
        for (enable in listOf(false, true)) {
            menu.findViewWithTag<View>("online_source_RAKUTEN").performClick()
            val sheet = latest() as ViewGroup
            assertNull(sheet.findViewWithTag<View>("online_login"))
            assertFalse(sheet.descendants.filterIsInstance<OptionsRowView>().any { it.label.startsWith("Accedi") })
            sheet.findViewWithTag<View>("online_service_toggle").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(enable, settings.active(source))
            assertNull(shadowOf(activity).nextStartedActivity)
        }
    }

    @Test fun watchMovieHandsTheGuestTitleToLumeAfterTheFirstNotice() {
        show("film", VodMediaType.MOVIE)
        assertEquals("Guarda", (page.action("video_play") as TextView).text.toString())
        page.click("video_play")
        val accept = videoOption("Continua")
        assertTrue(selected.isEmpty())
        assertNull(shadowOf(activity).nextStartedActivity)
        accept.performClick()
        assertGuestSelection("film")
    }

    @Test fun cancelFromFeaturedPlayLeavesTheMovieOpenForSavingWithoutPlaying() {
        show("film", VodMediaType.MOVIE, autoplay = true)
        videoOption("Annulla").performClick()
        page.click("video_saved")
        assertTrue(page.action("video_saved").isSelected)
        assertEquals("film", OnlineFavorites.list(activity).single().nativeIds[source])
        page.click("video_saved")
        assertTrue(OnlineFavorites.list(activity).isEmpty())
        assertTrue(selected.isEmpty())
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun choosingAnEpisodeHandsTheChosenSeasonAndEpisodeToLume() {
        show("anthology", VodMediaType.TV)
        episode(0, "Pilota", "Apertura one")
        assertEquals("Stagione 2", (page.action("online_season_1") as TextView).text.toString())
        page.click("online_season_1")
        val pilot = episode(0, "Pilota", "Apertura two")
        assertFalse(pilot.findViewWithTag<View>("online_episode_restart").isShown)
        pilot.findViewWithTag<View>("online_episode_play").performClick()
        videoOption("Continua").performClick()
        assertGuestSelection("anthology~two~pilot")
    }

    @Test fun disablingTheSourceWhileTheNoticeIsOpenBlocksPlayback() {
        show("film", VodMediaType.MOVIE)
        page.click("video_play")
        val accept = videoOption("Continua")
        OnlineSettings.get(activity).setEnabled(source, false)
        accept.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(selected.isEmpty())
        assertNull(shadowOf(activity).nextStartedActivity)
        val prefs = activity.getSharedPreferences("online_video_sources", Context.MODE_PRIVATE)
        assertFalse(prefs.getBoolean("rakuten_privacy_notice_v1", false))
    }

    @Test fun cancelKeepsTheNoticeAndContinueRemembersItWithoutForgettingTheRestartChoice() {
        save("film")
        show("film", VodMediaType.MOVIE)
        awaitVideoUi { page.text("video_play") == "Riprendi" && page.text("video_resume")?.contains("1:05") == true }
        page.click("video_play")
        videoOption("Annulla").performClick()
        assertTrue(selected.isEmpty())
        page.click("video_more_actions")
        page.click("video_restart")
        videoOption("Continua").performClick()
        assertGuestSelection("film", restart = true)
        page.resume()
        page.click("video_play")
        assertGuestSelection("film", count = 2)
    }

    @Test fun mobileOffersRestartEvenForAnOnlinePositionUnderFiveSeconds() {
        save("film", 3_800)
        show("film", VodMediaType.MOVIE, mobile = true)
        awaitVideoUi { page.text("video_play") == "Riprendi" && page.text("video_resume") == "Riprendi da 0:03" }
        page.click("video_restart")
        videoOption("Continua").performClick()
        assertGuestSelection("film", restart = true)
    }

    @Test fun lastEpisodeIsMarkedAndTheChosenEpisodeRetainsItsStableId() {
        save("show~one~second")
        show("show", VodMediaType.TV)
        val last = episode(1, "Il ritorno")
        assertEquals("Riprendi da 1:05", last.findViewWithTag<TextView>("online_episode_position").text.toString())
        assertTrue(last.findViewWithTag<View>("online_episode_restart").isShown)
        last.findViewWithTag<View>("online_episode_play").performClick()
        videoOption("Continua").performClick()
        assertGuestSelection("show~one~second")
        page.resume()
        episode(1, "Il ritorno").findViewWithTag<View>("online_episode_restart").performClick()
        assertGuestSelection("show~one~second", restart = true, count = 2)
    }

    @Test fun clearRequiresConfirmationAndWatchNextIsOptionalOnTv() {
        save("film")
        shadowOf(activity.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
        OnlineServices.show(activity) { fail("Unexpected login") }
        latest().findViewWithTag<View>("online_source_RAKUTEN").performClick()
        val sheet = latest()
        assertFalse(RakutenWatchNext.enabled(activity))
        assertNotNull(sheet.findViewWithTag<View>("rakuten_watch_next"))
        sheet.findViewWithTag<View>("rakuten_clear_progress").performClick()
        latest().findViewWithTag<View>("rakuten_cancel_clear").performClick()
        assertNotNull(runBlocking { store.read("film") })
        sheet.findViewWithTag<View>("rakuten_clear_progress").performClick()
        val confirm = ShadowDialog.getLatestDialog()
        latest().findViewWithTag<View>("rakuten_confirm_clear").performClick()
        awaitVideoUi { !confirm.isShowing }
        assertNull(runBlocking { store.read("film") })
    }
}
