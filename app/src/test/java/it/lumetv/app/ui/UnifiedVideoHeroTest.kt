package it.lumetv.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.text.Layout
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.children
import it.lumetv.app.data.VideoItem
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.core.VodKind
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
    @Test fun tallFallbackDoesNotMoveTheNextShelfOrChangeTheTitleOnPhone() {
        val context: Context = RuntimeEnvironment.getApplication()
        val item = VideoItem("1", "list", "Un lungo viaggio di ritorno a casa", VodKind.MOVIE)
        val hero = UnifiedVideoHero(context, true, {}, {})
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
        assertEquals(before, hero.children.filterIsInstance<ImageView>().single().height)
        val title = requireNotNull(hero.findViewWithTag<TextView>("video_featured_title"))
        assertEquals(item.title, title.text.toString())
        assertEquals(Layout.BREAK_STRATEGY_BALANCED, title.breakStrategy)
        assertEquals(2, title.maxLines)
    }
}
