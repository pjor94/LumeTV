package it.lumetv.app.ui

import it.lumetv.app.data.*
import it.lumetv.core.VodKind
import it.lumetv.core.VodMediaType
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal sealed interface VideoEntry {
    val key: String

    data class Card(
        val online: OnlineTitle? = null,
        val personal: List<VideoItem> = emptyList(),
        val point: RakutenProgress.Entry? = null,
        val span: Int = 1,
        override val key: String = online?.let { "s/" + it.key } ?: "p/" + personal.first().key,
        val continuing: Boolean = false
    ) : VideoEntry {
        val name get() = online?.title ?: personal.first().displayTitle
        val type get() = online?.type ?: when (personal.first().kind) {
            VodKind.MOVIE -> VodMediaType.MOVIE
            VodKind.EPISODE -> VodMediaType.TV
            else -> null
        }
        val sources get() = buildList {
            online?.sources?.forEach { add(it.label) }
            if (personal.isNotEmpty()) add("Le mie liste")
        }.joinToString(" · ")
        val progress: Float get() {
            val video = personal.firstOrNull { it.resume > 0 }
            val duration = point?.durationMs ?: video?.watchedDuration?.takeIf { it > 0 } ?: video?.duration ?: 0
            val elapsed = point?.positionMs ?: video?.resume ?: 0
            return if (duration > 0) (elapsed.toFloat() / duration).coerceIn(0f, 1f) else 0f
        }
    }

    data class Featured(val card: Card, val saved: Boolean, val extra: TmdbMetadata? = null)
    data class Carousel(val slides: List<Featured>) : VideoEntry {
        override val key = "featured"
    }
    data class Shelf(val id: String, val items: List<Card>, val wide: Boolean = false) : VideoEntry {
        override val key = "shelf/$id"
    }
    data class Shortcuts(val title: String, val links: List<Heading>) : VideoEntry {
        override val key = "browse/$title"
    }
    data class Heading(val title: String, val destination: String? = null,
                       val source: String? = null, val genre: String? = null,
                       val query: VideoQuery? = null, val rowKey: String? = null) : VideoEntry {
        override val key = "heading/" + (rowKey ?: title)
    }
}

/** Preserve every playback reference. Only match across sources with an exact title, year and kind. */
internal class UnifiedTitles {
    private val cards = linkedMapOf<String, VideoEntry.Card>()
    private val matches = mutableMapOf<String, String>()
    private val native = mutableMapOf<Triple<VodMediaType, OnlineSource, String>, String>()
    private val personal = mutableMapOf<String, String>()
    private val spaces = Regex("\\s+")

    private fun identity(card: VideoEntry.Card): String? {
        val local = card.personal.firstOrNull()
        val type = card.online?.type ?: when {
            local?.isSeries == true -> VodMediaType.TV
            local?.kind == VodKind.MOVIE -> VodMediaType.MOVIE
            else -> return null // Individual episodes and generic files are not movie/series matches.
        }
        val year = card.online?.year ?: local?.year ?: return null
        val name = card.name.trim().lowercase().replace(spaces, " ")
        return if (name.isBlank()) null else "$type/$year/$name"
    }

    private fun existing(card: VideoEntry.Card): String? {
        card.personal.forEach { personal[it.key]?.let { key -> return key } }
        card.online?.nativeIds?.forEach { (service, id) -> native[Triple(card.online.type, service, id)]?.let { return it } }
        if (card.key in cards) return card.key
        return matches[identity(card)]
    }

    private fun combine(old: OnlineTitle?, new: OnlineTitle?): OnlineTitle? {
        if (old == null || new == null) return old ?: new
        return old.copy(
            sources = old.sources + new.sources, nativeIds = old.nativeIds + new.nativeIds,
            description = old.description.ifBlank { new.description },
            posterPath = old.posterPath.ifBlank { new.posterPath },
            backdropPath = old.backdropPath.ifBlank { new.backdropPath }
        )
    }

    fun add(card: VideoEntry.Card): String {
        val prior = cards[existing(card)]
        val a = prior?.online
        val b = card.online
        val compatible = a == null || b == null || (
            a.id == b.id && a.officialUrl == b.officialUrl && a.type == b.type &&
                a.nativeIds.none { (s, id) -> b.nativeIds[s]?.let { it != id } == true })
        val result = if (prior == null || !compatible) {
            // Different IDs in one catalogue can denote distinct editions, even in the same year.
            if (card.key in cards) card.copy(key = card.key + "/" + cards.size) else card
        } else prior.copy(
            online = combine(prior.online, card.online),
            personal = (prior.personal + card.personal).distinctBy { it.key },
            point = prior.point ?: card.point
        )
        cards[result.key] = result
        identity(result)?.let { matches.getOrPut(it) { result.key } }
        result.online?.nativeIds?.forEach { (s, id) -> native[Triple(result.online.type, s, id)] = result.key }
        result.personal.forEach { personal[it.key] = result.key }
        return result.key
    }

