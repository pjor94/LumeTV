package it.lumetv.app.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import androidx.lifecycle.lifecycleScope
import it.lumetv.app.data.*
import it.lumetv.core.Channel
import it.lumetv.core.PlaybackMode
import it.lumetv.core.PlaybackTarget
import it.lumetv.core.VodLookupQuery
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleCandidate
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
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.TimeUnit

/** The real retained catalogue route, with only the service data and playback destination replaced. */
internal class DetailPanelFixture(
    activity: ComponentActivity, library: PersonalPlaylistRepository, catalog: OnlineCatalog,
    mobile: Boolean = false
) {
    val selected = mutableListOf<Pair<Channel, Boolean>>()
    private val host = CatalogPanelHost.get(activity)
    private val channels = ChannelRepository(activity, HttpClient())
    private val panel = VideoCatalogPanel(
        activity, activity.lifecycleScope, library, VideoArtworkRepository(activity, library, HttpClient(), activity.lifecycleScope),
        toggleFavorite = { channels.toggleVideoFavorite(it) },
        choose = { channel, restart -> selected += channel to restart },
        mobile = mobile, host = host, catalog = catalog
    )

    init { host.push(panel.view, panel::close) }

    fun select(card: VideoEntry.Card, autoplay: Boolean = false) {
        awaitVideoUi { panel.view.findViewWithTag<View>("online_catalog")?.isShown == true }
        panel.openTitle(card, autoplay)
    }

    fun open(card: VideoEntry.Card, autoplay: Boolean = false) {
        select(card, autoplay)
        awaitVideoUi { current() != null }
    }

    fun resume() {
        assertTrue(host.resume())
        panel.refresh()
        awaitVideoUi { current() != null }
    }

    fun current() = panel.view.descendants.firstOrNull { it.tag == "video_detail" && it.isShown } as? ViewGroup
    fun action(tag: String): View {
        awaitVideoUi { current()?.findViewWithTag<View>(tag)?.let { it.isShown && it.isEnabled && it.isClickable } == true }
        return requireNotNull(current()?.findViewWithTag<View>(tag))
    }

    fun text(tag: String): String? = current()?.findViewWithTag<TextView>(tag)?.text?.toString()
    fun click(tag: String) { assertTrue(action(tag).performClick()) }
}

internal fun awaitVideoUi(condition: () -> Boolean) {
    // Background catalogue work is real. Advance frames so the RecyclerView can bind its holders.
    repeat(350) {
        shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
        if (condition()) return
        Thread.sleep(8)
    }
    assertTrue(condition())
}

