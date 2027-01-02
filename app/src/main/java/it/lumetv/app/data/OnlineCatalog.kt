package it.lumetv.app.data

import it.lumetv.core.VodMediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class OnlineSource(val label: String) {
    PLUTO("Pluto TV"), RAKUTEN("Rakuten TV"), LA7("La7Play"), NEXO("Nexo TV"),
    RAI("RaiPlay"), MEDIASET("Mediaset Infinity")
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

/** One bounded request per active service. Each completion extends the snapshot without reordering it. */
internal class OnlineCatalog(private val provider: (OnlineSource) -> NativeVod) {
    // Only public entries already loaded during this catalogue visit. No requests while scrolling.
    private val seen = linkedMapOf<Pair<OnlineSource, String>, OnlineTitle>()
    val known: List<OnlineTitle> get() = synchronized(seen) { seen.values.toList() }
    fun clear() = synchronized(seen) { seen.clear() }

    private data class Update(val source: OnlineSource, val page: NativePage?)

    suspend fun page(sources: Set<OnlineSource>, type: VodMediaType?, page: Int,
                     onProgress: (OnlinePage) -> Unit = {}) = search(sources, type, "", page, onProgress)

    suspend fun search(sources: Set<OnlineSource>, type: VodMediaType?, text: String, page: Int = 1,
                       onProgress: (OnlinePage) -> Unit = {}): OnlinePage =
        load(sources, type, text, page, null, onProgress)

    suspend fun collection(sources: Set<OnlineSource>, collection: VodCollection, text: String, page: Int,
                           onProgress: (OnlinePage) -> Unit = {}): OnlinePage {
        val supported = when (collection) {
            VodCollection.DOCUMENTARIES -> sources
            VodCollection.RECENT -> sources.intersect(setOf(OnlineSource.RAKUTEN, OnlineSource.PLUTO, OnlineSource.NEXO))
        }
        return load(supported, null, text, page, collection, onProgress)
    }

    private suspend fun load(sources: Set<OnlineSource>, type: VodMediaType?, text: String, page: Int,
                             collection: VodCollection?, onProgress: (OnlinePage) -> Unit): OnlinePage {
        require(page > 0)
        val query = text.trim().take(200)
        val items = mutableListOf<OnlineTitle>()
        val failed = linkedSetOf<OnlineSource>()
        var more = false
        fun snapshot() = OnlinePage(items.toList(), more, failed.toSet())
        channelFlow {
            for (source in sources) launch {
                val rows = try {
                    val service = provider(source)
                    if (collection == null) service.browse(type, query, page)
                    else service.collection(collection, query, page)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
                send(Update(source, rows))
            }
        }.flowOn(Dispatchers.IO).collect { (source, rows) ->
            if (rows == null) failed.add(source)
            else {
                more = more || rows.more
                for (row in rows.items.distinctBy { it.type to it.id }) {
                    if (type != null && row.type != type || row.title.isBlank() || !validVodId(row.id)) continue
                    val title = OnlineTitle(0, row.type, row.title.trim(), row.year, row.description, row.poster,
                        row.backdrop, setOf(source), mapOf(source to row.id))
                    items.add(title)
                    synchronized(seen) {
                        seen[source to row.id] = title
                        if (seen.size > 400) seen.remove(seen.keys.first())
                    }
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
