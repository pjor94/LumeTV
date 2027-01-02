package it.lumetv.app.playback

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.source.chunk.MediaChunkIterator
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.BandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import it.lumetv.app.data.OnlineSource
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class RakutenTrackSelectionTest {
    private val meter = object : BandwidthMeter by DefaultBandwidthMeter.Builder(RuntimeEnvironment.getApplication()).build() {
        var estimate = 0L
        override fun getBitrateEstimate() = estimate
    }

    private fun selection(tag: Any? = OnlineSource.RAKUTEN, ad: Boolean = false,
                          missing: Boolean = false, fixed: Boolean = false): ExoTrackSelection {
        fun video(width: Int, height: Int, bitrate: Int) = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264)
            .setWidth(width).setHeight(height).setAverageBitrate(bitrate).build()
        val group = TrackGroup("video", video(768, 432, 700_000), video(1280, 720, 3_000_000),
            video(1920, 1080, 6_000_000))
        val tracks = if (fixed) intArrayOf(1) else intArrayOf(0, 1, 2)
        val item = MediaItem.Builder().setUri("https://example.invalid/video.mpd").setTag(tag).build()
        val timeline = SinglePeriodTimeline(100_000_000L, true, false, false, null, item)
        val uid = timeline.getUidOfPeriod(0)
        val period = if (ad) MediaPeriodId(uid, 0, 0, 1L) else MediaPeriodId(uid)
        val definition = ExoTrackSelection.Definition(group, *tracks)
        return requireNotNull(playbackTrackSelections().createTrackSelections(arrayOf(definition), meter, period,
            if (missing) Timeline.EMPTY else timeline).single()).apply { enable() }
    }

    private fun ExoTrackSelection.height(mbps: Int, bufferedSeconds: Int): Int {
        meter.estimate = mbps * 1_000_000L
        updateSelectedTrack(0L, bufferedSeconds * 1_000_000L, C.TIME_UNSET, emptyList(),
            Array(length()) { MediaChunkIterator.EMPTY })
        return selectedFormat.height
    }

    @Test fun `auto requires headroom and buffer and responds to a slow connection`() {
        val auto = selection()
        assertEquals(432, auto.height(2, 0))
        assertEquals(432, auto.height(10, 2))
        assertEquals(720, auto.height(6, 5))
        assertEquals(1080, auto.height(10, 5))
        assertEquals(432, auto.height(2, 2))
        assertEquals(720, auto.height(6, 5))
    }

    @Test fun `other items ads and missing periods retain the standard buffer threshold`() {
        for (auto in listOf(selection(tag = null), selection(ad = true), selection(missing = true))) {
            assertEquals(432, auto.height(2, 0))
            assertEquals(432, auto.height(10, 5))
            assertEquals(1080, auto.height(10, 12))
        }
    }

    @Test fun `a fixed track stays selected across bandwidth changes`() {
        val manual = selection(fixed = true)
        assertEquals(720, manual.height(2, 0))
        assertEquals(720, manual.height(10, 15))
    }
}
