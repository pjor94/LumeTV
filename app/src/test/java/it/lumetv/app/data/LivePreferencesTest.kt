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

    @Test fun editorUsesSameLayoutForBuiltInIdsAndPreservesProviderValues() {
        val input=listOf(1,10,2).map { n->channel(n).copy(sourceId=it.lumetv.core.BUILTIN_TV_SOURCE, broadcaster="rai") }
        val builtin=input.first().sourceId
        live.setOrder("builtin", LiveOrder.AZ)
        assertEquals(listOf(1,2,10),live.rows(input,builtin).map {it.number})
        live.edits.move("builtin","id2",1)
        live.edits.set(builtin,"id10",LiveEdit(name="Altra",number=1))
        assertEquals(listOf("id2","id1","id10"),live.rows(input,builtin).map { it.id })
        assertEquals("Altra",live.rows(input,"builtin","01").first().name)
        live.edits.group("builtin","Test",setOf("Rai"))
        assertEquals(3,live.rows(input,builtin,group="Test").size)
        val restored=LivePreferences(app)
        assertEquals(live.rows(input,builtin),restored.rows(input,"builtin"))
        restored.edits.reset("builtin")
        assertEquals(input,live.rows(input,builtin))
    }

    @Test fun missingPreferredVersionDoesNotLeaveABlankGroup() {
        val input=listOf(channel(1),channel(2))
        live.edits.set(source,"id2", LiveEdit(hiddenVariant=true,variant="id1"))
        assertEquals("id1",live.rows(input,source).single().id)
        assertEquals("id2",live.rows(input.drop(1),source).single().id)
    }

    @Test fun tvGroupPositionsSurviveRenameButAreLocalAndNotPartOfChannelQueries() {
        val before=live.query(query)
        live.saveTvGroupSlots(source,mapOf("Sport" to 4500,"Cinema" to 1))
        assertEquals(before,live.query(query))
        assertEquals(mapOf("Sport" to 4500,"Cinema" to 1), LivePreferences(app).tvGroupSlots(source))
        assertTrue(live.tvGroupSlots("other").isEmpty())
        val initial=live.edits.checkpoint(source)
        live.edits.renameGroup(source,"Sport","Calcio")
        val renamed=live.edits.checkpoint(source)
        assertEquals(mapOf("Calcio" to 4500,"Cinema" to 1), live.tvGroupSlots(source))
        assertTrue(live.edits.undo(source,initial,renamed))
        assertEquals(mapOf("Sport" to 4500,"Cinema" to 1), live.tvGroupSlots(source))
        live.edits.reset(source)
        assertTrue(live.tvGroupSlots(source).isEmpty())
        live.saveTvGroupSlots(source,mapOf("A" to 9))
        live.remove(source)
        assertTrue(live.tvGroupSlots(source).isEmpty())
    }
}
