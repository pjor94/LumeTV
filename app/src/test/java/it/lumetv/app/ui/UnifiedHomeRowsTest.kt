package it.lumetv.app.ui

import it.lumetv.app.data.*
import it.lumetv.core.VodKind
import org.junit.Assert.*
import org.junit.Test

class UnifiedHomeRowsTest {
    private val a = VideoRules.personalKey("a")
    private val b = VideoRules.personalKey("b")
    private val services = setOf(OnlineSource.PLUTO, OnlineSource.NEXO)

    @Test fun oldRulesStayPersonalAndNewOnesNeverExpandTheirHomeSelection() {
        val old = VideoQuery(group = "Storici")
        val current = old.forHome(setOf("a", "b"), services)!!
        assertEquals(setOf(a, b), current.services)
        assertEquals(setOf("a", "b"), current.sources)
        assertNull(old.forHome(emptySet(), services))
        assertNull(old.copy(source = "b").forHome(setOf("a"), services))
        val mixed = VideoQuery(unified = true, services = setOf(a, b, "PLUTO", "RAI"), genre = "Satira")
        assertEquals(setOf(a, "PLUTO"), mixed.forHome(setOf("a"), services)?.services)
        assertEquals(setOf(a), mixed.forHome(setOf("a"), emptySet())?.services)
        assertEquals(setOf("PLUTO"), mixed.forHome(emptySet(), services)?.services)
        assertNull(mixed.forHome(setOf("c"), setOf(OnlineSource.NEXO)))
        assertNull(mixed.copy(services = emptySet()).forHome(setOf("a"), services))
    }

    @Test fun oneLayoutCoversAllSevenPresetsCategoriesAndTwentyFourRules() {
        val rules = List(24) { VideoRule("Riga $it", VideoQuery(text = "Titolo $it")) }
        val groups = List(6) { VideoCategory("g$it", "Nome $it", 2, listOf("Alias $it")) }
        val labels = listOf("next", "series", "browse", "docs", "rule:Riga 23")
        val rows = unifiedHomeRows(setOf("a"), services, rules, labels, setOf("series", "recent"),
            groups, pinned = setOf("g5"))
        assertEquals(labels, rows.options().take(5).map { it.first })
        assertEquals(listOf("next", "browse", "docs", "rule:Riga 23"), rows.visible.take(4))
        assertTrue("recent" !in rows.visible && "series" !in rows.visible)
        assertEquals(24, rows.visible.count { it.startsWith("rule:") })
        assertEquals(6, rows.visible.count { it.startsWith("group:") })
        assertTrue(rows.visible.indexOf("group:g5") < rows.visible.indexOf("movies"))
        assertEquals(listOf("Alias 0"), rows.queries.getValue("group:g0").groupAliases)
        assertTrue(rows.queries.values.all { it.sources == setOf("a") })
        assertEquals(VideoShelf.ARRIVALS, rows.queries.getValue("arrivals").shelf)
        assertEquals(VideoShelf.NEXT, rows.queries.getValue("next").shelf)
        assertFalse(rows.queries.getValue("next").collapseSeries)
        assertEquals(VideoOrder.YEAR_DESC, rows.queries.getValue("released").order)
        assertEquals(VideoShelf.SAVED, rows.queries.getValue("updates").shelf)
        assertEquals(90, rows.queries.getValue("short").maxMinutes)
        assertEquals(30, rows.queries.getValue("time").maxRemainingMinutes)
        assertEquals(7.0, rows.queries.getValue("rated").minRating)
        assertEquals(VideoWatchState.UNWATCHED, rows.queries.getValue("unseen").watchState)
        assertEquals(VideoOrder.LAST_WATCHED, rows.queries.getValue("again").order)
    }

    @Test fun userDefinedRowsCanShareTitlesWithTabsAndShowAlreadySeenCards() {
        val plain = VideoEntry.Heading("Film", "MOVIE", rowKey = "movies")
        val custom = VideoEntry.Heading("Film", query = VideoQuery(), rowKey = "rule:Film")
        assertNotEquals(plain.key, custom.key)
        val items = List(16) {
            VideoEntry.Card(personal = listOf(VideoItem("id$it", "a", "Film $it", VodKind.MOVIE)))
        }
        val seen = hashSetOf<String>()
        val first = previewCards("movies", items, seen)
        assertEquals(12, first.size)
        assertEquals(items.drop(12), previewCards("recent", items, seen))
        for (key in listOf("continue", "next", "saved", "rule:Film", "all"))
            assertEquals(first, previewCards(key, items, seen))
    }

    @Test fun servicesOnlyKeepTheMixedRowsAndDropPersonalOnlyRules() {
        val rules = listOf(VideoRule("Storico", VideoQuery()),
            VideoRule("Misto", VideoQuery(unified = true, services = setOf(a, "PLUTO"))))
        val rows = unifiedHomeRows(emptySet(), services, rules, emptyList(), emptySet())
        assertEquals(setOf("rule:Misto"), rows.queries.keys)
        assertEquals(setOf("PLUTO"), rows.queries.getValue("rule:Misto").services)
        assertTrue(listOf("movies", "series", "genres", "docs", "services").all(rows.visible::contains))
    }
}
