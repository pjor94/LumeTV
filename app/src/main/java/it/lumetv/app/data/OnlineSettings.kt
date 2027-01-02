package it.lumetv.app.data

import android.content.Context
import it.lumetv.app.BuildConfig
import it.lumetv.core.Channel
import it.lumetv.core.PlaylistContentKind
import it.lumetv.core.ResolvedStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun safeVodUrl(url: HttpUrl): Boolean {
    if (BuildConfig.DEBUG && url.host == "10.0.2.2") return true
    return url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.port == 443 &&
        url.host.contains('.') && url.host.last().isLetter() && !url.host.endsWith(".local")
}

internal data class OnlinePlayback(val stream: ResolvedStream, val rakuten: RakutenMedia? = null)
internal val Channel.isRakuten get() = isOnlineVod && source == OnlineSource.RAKUTEN.name

/** Only anonymous service preferences survive process death. Accounts belong to one profile visit. */
internal class OnlineSettings internal constructor(private val context: Context) {
    companion object {
        private val instances = java.util.WeakHashMap<Context, OnlineSettings>()
        fun get(context: Context): OnlineSettings = synchronized(instances) {
            val app = context.applicationContext
            instances.getOrPut(app) { OnlineSettings(app) }
        }

        internal fun needsAccount(source: OnlineSource) = source == OnlineSource.RAI || source == OnlineSource.MEDIASET
    }

    private val prefs = context.getSharedPreferences("online_video_sources", Context.MODE_PRIVATE)
    private val choices = MutableStateFlow<Set<OnlineSource>>(OnlineSource.entries.filterTo(linkedSetOf()) {
        !needsAccount(it) && prefs.getBoolean(it.name, true)
    })
    val enabled = choices.asStateFlow()
    private val library = lazy { OnlineIndex(context, this) }
    internal val index by library
    val rai by lazy { RaiVod() }
    val mediaset by lazy { MediasetVod() }
    private val supportsWidevine by lazy {
        runCatching { android.media.MediaDrm.isCryptoSchemeSupported(androidx.media3.common.C.WIDEVINE_UUID) }
            .getOrDefault(false)
    }
    private val justWatch by lazy { JustWatchVod() }
    private val adapters by lazy { mutableMapOf<OnlineSource, NativeVod>(
        OnlineSource.PLUTO to PlutoVod(supportsWidevine = supportsWidevine), OnlineSource.RAKUTEN to RakutenVod.visitor(context),
        OnlineSource.LA7 to La7Vod(), OnlineSource.NEXO to NexoVod(),
        OnlineSource.WEDOTV to WedoVod(asset = { file ->
            context.assets.open(file).bufferedReader().use { it.readText() }
        }),
        OnlineSource.RAI to rai, OnlineSource.MEDIASET to mediaset, OnlineSource.JUSTWATCH to justWatch
    ) }

    fun active(source: OnlineSource): Boolean = source in enabled.value && !VideoProfiles.get(context).active.value.kids &&
        when (source) {
            OnlineSource.RAI -> rai.signedIn
            OnlineSource.MEDIASET -> mediaset.signedIn
            else -> true
        }

    @Synchronized fun setEnabled(source: OnlineSource, enabled: Boolean) {
        if (!needsAccount(source)) prefs.edit().putBoolean(source.name, enabled).apply()
        else when (source) {
            OnlineSource.RAI -> if (!enabled) rai.logout() else if (!rai.signedIn) return
            OnlineSource.MEDIASET -> if (!enabled) mediaset.logout() else if (!mediaset.signedIn) return
            else -> return
        }
        if (source == OnlineSource.JUSTWATCH && !enabled) justWatch.endVisit()
        if (source == OnlineSource.RAKUTEN && !enabled) {
            resetVisitor()
            RakutenWatchNext.clear(context)
        }
        val changed = enabled != (source in choices.value)
        choices.value = if (enabled) choices.value + source else choices.value - source
        if (changed && library.isInitialized()) {
            if (enabled) index.request(force = true, sources = setOf(source))
            else index.disable(source)
        }
    }

    // The player can save a series even when its current stream represents one episode.
    @Volatile private var selection: Pair<Channel, OnlineTitle>? = null
    fun bookmark(channel: Channel): OnlineTitle? =
        selection?.takeIf { it.first.id == channel.id && it.first.sourceId == channel.sourceId && authorized(channel) }?.second

    internal fun rakutenTitle(id: String): OnlineTitle? = selection?.takeIf { (channel, _) ->
        channel.isRakuten && channel.key == id && authorized(channel)
    }?.second

    @Synchronized private fun resetVisitor() {
        if (adapters[OnlineSource.RAKUTEN] is RakutenVod)
            adapters[OnlineSource.RAKUTEN] = RakutenVod.visitor(context)
    }

    fun endVisit() {
        selection = null
        if (OnlineSource.JUSTWATCH in enabled.value) justWatch.endVisit()
        if (library.isInitialized()) enabled.value.forEach(index::disable)
        resetVisitor()
        setEnabled(OnlineSource.RAI, false)
        setEnabled(OnlineSource.MEDIASET, false)
    }

    @Synchronized fun provider(source: OnlineSource): NativeVod {
        if (!active(source)) throw SourceException("Servizio non attivo. Controlla l’accesso in Servizi video.")
        return adapters.getValue(source)
    }

    fun channel(source: OnlineSource, id: String, title: String, bookmark: OnlineTitle? = null): Channel {
        require(validVodId(id))
        val visit = VideoProfiles.get(context).selection
        return Channel("vod:${source.name}:$id", title, 9999, "", source.label, "", source.name, "online_vod", id,
            sourceId = "online_${source.name}_$visit", contentKind = PlaylistContentKind.VOD).also { channel ->
            selection = bookmark?.takeIf { source in it.sources && it.validEntry() }?.let { channel to it }
        }
    }

    fun authorized(channel: Channel): Boolean {
        val service = OnlineSource.entries.find { it.name == channel.source } ?: return false
        return channel.isOnlineVod && active(service) && validVodId(channel.key) &&
            channel.id == "vod:${service.name}:${channel.key}" &&
            channel.sourceId == "online_${service.name}_${VideoProfiles.get(context).selection}"
    }

    suspend fun resolve(channel: Channel): OnlinePlayback = withContext(Dispatchers.IO) {
        if (!authorized(channel)) throw SourceException("Riapri il titolo dal profilo attivo.")
        val adapter = provider(OnlineSource.valueOf(channel.source))
        val playback = if (adapter is RakutenVod) adapter.playback(channel.key)
            else OnlinePlayback(adapter.resolve(channel.key))
        val stream = playback.stream
        if (!authorized(channel)) throw SourceException("Servizio disattivato.")
        if (stream.drm?.scheme == it.lumetv.core.DrmScheme.WIDEVINE && !supportsWidevine)
            throw SourceException("Questo video richiede Widevine. Il dispositivo non lo supporta.")
        fun safeUrl(value: String) = value.toHttpUrlOrNull()?.let(::safeVodUrl) == true
        if (!safeUrl(stream.url) || stream.drm?.let { !safeUrl(it.licenseUrl) } == true ||
            stream.subtitleUrl?.let { !safeUrl(it) } == true) throw SourceException("Indirizzo video non valido.")
        playback
    }
}
