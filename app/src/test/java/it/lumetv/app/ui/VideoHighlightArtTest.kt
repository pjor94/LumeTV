package it.lumetv.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View.MeasureSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VideoHighlightArtTest {
    private fun VideoHighlightArt.render(width: Int): Bitmap {
        val exact = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
        measure(exact, MeasureSpec.makeMeasureSpec(240, MeasureSpec.AT_MOST))
        assertEquals(0, measuredHeight)
        measure(exact, MeasureSpec.makeMeasureSpec(240, MeasureSpec.EXACTLY))
        assertEquals(240, measuredHeight)
        layout(0, 0, measuredWidth, measuredHeight)
        return Bitmap.createBitmap(width, 240, Bitmap.Config.ARGB_8888).also { draw(Canvas(it)) }
    }

    @Test fun posterKeepsBothEndsAndHasADimSurround() {
        val poster = Bitmap.createBitmap(80, 160, Bitmap.Config.ARGB_8888)
        poster.eraseColor(Color.RED)
        Canvas(poster).apply {
            drawRect(0f, 0f, 80f, 24f, Paint().apply { color = Color.GREEN })
            drawRect(0f, 115f, 80f, 160f, Paint().apply { color = Color.BLUE })
        }
        for (mobile in listOf(true, false)) {
            val view = VideoHighlightArt(RuntimeEnvironment.getApplication(), mobile)
            view.show(poster, animated = false)
            val frame = view.render(if (mobile) 320 else 800)
            val center = if (mobile) 160 else 616
            assertTrue(Color.green(frame.getPixel(center, 20)) > 200)
            val bottom = frame.getPixel(center, 192)
            assertTrue(Color.blue(bottom) > Color.red(bottom) + 10)
            assertTrue(Color.red(frame.getPixel(frame.width - 8, 120)) in 25..145)
            view.show(null, animated = true)
            assertEquals(Color.TRANSPARENT, view.render(frame.width).getPixel(center, 20))
            assertFalse(poster.isRecycled)
        }
    }

    @Test fun wideImageDarkensTheTextSideOfEachLayout() {
        val backdrop = Bitmap.createBitmap(400, 160, Bitmap.Config.ARGB_8888)
        backdrop.eraseColor(Color.WHITE)
        for (mobile in listOf(true, false)) {
            val view = VideoHighlightArt(RuntimeEnvironment.getApplication(), mobile)
            view.show(backdrop, animated = false)
            val frame = view.render(if (mobile) 320 else 800)
            assertTrue(Color.red(frame.getPixel(frame.width - 40, 20)) > 200)
            val copy = if (mobile) frame.getPixel(160, 200) else frame.getPixel(240, 120)
            assertTrue(Color.red(copy) < 70)
        }
    }
}
