package it.lumetv.app.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import it.lumetv.app.data.OnlineSource
import it.lumetv.app.data.SourceException
import it.lumetv.app.data.rakutenPlaybackError
import it.lumetv.core.PlaylistFormatException
import java.io.IOException
import javax.net.ssl.SSLException

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun HttpDataSource.InvalidResponseCodeException.missingAt(entry:Uri?):Boolean =
    entry!=null && (responseCode==404 || responseCode==410) && dataSpec.uri==entry

/** Skip Media3's internal retries only for the missing VOD file or initial manifest.
 * Segments and alternate renditions still use the standard fallback and retry policy. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class VodLoadErrorPolicy(private val entry:Uri):DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo:LoadErrorHandlingPolicy.LoadErrorInfo):Long {
        val http=generateSequence<Throwable>(loadErrorInfo.exception){it.cause}
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
        return if(http?.missingAt(entry)==true)C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)
    }
}

data class PlaybackFailure(val message: String, val recoverable: Boolean) {
    companion object {
        fun fromSource(error: Exception, onDemand: Boolean = false): PlaybackFailure {
            val recoverable = when (error) {
                is SourceException -> error.status == 408 || error.status in 500..599
                is SSLException -> false
                is IOException -> true
                else -> false
            }
            return PlaybackFailure((error as? SourceException)?.message ?: (error as? PlaylistFormatException)?.message
                ?: if (onDemand) "Impossibile avviare il video. Controlla la connessione e riprova."
                else "Non riesco ad aprire la diretta. Controlla la connessione e riprova.", recoverable)
        }

        internal fun fromPlayer(error: PlaybackException, onDemand: Boolean = false, vodEntry: Uri? = null,
                                onlineSource: OnlineSource? = null): PlaybackFailure {
            val causes = generateSequence<Throwable>(error) { it.cause }.toList()
            val http = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
            val httpStatus = http?.responseCode
            val rakuten = onlineSource == OnlineSource.RAKUTEN
            val profileError = if (rakuten) rakutenPlaybackError(httpStatus) else null
            val unavailable = rakuten && httpStatus in setOf(404, 410)
            val missing = http?.missingAt(vodEntry)==true
            val recoverable = when {
                missing || unavailable || (rakuten && httpStatus == 403) -> false
                causes.any { it is SSLException } -> false
                httpStatus != null -> httpStatus in setOf(401, 403, 404, 408, 410) || httpStatus in 500..599
                else -> error.errorCode in setOf(
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                    PlaybackException.ERROR_CODE_TIMEOUT,
                    PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
                )
            }
            val message = when {
                unavailable && !missing -> "Rakuten TV non ha reso disponibile la risorsa richiesta."
                rakuten && error.errorCode == PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR ->
                    "I dati di protezione di questo titolo Rakuten TV non sono compatibili."
                rakuten && error.errorCode == PlaybackException.ERROR_CODE_DRM_DEVICE_REVOKED ->
                    "Il sistema di protezione segnala che il dispositivo è stato revocato."
                rakuten && error.errorCode == PlaybackException.ERROR_CODE_DRM_LICENSE_EXPIRED ->
                    "La licenza caricata è scaduta. Riapri il titolo su Rakuten TV."
                onDemand && error.errorCode == PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED ->
                    "Il dispositivo non è riuscito a configurare la riproduzione protetta."
                profileError != null -> profileError
                onDemand && error.errorCode == PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED &&
                    httpStatus in setOf(401, 403) -> when (onlineSource) {
                        OnlineSource.RAKUTEN -> "Rakuten TV ha rifiutato la licenza per questo titolo nella sessione ospite. Prova un’altra fonte."
                        else -> "Il servizio non ha autorizzato la licenza per questo video."
                    }
                rakuten && httpStatus == 403 -> "Rakuten TV non autorizza la riproduzione di questo video."
                missing -> "Impossibile avviare il video. Il titolo non è disponibile."
                httpStatus == 429 -> "Il servizio richiede una pausa. Riprova più tardi."
                httpStatus in setOf(401, 403) -> if(onDemand)"Il servizio non autorizza la riproduzione di questo video." else "L’emittente non autorizza questo flusso dalla rete attuale."
                else -> when (error.errorCode) {
                    PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED -> if(onDemand)"Il servizio non ha rilasciato la licenza per questo video." else "L’emittente non ha rilasciato la licenza DRM. Riprova o scegli un altro canale."
                    PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED, PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR -> "Il dispositivo non riesce a inizializzare la riproduzione protetta."
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> if(onDemand)"Il dispositivo non supporta questo formato video." else "Il formato video di questo canale non è supportato dalla TV."
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> "Connessione assente. Controlla la rete e riprova."
                    else -> if(onDemand)"Impossibile avviare il video." else "La diretta si è interrotta. Premi OK per riprovare o Indietro per scegliere un altro canale."
                }
            }
            // A license request may itself fail with HTTP 403 or 500: do not retry DRM errors.
            return PlaybackFailure(message, recoverable && error.errorCode !in 6000..6999)
        }
    }
}
