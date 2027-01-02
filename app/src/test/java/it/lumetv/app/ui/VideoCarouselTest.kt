package it.lumetv.app.ui

import android.app.Activity
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import it.lumetv.app.data.OnlineSource
import it.lumetv.app.data.OnlineTitle
import it.lumetv.app.data.VideoItem
import it.lumetv.core.VodKind
import it.lumetv.core.VodMediaType
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h720dp-mdpi")
class VideoCarouselTest {
    private val host by lazy { Robolectric.buildActivity(Activity::class.java).setup() }
    private val activity get() = host.get()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val other by lazy { View(activity).apply { isFocusableInTouchMode = true } }
    private val items = listOf("Uno", "Due", "Tre").map {
        VideoEntry.Featured(VideoEntry.Card(personal = listOf(VideoItem(it, "list", it, VodKind.MOVIE))), false)
    }
    private val loaded = mutableListOf<String>()
    private val targets = mutableListOf<VideoEntry.Card>()
    private val actions = mutableListOf<String>()
    private lateinit var hero: UnifiedVideoHero
    private lateinit var carousel: VideoCarousel
    private var selected = ""
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    private fun control(tag: String) = hero.findViewWithTag<View>("video_featured_$tag")

    private fun start(mobile: Boolean, count: Int = 3) {
        hero = UnifiedVideoHero(activity, mobile,
            { card, play ->
                targets += card
                actions += (if (play) "play " else "info ") + card.name
            },
            { actions += "save " + it.name })
        activity.setContentView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(other, 50, 50)
            addView(hero, -1, -2)
        })
        other.requestFocus()
        host.windowFocusChanged(true)
        carousel = VideoCarousel(hero, scope, { loaded += it.card.name; null }) { selected = it }
        carousel.bind(items.take(count), null)
        shadowOf(Looper.getMainLooper()).idle()
        advance(50)
        carousel.enable(true)
    }

    @After fun close() {
        if (::carousel.isInitialized) carousel.release()
        scope.cancel()
        host.pause().stop().destroy()
    }

    @Test fun rotatesOnlyAfterTenSecondsOfVisibilityAndPreloadsOnlyOne() {
        start(true)
        assertEquals(listOf("Uno", "Due"), loaded)
        advance(9_999)
        assertEquals(items[0].card.key, selected)
        advance(1)
        assertEquals(items[1].card.key, selected)
        assertEquals(listOf("Uno", "Due", "Tre"), loaded)
        carousel.enable(false)
        advance(30_000)
        assertEquals(items[1].card.key, selected)
        carousel.enable(true)
        advance(10_000)
        assertEquals(items[2].card.key, selected)
        hero.visibility = View.INVISIBLE
        advance(15_000)
        assertEquals(items[2].card.key, selected)
    }

    @Test fun remoteKeepsFocusAndAllActionsUseTheVisibleTitle() {
        start(false)
        val strip = control("pages")
        assertTrue(strip.requestFocus())
        advance(11_000)
        assertEquals(items[0].card.key, selected)
        assertTrue(hero.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)))
        assertTrue(strip.hasFocus())
        assertEquals("Proposta 3 di 3", strip.contentDescription)
        for (tag in listOf("play", "info", "save")) control(tag).performClick()
        assertEquals(listOf("play Tre", "info Tre", "save Tre"), actions)
        carousel.bind(items.take(2), null)
        assertEquals(items[2].card.key, selected)
        other.requestFocus()
        advance(100)
        assertEquals(items[0].card.key, selected)
        advance(10_000)
        assertEquals(items[1].card.key, selected)
    }

    @Test fun swipeSuppressesClickAndRestartsDelay() {
        start(true)
        fun touch(action: Int, x: Float) {
            val event = MotionEvent.obtain(0, 0, action, x, 20f, 0)
            hero.dispatchTouchEvent(event)
            event.recycle()
        }
        touch(MotionEvent.ACTION_DOWN, 300f)
        advance(12_000)
        assertEquals(items[0].card.key, selected)
        touch(MotionEvent.ACTION_MOVE, 180f)
        touch(MotionEvent.ACTION_UP, 80f)
        advance(500)
        assertEquals(items[1].card.key, selected)
        assertTrue(actions.isEmpty())
        advance(9_500)
        assertEquals(items[2].card.key, selected)
    }

    @Test fun rankingDuringFocusKeepsTheActionOnThePreviewAndEnablesNavigation() {
        start(false, 1)
        val play = control("play")
        assertTrue(play.requestFocus())
        carousel.bind(items.drop(1), null)
        assertEquals(View.VISIBLE, control("pages").visibility)
        play.performClick()
        assertTrue(hero.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)))
        assertTrue(play.hasFocus())
        play.performClick()
        assertEquals(listOf("play Uno", "play Tre"), actions)
    }

    @Test fun aSameTitleUpdateCannotSwitchProviderUnderTheRemote() {
        start(false)
        fun slide(source: OnlineSource): VideoEntry.Featured {
            val online = OnlineTitle(0, VodMediaType.MOVIE, "Il viaggio", 2024, "", "", "",
                setOf(source), mapOf(source to "film"))
            return VideoEntry.Featured(VideoEntry.Card(online = online), false)
        }
        carousel.bind(listOf(slide(OnlineSource.PLUTO)), null)
        val play = control("play")
        assertTrue(play.requestFocus())
        carousel.bind(listOf(slide(OnlineSource.RAKUTEN)), null)
        play.performClick()
        other.requestFocus()
        advance(50)
        play.performClick()
        assertEquals(listOf(OnlineSource.PLUTO, OnlineSource.RAKUTEN), targets.map { it.online!!.sources.single() })
    }

    @Test fun firstPagePreviewDoesNotOverwriteRestoredSelection() {
        start(false, 1)
        carousel.bind(items, items[2].card.key)
        assertEquals("Proposta 3 di 3", control("pages").contentDescription)
        control("info").performClick()
        assertEquals(listOf("info Tre"), actions)
    }

    @Test fun singleTitleHasNoPagingControlsOrAutomaticTimer() {
        start(true, 1)
        assertEquals(View.GONE, control("pages").visibility)
        advance(25_000)
        assertEquals(listOf("Uno"), loaded)
    }

    @Test fun posterFocusPausesRotationAndReturnsToTheDailyProposal() {
        start(false)
        advance(10_000)
        assertEquals(items[1].card.key, selected)
        carousel.preview(items[2])
        advance(20_000)
        for (tag in listOf("info", "play", "save")) control(tag).performClick()
        assertEquals(listOf("info Tre", "play Tre", "save Tre"), actions)
        assertEquals(items[1].card.key, selected)
        carousel.preview(null)
        control("info").performClick()
        assertEquals("info Due", actions.last())
        advance(10_000)
        assertEquals(items[2].card.key, selected)
    }

    @Test fun phoneHasSeparateSavePlayAndInfoActionsIncludingFollowSeries() {
        start(true)
        val series = VideoItem("e1", "list", "Puntata", VodKind.EPISODE, series = "s", seriesTitle = "La serie")
        carousel.bind(listOf(VideoEntry.Featured(VideoEntry.Card(personal = listOf(series)), false)), null)
        assertTrue(control("save").isShown)
        assertEquals("Segui serie, La serie", control("save").contentDescription)
        for (tag in listOf("save", "play", "info")) control(tag).performClick()
        assertEquals(listOf("save La serie", "play La serie", "info La serie"), actions)
    }
}
