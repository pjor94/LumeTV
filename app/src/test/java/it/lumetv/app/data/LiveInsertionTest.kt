package it.lumetv.app.data

import android.content.Context
import it.lumetv.core.MediaKind
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.random.Random

class LiveInsertionTest {
    @Test fun previewMatchesSavedSlotsAcrossRepeatedMoves() {
        val random=Random(17015)
        val provider=(1..120).map(Int::toString)
        var sequence=provider
        var slots=emptyMap<String,Int>()
        repeat(250) {
            val selection=sequence.shuffled(random).take(random.nextInt(1,11))
            val origins=selection.associateWith {sequence.indexOf(it)+1}
            val target=random.nextInt(1,sequence.size-selection.size+2)
            val plan=LiveInsertion(origins,target)
            val expected=(sequence-selection.toSet()).toMutableList().apply {addAll(target-1,selection)}
            val preview=sequence.indices.map {i->
                plan.previousPosition(i+1)?.let {sequence[it-1]} ?: selection[i+1-target]
            }
            slots=plan.slots(slots)
            val occupied=customSlots(slots,sequence.size)
            val remaining=(provider-slots.keys).iterator()
            sequence=sequence.indices.map {occupied[it] ?: remaining.next()}
            assertEquals(expected,preview)
            assertEquals(preview,sequence)
        }
    }

    @Test fun longJumpKeepsOnlyTouchedIdsAndMapsImmediateNeighbours() {
        val plan=LiveInsertion(linkedMapOf("last" to 200000,"start" to 1,"middle" to 150000),2)
        assertEquals(2,plan.previousPosition(1))
        assertNull(plan.previousPosition(2))
        assertNull(plan.previousPosition(4))
        assertEquals(3,plan.previousPosition(5))
        assertEquals(199999,plan.previousPosition(200000))
        assertEquals(mapOf("last" to 2,"start" to 3,"middle" to 4,"kept" to 12),
            plan.slots(mapOf("kept" to 10)))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class LiveEditorUndoTest {
    private val app:Context get()=RuntimeEnvironment.getApplication()
    private val source="user_moves"
    @Test fun undoRestoresGroupAndOrderWithoutOverwritingPlaybackOrOtherLists() {
        val live=LivePreferences(app)
        val edits=live.edits
        live.setOrder(source,LiveOrder.AZ)
        edits.move(source,"a",200000)
        live.setOrder(source,LiveOrder.AZ,"Sport")
        val before=edits.checkpoint(source)
        edits.insert(source,"Sport",LiveInsertion(mapOf("b" to 2),1),mapOf("a" to 3))
        val after=edits.checkpoint(source)
        assertEquals(1,edits.position(source,"b","Sport"))
        assertEquals(3,edits.position(source,"a","Sport"))
        assertEquals(200000,edits.position(source,"a"))
        assertEquals(LiveOrder.CUSTOM,live.order(source,"Sport"))
        live.remember(source,"Sport")
        live.setGroup(source,"Altri")
        live.setOrder("user_other",LiveOrder.NEWEST)
        assertTrue(edits.undo(source,before,after))
        assertEquals(LiveOrder.AZ,live.order(source,"Sport"))
        assertEquals("Altri",live.group(source))
        assertEquals(listOf("Sport"),live.history(source))
        assertEquals(LiveOrder.NEWEST,live.order("user_other"))
        assertEquals(200000,edits.position(source,"a"))
        assertNull(edits.position(source,"b","Sport"))
    }
    @Test fun staleUndoCannotRevertLaterChanges() {
        val edits=LiveEdits(app)
        val before=edits.checkpoint(source)
        edits.move(source,"a",20)
        val after=edits.checkpoint(source)
        edits.set(source,"b",LiveEdit(number=5))
        assertFalse(edits.undo(source,before,after))
        assertEquals(20,edits.position(source,"a"))
        assertEquals(5,edits.entry(source,"b").number)
    }
    @Test fun batchHideAndRestoreLeaveOtherSourcesAndKindsAlone() {
        val p=ChannelPersonalization.get(app)
        val keep=HiddenChannel("other","user_2","Other",MediaKind.TV)
        val group=listOf("A","B","C").map {HiddenChannel(it,source,it,MediaKind.TV)}
        p.changeLiveHidden(listOf(keep),true)
        p.changeLiveHidden(group,true)
        assertTrue(p.hidden.containsAll(group))
        assertTrue(runCatching {p.changeLiveHidden(group,true)}.isFailure)
        assertTrue(runCatching {p.changeLiveHidden(listOf(keep.copy(kind=MediaKind.RADIO)),false)}.isFailure)
        p.changeLiveHidden(group,false)
        assertEquals(listOf(keep),p.hidden)
    }
}
