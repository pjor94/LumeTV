package it.lumetv.app.data

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** A child must always be able to return to the PIN-protected profile picker, even without playlists. */
internal fun PersonalPlaylistRepository.hasVideoDestination(context: Context): Boolean =
    videoSources.value.isNotEmpty() || OnlineSettings.get(context).enabled.value.isNotEmpty() ||
        VideoProfiles.get(context).active.value.kids

internal fun PersonalPlaylistRepository.videoDestination(context: Context): Flow<Boolean> =
    combine(videoSources, OnlineSettings.get(context).enabled, VideoProfiles.get(context).active) { personal, services, profile ->
        personal.isNotEmpty() || services.isNotEmpty() || profile.kids
    }.distinctUntilChanged()
