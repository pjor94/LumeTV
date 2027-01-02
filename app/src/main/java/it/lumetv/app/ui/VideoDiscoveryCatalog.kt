package it.lumetv.app.ui

import it.lumetv.app.data.OnlineTitle
import it.lumetv.app.data.TmdbMetadata
import it.lumetv.app.data.TmdbPerson
import it.lumetv.app.data.VideoMetadataRepository
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A TMDB ID identifies a work only within a media type. Playback still uses the service references. */
internal data class DiscoveredTitle(val title: OnlineTitle, val id: Int, val metadata: TmdbMetadata?) {
    val identity get() = title.type to id
    val anchor get() = "service:${title.type}:$id"
}

internal class VideoDiscoveryCatalog(private val current: TmdbMetadata, known: List<DiscoveredTitle>) {
    private val other = known.filterNot { it.id == current.id && it.title.type == current.type }
        .distinctBy { it.identity }

    fun withPerson(person: TmdbPerson): List<DiscoveredTitle> {
        val id = person.id?.takeIf { it > 0 } ?: return emptyList()
        return other.filter { row -> row.metadata?.people?.any { it.id == id } == true }
    }

    fun suggestions(): List<Pair<String, List<DiscoveredTitle>>> = buildList {
        val candidates = other.filter { it.title.type == current.type }.toMutableList()
        fun row(label: String, items: List<DiscoveredTitle>) {
            if (items.isEmpty()) return
            add(label to items.take(10))
            candidates.removeAll(items.toSet())
        }
        if (current.type == VodMediaType.MOVIE && current.collectionId != null) {
            val saga = candidates.filter { it.metadata?.collectionId == current.collectionId }
                .sortedBy { it.metadata?.year ?: it.title.year ?: Int.MAX_VALUE }
            row("Altri film della saga nei servizi", saga)
        }
        val related = candidates.associateBy { it.id }
        row("Simili nei servizi", current.relatedIds.distinct().mapNotNull(related::get))
        val genre = current.genres.firstOrNull { name ->
            name.isNotBlank() && candidates.any { it.metadata?.genres?.contains(name) == true }
        }
        if (genre != null) row("Nei servizi · $genre", candidates.filter { it.metadata?.genres?.contains(genre) == true })
    }

    companion object {
        /** Read the bounded in-session index sequentially. Never trigger a search or a metadata download. */
        suspend fun load(current: TmdbMetadata, known: List<OnlineTitle>, metadata: VideoMetadataRepository,
                         allowed: (OnlineTitle) -> Boolean): VideoDiscoveryCatalog = withContext(Dispatchers.IO) {
            val rows = linkedMapOf<Pair<VodMediaType, Int>, DiscoveredTitle>()
            for (title in known) {
                ensureActive()
                if (!allowed(title)) continue
                try {
                    val id = metadata.storedMatch(title)?.takeUnless { it.excluded }?.id ?: continue
                    if (current.type == title.type && current.id == id) continue
                    val identity = title.type to id
                    val previous = rows[identity]
                    if (previous != null) {
                        // Merge only confirmed matches, retaining a single playable ID per service.
                        val old = previous.title
                        if (old.sources.intersect(title.sources).isEmpty()) rows[identity] = previous.copy(
                            title = old.copy(sources = old.sources + title.sources, nativeIds = old.nativeIds + title.nativeIds,
                                posterPath = old.posterPath.ifBlank { title.posterPath },
                                backdropPath = old.backdropPath.ifBlank { title.backdropPath }))
                        continue
                    }
                    val details = metadata.cached(title)
                    if (details != null && (details.id != id || details.type != title.type)) continue
                    rows[identity] = DiscoveredTitle(title, id, details)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* A missing cached association must not hide the other titles. */ }
            }
            VideoDiscoveryCatalog(current, rows.values.toList())
        }
    }
}
