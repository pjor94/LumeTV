package it.lumetv.app.ui

import it.lumetv.app.data.*
import it.lumetv.core.VodKind
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class OrderedVideoPagesTest {
    private fun service(name: String, year: Int? = null, seconds: Int? = null) =
        NativeTitle(name, VodMediaType.MOVIE, name, year, facts = NativeFacts(seconds = seconds))
            .online(mapOf(OnlineSource.PLUTO to "$name-$year"))

    private fun local(name: String, year: Int? = null, seconds: Int? = null) =
        VideoItem(name, "list", name, VodKind.MOVIE, year = year, duration = (seconds ?: 0) * 1_000L)

    @Test fun mergeUsesBoundedWindowsAcrossUnevenPagesAndDoesNotAdvanceOnCancellation() = runBlocking {
        val calls = mutableListOf<Int>()
        val online = (1..199 step 2).map { service("A%03d".format(it)) }
        val library = (2..140 step 2).map { local("a%03d".format(it)) }
        var cursor = OrderedVideoPages(VideoOrder.TITLE, online, { offset, limit ->
            calls.add(offset)
            VideoPage(library.drop(offset).take(limit), library.size)
        })
        val discarded = cursor.next(18)
        assertEquals(listOf(0), calls)
        calls.clear()
        val cards = mutableListOf<VideoEntry.Card>()
        while (cursor.moreLocal || cursor.moreRemote) {
            val page = cursor.next(18)
            if (cards.isEmpty()) assertEquals(discarded.cards, page.cards)
            cards += page.cards
            cursor = page.cursor
        }
        assertEquals(listOf(0, 18, 36, 54), calls)
        assertEquals((1..199).filter { it <= 140 || it % 2 == 1 }, cards.map { it.name.drop(1).toInt() })
    }

    @Test fun knownValuesFromBothSourcesPrecedeMissingValuesInBothDirections() = runBlocking {
        for (order in listOf(VideoOrder.YEAR_ASC, VideoOrder.YEAR_DESC, VideoOrder.DURATION_ASC, VideoOrder.DURATION_DESC)) {
            val online = listOf(service("S", 2005, 550), service("X"))
            val local = listOf(local("L", 2000, 500), local("Y"))
            val cursor = OrderedVideoPages(order, online, { offset, size ->
                VideoPage(local.drop(offset).take(size), local.size)
            })
            var batch = cursor.next(1)
            val titles = mutableListOf(batch.cards.single().name)
            while (batch.cursor.moreLocal || batch.cursor.moreRemote) {
                batch = batch.cursor.next(1)
                titles += batch.cards.single().name
            }
            assertEquals(if (order.name.endsWith("ASC")) "LS" else "SL", titles.take(2).joinToString(""))
            assertEquals(setOf("X", "Y"), titles.drop(2).toSet())
        }
    }

    @Test fun sharedTitleStaysOneCardWithBothOffersAcrossPageBoundaryAndRemakeIsDistinct() = runBlocking {
        val cursor = OrderedVideoPages(VideoOrder.YEAR_DESC, listOf(service("Film", 2021), service("Film", 1982)),
            { _, _ -> VideoPage(listOf(local("Film", 2021)), 1) })
        val merged = UnifiedTitles()
        var next = cursor
        while (next.moreLocal || next.moreRemote) {
            val page = next.next(1)
            page.cards.forEach { merged.add(it) }
            next = page.cursor
        }
        assertEquals(2, merged.values.size)
        assertEquals("list", merged.values.first().personal.single().source)
        assertEquals(listOf(2021, 1982), merged.values.map { it.online?.year })
    }
}
