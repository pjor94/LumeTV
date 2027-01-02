package it.lumetv.app.ui

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import it.lumetv.app.data.*
import it.lumetv.core.Channel
import it.lumetv.core.VodKind
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.*

/** Local, bounded catalogue reads only. Even a confirmed copy opens its detail before playback. */
internal data class LibraryCopy(val video: VideoItem, val matchedById: Boolean)

internal suspend fun PersonalPlaylistRepository.libraryCopy(item: OnlineTitle): LibraryCopy? = withContext(Dispatchers.IO) {
    if (videoSources.value.isEmpty()) return@withContext null
    val kind = if (item.type == VodMediaType.MOVIE) VodKind.MOVIE else VodKind.EPISODE
    val query = VideoQuery(kind = kind, details = false)
    val byId = if (item.id > 0) query.copy(tmdbIds = listOf(item.id)) else null
    val byTitle = item.year?.let { query.copy(text = item.title, yearFrom = it, yearTo = it) }
    var possible: LibraryCopy? = null
    for (search in listOfNotNull(byId, byTitle)) {
        for (row in videoPreview(search).rows) {
            ensureActive()
            val input = videoLookup(row) ?: continue
            val local = input.query
            if (local.type != item.type || row.isSeries != (item.type == VodMediaType.TV)) continue
            val stored = videoMetadata.storedMatch(input)
            if (stored?.excluded == true || !validVideoLookup(input)) continue
            // A matching name must never override a conflicting playlist or cached TMDB identifier.
            val ids = listOfNotNull(local.tmdbId, stored?.id)
            if (item.id > 0 && ids.any { it != item.id }) continue
            if (item.id > 0 && ids.isNotEmpty()) return@withContext LibraryCopy(row, matchedById = true)
            if (possible == null && item.year != null && item.year == local.year && item.year == row.year &&
                item.title.trim().equals(local.title, ignoreCase = true)) {
                possible = LibraryCopy(row, matchedById = false)
            }
        }
    }
    possible
}

/** A page has a single active edition. Keep its references separate from the presentation. */
internal data class TitleSelection(
    val online: OnlineTitle?,
    val personal: List<VideoItem>,
    val selected: String
) {
    val service get() = online?.sources?.firstOrNull { it.name == selected }
    val local get() = personal.firstOrNull { it.key == selected }
    val size get() = online?.sources.orEmpty().size + personal.size

    fun options(repository: PersonalPlaylistRepository): Map<String, String> = buildMap {
        online?.sources?.forEach { put(it.name, it.label) }
        personal.forEach { row ->
            val list = repository.state.value.firstOrNull { it.id == row.source }?.name ?: "Le mie liste"
            val label = listOf(list, row.quality, row.language).filter(String::isNotBlank).joinToString(" · ")
            put(row.key, if (label in values) "$label · ${size + 1}" else label)
        }
    }

    /** Presentation only. This row must never be treated as a playlist ID or player reference. */
    fun display(): VideoItem {
        local?.let { return it }
        val title = requireNotNull(online)
        val source = requireNotNull(service)
        val id = title.nativeIds[source] ?: title.key
        val series = title.type == VodMediaType.TV
        val copy = personal.firstOrNull()
        return VideoItem(id, source.name, title.title, if (series) VodKind.EPISODE else VodKind.MOVIE,
            series = if (series) id else "", seriesTitle = if (series) title.title else "",
            description = title.description.ifBlank { copy?.description.orEmpty() },
            year = title.year ?: copy?.year, genres = copy?.genres.orEmpty(), episodes = 0)
    }

    fun save(out: Bundle) {
        out.putString("selected_edition", selected)
        out.putParcelableArrayList("list_editions", ArrayList(personal.take(32).map { row -> Bundle().apply {
            putString("source", row.source)
            putString("id", row.id)
            putString("series", row.series)
        }}))
        online?.let { title ->
            out.putBundle("service_title", Bundle().apply {
                putInt("id", title.id)
                putString("type", title.type.name)
                putString("name", title.title.take(300))
                putInt("year", title.year ?: 0)
                putString("plot", title.description.take(1500))
                putString("poster", title.posterPath.substringBefore('?').take(1024))
                putString("backdrop", title.backdropPath.substringBefore('?').take(1024))
                putString("page", title.officialUrl)
                title.sources.forEach { putString(it.name, title.nativeIds[it].orEmpty()) }
            })
        }
    }

    companion object {
        fun create(online: OnlineTitle?, personal: List<VideoItem>, settings: OnlineSettings,
                   preferred: String? = null): TitleSelection? {
            val sources = online?.sources.orEmpty().filterTo(linkedSetOf(), settings::active)
            val title = online?.copy(sources = sources,
                nativeIds = online.nativeIds.filterKeys { it in sources })?.takeIf { it.validEntry() }
            val local = personal.distinctBy { it.key }
            val selected = preferred?.takeIf { key -> title?.sources?.any { it.name == key } == true || local.any { it.key == key } }
                ?: title?.sources?.firstOrNull()?.name ?: local.firstOrNull()?.key ?: return null
            return TitleSelection(title, local, selected)
        }

        suspend fun restore(route: Bundle, repository: PersonalPlaylistRepository, settings: OnlineSettings): TitleSelection? {
            val online = route.getBundle("service_title")?.let { state ->
                val type = VodMediaType.entries.firstOrNull { it.name == state.getString("type") } ?: return@let null
                val services = OnlineSource.entries.filterTo(linkedSetOf()) { state.containsKey(it.name) }
                OnlineTitle(state.getInt("id"), type, state.getString("name").orEmpty(),
                    state.getInt("year").takeIf { it > 0 }, state.getString("plot").orEmpty(),
                    state.getString("poster").orEmpty(), state.getString("backdrop").orEmpty(), services,
                    services.mapNotNull { source -> state.getString(source.name)?.takeIf(::validVodId)?.let { source to it } }.toMap(),
                    state.getString("page"))
            }
            @Suppress("DEPRECATION")
            val local = route.getParcelableArrayList<Bundle>("list_editions").orEmpty().take(32).mapNotNull { state ->
                val source = state.getString("source")?.takeIf { it in repository.videoSources.value } ?: return@mapNotNull null
                val series = state.getString("series")?.takeIf(String::isNotBlank)
                val id = state.getString("id") ?: return@mapNotNull null
                val query = VideoQuery(source = source, id = if (series == null) id else null,
                    collapseSeries = series != null, series = series, limit = 1)
                repository.videos(query).rows.firstOrNull()
            }
            return create(online, local, settings, route.getString("selected_edition"))
        }
    }
}

