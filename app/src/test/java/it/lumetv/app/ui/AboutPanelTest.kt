package it.lumetv.app.ui

import android.content.Intent
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.activity.ComponentActivity
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AboutPanelTest {
    private fun withPanel(mobile: Boolean, check: (ComponentActivity, CatalogPanelHost) -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        try {
            activity.setContentView(FrameLayout(activity))
            var licensesOpened = false
            AboutPanel(activity, mobile).show({ licensesOpened = true })
            val host = CatalogPanelHost.get(activity)
            assertNull(shadowOf(activity).nextStartedActivity)
            check(activity, host)
            host.findViewWithTag<View>("about_licenses").performClick()
            assertTrue(licensesOpened)
            assertTrue(host.back())
            assertFalse(host.isOpen)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun phoneSharesOnlyThePublicSiteAndOpensTheRepositorySeparately() = withPanel(true) { activity, host ->
        host.findViewWithTag<View>("about_share").performClick()
        val chooser = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertTrue(send.getStringExtra(Intent.EXTRA_TEXT)!!.endsWith("https://pjor94.github.io/LumeTV/"))
        assertFalse(send.hasExtra(Intent.EXTRA_STREAM))
        host.findViewWithTag<View>("about_star").performClick()
        val project = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, project.action)
        assertEquals("https://github.com/pjor94/LumeTV", project.dataString)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun tvUsesPublicLinksWithoutBrowserOrPairingAndBackRestoresAbout() = withPanel(false) { activity, host ->
        val about = host.currentView
        for ((tag, url) in listOf(
            "about_share" to "https://pjor94.github.io/LumeTV/#download",
            "about_star" to "https://github.com/pjor94/LumeTV"
        )) {
            host.findViewWithTag<View>(tag).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val image = host.currentView!!.findViewWithTag<ImageView>("about_qr")
            image.layout(0, 0, 460, 372)
            val bitmap = (image.drawable as BitmapDrawable).bitmap
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
            assertEquals(url, QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text)
            assertNull(shadowOf(activity).nextStartedActivity)
            assertTrue(host.back())
            assertSame(about, host.currentView)
        }
    }
}
