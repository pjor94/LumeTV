package it.lumetv.app.data

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.media.MediaDrm
import android.os.Build
import android.view.Display
import androidx.core.content.edit
import androidx.media3.common.C
import it.lumetv.app.BuildConfig
import it.lumetv.app.home.HomeChannels
import it.lumetv.core.DrmScheme
import java.util.UUID

/** An installation belongs to Lume. The UUID never leaves the device or grants access to a video. */
internal object RakutenInstallation {
    @Synchronized fun id(context: Context): String {
        val prefs = context.getSharedPreferences("online_video_sources", Context.MODE_PRIVATE)
        val stored = prefs.getString("rakuten_installation", null)
        if (stored != null && runCatching { UUID.fromString(stored).toString() == stored }.getOrDefault(false))
            return stored
        return UUID.randomUUID().toString().also { prefs.edit { putString("rakuten_installation", it) } }
    }
}

internal enum class RakutenQuality(val width: Int, val height: Int) {
    // Rakuten's SD DASH packages can include a 960x540 representation.
    SD(960, 540), HD(1280, 720), FHD(1920, 1080), UHD(3840, 2160);

    companion object {
        fun display(width: Int, height: Int): RakutenQuality {
            val long = maxOf(width, height)
            val short = minOf(width, height)
            return entries.lastOrNull { it.width <= long && it.height <= short } ?: SD
        }
    }
}

internal data class RakutenDrmInfo(
    val securityLevel: String? = null,
    val connectedHdcp: String? = null,
    val maxHdcp: String? = null
)

/** The AVOD client can change during negotiation. The physical device type stays the same. */
internal data class RakutenProfile(
    val television: Boolean,
    val appVersion: String = BuildConfig.VERSION_NAME,
    val appBundle: String? = BuildConfig.APPLICATION_ID,
    val appStoreUrl: String? = null,
    val client: Client = if (television) Client.ANDROID_TV else Client.ANDROID
) {
    enum class Client(val identifier: String) { ANDROID_TV("andtv"), ANDROID("android") }

    val deviceIdentifier = client.identifier
    val player = "$deviceIdentifier:DASH-CENC:WVM"
    val mediaHeaders = mapOf("User-Agent" to "LumeTV/$appVersion (Android)")
    val apiHeaders = mediaHeaders + mapOf("Accept" to "application/json", "Accept-Language" to "it-IT,it;q=0.9")
    val licenseHeaders = mediaHeaders + ("Content-Type" to "application/octet-stream")
}

/** Capability properties are informational. Only MediaDrm and the service enforce playback rights. */
internal data class RakutenDevice(
    val systems: Map<DrmScheme, RakutenDrmInfo>,
    val quality: RakutenQuality,
    val profile: RakutenProfile,
    val hdrTypes: Set<Int> = emptySet(),
    val surround: Boolean = false
) {
    val requestedQuality = minOf(quality, RakutenQuality.FHD)

    companion object {
        @Suppress("DEPRECATION")
        private fun probe(uuid: UUID): RakutenDrmInfo? {
            if (!runCatching { MediaDrm.isCryptoSchemeSupported(uuid) }.getOrDefault(false)) return null
            val module = runCatching { MediaDrm(uuid) }.getOrNull() ?: return RakutenDrmInfo()
            fun property(key: String) = runCatching { module.getPropertyString(key).trim().ifEmpty { null } }.getOrNull()
            return try {
                val current = if (Build.VERSION.SDK_INT >= 28) runCatching { module.connectedHdcpLevel.toString() }.getOrNull() else null
                val maximum = if (Build.VERSION.SDK_INT >= 28) runCatching { module.maxHdcpLevel.toString() }.getOrNull() else null
                RakutenDrmInfo(property("securityLevel"), current ?: property("hdcpLevel"), maximum ?: property("maxHdcpLevel"))
            } finally {
                if (Build.VERSION.SDK_INT >= 28) module.close() else module.release()
            }
        }

        @Suppress("DEPRECATION")
        fun inspect(context: Context): RakutenDevice {
            RakutenInstallation.id(context)
            val systems = buildMap {
                probe(C.WIDEVINE_UUID)?.let { put(DrmScheme.WIDEVINE, it) }
            }
            val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            val quality = runCatching { display?.mode?.let { RakutenQuality.display(it.physicalWidth, it.physicalHeight) } }
                .getOrNull() ?: RakutenQuality.FHD
            val hdr = if (Build.VERSION.SDK_INT >= 24)
                runCatching { display?.hdrCapabilities?.supportedHdrTypes?.toSet() }.getOrNull().orEmpty() else emptySet()
            val surround = runCatching {
                context.getSystemService(AudioManager::class.java)?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    ?.any { output -> output.channelCounts.any { it >= 6 } } == true
            }.getOrDefault(false)
            return RakutenDevice(systems, quality, RakutenProfile(HomeChannels.television(context)), hdr, surround)
        }
    }
}

internal data class RakutenMedia(
    val quality: RakutenQuality,
    val creditsMs: Long? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val nextId: String? = null
)
