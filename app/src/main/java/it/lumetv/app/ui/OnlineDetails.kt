package it.lumetv.app.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import it.lumetv.app.data.*
import it.lumetv.core.Channel
import it.lumetv.core.VodKind
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.*
import java.util.Locale

/** Local, bounded catalogue reads only. Even a confirmed copy opens its detail before playback. */
internal data class LibraryCopy(val video: VideoItem, val matchedById: Boolean)

internal suspend fun PersonalPlaylistRepository.libraryCopy(item: OnlineTitle, sources: Set<String>? = null): LibraryCopy? = withContext(Dispatchers.IO) {
    if (videoSources.value.isEmpty()) return@withContext null
    val kind = if (item.type == VodMediaType.MOVIE) VodKind.MOVIE else VodKind.EPISODE
    val query = VideoQuery(kind = kind, details = false, sources = sources)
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
    // The merged card carries metadata from one edition. Another service can have a different cut or audio.
    val nativeDetails get() = online?.takeIf { service != null &&
        (it.nativeIds.isEmpty() || it.nativeIds.keys.first() == service) }

    fun options(repository: PersonalPlaylistRepository): Map<String, String> = buildMap {
        online?.sources?.forEach { put(it.name, it.label) }
        personal.forEach { row ->
            val list = repository.state.value.firstOrNull { it.id == row.source }?.name ?: "Le mie liste"
            val label = listOf(list, row.quality, row.language).filter(String::isNotBlank).joinToString(" · ")
            put(row.key, if (label in values) "$label · ${size + 1}" else label)
        }
    }

    /** Presentation only. This row must never be treated as a playlist ID or player reference. */
    fun display(native: OnlineTitle? = nativeDetails): VideoItem {
        local?.let { return it }
        val title = requireNotNull(online)
        val source = requireNotNull(service)
        val id = title.nativeIds[source] ?: title.key
        val series = title.type == VodMediaType.TV
        val copy = personal.firstOrNull()
        return VideoItem(id, source.name, title.title, if (series) VodKind.EPISODE else VodKind.MOVIE,
            series = if (series) id else "", seriesTitle = if (series) title.title else "",
            description = native?.description.orEmpty().ifBlank { title.description }.ifBlank { copy?.description.orEmpty() },
            year = title.year ?: native?.facts?.startYear?.takeUnless { series } ?: copy?.year,
            duration = (native?.facts?.seconds ?: 0) * 1000L,
            genres = native?.genres.orEmpty().ifEmpty { copy?.genres.orEmpty() }, episodes = 0)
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
                putString("primary", title.nativeIds.keys.firstOrNull()?.name)
                fun labels(key: String, values: List<String>) {
                    if (values.isNotEmpty()) putStringArrayList(key, ArrayList(values.take(16).map { it.take(100) }))
                }
                labels("genres", title.genres)
                with(title.facts) {
                    seconds?.let { putInt("seconds", it) }
                    startYear?.let { putInt("startYear", it) }
                    labels("people", people)
                    labels("countries", countries)
                    labels("languages", languages)
                    labels("subtitles", subtitles)
                    putString("certificate", certificate.take(40))
                    score?.let { putDouble("score", it) }
                    putString("scoreSource", scoreSource.take(40))
                    votes?.let { putInt("votes", it) }
                }
                title.sources.forEach { putString(it.name, title.nativeIds[it].orEmpty()) }
            })
        }
    }

    companion object {
        fun create(online: OnlineTitle?, personal: List<VideoItem>, settings: OnlineSettings,
                   preferred: String? = null): TitleSelection? {
            val sources = online?.sources.orEmpty().filterTo(linkedSetOf(), settings::active)
            val title = online?.copy(sources = sources,
                nativeIds = online.nativeIds.filterKeys { it in sources })?.takeIf { it.validEntry() }?.let {
                if (it.nativeIds.keys.firstOrNull() == online.nativeIds.keys.firstOrNull()) it
                else it.copy(facts = NativeFacts(), genres = emptyList())
            }
            val local = personal.distinctBy { it.key }
            // Enabling the beta service should preserve the existing default edition of a shared title.
            val selected = preferred?.takeIf { key -> title?.sources?.any { it.name == key } == true || local.any { it.key == key } }
                ?: title?.sources?.firstOrNull { it != OnlineSource.JUSTWATCH }?.name
                ?: local.firstOrNull()?.key ?: title?.sources?.firstOrNull()?.name ?: return null
            return TitleSelection(title, local, selected)
        }

        suspend fun restore(route: Bundle, repository: PersonalPlaylistRepository, settings: OnlineSettings): TitleSelection? {
            val online = route.getBundle("service_title")?.let { state ->
                val type = VodMediaType.entries.firstOrNull { it.name == state.getString("type") } ?: return@let null
                val services = OnlineSource.entries.sortedByDescending { it.name == state.getString("primary") }
                    .filterTo(linkedSetOf()) { state.containsKey(it.name) }
                fun labels(key: String) = state.getStringArrayList(key).orEmpty()
                val facts = NativeFacts(
                    seconds = state.getInt("seconds").takeIf { it > 0 },
                    startYear = state.getInt("startYear").takeIf { it > 0 },
                    people = labels("people"), countries = labels("countries"),
                    languages = labels("languages"), subtitles = labels("subtitles"),
                    certificate = state.getString("certificate").orEmpty(),
                    score = state.getDouble("score", -1.0).takeIf { it in 0.0..10.0 },
                    scoreSource = state.getString("scoreSource").orEmpty(),
                    votes = state.getInt("votes", -1).takeIf { it >= 0 }
                )
                OnlineTitle(state.getInt("id"), type, state.getString("name").orEmpty(),
                    state.getInt("year").takeIf { it > 0 }, state.getString("plot").orEmpty(),
                    state.getString("poster").orEmpty(), state.getString("backdrop").orEmpty(), services,
                    services.mapNotNull { source -> state.getString(source.name)?.takeIf(::validVodId)?.let { source to it } }.toMap(),
                    state.getString("page"), facts = facts, genres = labels("genres"))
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

internal fun NativeFacts.detailText(extra: TmdbMetadata?): String = buildList {
    fun language(code: String) = Locale.forLanguageTag(code).getDisplayLanguage(Locale.ITALIAN).ifBlank { code }
    if (certificate.isNotBlank()) add("Classificazione · $certificate")
    if (countries.isNotEmpty()) add("Produzione · " + countries.joinToString())
    if (languages.isNotEmpty()) add("Audio · " + languages.joinToString(transform = ::language))
    if (subtitles.isNotEmpty()) add("Sottotitoli · " + subtitles.joinToString(transform = ::language))
    if (score != null && scoreSource.isNotBlank() && (scoreSource != "TMDB" || extra?.rating == null)) {
        val count = votes?.takeIf { it > 0 }?.let { if (it == 1) " (1 voto)" else " ($it voti)" }.orEmpty()
        add("$scoreSource · ${score.videoScore()}/10$count")
    }
    if (people.isNotEmpty() && extra?.people.isNullOrEmpty() &&
        extra?.cast.isNullOrEmpty() && extra?.directors.isNullOrEmpty()) {
        add("Cast e regia · " + people.joinToString())
    }
}.joinToString("\n")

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
                val channel = settings.channel(source, key, label, title)
                if (settings.authorized(channel)) launchPlayer(channel, restart)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (ready()) menu.toast("Titolo non disponibile. Riprova o scegli un’altra fonte.")
            }
        }
    }
}