/** Only a deliberate Play action may request a service channel. The film page stays on the back stack. */
internal class OnlineVideoPlayback(
    private val activity: ComponentActivity,
    private val scope: CoroutineScope,
    private val menu: VideoMenu,
    private val catalog: OnlineCatalog,
    private val title: OnlineTitle,
    private val source: OnlineSource,
    private val visible: () -> Boolean,
    private val launchPlayer: (Channel, Boolean) -> Unit
) {
    private val settings = OnlineSettings.get(activity)
    private val profiles = VideoProfiles.get(activity)
    private val visit = profiles.selection
    private var pending: Job? = null
    private fun ready() = visible() && !activity.isFinishing && !activity.isDestroyed &&
        profiles.selection == visit && settings.active(source)

    fun cancel() { pending?.cancel() }

    fun play(restart: Boolean, point: RakutenProgress.Entry? = null, episode: NativeEpisode? = null) {
        if (!ready() || pending?.isActive == true) return
        pending = scope.launch {
            try {
                // The episode has already been resolved from the active provider's season.
                val id = episode?.id ?: catalog.identify(title, source)
                val row = when {
                    title.type == VodMediaType.MOVIE -> null
                    episode != null -> episode
                    else -> {
                        val parts = point?.id?.split('~').orEmpty()
                        check(source == OnlineSource.RAKUTEN && parts.size == 3 && parts.first() == id)
                        catalog.episodes(source, id, parts[1]).single { it.id == point?.id }
                    }
                }
                if (!ready()) return@launch
                val key = row?.id ?: id
                check(validVodId(key))
                val label = if (row == null) title.title else "${title.title} · ${row.title}"
                fun start() {
                    if (!ready()) return
                    val channel = settings.channel(source, key, label, title)
                    if (settings.authorized(channel)) launchPlayer(channel, restart)
                }
                val prefs = activity.getSharedPreferences("online_video_sources", Context.MODE_PRIVATE)
                val notice = "rakuten_privacy_notice_v1"
                if (source == OnlineSource.RAKUTEN && !prefs.getBoolean(notice, false)) {
                    menu.choices("Prima di guardare", listOf("Continua", "Annulla"),
                        description = "I video gratuiti di Rakuten TV includono pubblicità. Lume invia le richieste di riproduzione " +
                            "direttamente a Rakuten TV senza trasmettere il tuo ID pubblicitario. La posizione di visione resta " +
                            "su questo dispositivo. Puoi cancellarla in Servizi → Rakuten TV.") {
                        if (it == 0 && ready()) {
                            prefs.edit().putBoolean(notice, true).apply()
                            start()
                        }
                    }
                } else start()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (ready()) menu.toast("Titolo non disponibile. Riprova o scegli un’altra fonte.")
            }
        }
    }
}
