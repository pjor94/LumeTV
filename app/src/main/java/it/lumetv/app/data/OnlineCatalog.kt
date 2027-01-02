package it.lumetv.app.data

import it.lumetv.core.VodKind
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class OnlineSource(val label: String) {
    PLUTO("Pluto TV"), RAKUTEN("Rakuten TV"), LA7("La7Play"), NEXO("Nexo TV"),
    RAI("RaiPlay"), MEDIASET("Mediaset Infinity"), WEDOTV("wedotv"), JUSTWATCH("JustWatch TV Free")
}

internal data class OnlineTitle(
    val id: Int, val type: VodMediaType, val title: String, val year: Int?,
    val description: String, val posterPath: String, val backdropPath: String,
    val sources: Set<OnlineSource>, val nativeIds: Map<OnlineSource, String> = emptyMap(),
    // Read-only compatibility with bookmarks made in the web beta.
    val officialUrl: String? = null,
    val facts: NativeFacts = NativeFacts(),
    val genres: List<String> = emptyList(),
    // Display and filtering only. Neither value can change an edition's key or its TMDB query.
    val catalogYear: Int? = year ?: facts.startYear,
    val catalogDuration: Long = (facts.seconds ?: 0) * 1000L,
    val catalogRating: Double? = facts.score,
    val catalogPopularity: Double? = null,
    val catalogProgress: RakutenProgress.Entry? = null,
    val catalogSavedAt: Long? = null
) {
    val key: String get() = when {
        officialUrl != null -> officialUrl
        id > 0 -> "${type.apiName}:$id"
        year != null -> "${type.apiName}:$year:${title.trim().lowercase()}"
        else -> "${type.apiName}:${nativeIds.entries.firstOrNull()}"
    }
}

internal data class OnlinePage(val items: List<OnlineTitle>, val more: Boolean, val failed: Set<OnlineSource>)

/** Presentation queries use the device index. A provider-only constructor keeps the
 * isolated adapter tests and standalone clients usable without an Android database. */
