package it.lumetv.app.data

import it.lumetv.core.ResolvedStream
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** Stable public identifiers, never playback URLs, account identifiers or authorization headers. */
internal data class NativeTitle(
    val id: String,
    val type: VodMediaType,
    val title: String,
    val year: Int? = null,
    val description: String = "",
    val poster: String = "",
    val backdrop: String = "",
    val genres: List<String> = emptyList(),
    val expiresAt: Long? = null // Exclusive wall-clock time in milliseconds, if supplied by the service.
)
/** A last page may still be incomplete. Never use a partial or mixed revision to infer withdrawals. */
internal data class NativePage(
    val items: List<NativeTitle>,
    val more: Boolean = false,
    val complete: Boolean = true,
    val revision: Long = 0L
)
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
    /** Clear browsing data only. Playback and account sessions are independent. */
    suspend fun invalidateCatalog() {}
    /** Later categories may also contain a title returned on an earlier page. */
    suspend fun catalogGenres(): Map<Pair<VodMediaType, String>, List<String>> = emptyMap()
    /** One-based, bounded pages. An empty query opens the service's free catalogue. */
    suspend fun browse(type: VodMediaType?, query: String, page: Int): NativePage
    suspend fun collection(collection: VodCollection, query: String, page: Int): NativePage = NativePage(emptyList())
    /** The synchronizer never sends a user's query and can use larger provider-specific batches. */
    suspend fun scanPage(collection: VodCollection?, page: Int): NativePage =
        if (collection == null) browse(null, "", page) else this.collection(collection, "", page)
    suspend fun seasons(seriesId: String): List<NativeSeason>
    suspend fun episodes(seriesId: String, seasonId: String): List<NativeEpisode>
    /** A film ID or a complete episode ID, revalidated every time. */
    suspend fun resolve(id: String): ResolvedStream
}

internal fun nativeGenre(value: String): String? = value.trim().takeIf { label ->
    label.length in 1..80 && label.none(Char::isISOControl) && "://" !in label &&
        !VodCollection.RECENT.matchesCategory(label)
}

/** Some services expose a string array, others expose objects with a name. */
internal fun JSONObject.vodGenres(): List<String> {
    val labels = optJSONArray("genres") ?: return emptyList()
    return (0 until minOf(labels.length(), 32)).mapNotNull { i ->
        val value = labels.opt(i)
        ((if (value is JSONObject) value.opt("name") else value) as? String)?.let(::nativeGenre)
    }.distinct().take(16)
}

/** Each catalogue or collection caches only public metadata and its own paging positions. */
internal class PublicVodIndex(
    private val roots: List<String>,
    private val fetch: suspend (String, Int) -> PublicVodFeed
) {
    private val lock = Mutex()
    private val pending = ArrayDeque<Pair<String, Int>>()
    private val seen = hashMapOf<Pair<VodMediaType, String>, Int>()
    private val categoryLabels = mutableMapOf<String, String>()
    private val items = mutableListOf<Pair<NativeTitle, String>>()
    private val offsets = linkedMapOf<Pair<VodMediaType?, String>, MutableMap<Int, Int>>()
    private var updated: Long? = null
    private var complete = true
    private var revision = 0L

    suspend fun invalidate() = lock.withLock { reset() }

    private fun reset() {
        items.clear()
        seen.clear()
        categoryLabels.clear()
        offsets.clear()
        pending.clear()
        updated = null
    }

    suspend fun genres(): Map<Pair<VodMediaType, String>, List<String>> = lock.withLock {
        buildMap {
            for ((title, _) in items) if (title.genres.isNotEmpty()) put(title.type to title.id, title.genres)
        }
    }

    suspend fun browse(type: VodMediaType?, query: String, page: Int): NativePage = lock.withLock {
        require(page >= 1)
        if (page > 512) return NativePage(emptyList(), complete = false)
        val now = System.currentTimeMillis()
        if (updated?.let { now - it in 0 until 15 * 60_000L } != true) {
            reset()
            roots.forEach { pending.addLast(it to 1) }
            revision = nextRevision.incrementAndGet()
            complete = true
            updated = now
        }
        val text = VodTitleMatcher.fold(query.take(200))
        val words = text.split(' ').filter(String::isNotEmpty)
        val positions = offsets.getOrPut(type to text) { mutableMapOf() }
        if (offsets.size > 24) offsets.remove(offsets.keys.first())
        val continued = page == 1 || page in positions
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
                        404 -> PublicVodFeed(complete = false)
                        401, 403, 429, 451 -> throw e
                        else -> if (found.isNotEmpty()) break else throw e
                    }
                }
                pending.removeFirst()
                if (!feed.complete) complete = false
                val category = categoryLabels[section]
                for (item in feed.titles) {
                    if (items.size >= MAX_TITLES) break
                    val key = item.type to item.id
                    val genres = if (category == null || category in item.genres) item.genres else
                        (item.genres + category).take(16)
                    val index = seen[key]
                    if (index == null) {
                        seen[key] = items.size
                        val title = if (genres === item.genres) item else item.copy(genres = genres)
                        items += title to VodTitleMatcher.fold(item.title)
                    } else if (genres.isNotEmpty()) {
                        val (old, folded) = items[index]
                        val union = (old.genres + genres).distinct().take(16)
                        if (old.genres != union) items[index] = old.copy(genres = union) to folded
                    }
                }
                val sections = feed.sections.distinct()
                if (sections.size > 128 || feed.more && number >= 100) complete = false
                sections.take(128).forEach {
                    feed.labels[it]?.let { label -> categoryLabels[it] = label }
                    pending.addLast(it to 1)
                }
                if (feed.more && number < 100) pending.addLast(section to number + 1)
                if (items.size >= MAX_TITLES) {
                    complete = false
                    pending.clear()
                }
                continue
            }
            val (item, title) = items[position++]
            if ((type == null || item.type == type) && words.all(title::contains)) {
                if (skip > 0) skip-- else found += item
            }
        }
        positions[page + 1] = position
        NativePage(found, position < items.size || pending.isNotEmpty(), complete && continued, revision)
    }

    private companion object {
        const val MAX_TITLES = 10_000
        val nextRevision = AtomicLong()
    }
}

internal class PublicVodFeed(
    val titles: List<NativeTitle> = emptyList(),
    val more: Boolean = false,
    val sections: List<String> = emptyList(),
    val complete: Boolean = true,
    val labels: Map<String, String> = emptyMap()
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