    /** A home shelf only needs the matching offers from the full grid. */
    fun addPreview(card: VideoEntry.Card, grid: UnifiedTitles): String {
        val match = grid.existing(card)
        if (match != null && match !in cards) grid[match]?.let { add(it) }
        return add(card)
    }

    /** Retain the reader's order across a completed background refresh. Only new titles move to the end. */
    fun keepOrderOf(previous: UnifiedTitles) {
        val retained = previous.cards.keys.mapNotNull { cards.remove(it) }
        val added = cards.values.toList()
        cards.clear()
        for (card in retained) cards[card.key] = card
        for (card in added) cards[card.key] = card
    }

    operator fun get(key: String) = cards[key]
    /** Resume is a property of the shelf, not of every appearance of the same title. */
    fun rows(keys: Iterable<String> = cards.keys, continuing: Boolean = false): List<VideoEntry.Card> =
        keys.mapNotNull { key ->
            val card = cards[key] ?: return@mapNotNull null
            if (card.continuing == continuing) card else card.copy(continuing = continuing)
        }

    fun updatePositions(read: (VideoPage) -> VideoPage) {
        cards.entries.forEach { entry ->
            val rows = entry.value.personal
            if (rows.isNotEmpty()) entry.setValue(entry.value.copy(personal = read(VideoPage(rows, rows.size)).rows))
        }
    }
    val values get() = cards.values
}

/** Some series have no release year. Require an unambiguous exact match of the public
 * poster as well as the name and media type. Private references never leave the device. */
internal suspend fun groupUndated(
    cards: List<VideoEntry.Card>, poster: suspend (VideoItem) -> String?
): List<VideoEntry.Card> {
    val services = cards.mapNotNull { it.online }.filter { it.posterPath.isNotEmpty() }
    if (services.isEmpty()) return cards
    val copies = mutableMapOf<OnlineTitle, MutableList<VideoItem>>()
    fun imageId(value: String?) = value?.toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
            it.encodedPath.substringAfterLast('/').length > 12 &&
            !it.encodedPath.contains("placeholder", ignoreCase = true)
    }?.let { it.host to it.encodedPath }
    for (local in cards.flatMap { it.personal }) {
        val candidates = services.filter {
            (local.year == null || it.year == null) &&
                ((it.type == VodMediaType.TV && local.isSeries) ||
                    (it.type == VodMediaType.MOVIE && local.kind == VodKind.MOVIE)) &&
                it.title.trim().equals(local.displayTitle.trim(), ignoreCase = true)
        }
        if (candidates.isEmpty()) continue
        val path = imageId(poster(local)) ?: continue
        val match = candidates.singleOrNull { imageId(it.posterPath) == path } ?: continue
        copies.getOrPut(match) { mutableListOf() }.add(local)
    }
    if (copies.isEmpty()) return cards
    val matched = copies.values.flatten().mapTo(hashSetOf()) { it.key }
    return cards.mapNotNull { card ->
        when {
            card.online != null -> card.copy(personal = copies[card.online].orEmpty())
            card.personal.any { it.key in matched } -> null
            else -> card
        }
    }
}

/** Interleave complete pages without letting the fastest service fill the entire first screen. */
internal fun mixSources(online: List<OnlineTitle>, personal: List<VideoItem>): List<VideoEntry.Card> {
    val byService = online.groupBy { it.sources.first() }.toSortedMap()
    val size = maxOf(personal.size, byService.values.maxOfOrNull { it.size } ?: 0)
    return buildList {
        repeat(size) { index ->
            personal.getOrNull(index)?.let { add(VideoEntry.Card(personal = listOf(it))) }
            byService.values.forEach { titles ->
                titles.getOrNull(index)?.let { add(VideoEntry.Card(online = it)) }
            }
        }
    }
}

/** Suggestions are confined to the active profile and already loaded titles. */
internal fun unifiedVideoPicks(
    candidates: List<VideoEntry.Card>, signals: List<VideoEntry.Card>,
    metadata: Map<OnlineTitle, TmdbMetadata>
): List<VideoEntry.Card> {
    if (signals.isEmpty()) return emptyList()
    val seen = signals.mapTo(hashSetOf()) { it.key }
    fun VideoEntry.Card.genres() = (personal.flatMap { it.genres } + online?.genres.orEmpty() + metadata[online]?.genres.orEmpty())
        .filter(String::isNotBlank).map { it.lowercase() }.toSet()
    val genres = signals.flatMap { it.genres() }.toSet()
    val kinds = signals.mapNotNull { it.type }.toSet()
    val services = signals.flatMap { it.online?.sources.orEmpty() }.toSet()
    val lists = signals.flatMap { card -> card.personal.map { it.source } }.toSet()
    return candidates.mapNotNull { card ->
        if (card.key in seen || card.point != null ||
            card.personal.any { it.completed || it.resume > 0 || it.hiddenFromContinue }) return@mapNotNull null
        val match = card.genres().any { it in genres }
        val similar = card.type in kinds &&
            (card.online?.sources?.any { it in services } == true || card.personal.any { it.source in lists })
        if (match || similar) card to match else null
    }.sortedByDescending { it.second }.take(12).map { it.first }
}