internal class OnlineCatalog(
    private val index: OnlineIndex?,
    private val provider: (OnlineSource) -> NativeVod
) {
    constructor(provider: (OnlineSource) -> NativeVod) : this(null, provider)
    constructor(settings: OnlineSettings) : this(settings.index, settings::provider)

    val updates: StateFlow<Long> = index?.updates ?: MutableStateFlow(0L)
    val indexing: StateFlow<Set<OnlineSource>> = index?.indexing ?: MutableStateFlow(emptySet())
    fun requestRefresh(force: Boolean = false) { index?.request(force) }

    /** Committed editions only. A null result tells a provider-only client to use its current grid. */
    suspend fun highlightCandidates(sources: Set<OnlineSource>, rotation: Long): List<OnlineTitle>? =
        withContext(Dispatchers.IO) {
            val local = index ?: return@withContext null
            val context = currentCoroutineContext()
            val rows = sources.intersect(local.active()).flatMap { source ->
                context.ensureActive()
                local.store.highlightCandidates(source, rotation + source.ordinal) { context.ensureActive() }
                    .map { it.online(mapOf(source to it.id)) }
            }
            val visible = local.active()
            rows.filter { it.sources.single() in visible }
        }

    private val seen = linkedMapOf<Triple<OnlineSource, VodMediaType, String>, OnlineTitle>()
    val known: List<OnlineTitle> get() = synchronized(seen) { seen.values.toList() }
    private data class Query(val source: OnlineSource, val kind: VodMediaType?, val text: String,
                             val collection: VodCollection?, val genre: String?)
    private val ends = linkedMapOf<Query, Int>()
    fun clear() {
        synchronized(seen) { seen.clear() }
        synchronized(ends) { ends.clear() }
    }

    private data class Update(val source: OnlineSource, val rows: List<OnlineTitle>,
                              val more: Boolean, val failed: Boolean)

    suspend fun page(sources: Set<OnlineSource>, type: VodMediaType?, page: Int,
                     onProgress: (OnlinePage) -> Unit = {}) = search(sources, type, "", page, onProgress)

    suspend fun search(sources: Set<OnlineSource>, type: VodMediaType?, text: String, page: Int = 1,
                       onProgress: (OnlinePage) -> Unit = {}): OnlinePage =
        load(sources, type, text, page, null, null, onProgress)

    suspend fun collection(sources: Set<OnlineSource>, collection: VodCollection, text: String, page: Int,
                           onProgress: (OnlinePage) -> Unit = {}): OnlinePage =
        load(sources.filterTo(linkedSetOf()) { it.supports(collection) }, null, text, page, collection, null, onProgress)

    suspend fun genres(sources: Set<OnlineSource>, metadata: VideoMetadataRepository? = null): List<String> =
        withContext(Dispatchers.IO) {
            if (index == null) return@withContext emptyList()
            val allowed = sources.intersect(index.active())
            if (allowed.isEmpty()) return@withContext emptyList()
            val cache = metadata?.onlineCatalogFacts()
            if (cache == null || cache.empty) return@withContext index.store.genres(allowed)
            val context = currentCoroutineContext()
            val labels = linkedMapOf<String, String>()
            for (row in index.editions(allowed, null, null, VideoQuery()) { context.ensureActive() }) {
                for (label in row.title.genres + cache.get(row.title, row.fingerprint)?.genres.orEmpty())
                    if (label.isNotBlank()) labels.getOrPut(label.lowercase()) { label }
            }
            if (cache.current() && allowed.all(index::allowed)) labels.values.sortedBy(VodTitleMatcher::fold)
            else emptyList()
        }

    fun incomplete(sources: Set<OnlineSource>, collection: VodCollection?) =
        sources.filter { it.supports(collection) && index?.hasError(it, collection) == true }

    suspend fun ordered(sources: Set<OnlineSource>, query: VideoQuery, collection: VodCollection?,
                        metadata: VideoMetadataRepository, favorites: List<OnlineTitle>? = null,
                        progress: List<Pair<OnlineTitle, RakutenProgress.Entry>> = emptyList()): List<OnlineTitle> =
        selectEditions(sources, query, collection, metadata, favorites, progress, null)

    /** Match individual offers before grouping. Another copy can provide a second audio language. */
    suspend fun languages(sources: Set<OnlineSource>, query: VideoQuery, metadata: VideoMetadataRepository,
                          favorites: List<OnlineTitle>? = null,
                          progress: List<Pair<OnlineTitle, RakutenProgress.Entry>> = emptyList()): List<String> {
        val collection = when {
            query.documentaries -> VodCollection.DOCUMENTARIES
            query.shelf == VideoShelf.ADDED -> VodCollection.RECENT
            else -> null
        }
        val choices = linkedSetOf<String>()
        val matching = selectEditions(sources, query.copy(language = null), collection, metadata, favorites,
            progress, choices)
        return if (matching.isEmpty()) emptyList() else choices.sorted()
    }

    private suspend fun selectEditions(
        sources: Set<OnlineSource>, query: VideoQuery, collection: VodCollection?,
        metadata: VideoMetadataRepository, favorites: List<OnlineTitle>?,
        progress: List<Pair<OnlineTitle, RakutenProgress.Entry>>, languages: MutableSet<String>?
    ): List<OnlineTitle> {
        // A missing attribute is unknown. A personal category or a specific episode is never
        // a reason to append the entire online catalogue to the result.
        if (query.group != null || query.source != null || query.episodeFavoritesOnly || query.quality != null ||
            query.versionKey != null || query.hiddenOnly || query.series != null || query.season != null ||
            query.id != null || query.shelf == VideoShelf.ARRIVALS || query.shelf == VideoShelf.NEXT ||
            query.watchState == VideoWatchState.UNWATCHED || query.watchState == VideoWatchState.WATCHED ||
            query.usesFavorites && favorites == null || favorites?.isEmpty() == true) return emptyList()
        val progressOnly = query.shelf == VideoShelf.CONTINUE || query.watchState != null || query.maxRemainingMinutes != null
        if (progressOnly && progress.isEmpty()) return emptyList()
        val visit = index?.visit
        return withContext(Dispatchers.IO) {
            val active = index?.active() ?: sources
            val allowed = sources.filterTo(linkedSetOf()) {
                it in active && it.supports(collection) && query.services?.contains(it.name) != false &&
                    (!progressOnly || it == OnlineSource.RAKUTEN)
            }
            if (allowed.isEmpty()) return@withContext emptyList()
            val type = when (query.kind) {
                VodKind.MOVIE -> VodMediaType.MOVIE
                VodKind.EPISODE -> VodMediaType.TV
                VodKind.VIDEO -> return@withContext emptyList()
                null -> null
            }
            val context = currentCoroutineContext()
            val cache = metadata.onlineCatalogFacts()
            if (!cache.current()) return@withContext emptyList()
            val rows = index?.editions(allowed, type, collection, query, languages != null) { context.ensureActive() }
                ?: standalone(allowed, type, collection)
            val chosen = if (favorites == null) rows else rows.savedEditions(favorites, allowed, type)
            val candidates = if (progress.isEmpty() || OnlineSource.RAKUTEN !in allowed) chosen
                else chosen.withProgress(progress, progressOnly)
            val sorted = candidates.orderedTitles(query, cache, languages) { context.ensureActive() }
            if (cache.current() && (index == null || visit == index.visit && allowed.all(index::allowed))) sorted
            else emptyList()
        }
    }

    /** Only for the provider-only constructor. A cold Android index reads its pending rows instead. */
    private suspend fun standalone(sources: Set<OnlineSource>, type: VodMediaType?,
                                   collection: VodCollection?): List<OnlineEdition> {
        val rows = linkedMapOf<Triple<OnlineSource, VodMediaType, String>, OnlineEdition>()
        var stalled = 0
        for (page in 1..512) {
            val result = load(sources, type, "", page, collection, null) {}
            val before = rows.size
            for (item in result.items) {
                val ref = item.nativeIds.entries.single()
                rows.getOrPut(Triple(ref.key, item.type, ref.value)) { OnlineEdition(item) }
            }
            stalled = if (before == rows.size) stalled + 1 else 0
            if (!result.more || stalled >= 16) break
        }
        return rows.values.toList()
    }

    /** Restore the plot, artwork and optional fields only for the card being opened. */
    suspend fun hydrate(title: OnlineTitle): OnlineTitle = withContext(Dispatchers.IO) {
        if (index == null || !title.sources.all(index::allowed)) return@withContext title
        val row = title.nativeIds.keys.firstNotNullOfOrNull { index.store.detail(title, it) }
            ?: return@withContext title
        if (!title.sources.all(index::allowed)) return@withContext title
        title.copy(description = row.description, backdropPath = row.backdrop, posterPath = row.poster,
            facts = row.facts, genres = row.genres, catalogRating = row.facts.score ?: title.catalogRating)
    }

    suspend fun byGenre(sources: Set<OnlineSource>, genre: String, text: String, page: Int): OnlinePage =
        if (index == null) OnlinePage(emptyList(), false, emptySet())
        else load(sources, null, text, page, null, genre) {}

    suspend fun preview(services: Set<OnlineSource>, type: VodMediaType): List<OnlineTitle> =
        if (index == null) emptyList() else search(services, type, "").items

    /** Use the lightweight local join before resolving metadata for a subset of titles. */
    suspend fun matchedTitles(metadata: VideoMetadataRepository, services: Set<OnlineSource>? = null): List<OnlineTitle> =
        withContext(Dispatchers.IO) {
            if (index == null) return@withContext known.filter { services == null || services.containsAll(it.sources) }
            val visit = index.visit
            val allowed = index.active().filterTo(linkedSetOf()) { services == null || it in services }
            val titles = index.store.references(allowed, metadata.onlineFingerprints())
            if (visit == index.visit && allowed.all(index::allowed)) titles else emptyList()
        }

    /** Other editions may only come from the current source selection. */
    suspend fun alternatives(title: OnlineTitle, services: Set<OnlineSource>? = null): OnlineTitle =
        withContext(Dispatchers.IO) {
            val permitted = services?.let { title.sources.intersect(it) } ?: title.sources
            val item = if (permitted == title.sources) title else title.copy(sources = permitted,
                nativeIds = title.nativeIds.filterKeys { it in permitted })
            val year = item.year
            if (index == null || year == null || item.nativeIds.isEmpty()) return@withContext item
            val visit = index.visit
            val active = index.active().filterTo(linkedSetOf()) { services == null || it in services }
            val matches = index.store.alternatives(active, item.type, item.title, year)
            if (visit != index.visit || item.nativeIds.none { (source, id) -> matches[source] == id }) return@withContext item
            val references = item.nativeIds + matches.filterKeys { it !in item.sources && index.allowed(it) }
            item.copy(sources = references.keys, nativeIds = references)
        }

    private suspend fun load(sources: Set<OnlineSource>, type: VodMediaType?, text: String, page: Int,
                             collection: VodCollection?, genre: String?, onProgress: (OnlinePage) -> Unit): OnlinePage {
        require(page > 0)
        val query = text.trim().take(200)
        val items = mutableListOf<OnlineTitle>()
        val failed = linkedSetOf<OnlineSource>()
        var more = false
        val visit = index?.visit
        fun snapshot() = if (index == null) OnlinePage(items.toList(), more, failed.toSet())
            else if (visit != index.visit) OnlinePage(emptyList(), false, emptySet())
            else OnlinePage(items.filter { it.sources.all(index::allowed) }, more, failed.toSet())
        val allowed = if (index == null) sources else sources.intersect(index.active())
        channelFlow {
            for (source in allowed) {
                val key = Query(source, type, query, collection, genre)
                val skip = synchronized(ends) {
                    if (page == 1) ends.remove(key)
                    page > (ends[key] ?: Int.MAX_VALUE)
                }
                if (skip) continue
                launch {
                    val result = try {
                        val rows = when {
                            index != null -> index.page(source, type, query, page, collection, genre)
                            collection != null -> provider(source).collection(collection, query, page)
                            else -> provider(source).browse(type, query, page)
                        }
                        val matches = if (index != null && allowed.size > 1)
                            index.store.alternatives(allowed, rows.items) else emptyMap()
                        val titles = rows.items.distinctBy { it.type to it.id }.mapNotNull { row ->
                            if (type != null && row.type != type || row.title.isBlank() || !validVodId(row.id))
                                return@mapNotNull null
                            val offers = matches[row].orEmpty()
                            // Two distinct editions on one service must not be joined through a third one.
                            val refs = if (offers[source] == row.id) mapOf(source to row.id) + offers
                                else mapOf(source to row.id)
                            row.online(refs)
                        }
                        if (!rows.more) synchronized(ends) {
                            ends[key] = page
                            if (ends.size > 96) ends.remove(ends.keys.first())
                        }
                        Update(source, titles, rows.more, index?.hasError(source, collection) == true)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { Update(source, emptyList(), false, true) }
                    send(result)
                }
            }
        }.flowOn(Dispatchers.IO).collect { result ->
            if (visit != index?.visit) return@collect
            if (result.failed) failed.add(result.source)
            more = more || result.more
            for (title in result.rows) {
                if (index != null && !title.sources.all(index::allowed)) continue
                items.add(title)
                if (index == null) synchronized(seen) {
                    seen[Triple(result.source, title.type, title.nativeIds.getValue(result.source))] = title
                    if (seen.size > 400) seen.remove(seen.keys.first())
                }
            }
            onProgress(snapshot())
        }
        return snapshot()
    }

    /** Old bookmarks only have metadata. Never pick an approximate or ambiguous hit. */
    suspend fun identify(item: OnlineTitle, source: OnlineSource): String = withContext(Dispatchers.IO) {
        item.nativeIds[source]?.let { return@withContext it }
        val candidates = provider(source).browse(item.type, item.title, 1)
        candidates.items.singleOrNull { it.type == item.type && it.title.trim().equals(item.title.trim(), true) &&
            (item.year != null && it.year == item.year || item.officialUrl != null && source == OnlineSource.LA7) }
            ?.id ?: throw SourceException("Cerca di nuovo il titolo nel catalogo.")
    }

    suspend fun seasons(source: OnlineSource, id: String) = withContext(Dispatchers.IO) { provider(source).seasons(id) }
    suspend fun episodes(source: OnlineSource, id: String, season: String) =
        withContext(Dispatchers.IO) { provider(source).episodes(id, season) }
}

internal fun NativeTitle.online(refs: Map<OnlineSource, String>) = OnlineTitle(
    0, type, title.trim(), year, description, poster, backdrop, refs.keys, refs, facts = facts, genres = genres
)

internal fun validVodId(id: String) = id.length in 1..512 && id.all {
    it.isLetterOrDigit() || it in "_~.-:"
} && ".." !in id
