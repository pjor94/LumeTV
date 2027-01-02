package it.lumetv.app.ui

import it.lumetv.app.data.*
import it.lumetv.app.ui.VideoEntry.Card
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.random.Random

internal fun personalHighlightCount(total: Int) = when {
    total >= 5_000 -> 4
    total >= 2_000 -> 3
    total >= 500 -> 2
    total > 0 -> 1
    else -> 0
}

/** Read the video indexes only. The count is per list, with episodes collapsed into series.
 * A rotating window keeps even a large imported list cheap to sample on a TV. */
internal suspend fun videoHighlights(
    catalog: OnlineCatalog, repository: PersonalPlaylistRepository, services: Set<OnlineSource>,
    includePersonal: Boolean, profileId: String, day: Long, signals: List<Card>, recent: List<Card>,
    cached: Map<OnlineTitle, TmdbMetadata>, previous: Set<String>,
    sourceIds: Set<String>? = null
): List<Card> = withContext(Dispatchers.IO) {
    val rotation = day + profileId.hashCode()
    val online = if (services.isEmpty()) emptyList() else catalog.highlightCandidates(services, rotation).orEmpty()
    val personal = mutableListOf<VideoItem>()
    var total = 0
    if (includePersonal) {
        val sources = repository.videoSources.value.filter { sourceIds == null || it in sourceIds }
        val size = (48 / maxOf(1, sources.size)).coerceIn(6, 24)
        for (source in sources.sorted()) {
            ensureActive()
            try {
                val query = VideoQuery(source = source, unified = true, collapseSeries = true, details = false)
                val first = repository.videos(query.copy(limit = 1))
                if (first.total == 0) continue
                total += first.total
                val random = Random(rotation xor source.hashCode().toLong())
                // A single large playlist would otherwise put ten adjacent titles in the banner.
                // Keep the same sample budget and take small windows from separate thirds.
                val windows = if (services.isEmpty() && first.total >= size * 3 && size >= 12) 3 else 1
                for (i in 0 until windows) {
                    ensureActive()
                    val limit = size / windows
                    val start = i * first.total / windows
                    val end = (i + 1) * first.total / windows
                    val offset = start + random.nextInt(maxOf(1, end - start - limit + 1))
                    personal += repository.videos(query.copy(offset = offset, limit = limit, details = true)).rows
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A rebuilding or unavailable playlist must not hide the other libraries.
            }
        }
    }
    chooseVideoHighlights(online, personal, total, profileId, day, signals, recent, cached, previous,
        checkActive = { ensureActive() }, expand = services.isEmpty() || !includePersonal && services.size <= 2)
}

private enum class HighlightKind { MOVIE, SERIES, DOCUMENTARY, OTHER }

private data class Highlight(val card: Card, val identity: String, val kind: HighlightKind, val weight: Int)

private fun Card.identity() = "${type}/${online?.year ?: personal.firstOrNull()?.year}/${VodTitleMatcher.fold(name)}"

/** Keep a single edition on each card. Alternatives are expanded when its details open. */
internal fun chooseVideoHighlights(
    online: List<OnlineTitle>, personal: List<VideoItem>, personalTotal: Int, profileId: String, day: Long,
    signals: List<Card>, recent: List<Card>, cached: Map<OnlineTitle, TmdbMetadata>, previous: Set<String>,
    checkActive: () -> Unit = {}, expand: Boolean = false
): List<Card> {
    val seed = day xor (profileId.hashCode().toLong() shl 32)
    fun draw(id: String) = Random(seed xor id.hashCode().toLong()).nextInt()
    val metadata = cached.entries.associate { it.key.key to it.value }
    fun genres(card: Card) = (card.online?.genres.orEmpty() + card.personal.firstOrNull()?.genres.orEmpty() +
        metadata[card.online?.key]?.genres.orEmpty()).map { it.lowercase() }
    val liked = signals.flatMap(::genres).toSet()
    val familiar = signals.mapTo(hashSetOf()) { it.identity() }
    val arrivals = recent.mapTo(hashSetOf()) { it.identity() }
    fun rank(card: Card): Highlight {
        checkActive()
        val remote = card.online
        val extra = metadata[remote?.key]
        val local = card.personal.firstOrNull()
        val labels = genres(card)
        val kind = when {
            labels.any { it.startsWith("documentar") } -> HighlightKind.DOCUMENTARY
            card.type == VodMediaType.TV -> HighlightKind.SERIES
            card.type == VodMediaType.MOVIE -> HighlightKind.MOVIE
            else -> HighlightKind.OTHER
        }
        val id = card.identity()
        // Vary the shortlist daily without letting artwork or a high score win permanently.
        var score = draw(card.key) ushr 27
        if (!remote?.backdropPath.isNullOrBlank() || !extra?.backdropPath.isNullOrBlank()) score += 12
        if (!remote?.posterPath.isNullOrBlank() || !extra?.posterPath.isNullOrBlank()) score += 4
        if (!remote?.description.isNullOrBlank() || !extra?.overview.isNullOrBlank() || !local?.description.isNullOrBlank()) score += 5
        val rating = remote?.facts?.score ?: local?.rating ?: extra?.rating
        score += rating?.takeIf { it in 0.0..10.0 }?.toInt() ?: 0
        if ((remote?.facts?.votes ?: extra?.votes ?: 0) >= 100) score += 2
        if (labels.any { it in liked }) score += 9
        if (id in arrivals) score += 8
        if (card.key in previous) score -= 120
        if (id in familiar || local?.let { it.completed || it.resume > 0 || it.hiddenFromContinue } == true) score -= 150
        return Highlight(card, id, kind, score)
    }

    val providers = online.filter {
        it.sources.size == 1 && !it.nativeIds[it.sources.single()].isNullOrBlank() && it.title.isNotBlank()
    }
        .groupBy({ it.sources.single() }, { rank(Card(online = it)) })
    val local = personal.filter { it.displayTitle.isNotBlank() }.map { rank(Card(personal = listOf(it))) }
    val services = providers.entries.sortedWith(compareBy({ it.value.size }, { draw(it.key.name) }))
    val perService = when {
        !expand || local.isNotEmpty() -> 1
        services.size == 1 -> 6
        services.size == 2 -> 4
        else -> 1
    }
    val localSlots = if (expand && services.isEmpty()) when {
        personalTotal >= 5_000 -> 10
        personalTotal >= 2_000 -> 9
        personalTotal >= 500 -> 8
        else -> 6
    } else personalHighlightCount(personalTotal)
    val remotePools = List(perService) { services.map { it.value } }.flatten()
    val pools = remotePools + List(localSlots.coerceAtMost(local.size)) { local }
    val picks = arrayOfNulls<Highlight>(pools.size)
    fun pick(slot: Int, visited: MutableSet<Int>): Boolean {
        checkActive()
        if (!visited.add(slot)) return false
        val occupied = picks.indices.filter { picks[it] != null }.associateBy { picks[it]!!.identity }
        val kinds = picks.mapNotNull { it?.kind }
        val lists = picks.mapNotNull { it?.card?.personal?.firstOrNull()?.source }
        val rank = compareBy<Highlight> {
            val list = it.card.personal.firstOrNull()?.source
            it.weight + (if (it.kind != HighlightKind.OTHER && it.kind !in kinds) 32 else 0) +
                (if (list != null && list !in lists) 90 else 0)
        }.thenBy { it.card.key }
        val pool = pools[slot]
        // If a list only has a title already picked, move that pick to an alternative if possible.
        // Visit each slot at most once, even when several services share an identical catalogue.
        val best = pool.asSequence().filterNot { it.identity in occupied }.maxWithOrNull(rank)
            ?: pool.sortedWith(rank.reversed()).firstOrNull { pick(occupied.getValue(it.identity), visited) }
            ?: return false
        picks[slot] = best
        return true
    }
    for (slot in pools.indices) pick(slot, hashSetOf())
    val onlineSlots = picks.take(remotePools.size).mapNotNull { it?.card }
    val remote = if (perService > 1) onlineSlots else onlineSlots.sortedBy { draw(it.online!!.sources.single().name) }
    val selected = picks.drop(remotePools.size).mapNotNull { it?.card }
    if (selected.isEmpty()) return remote
    val slots = remote.size + selected.size
    val shift = Random(seed).nextInt(slots)
    val positions = selected.indices.map { (shift + it * slots / selected.size) % slots }.toSet()
    val a = remote.iterator()
    val b = selected.iterator()
    return List(slots) { if (it in positions) b.next() else a.next() }
}
