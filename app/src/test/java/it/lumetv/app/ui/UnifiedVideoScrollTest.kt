package it.lumetv.app.ui

import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.AsyncDifferConfig
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.data.*
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** Exercise the real panel and both layouts, with no network or playback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w880dp-h540dp-land")
class UnifiedVideoScrollTest {
    private val controller by lazy { Robolectric.buildActivity(ComponentActivity::class.java).setup() }
    private val activity get() = controller.get()
    private val library by lazy {
        PersonalPlaylistRepository(activity).apply { configureVideoMetadataForTests(TmdbClient("")) }
    }
    private val requests = CopyOnWriteArrayList<Int>()
    private lateinit var panel: UnifiedVideoPanel
    private val grid get() = panel.view.findViewWithTag<RecyclerView>("online_grid")
    private val manager get() = grid.layoutManager as GridLayoutManager
    private val adapter get() = grid.adapter as UnifiedVideoGrid

    private fun open(mobile: Boolean = false, saved: Bundle? = null, read: suspend (Int) -> NativePage) {
        val catalog = OnlineCatalog { service ->
            check(service == OnlineSource.PLUTO)
            object : NativeVod {
                override suspend fun browse(type: VodMediaType?, query: String, page: Int): NativePage {
                    requests += page
                    return read(page)
                }
                override suspend fun seasons(seriesId: String): Nothing = error("Unexpected season request")
                override suspend fun episodes(seriesId: String, seasonId: String): Nothing = error("Unexpected episode request")
                override suspend fun resolve(id: String): Nothing = error("Unexpected playback")
            }
        }
        mount(catalog, mobile, saved)
    }

    private fun mount(catalog: OnlineCatalog, mobile: Boolean = false, saved: Bundle? = null) {
        panel = UnifiedVideoPanel(activity, activity.lifecycleScope, mobile, library,
            VideoArtworkRepository(activity, library, HttpClient(), activity.lifecycleScope),
            saved ?: Bundle().apply { putString("online_tab", "MOVIE"); putString("online_filter", OnlineSource.PLUTO.name) },
            {}, {}, {}, { _, _ -> error("Unexpected selection") }, catalog, {})
        activity.setContentView(panel.view)
        panel.resume()
    }

    private fun films(page: Int, lastPage: Int): NativePage {
        val start = (page - 1) * 24 + 1
        return NativePage((start until start + 24).map {
            NativeTitle("id-$it", VodMediaType.MOVIE, "Film $it")
        }, page < lastPage)
    }