internal fun videoOption(label: String): OptionsRowView {
    fun find() = (ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView as? ViewGroup)
        ?.descendants?.filterIsInstance<OptionsRowView>()?.firstOrNull { it.label == label && it.isShown }
    awaitVideoUi { find() != null }
    return requireNotNull(find())
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w960dp-h720dp-land")
class UnifiedVideoDetailTest {
    private val controller by lazy { Robolectric.buildActivity(ComponentActivity::class.java).setup() }
    private val activity get() = controller.get()
    private var metadata = false
    private val library by lazy {
        PersonalPlaylistRepository(activity).apply {
            configureVideoMetadataForTests(object : TmdbService {
                override val configured = this@UnifiedVideoDetailTest.metadata
                override suspend fun search(query: VodLookupQuery) =
                    listOf(VodTitleCandidate(51, query.type, query.title, year = query.year))
                override suspend fun details(type: VodMediaType, id: Int) = TmdbMetadata(
                    id, type, "Orizzonte", 2023, "Trama di prova", cast = listOf("Anna Rossi"),
                    people = listOf(TmdbPerson(81, "Anna Rossi", "Sara")),
                    trailers = listOf(TmdbTrailer("AAAAAAAAAAA", "YouTube", "it", official = true))
                )
            })
        }
    }
    private val source = OnlineSource.RAKUTEN
    private val film = OnlineTitle(0, VodMediaType.MOVIE, "Orizzonte", 2023, "Trama del servizio",
        "", "", setOf(source), mapOf(source to "orizzonte"))
    private val catalog = OnlineCatalog {
        object : NativeVod {
            override suspend fun browse(type: VodMediaType?, query: String, page: Int) = NativePage(emptyList())
            override suspend fun seasons(seriesId: String): List<NativeSeason> = error("Unexpected season request")
            override suspend fun episodes(seriesId: String, seasonId: String): List<NativeEpisode> = error("Unexpected episodes")
            override suspend fun resolve(id: String): Nothing = error("The details page must not start a stream")
        }
    }

    @After fun close() {
        controller.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
        library.videoMetadata.close()
    }

    private fun videos() = runBlocking {
        val text = """
            #EXTM3U
            #EXTINF:-1 type="movie" year="2023" plot="Trama della lista",Orizzonte
            https://example.invalid/1.mp4
            #EXTINF:-1 type="series",Orbita S01E01
            https://example.invalid/2.mp4
            #EXTINF:-1 type="series",Orbita S01E02
            https://example.invalid/3.mp4
        """.trimIndent()
        val id = library.prepareFile(text.toByteArray()).use { library.save("Cinema", it) }
        library.videos(VideoQuery(source = id, details = false)).rows
    }

    private fun show(video: VideoItem, service: OnlineTitle? = null, mobile: Boolean = false) =
        DetailPanelFixture(activity, library, catalog, mobile).apply {
            open(VideoEntry.Card(online = service, personal = listOf(video)))
        }

    @Test fun personalFilmLoadsDetailsSavesAndRestartsWithoutUsingAService() {
        val movie = videos().single { !it.isSeries }
        PersonalPlaybackStore.get(activity).write(movie.source, PlaybackTarget(movie.id, PlaybackMode.VOD), 65_600, 600_000)
        val page = show(movie, mobile = true)
        assertNull(page.current()?.findViewWithTag<View>("video_sources")?.takeIf { it.isShown })
        awaitVideoUi { page.text("video_plot") == "Trama della lista" && page.text("video_play") == "Riprendi" }
        assertTrue(page.text("video_resume")?.contains("1:05") == true)
        page.click("video_saved")
        awaitVideoUi { page.text("video_saved") == "Rimuovi dalla mia lista" }
        page.click("video_restart")
        awaitVideoUi { page.selected.size == 1 }
        val (channel, restart) = page.selected.single()
        assertTrue(channel.isPersonal && restart)
        assertEquals(movie.id, channel.id)
    }

    @Test fun continuingAMixedMovieOpensTheEditionWithProgress() {
        val movie = videos().single { !it.isSeries }
        PersonalPlaybackStore.get(activity).write(movie.source, PlaybackTarget(movie.id, PlaybackMode.VOD), 65_600, 600_000)
        val page = DetailPanelFixture(activity, library, catalog, mobile = true)
        page.open(VideoEntry.Card(film, listOf(movie.copy(position = 65_600)), continuing = true))
        awaitVideoUi { page.text("video_plot") == "Trama della lista" && page.text("video_play") == "Riprendi" }
        assertTrue(page.text("video_resume")?.contains("1:05") == true)
        assertNotNull(page.action("video_sources"))
        assertTrue(page.selected.isEmpty())
    }

    @Test fun mixedTitleLetsTheViewerPickThePersonalSourceOrReturnToTheService() {
        val movie = videos().single { !it.isSeries }
        val page = show(movie, film)
        awaitVideoUi { page.text("video_plot") == "Trama del servizio" }
        page.click("video_sources")
        assertNotNull(videoOption("Rakuten TV"))
        videoOption("Cinema").performClick()
        awaitVideoUi { page.text("video_plot") == "Trama della lista" }
        assertTrue(page.selected.isEmpty())
        page.click("video_play")
        awaitVideoUi { page.selected.size == 1 }
        val (video, restart) = page.selected.single()
        assertEquals(movie.id, video.id)
        assertFalse(restart)
        page.resume()
        page.click("video_sources")
        videoOption("Rakuten TV").performClick()
        awaitVideoUi { page.text("video_plot") == "Trama del servizio" }
        page.click("video_play")
        videoOption("Continua").performClick()
        awaitVideoUi { page.selected.size == 2 }
        assertTrue(page.selected.last().first.isRakuten)
        assertEquals("orizzonte", page.selected.last().first.key)
    }

    @Test fun favoriteWithoutAnActiveAccountPromptsForLoginAndKeepsOtherEditionsUsable() {
        val page = DetailPanelFixture(activity, library, catalog)
        for (service in listOf(OnlineSource.RAI, OnlineSource.MEDIASET)) {
            val saved = film.copy(sources = setOf(service), nativeIds = mapOf(service to "1234"))
            page.select(VideoEntry.Card(online = saved))
            assertEquals("Accedi di nuovo a ${service.label} in Servizi video.", ShadowToast.getTextOfLatestToast())
            assertNull(page.current())
            assertTrue(page.selected.isEmpty())
        }
        val merged = film.copy(sources = setOf(OnlineSource.RAI, source),
            nativeIds = film.nativeIds + (OnlineSource.RAI to "1234"))
        page.open(VideoEntry.Card(online = merged))
        assertTrue(page.action("video_play").contentDescription.toString().contains(source.label))
    }

    @Test fun nexoMovieKeepsItsServiceIdInFavoritesAndTheNativePlayer() {
        val nexo = OnlineSource.NEXO
        val title = film.copy(sources = setOf(nexo), nativeIds = mapOf(nexo to "1234"))
        val page = DetailPanelFixture(activity, library, catalog)
        page.open(VideoEntry.Card(online = title))
        page.click("video_saved")
        assertEquals(title, OnlineFavorites.list(activity).single())
        assertTrue(page.action("video_play").contentDescription.toString().contains("Nexo TV"))
        page.click("video_play")
        awaitVideoUi { page.selected.size == 1 }
        val channel = page.selected.single().first
        val settings = OnlineSettings.get(activity)
        assertEquals(nexo.name, channel.source)
        assertEquals("1234", channel.key)
        assertTrue(settings.authorized(channel))
        assertEquals(title, settings.bookmark(channel))
        assertNull(shadowOf(activity).nextStartedActivity)
        settings.setEnabled(nexo, false)
        assertFalse(settings.authorized(channel))
        assertTrue(OnlineFavorites.list(activity).isEmpty())
        settings.setEnabled(nexo, true)
        assertEquals(title, OnlineFavorites.list(activity).single())
    }

    @Test fun seriesCanBeFollowedAndOnlyAResolvedEpisodeCanPlay() {
        val series = videos().single { it.isSeries }
        val page = show(series)
        page.click("video_saved")
        awaitVideoUi { page.text("video_saved") == "Serie seguita" && page.text("video_play")?.contains("S1 E1") == true }
        page.click("video_play")
        awaitVideoUi { page.selected.size == 1 }
        val channel = page.selected.single().first
        assertTrue(channel.isPersonal)
        assertEquals("Orbita S01E01", channel.name)
    }

    @Test fun disablingThePlaylistInvalidatesAnAlreadyDisplayedAction() {
        val movie = videos().single { !it.isSeries }
        val page = show(movie)
        val watch = page.action("video_play")
        runBlocking { library.setEnabled(movie.source, false) }
        watch.performClick()
        awaitVideoUi { page.current() == null }
        assertTrue(page.selected.isEmpty())
    }

    @Test fun onlineDetailsShowFixtureCastAndTrailerWithoutStartingPlayback() {
        metadata = true
        val page = DetailPanelFixture(activity, library, catalog, mobile = true)
        page.open(VideoEntry.Card(online = film))
        awaitVideoUi { page.text("video_trailer") == "Trailer in italiano" }
        val cast = requireNotNull(page.current()?.findViewWithTag<ViewGroup>("video_cast"))
        awaitVideoUi { cast.descendants.filterIsInstance<TextView>().any { it.text.contains("Anna Rossi") } }
        assertTrue(page.selected.isEmpty())
        assertNull(shadowOf(activity).nextStartedActivity)
    }
}
