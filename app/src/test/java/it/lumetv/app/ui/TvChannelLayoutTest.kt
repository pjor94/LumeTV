package it.lumetv.app.ui

import android.graphics.drawable.ColorDrawable
import android.view.View
import android.widget.ImageView
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.data.ChannelLogoRepository
import it.lumetv.app.data.HttpClient
import it.lumetv.app.data.Programme
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.core.Channel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w960dp-h540dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvChannelLayoutTest {
    private val context = RuntimeEnvironment.getApplication()
    private val prefs = TvLivePreferences(context)
    // Detached holders exercise binding and sizing without scheduling network or logo work.
    private val logos by lazy {
        ChannelLogoRepository(context, HttpClient(), CoroutineScope(Job().apply { cancel() }))
    }
    private val channel = Channel("0000000000000001", "Canale nazionale 150001", 150001,
        "primo", "Sport", "", "", "direct", "")
    private val now = System.currentTimeMillis()
    private val guide = listOf(Programme("Partita", now - 60_000, now + 60_000),
        Programme("Dopo partita", now + 60_000, now + 120_000))

    private fun adapter() = ChannelAdapter(logos, { false }, {}, {}).apply {
        items = listOf(channel)
        programmes = mapOf(channel.epgId to guide)
        channelCards = true
    }

    private fun ChannelAdapter.row(position: Int = 0): ChannelAdapter.Holder {
        applyLivePreferences(prefs)
        return createViewHolder(RecyclerView(context), getItemViewType(position)).also { bindViewHolder(it, position) }
    }

    private fun exact(value: Int) = View.MeasureSpec.makeMeasureSpec(value, View.MeasureSpec.EXACTLY)

    @Test fun gridRespondsToFontSizeAndUserDensityButListsNeverHaveMultipleColumns() {
        assertEquals(3, TvChannelLayout.columns(prefs, 960, 1f))
        assertEquals(2, TvChannelLayout.columns(prefs, 960, 1.3f))
        assertEquals(2, TvChannelLayout.columns(prefs, 640, 1f))
        prefs.size = TvLiveSize.LARGE
        assertEquals(2, TvChannelLayout.columns(prefs, 960, 1f))
        assertEquals(1, TvChannelLayout.columns(prefs, 640, 1.3f))
        for (view in listOf(TvLiveView.NOW_NEXT, TvLiveView.GROUPS)) {
            prefs.view = view
            assertEquals(1, TvChannelLayout.columns(prefs, 1920, 1f))
        }
    }

    @Test fun switchingDensityAndFormatBindsOnlyTheRequestedChannelEvenInA200kList() {
        val adapter = adapter()
        val reads = mutableSetOf<Int>()
        adapter.items = object : AbstractList<Channel>() {
            override val size = 200_000
            override fun get(index: Int): Channel {
                reads += index
                return channel
            }
        }
        val typeIds = mutableSetOf<Int>()
        for (view in TvLiveView.entries) {
            prefs.view = view
            val heights = TvLiveSize.entries.map { size ->
                prefs.size = size
                val holder = adapter.row(150_000)
                assertTrue(typeIds.add(holder.itemViewType))
                assertEquals("150001", holder.number.text.toString())
                assertEquals(channel.name, holder.name.text.toString())
                assertTrue(holder.card.contentDescription.toString().startsWith("150001, Canale nazionale 150001"))
                holder.card.layoutParams.height
            }
            assertTrue("$view heights $heights", heights.zipWithNext().all { (a, b) -> a < b })
        }
        assertEquals(setOf(150_000), reads)
    }

    @Test fun lateGuideAndHiddenNumbersReclaimSpaceWithoutMovingTheRow() {
        prefs.view = TvLiveView.NOW_NEXT
        val adapter = adapter()
        val holder = adapter.row()
        val h = holder.card.layoutParams.height
        fun titleWidth(): Int {
            holder.card.measure(exact(context.dp(558)), exact(h))
            holder.card.layout(0, 0, context.dp(558), h)
            return holder.name.measuredWidth
        }
        assertTrue(holder.show.text.contains("Partita"))
        val after = requireNotNull(holder.after)
        assertTrue(after.text.contains("Dopo partita"))
        val withGuide = titleWidth()
        adapter.programmes = emptyMap()
        adapter.onBindViewHolder(holder, 0, mutableListOf("programme"))
        assertTrue(titleWidth() > withGuide)
        assertFalse(holder.show.isVisible)
        assertFalse(after.isVisible)
        adapter.programmes = mapOf(channel.epgId to guide)
        adapter.onBindViewHolder(holder, 0, mutableListOf("programme"))
        assertEquals(withGuide, titleWidth())
        prefs.showNumbers = false
        prefs.programmes = TvLiveProgrammes.HIDDEN
        adapter.applyLivePreferences(prefs)
        adapter.onBindViewHolder(holder, 0)
        assertFalse(holder.number.isVisible)
        assertFalse(holder.show.isVisible)
        assertFalse(holder.card.contentDescription.toString().contains("Partita"))
        assertEquals(h, holder.card.layoutParams.height)
    }

    @Test fun groupedRowsRequireOptInForGuideInformation() {
        prefs.view = TvLiveView.GROUPS
        val adapter = adapter()
        assertFalse(adapter.row().show.isVisible)
        prefs.programmes = TvLiveProgrammes.ALWAYS
        assertEquals("Partita", adapter.row().show.text.toString())
        adapter.programmes = emptyMap()
        assertEquals("Palinsesto non disponibile", adapter.row().show.text.toString())
        adapter.channelCards = false
        prefs.showNumbers = false
        adapter.items = listOf(channel.copy(kind = it.lumetv.core.MediaKind.RADIO))
        assertTrue(adapter.row().number.text.contains("150001"))
    }

    @Test fun changingLayoutsNeverTunesAStreamAndActionsFollowTheReboundChannel() {
        val watched = mutableListOf<Channel>()
        val edited = mutableListOf<Channel>()
        val playing = "0000000000000012"
        val adapter = ChannelAdapter(logos, { false }, { watched += it }, { edited += it }).apply {
            channelCards = true
            currentId = playing
        }
        val next = channel.copy(id = "0000000000000002", name = "Sport 2", number = 2)
        for (view in TvLiveView.entries) {
            prefs.view = view
            adapter.items = listOf(channel)
            val holder = adapter.row()
            adapter.items = listOf(next)
            adapter.onBindViewHolder(holder, 0)
            assertEquals(playing, adapter.currentId)
            assertTrue(holder.card.performLongClick())
            assertEquals(next, edited.last())
            assertTrue(watched.isEmpty())
            assertTrue(holder.card.performClick())
            assertEquals(listOf(next), watched)
            watched.clear()
        }
    }

    @Test fun recycledCellsKeepNeitherArtworkNorActionsAndOnlyTheActiveDensityIsCached() {
        val adapter = adapter()
        val rows = RecyclerView(context).apply { this.adapter = adapter }
        val pool = rows.recycledViewPool
        val oldTypes = TvLiveView.entries.map { view ->
            prefs.view = view
            adapter.applyLivePreferences(prefs)
            val type = adapter.getItemViewType(0)
            val holder = adapter.createViewHolder(rows, type)
            adapter.bindViewHolder(holder, 0)
            val image = holder.logo.children.filterIsInstance<ImageView>().single()
            image.setImageDrawable(ColorDrawable(0xFF552233.toInt()))
            assertTrue(holder.card.hasOnClickListeners())
            adapter.onViewRecycled(holder)
            assertNull(image.drawable)
            assertFalse(holder.card.hasOnClickListeners())
            val limit = if (view == TvLiveView.GRID) 15 else 6
            repeat(limit + 1) { pool.putRecycledView(adapter.createViewHolder(rows, type)) }
            assertEquals(limit, pool.getRecycledViewCount(type))
            type
        }
        prefs.size = TvLiveSize.LARGE
        adapter.applyLivePreferences(prefs)
        oldTypes.forEach { assertEquals(0, pool.getRecycledViewCount(it)) }
        val newType = adapter.getItemViewType(0)
        pool.putRecycledView(adapter.createViewHolder(rows, newType))
        assertEquals(1, pool.getRecycledViewCount(newType))
        adapter.channelCards = false
        assertEquals(0, pool.getRecycledViewCount(newType))
    }
}