    private fun show(index: Int): View {
        manager.scrollToPositionWithOffset(index, 0)
        awaitVideoUi { manager.findViewByPosition(index) != null }
        return requireNotNull(manager.findViewByPosition(index))
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(160, TimeUnit.MILLISECONDS)

    @After fun close() {
        if (::panel.isInitialized) panel.close()
        controller.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
        library.videoMetadata.close()
    }

    // Hold only the comparison work. The real ListAdapter still commits each diff on the main looper.
    @Implements(AsyncDifferConfig::class, isInAndroidSdk = false)
    class ManualDiffs {
        companion object { val pending = ArrayDeque<Runnable>() }
        @Implementation fun getBackgroundThreadExecutor() = Executor { pending.addLast(it) }
    }

    @Test @Config(shadows = [ManualDiffs::class])
    fun tvWaitsForListCommitBeforePrefetchingAgain() = delayedPageCommit(mobile = false)

    @Test @Config(qualifiers = "w392dp-h780dp-port", shadows = [ManualDiffs::class])
    fun phoneWaitsForListCommitBeforePrefetchingAgain() = delayedPageCommit(mobile = true)

    private fun delayedPageCommit(mobile: Boolean) {
        val diffs = ManualDiffs.pending
        diffs.clear()
        open(mobile) { films(it, 3) }
        awaitVideoUi { adapter.itemCount == 24 }
        show(22)
        awaitVideoUi { diffs.isNotEmpty() && manager.findLastVisibleItemPosition() == 23 }

        // More viewport events arrive after page two is ready, while page one is still visible.
        grid.scrollBy(0, -1)
        settle()
        grid.scrollBy(0, 1)
        settle()
        assertEquals(24, adapter.itemCount)
        assertEquals(listOf(1, 2), requests)
        diffs.removeFirst().run()
        awaitVideoUi { adapter.itemCount == 48 || diffs.isNotEmpty() }
        assertEquals(48, adapter.itemCount)
        assertEquals(listOf(1, 2), requests)

        show(46)
        awaitVideoUi { diffs.isNotEmpty() }
        diffs.removeFirst().run()
        awaitVideoUi { adapter.itemCount == 72 }
        assertEquals(listOf(1, 2, 3), requests)
    }

    @Test fun remoteKeepsItsColumnAndNeverFocusesAPagerEvenOnASlowRead() {
        val release = CompletableDeferred<Unit>()
        open { page ->
            if (page == 3) release.await()
            films(page, 3)
        }
        awaitVideoUi { adapter.itemCount >= 24 }
        assertEquals(6, manager.spanCount)
        val current = show(22)
        assertTrue(current.requestFocusFromTouch())
        awaitVideoUi { adapter.itemCount == 48 }
        settle()
        assertTrue(current.hasFocus())
        assertEquals("Film 29, Pluto TV", current.focusSearch(View.FOCUS_DOWN)?.contentDescription)
        val edge = show(46)
        assertTrue(edge.requestFocusFromTouch())
        awaitVideoUi { requests.contains(3) }
        repeat(5) { assertSame(edge, edge.focusSearch(View.FOCUS_DOWN)) }
        release.complete(Unit)
        awaitVideoUi { adapter.itemCount == 72 }
        settle()
        assertTrue(edge.hasFocus())
        assertEquals("Film 53, Pluto TV", edge.focusSearch(View.FOCUS_DOWN)?.contentDescription)
        val last = show(71)
        last.requestFocusFromTouch()
        assertSame(last, last.focusSearch(View.FOCUS_DOWN))
        assertEquals(listOf(1, 2, 3), requests)
        assertTrue(adapter.currentList.all { it is VideoEntry.Card })
    }

    @Test fun nextTvRowKeepsFocusWhenLayoutRunsBeforeTheScrollAnimationFinishes() {
        open { films(it, 4) }
        awaitVideoUi { adapter.itemCount >= 24 && manager.findViewByPosition(1) != null }
        assertTrue(manager.findViewByPosition(1)!!.requestFocusFromTouch())
        for (row in 1..10) {
            val position = 1 + row * manager.spanCount
            awaitVideoUi { adapter.itemCount > position }
            val next = requireNotNull(grid.focusedChild?.focusSearch(View.FOCUS_DOWN))
            assertTrue(next.requestFocus())
            grid.requestLayout()
            settle()
            assertSame("Row $row", requireNotNull(manager.findViewByPosition(position)), grid.focusedChild)
        }
    }

    @Test fun emptyAndRepeatedPagesArePassedWithoutAGestureOrDuplicateCards() {
        open { page ->
            when (page) {
                1, 2 -> NativePage(emptyList(), more = true)
                3, 4 -> films(1, 2)
                5 -> films(2, 2)
                else -> error("Read beyond the end")
            }
        }
        awaitVideoUi { adapter.itemCount >= 24 }
        show(22)
        awaitVideoUi { adapter.itemCount == 48 }
        assertEquals(listOf(1, 2, 3, 4, 5), requests)
        assertEquals(48, adapter.currentList.distinctBy { it.key }.size)
    }

    @Test fun hiddenTvGridKeepsTheFocusedTitleAcrossAReloadAndAReorder() {
        var reordered = false
        open { page ->
            val titles = films(page, 1).items
            NativePage(if (reordered) titles.drop(6) + titles.take(6) else titles, false)
        }
        awaitVideoUi { adapter.itemCount == 24 }
        assertTrue(show(9).requestFocusFromTouch())
        settle()
        panel.pause()
        grid.visibility = View.GONE
        val parked = Bundle().also(panel::save)
        assertTrue(parked.getBoolean("online_focus"))
        assertEquals(9, parked.getInt("online_position"))
        reordered = true
        panel.invalidateCatalog()
        grid.visibility = View.VISIBLE
        panel.resume()
        awaitVideoUi { (adapter.currentList.getOrNull(3) as? VideoEntry.Card)?.name == "Film 10" }
        settle()
        assertEquals("Film 10, Pluto TV", grid.findFocus()?.contentDescription)
    }

    @Test fun pausedPrefetchResumesWithoutLosingLoadedTitlesOrRestartingAtPageOne() {
        val cancelled = CompletableDeferred<Unit>()
        open { page ->
            if (page == 2 && !cancelled.isCompleted) {
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
            films(page, 2)
        }
        awaitVideoUi { adapter.itemCount >= 24 }
        val focused = show(22)
        focused.requestFocusFromTouch()
        awaitVideoUi { requests.contains(2) }
        panel.pause()
        awaitVideoUi { cancelled.isCompleted }
        settle()
        assertEquals(listOf(1, 2), requests)
        panel.resume()
        awaitVideoUi { adapter.itemCount == 48 }
        assertTrue(focused.hasFocus())
        assertEquals(listOf(1, 2, 2), requests)
    }

    @Test fun failedPageStopsUntilRetriedWithoutLosingEarlierRows() {
        open { page ->
            if (page == 2 && requests.count { it == 2 } == 1) throw SourceException("Offline")
            films(page, 2)
        }
        awaitVideoUi { adapter.itemCount >= 24 }
        val selected = show(22)
        selected.requestFocusFromTouch()
        val retry = panel.view.findViewWithTag<View>("online_retry")
        awaitVideoUi { retry.isShown }
        settle()
        assertEquals(24, adapter.itemCount)
        assertTrue(selected.hasFocus())
        assertEquals(listOf(1, 2), requests)
        retry.performClick()
        awaitVideoUi { adapter.itemCount == 48 }
        assertTrue(selected.hasFocus())
        assertFalse(retry.isShown)
    }

    @Test @Config(qualifiers = "w392dp-h780dp-port")
    fun phoneSwipePrefetchesOnceBeforeReachingTheLastRow() {
        open(mobile = true) { films(it, 2) }
        awaitVideoUi { adapter.itemCount == 24 }
        show(6)
        settle()
        assertEquals(listOf(1), requests)
        val before = manager.findLastVisibleItemPosition()
        val start = SystemClock.uptimeMillis()
        fun touch(action: Int, elapsed: Long, y: Float) {
            val event = MotionEvent.obtain(start, start + elapsed, action, grid.width / 2f, y * grid.height, 0)
            grid.dispatchTouchEvent(event)
            event.recycle()
        }
        touch(MotionEvent.ACTION_DOWN, 0, 0.9f)
        touch(MotionEvent.ACTION_MOVE, 60, 0.7f)
        touch(MotionEvent.ACTION_MOVE, 120, 0.3f)
        awaitVideoUi { adapter.itemCount == 48 }
        val last = manager.findLastVisibleItemPosition()
        assertTrue("Swipe moved the last visible poster from $before to $last", last > before && last < 23)
        touch(MotionEvent.ACTION_UP, 380, 0.3f)
        assertEquals(listOf(1, 2), requests)
    }

    @Test fun indexRefreshUpdatesTheOpenGridWithoutEmptyingItOrMovingTheSelectedPoster() {
        val settings = OnlineSettings.get(activity)
        settings.enabled.value.filterNot { it == OnlineSource.PLUTO }.forEach { settings.setEnabled(it, false) }
        var entries = films(1, 2).items + films(2, 2).items
        val vod = object : NativeVod {
            override suspend fun browse(type: VodMediaType?, query: String, page: Int) = NativePage(entries)
            override suspend fun seasons(seriesId: String): Nothing = error("Unexpected season request")
            override suspend fun episodes(seriesId: String, seasonId: String): Nothing = error("Unexpected episode request")
            override suspend fun resolve(id: String): Nothing = error("Unexpected playback")
        }
        val index = OnlineIndex(activity, settings, provider = { vod }, pauseMs = 0)
        try {
            mount(OnlineCatalog(index) { vod })
            awaitVideoUi { adapter.itemCount >= 24 }
            val focused = show(22)
            assertTrue(focused.requestFocusFromTouch())
            awaitVideoUi { adapter.itemCount == 48 }
            settle()
            val oldTop = focused.top
            entries = listOf(NativeTitle("new", VodMediaType.MOVIE, "Novità")) + entries.dropLast(1)
            runBlocking { index.request(force = true).joinAll() }
            awaitVideoUi {
                assertTrue(adapter.itemCount > 0)
                adapter.currentList.any { (it as? VideoEntry.Card)?.name == "Novità" }
            }
            settle()
            assertEquals(48, adapter.itemCount)
            assertEquals("Film 23, Pluto TV", grid.findFocus()?.contentDescription)
            assertEquals(oldTop, grid.findFocus()?.top)
            assertFalse(adapter.currentList.any { (it as? VideoEntry.Card)?.name == "Film 48" })
        } finally {
            index.disable(OnlineSource.PLUTO)
            index.store.close()
        }
    }

    @Test @Config(qualifiers = "w392dp-h780dp-port")
    fun phoneRestoresADeepScrollBeyondFivePagesAndContinuesBothWays() {
        open(mobile = true) { films(it, 9) }
        for (page in 1..7) {
            awaitVideoUi { adapter.itemCount >= page * 24 }
            show(page * 24 - 1)
        }
        awaitVideoUi { adapter.itemCount == 192 }
        show(150)
        settle()
        val original = manager.findFirstVisibleItemPosition()
        assertTrue(original >= 144)
        val state = Bundle().also(panel::save)
        panel.close()
        requests.clear()
        open(mobile = true, saved = state) { films(it, 9) }
        awaitVideoUi { manager.findFirstVisibleItemPosition() == original }
        assertEquals("Film 151", (adapter.currentList[150] as VideoEntry.Card).name)
        awaitVideoUi { adapter.itemCount >= 168 }
        show(0)
        awaitVideoUi { manager.findFirstVisibleItemPosition() == 0 }
        assertEquals(1, requests.count { it == 1 })
    }
}
