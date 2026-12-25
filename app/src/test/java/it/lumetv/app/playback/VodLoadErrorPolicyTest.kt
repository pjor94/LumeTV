package it.lumetv.app.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class VodLoadErrorPolicyTest {
    private val entry=Uri.parse("https://example.org/video.mp4")
    private val segment=Uri.parse("https://example.org/part.ts")
    private fun error(code:Int,uri:Uri)=HttpDataSource.InvalidResponseCodeException(
        code,"Unavailable",null,emptyMap(),DataSpec(uri),byteArrayOf())
    private fun failure(code:Int,uri:Uri=entry,vod:Boolean=true)=PlaybackFailure.fromPlayer(
        PlaybackException("failure",error(code,uri),PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS),
        onDemand=vod,vodEntry=if(vod)entry else null)
    private fun delay(code:Int,uri:Uri):Long {
        val cause=error(code,uri)
        val info=LoadErrorHandlingPolicy.LoadErrorInfo(LoadEventInfo(1L,cause.dataSpec,0L),
            MediaLoadData(C.DATA_TYPE_MEDIA),cause,1)
        return VodLoadErrorPolicy(entry).getRetryDelayMsFor(info)
    }

    @Test fun `only missing VOD entry points bypass both retry loops`() {
        for(code in listOf(404,410)){
            assertFalse(failure(code).recoverable)
            assertEquals(C.TIME_UNSET,delay(code,entry))
            assertTrue(failure(code,vod=false).recoverable)
            assertTrue(failure(code,segment).recoverable)
            assertNotEquals(C.TIME_UNSET,delay(code,segment))
        }
        for(code in listOf(401,403,408,500,503))assertTrue(failure(code).recoverable)
    }
}
