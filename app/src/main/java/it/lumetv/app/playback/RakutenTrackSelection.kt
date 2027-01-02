package it.lumetv.app.playback

import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import it.lumetv.app.data.OnlineSource

/** Route by period, not the UI's current channel, which can change during preparation. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun playbackTrackSelections(): ExoTrackSelection.Factory {
    val standard = AdaptiveTrackSelection.Factory()
    // Let a fast connection replace queued low-resolution chunks sooner. Keep Media3's
    // bandwidth margin and downshift policy, including when a connection slows mid-film.
    val rakuten = AdaptiveTrackSelection.Factory(
        4_000, AdaptiveTrackSelection.DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS,
        10_000, 1280, 720, AdaptiveTrackSelection.DEFAULT_BANDWIDTH_FRACTION
    )
    return ExoTrackSelection.Factory { definitions, meter, period, timeline ->
        val adaptiveVideo = definitions.any {
            it != null && it.group.type == C.TRACK_TYPE_VIDEO && it.tracks.size > 1
        }
        val factory = if (adaptiveVideo && !period.isAd && timeline.isRakutenVod(period.periodUid)) rakuten else standard
        factory.createTrackSelections(definitions, meter, period, timeline)
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun Timeline.isRakutenVod(uid: Any): Boolean {
    val index = getIndexOfPeriod(uid)
    if (index == C.INDEX_UNSET) return false
    val window = getPeriod(index, Timeline.Period()).windowIndex
    return getWindow(window, Timeline.Window()).mediaItem.localConfiguration?.tag == OnlineSource.RAKUTEN
}
