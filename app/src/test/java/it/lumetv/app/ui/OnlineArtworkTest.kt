package it.lumetv.app.ui

import android.graphics.Bitmap
import android.graphics.Color
import it.lumetv.app.BuildConfig
import it.lumetv.app.data.LogoDownloadException
import it.lumetv.app.data.decodeVideoArtwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLog
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OnlineArtworkTest {
    private val poster = "https://images.rakuten.tv/poster.png?token=private"
    private val backdrop = "https://images.rakuten.tv/backdrop.png"

    private fun png(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.BLUE)
        check(image.compress(Bitmap.CompressFormat.PNG, 100, out))
        image.recycle()
        return out.toByteArray()
    }

    @Test fun smallPosterDecodesWithoutUpscalingAndIsCachedBeforeTryingBackdrop() = runBlocking {
        val urls = OnlineArtwork.candidates(poster, false, backdrop)
        val requests = mutableListOf<String>()
        val loader = OnlineArtwork.Loader { requests += it.toString(); png(16, 24) }
        val bitmap = requireNotNull(loader.firstAvailable(urls))
        assertEquals(16, bitmap.width)
        assertEquals(24, bitmap.height)
        assertEquals(Color.BLUE, bitmap.getPixel(0, 0))
        assertSame(bitmap, loader.firstAvailable(urls))
        assertEquals(listOf(poster), requests)
    }

    @Test fun sharedDecoderSamplesLargeArtworkAndRejectsBadBounds() {
        val bytes = png(3000, 600)
        val wide = decodeVideoArtwork(bytes, 1200)
        assertEquals(1200, wide.width)
        assertEquals(240, wide.height)
        assertThrows(IllegalArgumentException::class.java) { decodeVideoArtwork(bytes, 0) }
        assertThrows(IllegalArgumentException::class.java) { decodeVideoArtwork(png(8193, 1), 1200) }
        assertThrows(IllegalArgumentException::class.java) { decodeVideoArtwork(byteArrayOf(1, 2), 1200) }
    }

    @Test fun missingOrBlockedPosterUsesOnlyAnApprovedBackdrop() {
        fun urls(path: String, fallback: String) = OnlineArtwork.candidates(path, false, fallback).map { it.toString() }
        assertEquals(listOf(backdrop), urls("", backdrop))
        assertEquals(listOf(poster), urls(poster, poster))
        assertEquals(listOf("https://image.tmdb.org/t/p/w342/poster.jpg", "https://image.tmdb.org/t/p/w780/wide.jpg"),
            urls("/poster.jpg", "/wide.jpg"))
        for (blocked in listOf("https://rakuten.tv.example/test.png", "http://rakuten.tv/test.png",
            "https://user@rakuten.tv/test.png", "https://rakuten.tv:8443/test.png")) {
            assertEquals(listOf(backdrop), urls(blocked, backdrop))
            assertEquals(listOf(poster), urls(poster, blocked))
        }
    }

    @Test fun wedotvArtworkRequiresAnExactHttpsHost() {
        val image = "https://cdn-images.watch4.com/600/2/5413503.webp"
        assertEquals(image, OnlineArtwork.candidates(image, false, "").single().toString())
        for (blocked in listOf(image.replace("https:", "http:"), image.replace("cdn-images.", ""),
            image.replace("watch4.com", "watch4.com.invalid"), image.replace("cdn-images.", "other.cdn-images."))) {
            assertTrue(OnlineArtwork.candidates(blocked, false, "").isEmpty())
        }
    }

    @Test fun justWatchArtworkIsLimitedToTheImageHost() {
        val image = "https://images.justwatch.com/poster/319621144/s332/fantastic-mr-fox.jpg"
        assertEquals(image, OnlineArtwork.candidates(image, false, "").single().toString())
        for (blocked in listOf(image.replace("https:", "http:"), image.replace("images.", "apis."),
            image.replace("images.", "user@images."), image.replace(".com/", ".com:8443/"),
            image.replace("justwatch.com", "justwatch.com.invalid"), image.replace("images.", "other.images."))) {
            assertTrue(OnlineArtwork.candidates(blocked, false, "").isEmpty())
        }
    }

    @Test fun nexoArtworkRequiresAnExactHttpsHost() {
        val root = "https://nexostudios.tv.it/nexo-app/"
        val thumbnail = OnlineArtwork.candidates(root + "public/posters/film-1_23.png", false, "").single()
        assertEquals("/nexo-app/thumb.php", thumbnail.encodedPath)
        assertEquals("public/posters/film-1_23.png", thumbnail.queryParameter("src"))
        assertEquals("400", thumbnail.queryParameter("w"))
        val allowed = setOf("streamer.nexotv.it", "streamer.d-dr.com", "nexoapp.d-dr.com",
            "nexo.gotraxx.com", "nexostudios.tv.it", "play.nexotv.it")
        for (host in allowed) {
            val poster = "https://$host/poster.jpg"
            assertEquals(poster, OnlineArtwork.candidates(poster, false, "").single().toString())
            for (blocked in listOf("http://$host", "https://sub.$host", "https://$host.example",
                "https://user@$host", "https://$host:8443")) {
                assertTrue(blocked, OnlineArtwork.candidates("$blocked/poster.jpg", false, "").isEmpty())
            }
        }
    }

    @Test fun failedDownloadOrDecodeUsesBackdropWithoutCachingItAsThePoster() = runBlocking {
        val urls = OnlineArtwork.candidates(poster, false, backdrop)
        for (httpFailure in listOf(false, true)) {
            val requests = mutableListOf<String>()
            val loader = OnlineArtwork.Loader {
                requests += it.toString()
                if (it == urls.first()) {
                    if (httpFailure) throw LogoDownloadException(404)
                    byteArrayOf(1, 2)
                } else png(32, 18)
            }
            val bitmap = requireNotNull(loader.firstAvailable(urls))
            assertEquals(listOf(poster, backdrop), requests)
            assertNull(loader.cached(urls.first()))
            assertSame(bitmap, loader.cached(urls.last()))
            assertEquals(32, bitmap.width)
        }
        if (BuildConfig.DEBUG) {
            val diagnostics = ShadowLog.getLogsForTag("LumeArtwork").toString()
            assertTrue(diagnostics.contains("http=404"))
            assertFalse(diagnostics.contains("private"))
        }
    }

    @Test fun leavingACardNeverStartsTheBackdropRequest() = runBlocking {
        val requests = mutableListOf<String>()
        val loader = OnlineArtwork.Loader { requests += it.toString(); throw CancellationException() }
        val failure = runCatching { loader.firstAvailable(OnlineArtwork.candidates(poster, false, backdrop)) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(listOf(poster), requests)
    }
}
