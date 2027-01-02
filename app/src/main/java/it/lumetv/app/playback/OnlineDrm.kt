package it.lumetv.app.playback

import androidx.media3.common.C
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import it.lumetv.app.data.HttpClient
import okhttp3.OkHttpClient

// setUserAgent appends a second value after Media3's key request headers. A default is
// overridden by the provider instead. Keep all licence-specific headers off provisioning.
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun onlineLicenseFactory(client: OkHttpClient) = OkHttpDataSource.Factory(client)
    .setDefaultRequestProperties(mapOf("User-Agent" to HttpClient.USER_AGENT))

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun LoadErrorHandlingPolicy.LoadErrorInfo.httpStatus() =
    generateSequence<Throwable>(exception) { it.cause }
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class OnlineDrmErrorPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        return when (loadErrorInfo.httpStatus()) {
            401, 403, 429 -> C.TIME_UNSET
            else -> super.getRetryDelayMsFor(loadErrorInfo)
        }
    }
}

/** The retry budgets belong to a single Media3 load. The app does not reopen a denied licence. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class RakutenLoadPolicy(private val drm: Boolean) : DefaultLoadErrorHandlingPolicy(if (drm) 1 else 5) {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val status = loadErrorInfo.httpStatus()
        if (status in setOf(400, 403, 404, 410, 426) || drm && status in setOf(401, 429))
            return C.TIME_UNSET
        return super.getRetryDelayMsFor(loadErrorInfo)
    }
}
