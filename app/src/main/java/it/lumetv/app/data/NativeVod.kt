package it.lumetv.app.data

import it.lumetv.core.ResolvedStream
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Stable public identifiers, never playback URLs, account identifiers or authorization headers. */
internal data class NativeTitle(
    val id: String,
    val type: VodMediaType,
    val title: String,
    val year: Int? = null,
    val description: String = "",
    val poster: String = "",
    val backdrop: String = ""
)
internal data class NativePage(val items: List<NativeTitle>, val more: Boolean = false)
internal data class NativeSeason(val id: String, val label: String)
internal data class NativeEpisode(val id: String, val title: String, val description: String = "")

/** Match only the service's collection labels, never a title's date, name or plot. */
internal enum class VodCollection {
    DOCUMENTARIES, RECENT;

    fun matchesCategory(label: String): Boolean {
        val name = " ${VodTitleMatcher.fold(label.take(300))} "
        return when (this) {
            DOCUMENTARIES -> " documentari " in name || " documentario " in name
            RECENT -> " aggiunti di recente " in name || " aggiunte di recente " in name
        }
    }
}

internal interface NativeVod {
    /** One-based, bounded pages. An empty query opens the service's free catalogue. */
    suspend fun browse(type: VodMediaType?, query: String, page: Int): NativePage
    suspend fun collection(collection: VodCollection, query: String, page: Int): NativePage = NativePage(emptyList())
    suspend fun seasons(seriesId: String): List<NativeSeason>
    suspend fun episodes(seriesId: String, seasonId: String): List<NativeEpisode>
    /** A film ID or a complete episode ID, revalidated every time. */
    suspend fun resolve(id: String): ResolvedStream
}

/** Each catalogue or collection caches only public metadata and its own paging positions. */
internal class PublicVodIndex(
    private val roots: List<String>,
    private val fetch: suspend (String, Int) -> PublicVodFeed
) {
    private val lock = Mutex()
    private val pending = ArrayDeque<Pair<String, Int>>()
    private val seen = hashSetOf<String>()
    private val items = mutableListOf<Pair<NativeTitle, String>>()
    private val offsets = linkedMapOf<Pair<VodMediaType?, String>, MutableMap<Int, Int>>()
    private var updated = 0L

    suspend fun browse(type: VodMediaType?, query: String, page: Int): NativePage = lock.withLock {
        require(page >= 1)
        if (page > 512) return NativePage(emptyList())
        val now = System.currentTimeMillis()
        if (now - updated !in 0 until 15 * 60_000L) {
            items.clear()
            seen.clear()
            offsets.clear()
            pending.clear()
            roots.forEach { pending.addLast(it to 1) }
            updated = now
        }
        val text = VodTitleMatcher.fold(query.take(200))
        val words = text.split(' ').filter(String::isNotEmpty)
        val positions = offsets.getOrPut(type to text) { mutableMapOf() }
        if (offsets.size > 24) offsets.remove(offsets.keys.first())
        // A sparse page may consume several feeds. Continue immediately after the last examined row.
        var position = positions[page] ?: 0
        var skip = if (positions.containsKey(page)) 0 else (page - 1) * 24
        val found = mutableListOf<NativeTitle>()
        var budget = 3
        while (found.size < 24) {
            if (position == items.size) {
                if (pending.isEmpty() || budget-- == 0) break
                val (section, number) = pending.first()
                val feed = try {
                    fetch(section, number)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    // A missing category can be skipped. Preserve earlier results if a later feed
                    // fails temporarily and leave it queued for the next explicit page request.
                    when ((e as? SourceException)?.status) {
                        404 -> PublicVodFeed()
                        401, 403, 429, 451 -> throw e
                        else -> if (found.isNotEmpty()) break else throw e
                    }
                }
                pending.removeFirst()
                for (item in feed.titles) {
                    if (items.size >= 5_000) break
                    if (seen.add("${item.type}:${item.id}")) items += item to VodTitleMatcher.fold(item.title)
                }
                feed.sections.distinct().take(128).forEach { pending.addLast(it to 1) }
                if (feed.more && number < 100) pending.addLast(section to number + 1)
                if (items.size >= 5_000) pending.clear()
                continue
            }
            val (item, title) = items[position++]
            if ((type == null || item.type == type) && words.all(title::contains)) {
                if (skip > 0) skip-- else found += item
            }
        }
        positions[page + 1] = position
        NativePage(found, position < items.size || pending.isNotEmpty())
    }
}

internal class PublicVodFeed(
    val titles: List<NativeTitle> = emptyList(),
    val more: Boolean = false,
    val sections: List<String> = emptyList()
)

/** Parser and network exceptions can include a response body or a signed URL. */
internal suspend inline fun <T> publicVodRequest(service: String, block: () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    val status = (failure as? SourceException)?.status ?: 0
    throw SourceException(when (status) {
        401, 403, 451 -> "$service non autorizza la richiesta dalla rete attuale."
        429 -> "$service richiede una pausa. Riprova più tardi."
        else -> "Contenuto $service non disponibile. Riprova più tardi."
    }, status)
}
