package it.lumetv.app.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.MediaDrmCallbackException
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import it.lumetv.app.data.HttpClient
import it.lumetv.app.data.OnlineSource
import it.lumetv.app.data.RakutenProfile
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class OnlineDrmTest {
    @Test fun rakutenUsesOnlyTheOfferedLicenseAndNativeRequestHeaders() {
        MockWebServer().use { server ->
            for (tv in listOf(false, true)) {
                val profile = RakutenProfile(tv)
                val url = server.url("/license?sig=a%2Fb").toString()
                val callback = HttpMediaDrmCallback(url, true, onlineLicenseFactory(OkHttpClient()))
                profile.licenseHeaders.forEach { (key, value) -> callback.setKeyRequestProperty(key, value) }
                server.enqueue(MockResponse().setBody("ok"))
                val bytes = byteArrayOf(1, 0, 2)
                callback.executeKeyRequest(C.WIDEVINE_UUID,
                    ExoMediaDrm.KeyRequest(bytes, server.url("/manifest-default").toString()))
                val request = server.takeRequest()
                assertEquals("/license?sig=a%2Fb", request.path)
                assertEquals("POST", request.method)
                assertArrayEquals(bytes, request.body.readByteArray())
                assertEquals(listOf(profile.mediaHeaders.getValue("User-Agent")), request.headers.values("User-Agent"))
                assertEquals(listOf("application/octet-stream"), request.headers.values("Content-Type"))
                assertNull(request.getHeader("Origin"))
                assertNull(request.getHeader("Referer"))
                assertNull(request.getHeader("Cookie"))
            }
        }
    }

    @Test fun `a licence refusal is separate from provisioning and ordinary media errors`() {
        val http = HttpDataSource.InvalidResponseCodeException(403, "Denied", null, emptyMap(),
            DataSpec(Uri.parse("https://provider.example/license?private=1")), byteArrayOf())
        fun failure(code: Int, source: OnlineSource = OnlineSource.RAKUTEN) =
            PlaybackFailure.fromPlayer(PlaybackException("failure", http, code), true, onlineSource = source)
        val licence = failure(PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED)
        assertFalse(licence.recoverable)
        assertTrue(licence.message.contains("Rakuten TV"))
        assertFalse(licence.message.contains("private"))
        assertFalse(failure(PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED,
            OnlineSource.LA7).message.contains("Rakuten"))
        val provisioning = failure(PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED)
        assertFalse(provisioning.recoverable)
        assertTrue(provisioning.message.contains("dispositivo"))
        val media = failure(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
        assertFalse(media.message.contains("licenza"))
        assertFalse(media.recoverable)
        assertTrue(failure(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, OnlineSource.LA7).recoverable)
    }

    @Test fun rakutenReportsWrappedWidevineRefusalsWithoutReopeningOrRevealingRequestData() {
        MockWebServer().use { server ->
            val url = server.url("/license?token=private").toString()
            val callback = HttpMediaDrmCallback(url, true, onlineLicenseFactory(OkHttpClient()))
            for ((status, message) in mapOf(400 to "profilo", 403 to "licenza", 426 to "requisiti")) {
                server.enqueue(MockResponse().setResponseCode(status).setBody("private"))
                val cause = assertThrows(MediaDrmCallbackException::class.java) {
                    callback.executeKeyRequest(C.WIDEVINE_UUID, ExoMediaDrm.KeyRequest(byteArrayOf(1, 2), ""))
                }
                val error = PlaybackException("private", cause, PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED)
                val failure = PlaybackFailure.fromPlayer(error, true, onlineSource = OnlineSource.RAKUTEN)
                assertFalse(failure.recoverable)
                assertTrue(failure.message.contains(message))
                assertFalse(failure.message.contains("private"))
                assertFalse(PlaybackFailure.fromPlayer(error, true, onlineSource = OnlineSource.LA7).message.contains("Rakuten"))
            }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun `one user agent per request and origin only on licence`() {
        MockWebServer().use { server ->
            val url = server.url("/license").toString()
            val callback = HttpMediaDrmCallback(url, true, onlineLicenseFactory(OkHttpClient()))
            callback.setKeyRequestProperty("User-Agent", "Provider Agent")
            callback.setKeyRequestProperty("Origin", "https://provider.example")
            callback.setKeyRequestProperty("Content-Type", "application/octet-stream")
            server.enqueue(MockResponse().setBody("ok"))
            callback.executeKeyRequest(C.WIDEVINE_UUID, ExoMediaDrm.KeyRequest(byteArrayOf(1, 2), ""))
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/license", request.path)
            assertEquals(listOf("Provider Agent"), request.headers.values("User-Agent"))
            assertEquals("https://provider.example", request.getHeader("Origin"))
            assertEquals(listOf("application/octet-stream"), request.headers.values("Content-Type"))
            assertArrayEquals(byteArrayOf(1, 2), request.body.readByteArray())

            server.enqueue(MockResponse().setBody("ok"))
            callback.executeProvisionRequest(C.WIDEVINE_UUID,
                ExoMediaDrm.ProvisionRequest("test".toByteArray(), server.url("/provision").toString()))
            val provisioning = server.takeRequest()
            assertEquals(listOf(HttpClient.USER_AGENT), provisioning.headers.values("User-Agent"))
            assertNull(provisioning.getHeader("Origin"))
        }
    }

    @Test fun `a refusal does not repeat the licence request but outages keep the standard policy`() {
        val policy = OnlineDrmErrorPolicy()
        val spec = DataSpec(Uri.parse("https://provider.example/license"))
        fun delay(code: Int): Long {
            val error = HttpDataSource.InvalidResponseCodeException(
                code, "Unavailable", null, emptyMap(), spec, byteArrayOf())
            return policy.getRetryDelayMsFor(LoadErrorHandlingPolicy.LoadErrorInfo(
                LoadEventInfo.Builder(1L, spec, 0L).build(), MediaLoadData(C.DATA_TYPE_DRM), error, 1))
        }
        for (code in listOf(401, 403, 429)) assertEquals(C.TIME_UNSET, delay(code))
        for (code in listOf(408, 500, 503)) assertNotEquals(C.TIME_UNSET, delay(code))
    }

    @Test fun rakutenDrmAndMediaHaveIndependentBudgetsAndNeverRetryRefusals() {
        val drm = RakutenLoadPolicy(true)
        val media = RakutenLoadPolicy(false)
        assertEquals(1, drm.getMinimumLoadableRetryCount(C.DATA_TYPE_DRM))
        assertEquals(5, media.getMinimumLoadableRetryCount(C.DATA_TYPE_MANIFEST))
        val spec = DataSpec(Uri.parse("https://provider.example/source"))
        fun delay(policy: RakutenLoadPolicy, code: Int, nested: Boolean = false): Long {
            val http = HttpDataSource.InvalidResponseCodeException(
                code, "Unavailable", null, emptyMap(), spec, byteArrayOf())
            val error = if (nested) java.io.IOException(http) else http
            val type = if (policy === drm) C.DATA_TYPE_DRM else C.DATA_TYPE_MANIFEST
            return policy.getRetryDelayMsFor(LoadErrorHandlingPolicy.LoadErrorInfo(
                LoadEventInfo.Builder(1L, spec, 0L).build(), MediaLoadData(type), error, 1))
        }
        for (code in listOf(401, 429)) assertEquals(C.TIME_UNSET, delay(drm, code, true))
        for (policy in listOf(drm, media)) {
            for (code in listOf(400, 403, 404, 410, 426)) {
                assertEquals(C.TIME_UNSET, delay(policy, code))
                assertEquals(C.TIME_UNSET, delay(policy, code, true))
            }
            assertNotEquals(C.TIME_UNSET, delay(policy, 503))
        }
    }

    @Test fun unavailableIsNotAnExpiredLicence() {
        val http = HttpDataSource.InvalidResponseCodeException(410, "Gone", null, emptyMap(),
            DataSpec(Uri.parse("https://provider.example/license")), byteArrayOf())
        val error = PlaybackException("failure", http, PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED)
        val failure = PlaybackFailure.fromPlayer(error, true, onlineSource = OnlineSource.RAKUTEN)
        assertFalse(failure.recoverable)
        assertFalse(failure.message.contains("scaduta"))
    }
}
