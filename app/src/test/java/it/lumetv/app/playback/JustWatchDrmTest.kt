package it.lumetv.app.playback

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.MediaDrmCallbackException
import it.lumetv.app.data.JustWatchSample
import it.lumetv.app.data.JustWatchVod
import it.lumetv.app.data.OnlineSource
import it.lumetv.core.DrmScheme
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class JustWatchDrmTest {
    // Intercept the request in process. All challenge and response bytes are synthetic.
    private fun exercise(status: Int) {
        val response = JustWatchSample.response(JustWatchSample.payload())
        val stream = JustWatchVod().evaluate(response, JustWatchSample.OFFER)
        val drm = requireNotNull(stream.drm)
        assertEquals(DrmScheme.WIDEVINE, drm.scheme)
        val calls = AtomicInteger()
        val sample = byteArrayOf(1, 2, 3, 4)
        val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .addInterceptor { chain ->
                val request = chain.request()
                calls.incrementAndGet()
                assertEquals("POST", request.method)
                assertEquals(JustWatchSample.LICENSE, request.url.toString())
                assertNotEquals(stream.url, request.url.toString())
                assertEquals("application/octet-stream", request.header("Content-Type"))
                for (key in listOf("Cookie", "Authorization", "Referer", "Origin")) assertNull(request.header(key))
                val sink = okio.Buffer()
                request.body!!.writeTo(sink)
                assertArrayEquals(sample, sink.readByteArray())
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status)
                    .message("test").body("private".toResponseBody()).build()
            }.build()
        val callback = HttpMediaDrmCallback(drm.licenseUrl, true, onlineLicenseFactory(client))
        drm.headers.forEach { (key, value) -> callback.setKeyRequestProperty(key, value) }
        fun send() = callback.executeKeyRequest(C.WIDEVINE_UUID,
            ExoMediaDrm.KeyRequest(sample, "https://wrong.invalid/unused"))
        if (status == 200) send() else {
            val cause = assertThrows(MediaDrmCallbackException::class.java) { send() }
            val error = PlaybackException("private", cause, PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED)
            val failure = PlaybackFailure.fromPlayer(error, onDemand = true, onlineSource = OnlineSource.JUSTWATCH)
            assertFalse(failure.recoverable)
            assertFalse(failure.message.contains("private"))
        }
        assertEquals(1, calls.get())
    }

    @Test fun allowedOfferRoutesOnlyToSessionLicense() = exercise(200)
    @Test fun refusedChallengeStopsAtOneAttempt() = exercise(403)
}
