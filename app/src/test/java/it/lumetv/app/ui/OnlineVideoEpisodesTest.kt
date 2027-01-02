package it.lumetv.app.ui

import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.data.*
import it.lumetv.core.ResolvedStream
import it.lumetv.core.VodMediaType
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OnlineVideoEpisodesTest {
    private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val activity = controller.get()
    private val pluto = OnlineSource.PLUTO
    private val la7 = OnlineSource.LA7
    private val item = OnlineTitle(0, VodMediaType.TV, "Orbita", 2024, "", "", "",
        setOf(pluto, la7), mapOf(pluto to "pl", la7 to "la"))
    private val searches = AtomicInteger()
    private val seasons = AtomicInteger()
    private val requests = AtomicInteger()
    private val selected = mutableListOf<Triple<OnlineSource, String, Boolean>>()
    private lateinit var screen: OnlineVideoEpisodes
    private val catalog = OnlineCatalog {
        object : NativeVod {
            override suspend fun browse(type: VodMediaType?, query: String, page: Int): NativePage {
                if (searches.incrementAndGet() == 1) throw SourceException("private response")
                return NativePage(listOf(NativeTitle("pl", item.type, item.title, item.year)))
            }

            override suspend fun seasons(seriesId: String): List<NativeSeason> {
                seasons.incrementAndGet()
                return listOf(NativeSeason("one", "S1"), NativeSeason("two", "S2"))
            }

            override suspend fun episodes(seriesId: String, seasonId: String): List<NativeEpisode> {
                requests.incrementAndGet()
                return listOf(NativeEpisode("$seriesId~$seasonId~pilot", "$seriesId $seasonId", "Trama del pilota"))
            }

            override suspend fun resolve(id: String): ResolvedStream = error("Opening an episode list must not request the stream")
        }
    }

    private fun open(mobile: Boolean, state: Bundle? = null) {
        screen = OnlineVideoEpisodes(activity, mobile, activity.lifecycleScope, catalog, state) { source, row, restart ->
            selected.add(Triple(source, row.id, restart))
        }
        activity.setContentView(screen.view)
    }

    @After fun close() {
        if (::screen.isInitialized) screen.close()
        controller.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun await(condition: () -> Boolean) {
        repeat(250) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(8)
        }
        assertTrue(condition())
    }

    private fun episode(title: String): View {
        val list = screen.view.findViewWithTag<RecyclerView>("online_episodes")
        fun row() = list.findViewHolderForAdapterPosition(0)?.itemView
        await { row()?.findViewWithTag<TextView>("online_episode_title")?.text?.toString() == title }
        return requireNotNull(row())
    }

    @Test fun failedLegacySearchCanRetryAndPlayAnEpisodeInline() {
        open(mobile = true)
        val old = item.copy(id = 123, sources = setOf(pluto), nativeIds = emptyMap())
        screen.bind(old, pluto)
        val retry = screen.view.findViewWithTag<View>("online_episode_retry")
        await { retry.visibility == View.VISIBLE }
        assertFalse(screen.view.findViewWithTag<TextView>("online_episode_status").text.contains("private"))
        retry.performClick()
        val row = episode("pl one")
        assertEquals(2, searches.get())
        assertEquals("Trama del pilota", row.findViewWithTag<TextView>("online_episode_description").text.toString())
        assertEquals(View.GONE, row.findViewWithTag<View>("online_episode_restart").visibility)
        row.findViewWithTag<View>("online_episode_play").performClick()
        assertEquals(listOf(Triple(pluto, "pl~one~pilot", false)), selected)
    }

    @Test fun justWatchEpisodesUseTheStandardActionAndPreserveTheSelectedProvider() {
        val jw = OnlineSource.JUSTWATCH
        val mixed = item.copy(sources = setOf(jw, pluto), nativeIds = mapOf(jw to "jw", pluto to "pl"))
        open(mobile = true)
        screen.bind(mixed, jw)
        val row = episode("jw one")
        val play = row.findViewWithTag<View>("online_episode_play")
        assertTrue(play.contentDescription.toString().startsWith("Guarda"))
        assertEquals(View.GONE, row.findViewWithTag<View>("online_episode_position").visibility)
        assertTrue(selected.isEmpty())
        play.performClick()
        assertEquals(listOf(Triple(jw, "jw~one~pilot", false)), selected)
        screen.bind(mixed, pluto)
        val next = episode("pl one")
        assertEquals(View.GONE, next.findViewWithTag<View>("online_episode_position").visibility)
        assertTrue(next.findViewWithTag<View>("online_episode_play").contentDescription.toString().startsWith("Guarda"))
    }

    @Test fun sourceChangesReusePagesAndRememberTheSeasonAcrossRecreation() {
        open(mobile = false)
        screen.bind(item, pluto)
        screen.bind(item, pluto)
        episode("pl one")
        screen.view.findViewWithTag<View>("online_season_1").performClick()
        episode("pl two")
        screen.bind(item, la7)
        episode("la one")
        screen.bind(item, pluto)
        episode("pl two")
        assertEquals(2, seasons.get())
        assertEquals(3, requests.get())
        assertEquals(0, searches.get())
        val saved = Bundle().also(screen::save)
        screen.close()
        open(mobile = false, state = saved)
        screen.bind(item, pluto)
        episode("pl two").findViewWithTag<View>("online_episode_play").performClick()
        assertEquals(listOf(Triple(pluto, "pl~two~pilot", false)), selected)
    }
}
