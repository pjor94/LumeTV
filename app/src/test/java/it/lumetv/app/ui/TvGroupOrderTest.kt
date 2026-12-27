package it.lumetv.app.ui

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class TvGroupOrderTest {
    private val rows = (1..22).map { "Gruppo $it" to it }
    private fun group(n:Int) = rows[n - 1].first
    private fun order(pins:List<String>,recent:List<String>,moved:Map<String,Int>) =
        TvGroupOrder(pins,recent,moved,rows.filter { it.first in pins || it.first in recent || it.first in moved })

    private suspend fun pages(directory:TvGroupOrder,size:Int):List<TvGroupRow> {
        val rest=rows.filterNot { it.first in directory.excluded }
        val actual=mutableListOf<TvGroupRow>()
        for (start in rows.indices step size) {
            val (items,total)=directory.page(start,size) { offset,limit ->
                rest.drop(offset).take(limit) to rest.size
            }
            assertEquals(rows.size,total)
            actual.addAll(items)
        }
        assertEquals(rows.size,actual.distinct().size)
        return actual
    }

    @Test fun pinsAndRecentComeFirstOnceEvenAfterProviderRemoval()=runTest {
        val directory=order(listOf(group(12),"missing",group(3)),listOf(group(3),group(4),group(1)),emptyMap())
        val full=pages(directory,3)
        assertEquals(listOf(12,3,4,1,2,5),full.take(6).map { it.second })
        assertEquals(full,pages(directory,1))
        assertEquals(full,pages(directory,50))
        assertEquals(2,directory.fixed)
    }

    @Test fun aMovePreservesTheCurrentOrderAndStopsRecentHistoryMovingTheTarget()=runTest {
        val pins=listOf(group(9))
        val directory=order(pins,listOf(group(3),group(10),group(20)),emptyMap())
        val previous=pages(directory,5).toMutableList()
        val at=previous.indexOf(rows[17])
        val slots=directory.move(group(18),at+1,3,rows.size)
        previous.add(2,previous.removeAt(at))
        val next=order(pins,listOf(group(22)),slots)
        assertEquals(previous,pages(next,2))
        val twice=next.move(group(18),3,rows.size,rows.size)
        previous.add(previous.removeAt(2))
        assertEquals(previous,pages(order(pins,emptyList(),twice),3))
        assertThrows(IllegalArgumentException::class.java) { next.move(group(18),3,1,rows.size) }
    }

    @Test fun stalePositionsClampAtTheEndWithoutGapsOrDuplicates()=runTest {
        val directory=order(listOf(group(17)),emptyList(),mapOf(group(2) to 400, group(1) to 200,"deleted" to 7))
        val full=pages(directory,1)
        assertEquals(group(17),full.first().first)
        assertEquals(listOf(group(1),group(2)),full.takeLast(2).map { it.first })
        assertEquals(full,pages(directory,7))
    }

    @Test fun movingAnotherGroupDoesNotDropAPinnedOrUnavailableGroupsPlace()=runTest {
        val directory=order(listOf(group(4)),emptyList(),mapOf(group(4) to 8, "Hidden" to 3))
        val moved=directory.move(group(2),3,5,rows.size)
        assertEquals(8,moved[group(4)])
        assertEquals(3,moved["Hidden"])
        val unpinned=pages(order(emptyList(),emptyList(),moved),5)
        assertEquals(group(4),unpinned[7].first)
    }

    @Test fun pageAtTwoHundredThousandReadsJustTheRequestedWindow()=runTest {
        val order=TvGroupOrder(listOf("Pinned"),emptyList(),mapOf("End" to 199999),
            listOf("Pinned" to 10,"End" to 12))
        var reads=0
        val (last,total)=order.page(199950,50) {offset,count->
            reads++
            assertEquals(199949,offset)
            assertEquals(50,count)
            (offset until minOf(offset+count,199998)).map { "Row $it" to 1 } to 199998
        }
        assertEquals(1,reads)
        assertEquals(50,last.size)
        assertEquals(200000,total)
        assertEquals("End" to 12,last.last())
    }
}
