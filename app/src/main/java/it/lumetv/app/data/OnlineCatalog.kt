package it.lumetv.app.data

import it.lumetv.core.VodMediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class OnlineSource(val label: String) {
    PLUTO("Pluto TV"), RAKUTEN("Rakuten TV"), LA7("La7Play"), NEXO("Nexo TV"),
    RAI("RaiPlay"), MEDIASET("Mediaset Infinity"), WEDOTV("wedotv")
}

internal data class OnlineTitle(
    val id: Int, val type: VodMediaType, val title: String, val year: Int?,
    val description: String, val posterPath: String, val backdropPath: String,
    val sources: Set<OnlineSource>, val nativeIds: Map<OnlineSource, String> = emptyMap(),
    // Read-only compatibility with bookmarks made in the web beta.
    val officialUrl: String? = null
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

    suspend fun genres(sources: Set<OnlineSource>): List<String> = withContext(Dispatchers.IO) {
        if (index == null) emptyList() else index.store.genres(sources.intersect(index.active()))
    }

    suspend fun byGenre(sources: Set<OnlineSource>, genre: String, text: String, page: Int): OnlinePage =
        if (index == null) OnlinePage(emptyList(), false, emptySet())
        else load(sources, null, text, page, null, genre) {}

    suspend fun preview(services: Set<OnlineSource>, type: VodMediaType): List<OnlineTitle> =
        if (index == null) emptyList() else search(services, type, "").items

    /** Use the lightweight local join before resolving metadata for a subset of titles. */
    suspend fun matchedTitles(metadata: VideoMetadataRepository): List<OnlineTitle> = withContext(Dispatchers.IO) {
        if (index == null) return@withContext known
        index.store.references(index.active(), metadata.onlineFingerprints())
    }

    /** Expand the choices on a detail screen even if the grid was filtered to a single provider. */
    suspend fun alternatives(title: OnlineTitle): OnlineTitle = withContext(Dispatchers.IO) {
        val year = title.year
        if (index == null || year == null || title.nativeIds.isEmpty()) return@withContext title
        val active = index.active()
        val matches = index.store.alternatives(active, title.type, title.title, year)
        if (title.nativeIds.none { (source, id) -> matches[source] == id }) return@withContext title
        val references = title.nativeIds + matches.filterKeys { it !in title.sources && index.allowed(it) }
        title.copy(sources = title.sources + references.keys, nativeIds = references)
    }

    private suspend fun load(sources: Set<OnlineSource>, type: VodMediaType?, text: String, page: Int,
                             collection: VodCollection?, genre: String?, onProgress: (OnlinePage) -> Unit): OnlinePage {
        require(page > 0)
        val query = text.trim().take(200)
        val items = mutableListOf<OnlineTitle>()
        val failed = linkedSetOf<OnlineSource>()
        var more = false
        fun snapshot() = OnlinePage(items.toList(), more, failed.toSet())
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
                            OnlineTitle(0, row.type, row.title.trim(), row.year, row.description, row.poster,
                                row.backdrop, refs.keys, refs)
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

internal fun validVodId(id: String) = id.length in 1..512 && id.all {
    it.isLetterOrDigit() || it in "_~.-:"
} && ".." !in id
