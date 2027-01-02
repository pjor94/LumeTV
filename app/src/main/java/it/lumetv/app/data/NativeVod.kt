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
    val expiresAt: Long? = null, // Exclusive wall-clock time in milliseconds, if supplied by the service.
    val facts: NativeFacts = NativeFacts()
)

/** Optional fields from the existing provider responses. Missing data stays unknown. */
internal data class NativeFacts(
    val seconds: Int? = null,
    val people: List<String> = emptyList(),
    val countries: List<String> = emptyList(),
    val languages: List<String> = emptyList(),
    val subtitles: List<String> = emptyList(),
    val certificate: String = "",
    val score: Double? = null,
    val scoreSource: String = "",
    val votes: Int? = null,
    val startYear: Int? = null
) {
    /** Same provider, type and edition. A review score always travels with its own source and vote count. */
    fun withFallback(other: NativeFacts): NativeFacts {
        if (this == other) return this
        fun union(a: List<String>, b: List<String>) = when {
            b.isEmpty() || a == b -> a
            else -> (a + b).distinctBy { it.lowercase() }.take(32)
        }
        val review = if (score != null) this else other
        return NativeFacts(
            seconds = seconds ?: other.seconds,
            people = union(people, other.people),
            countries = union(countries, other.countries),
            languages = union(languages, other.languages),
            subtitles = union(subtitles, other.subtitles),
            certificate = certificate.ifBlank { other.certificate },
            score = review.score, scoreSource = review.scoreSource, votes = review.votes,
            startYear = startYear ?: other.startYear
        )
    }
}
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
    /** Only records enriched after their first appearance in the main catalogue. */
    suspend fun catalogFacts(): Map<Pair<VodMediaType, String>, NativeFacts> = emptyMap()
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
internal fun JSONObject.vodGenres(field: String = "genres"): List<String> {
    val labels = optJSONArray(field) ?: return emptyList()
    return (0 until minOf(labels.length(), 32)).mapNotNull { i ->
        val value = labels.opt(i)
        ((if (value is JSONObject) value.opt("name") else value) as? String)?.let(::nativeGenre)
    }.distinct().take(16)
}

/** Film runtimes are expressed in seconds throughout the local index. */
internal fun nativeSeconds(seconds: Long): Int? = seconds.takeIf { it in 1L..86_400L }?.toInt()

private val unknownLabels = setOf("", "-", "null", "none", "n/a", "n/d", "unknown", "unrated", "undefined")

private fun nativeLabel(value: String): String? = value.trim().takeIf {
    it.length <= 120 && it.lowercase() !in unknownLabels &&
        it.none(Char::isISOControl) && "://" !in it && '<' !in it && '>' !in it
}

internal fun nativeLabels(raw: String?): List<String> = raw?.takeIf { it.length <= 4096 && "://" !in it }
    ?.split(',', ';', limit = 32)?.mapNotNull(::nativeLabel)?.distinct().orEmpty()

internal fun nativeCertificate(value: String): String =
    nativeLabel(value)?.takeIf { it.length <= 40 }.orEmpty()

/** Providers send credits and country names as arrays or a single comma-separated label. */
internal fun JSONObject.vodLabels(vararg fields: String): List<String> {
    val names = linkedSetOf<String>()
    for (field in fields) {
        val array = optJSONArray(field)
        if (array != null) {
            for (i in 0 until minOf(array.length(), 32)) {
                val value = array.opt(i)
                val name = if (value is JSONObject) value.opt("name") else value
                (name as? String)?.let(::nativeLabel)?.let { names.add(it) }
            }
        } else {
            names.addAll(nativeLabels(opt(field) as? String))
        }
    }
    return names.take(32)
}

internal fun nativeLanguage(value: String): String? = when (val code = value.lowercase()) {
    "ita", "italiano", "italian", "it-it" -> "it"
    "eng", "inglese", "english" -> "en"
    "fra", "fre", "francese", "french" -> "fr"
    "deu", "ger", "tedesco", "german" -> "de"
    "spa", "spagnolo", "spanish" -> "es"
    "nld", "dut" -> "nl"
    "jpn" -> "ja"
    else -> code.takeIf { it.length == 2 && it.all { c -> c in 'a'..'z' } }
}

internal fun JSONObject.vodLanguages(field: String): List<String> =
    vodLabels(field).mapNotNull(::nativeLanguage).distinct()

/** Each catalogue or collection caches only public metadata and its own paging positions. */
internal class PublicVodIndex(
    private val roots: List<String>,
    private val fetch: suspend (String, Int) -> PublicVodFeed
) {
    private val lock = Mutex()
    private val pending = ArrayDeque<Pair<String, Int>>()
    private val seen = hashMapOf<Pair<VodMediaType, String>, Int>()
    private val laterFacts = mutableMapOf<Pair<VodMediaType, String>, NativeFacts>()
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
        laterFacts.clear()
        categoryLabels.clear()
        offsets.clear()
        pending.clear()
        updated = null
    }

    suspend fun facts(): Map<Pair<VodMediaType, String>, NativeFacts> = lock.withLock { laterFacts.toMap() }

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
                    } else {
                        val (old, folded) = items[index]
                        val union = (old.genres + genres).distinct().take(16)
                        val sameEdition = old.title.equals(item.title, ignoreCase = true) &&
                            (old.year == null || item.year == null || old.year == item.year)
                        val facts = if (sameEdition) old.facts.withFallback(item.facts) else old.facts
                        if (old.facts != facts) laterFacts[key] = facts
                        if (old.genres != union || old.facts != facts) {
                            items[index] = old.copy(genres = union, facts = facts) to folded
                        }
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
