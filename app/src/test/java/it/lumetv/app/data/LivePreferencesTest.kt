package it.lumetv.app.data

import android.content.Context
import it.lumetv.core.Channel
import it.lumetv.core.MediaKind
import it.lumetv.core.PlaylistContentKind
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LivePreferencesTest {
    private val source = "user_fixture"
    private val query = PersonalCatalogQuery(source = source, kind = MediaKind.TV)
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var live: LivePreferences
    private fun channel(n: Int, group: String = "Sport") = Channel(
        "id$n", "Canale $n", n, "", group, "", "", "personal", "",
        sourceId = source, groups = listOf(group)
    )

    @Before fun reset() {
        app.getSharedPreferences("live_channels", 0).edit().clear().commit()
        live = LivePreferences(app)
    }

    @Test fun zappingKeepsTheOriginalRankingUntilReselection() {
        val channels = (1..3).map { channel(it) }
        channels.forEach(live::played)
        live.setOrder(source, LiveOrder.RECENT)
        live.selectGroupForZap(source, "Sport")
        live.played(channels.first())
        val restored = LivePreferences(app)
        assertEquals("id1", restored.query(query).popular.first())
        assertEquals(listOf("id3", "id2", "id1"), restored.zapQuery(query).popular)
        assertEquals(channels.reversed(), restored.zapRows(channels, source))
        restored.selectGroupForZap(source, "Sport")
        assertEquals("id1", restored.zapQuery(query).popular.first())
        restored.setOrder(source, LiveOrder.POPULAR)
        assertEquals("id1", restored.zapQuery(query).popular.first())
    }

    @Test fun changingChannelOutsideTheGroupLeavesTheBrowseFilterAlone() {
        live.setGroup(source, "Sport")
        live.selectGroupForZap(source, "Sport")
        assertEquals("Sport", live.validateZap(channel(1)))
        assertNull(live.validateZap(channel(2, "Cinema")))
        assertNull(live.activeZapGroup(source))
        assertEquals("Sport", live.group(source))
        live.savePins(source, listOf("Cinema", "Sport"))
        live.hide(source, "Sport", true)
        assertNull(live.group(source))
        assertEquals(listOf("Cinema"), live.pinned(source))
        assertTrue(live.recentGroups(source).isEmpty())
        live.hide(source, "Sport", false)
        assertTrue(live.hidden(source).isEmpty())
    }

    @Test fun preferencesAreBoundedAndIsolatedByListAndMedia() {
        live.setOrder(source, LiveOrder.RECENT)
        for (i in 1..110) {
            live.played(channel(i))
            live.remember(source, "Trova $i")
        }
        live.remember(source, "  TROVA 110 ")
        live.played(channel(111).copy(kind = MediaKind.RADIO))
        live.played(channel(112).copy(contentKind = PlaylistContentKind.VOD))
        assertEquals(12, live.history(source).size)
        assertEquals("TROVA 110", live.history(source).first())
        assertEquals(40, live.query(query).popular.size)
        assertEquals("id110", live.query(query).popular.first())
        live.setOrder(source, LiveOrder.POPULAR)
        assertEquals(100, live.query(query).popular.size)
        assertTrue(live.history("other").isEmpty())
        assertEquals(LiveOrder.ORIGINAL, live.order("other"))
        for (other in listOf(query.copy(kind = MediaKind.RADIO), query.copy(content = PlaylistContentKind.VOD),
            query.copy(favoriteOrder = true), query.copy(ids = setOf("id1")))) {
            assertEquals(other, live.query(other))
        }
        live.remove(source)
        assertEquals(query, live.query(query))
        assertTrue(live.history(source).isEmpty())
    }
}
