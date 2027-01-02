package it.lumetv.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.text.Layout
import android.view.View
import android.widget.TextView
import androidx.core.view.children
import it.lumetv.app.data.OnlineSource
import it.lumetv.app.data.OnlineTitle
import it.lumetv.app.data.VideoItem
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.core.VodKind
import it.lumetv.core.VodMediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h720dp-mdpi")
class UnifiedVideoHeroTest {
    @Test fun justWatchUsesTheStandardFeaturedActionOnPhoneAndTv() {
        val context: Context = RuntimeEnvironment.getApplication()
        val jw = OnlineSource.JUSTWATCH
        val film = OnlineTitle(0, VodMediaType.MOVIE, "Orizzonte", 2021, "", "", "",
            setOf(jw), mapOf(jw to "tm123"))
        for (mobile in listOf(true, false)) {
            val hero = UnifiedVideoHero(context, mobile, { _, _ -> }, {})
            fun label(item: OnlineTitle): String {
                hero.bind(VideoEntry.Featured(VideoEntry.Card(online = item), false))
                return hero.findViewWithTag<TextView>("video_featured_play").text.toString()
            }
            assertEquals("Guarda", label(film))
            assertEquals("Guarda", label(film.copy(type = VodMediaType.TV)))
            assertEquals("Guarda", label(film.copy(sources = setOf(jw, OnlineSource.WEDOTV),
                nativeIds = film.nativeIds + (OnlineSource.WEDOTV to "orizzonte"))))
        }
    }

    @Test @Config(qualifiers = "w960dp-h540dp-land-mdpi")
    fun tvKeepsControlsAndShelfInPlaceForLongTitlesAndMissingPlots() {
        val context: Context = RuntimeEnvironment.getApplication()
        val hero = UnifiedVideoHero(context, false, { _, _ -> }, {})
        fun position(name: String, plot: String): Pair<Int, Int> {
            val item = VideoItem("1", "list", name, VodKind.MOVIE, description = plot)
            hero.bind(VideoEntry.Featured(VideoEntry.Card(personal = listOf(item)), false), 0, 6)
            hero.measure(View.MeasureSpec.makeMeasureSpec(context.dp(868), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            hero.layout(0, 0, hero.measuredWidth, hero.measuredHeight)
            val pages = hero.findViewWithTag<View>("video_featured_pages")
            val title = hero.findViewWithTag<TextView>("video_featured_title")
            assertTrue(title.height >= title.lineHeight)
            assertTrue(pages.bottom <= hero.height)
            return hero.height to pages.top
        }
        assertEquals(position("Il viaggio", "Una storia."), position("Un lungo viaggio di ritorno a casa tra le montagne", ""))
    }

    @Test fun tallFallbackDoesNotMoveTheNextShelfOrChangeTheTitleOnPhone() {
        val context: Context = RuntimeEnvironment.getApplication()
        val item = VideoItem("1", "list", "Un lungo viaggio di ritorno a casa", VodKind.MOVIE)
        val hero = UnifiedVideoHero(context, true, { _, _ -> }, {})
        hero.bind(VideoEntry.Featured(VideoEntry.Card(personal = listOf(item)), false))
        hero.clearImage()
        fun measure(): Int {
            hero.measure(View.MeasureSpec.makeMeasureSpec(context.dp(336), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            hero.layout(0, 0, hero.measuredWidth, hero.measuredHeight)
            return hero.measuredHeight
        }
        val before = measure()
        assertTrue(before >= context.dp(224))
        hero.display(Bitmap.createBitmap(480, 960, Bitmap.Config.RGB_565))
        assertEquals(before, measure())
        assertEquals(before, hero.children.filterIsInstance<VideoHighlightArt>().single().height)
        val title = requireNotNull(hero.findViewWithTag<TextView>("video_featured_title"))
        assertEquals(item.title, title.text.toString())
        assertEquals(Layout.BREAK_STRATEGY_BALANCED, title.breakStrategy)
        assertEquals(2, title.maxLines)
    }
}
