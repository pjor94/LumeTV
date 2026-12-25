package it.lumetv.app.ui

import it.lumetv.app.data.VideoCategory
import it.lumetv.app.data.VideoOrder
import it.lumetv.app.data.VideoQuery
import it.lumetv.app.data.VideoShelf
import it.lumetv.core.VodKind
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VideoBrowseTest {
    private val category = VideoCategory("Azione", "Azione", 20, listOf("VOD · Azione", "VOD · Film · Azione"))
    private val scope = VideoQuery(
        source = "lista", kind = VodKind.MOVIE, genre = "Avventura",
        shelf = VideoShelf.SAVED, order = VideoOrder.TITLE, details = false
    )

    @Test fun `a local search refines the collection from either entry point`() {
        val expected = scope.copy(text = "città", group = category.name, groupAliases = category.aliases)
        assertEquals(expected, scope.inCategory(category).copy(offset = 50).refine(" città "))
        assertEquals(expected, scope.refine("città").inCategory(category))
        assertEquals(scope, expected.refine("").withoutCategory())
        assertTrue(expected.isScoped)
        assertFalse(expected.isHome)
    }

    @Test fun `a real category named like reset keeps its own raw key and replaces all aliases`() {
        val actual = VideoCategory("Tutte le categorie", "Tutte le categorie", 5)
        val selected = scope.inCategory(category).inCategory(actual)
        assertEquals(actual.name, selected.group)
        assertTrue(selected.groupAliases.isEmpty())
        assertEquals(scope, selected.withoutCategory())
        assertFalse(VideoQuery().inCategory(actual).isHome)
    }

    @Test fun `global search explicitly drops filters and keeps the original title`() {
        val query = scope.inCategory(category).refine("Orbita 2x1").allVideos()
        assertEquals(VideoQuery(text = "Orbita 2x1", details = false), query)
        assertFalse(query.isScoped)
        assertFalse(query.isHome)
        assertTrue(query.refine("").isHome)
    }

    @Test fun `leaving continue restores a single poster per series without dropping the category`() {
        val selection = VideoQuery().inCategory(category)
        val watching = selection.inCollection(null, VideoShelf.CONTINUE)
        assertFalse(watching.collapseSeries)
        assertEquals(selection.copy(kind = VodKind.EPISODE), watching.inCollection(VodKind.EPISODE))
    }

    @Test fun `pins and recent groups persist in order and stay separate from genres`() {
        val context = RuntimeEnvironment.getApplication()
        val groups = listOf("Azione", "Dramma", "Musica", "Sport").map { VideoCategory(it, it, 1) }
        VideoCategoryOrder(context).apply {
            visit("Musica")
            visit("Dramma")
            visit("Musica")
            toggle("Sport")
            toggle("Assente")
        }
        val restored = VideoCategoryOrder(context)
        assertEquals(listOf("Sport", "Musica", "Dramma", "Azione"), restored.sorted(groups).map { it.name })
        assertEquals(groups, VideoCategoryOrder(context, genres = true).sorted(groups))
        restored.toggle("Sport")
        assertEquals(listOf("Musica", "Dramma", "Azione", "Sport"), restored.sorted(groups).map { it.name })
    }
}
