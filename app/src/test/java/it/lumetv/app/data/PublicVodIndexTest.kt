package it.lumetv.app.data

import it.lumetv.core.VodMediaType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PublicVodIndexTest {
    @Test fun boundsAndSkippedSectionsAreDifferentFromSuccessfulExhaustion() = runBlocking {
        val titles = (1..10_001).map { NativeTitle("film-$it", VodMediaType.MOVIE, "Film $it") }
        val capped = PublicVodIndex(listOf("all")) { _, _ -> PublicVodFeed(titles) }
        assertFalse(capped.browse(null, "", 1).complete)
        assertFalse(capped.browse(null, "", 513).complete)
        val missing = PublicVodIndex(listOf("bad", "good")) { id, _ ->
            if (id == "bad") throw SourceException("Gone", 404)
            PublicVodFeed(titles.take(1))
        }
        val end = missing.browse(null, "", 1)
        assertEquals(1, end.items.size)
        assertFalse(end.more)
        assertFalse(end.complete)
        val branches = PublicVodIndex(listOf("all")) { _, _ ->
            PublicVodFeed(sections = (1..129).map(Int::toString))
        }
        assertFalse(branches.browse(null, "", 1).complete)
    }

    @Test fun anInvalidatedCursorDoesNotClaimContinuity() = runBlocking {
        val index = PublicVodIndex(listOf("all")) { _, _ ->
            PublicVodFeed((1..25).map { NativeTitle("film-$it", VodMediaType.MOVIE, "Film $it") })
        }
        val before = index.browse(null, "", 1)
        assertTrue(before.complete)
        index.invalidate()
        val stale = index.browse(null, "", 2)
        assertFalse(stale.complete)
        assertNotEquals(before.revision, stale.revision)
        val fresh = index.browse(null, "", 1)
        val after = index.browse(null, "", 2)
        assertTrue(fresh.complete && after.complete)
        assertEquals(fresh.revision, after.revision)
    }
}
