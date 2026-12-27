package it.lumetv.app.ui

import it.lumetv.app.data.ChannelRepository
import it.lumetv.app.data.LiveInsertion
import it.lumetv.app.data.LiveNames
import it.lumetv.app.data.PersonalCatalogQuery
import it.lumetv.app.data.customSlots
import it.lumetv.app.data.isBuiltinTv
import it.lumetv.app.data.searchableBuiltins
import it.lumetv.core.MediaKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal typealias TvGroupRow = Pair<String, Int>
internal typealias TvGroupRows = Pair<List<TvGroupRow>, Int>

/**
 * Overlay the small set of explicit edits on the provider's paged name index. The displayed
 * positions include pins, but stored positions are relative to the unpinned part. After the first
 * move, visiting a group must no longer change its position. Recent groups keep their own tab.
 */
internal class TvGroupOrder(
    pins: List<String>, recent: List<String>, manual: Map<String, Int>, present: List<TvGroupRow>
) {
    private val byName = present.toMap()
    private val pinned = pins.filter { it in byName }.distinct()
    private val positions = if (manual.isEmpty()) {
        recent.distinct().filter { it in byName && it !in pinned }
            .mapIndexed { index, name -> name to index + 1 }.toMap()
    } else manual.filterKeys { it in byName && it !in pinned }
    // Keep an explicit place while a group is pinned, hidden or temporarily absent.
    private val parked = manual.filterKeys { it !in positions }
    val fixed get() = pinned.size
    val excluded = (pinned + positions.keys).toSet()

    private fun occupied(total: Int) = customSlots(positions, total - fixed)
    private fun baseOffset(offset: Int, moved: Map<Int, String>): Int {
        val skip = (offset - fixed).coerceAtLeast(0)
        return skip - moved.keys.count { it < skip }
    }

    /** At most one extra page if the provider removed groups and saved slots hit the new end. */
    suspend fun page(offset: Int, size: Int, fetch: suspend (Int, Int) -> TvGroupRows): TvGroupRows {
        require(offset >= 0 && size in 1..200)
        if (excluded.isEmpty()) return fetch(offset, size)
        val predicted = baseOffset(offset, occupied(Int.MAX_VALUE))
        val (first, ordinary) = fetch(predicted, size)
        val total = ordinary + excluded.size
        val moved = occupied(total)
        val actual = baseOffset(offset, moved)
        val plain = (if (actual == predicted) first else fetch(actual, size).first).iterator()
        val rows = buildList {
            for (index in offset until minOf(offset + size, total)) {
                val name = pinned.getOrNull(index) ?: moved[index - fixed]
                if (name != null) add(name to byName.getValue(name))
                else if (plain.hasNext()) add(plain.next()) else break
            }
        }
        return rows to total
    }

    /** Inputs and result are one-based. Reuse channel insertion semantics, including clamping. */
    fun move(name: String, from: Int, to: Int, total: Int): Map<String, Int> {
        require(from in (fixed + 1)..total && to in (fixed + 1)..total && name !in pinned)
        val previous = occupied(total).entries.associate { (index, id) -> id to index + 1 }
        return parked + LiveInsertion(mapOf(name to from - fixed), to - fixed).slots(previous)
    }
}

/**
 * A single snapshot for every page of a picker or sidebar. Selecting a group updates history,
 * but cannot move rows between blocks while the current rail remains open.
 */
internal class TvGroupPages(
    private val repository: ChannelRepository,
    private val source: String,
    private val query: String = "",
    private val initial: String? = null,
    private val subset: Set<String>? = null,
    private val showHidden: Boolean = false
) {
    var order: TvGroupOrder? = null
        private set
    private var reader: (suspend (Int, Int) -> TvGroupRows)? = null

    suspend fun page(offset: Int, size: Int) = withContext(Dispatchers.IO) {
        val load = reader ?: prepare().also { reader = it }
        load(offset, size)
    }

    private suspend fun prepare(): suspend (Int, Int) -> TvGroupRows {
        val live = repository.live
        val hidden = if (showHidden) emptySet() else live.hidden(source).toSet()
        // Only the small integrated catalogue is read in memory, never personal playlist records.
        val local = if (source.isBuiltinTv) {
            repository.searchableBuiltins(null, ignoreFilters = true)
                .flatMap { (listOf(it.family) + it.groups).distinct() }
                .filter { it.isNotBlank() && it !in hidden && LiveNames.rank(it, null, query) >= 0 }
                .filter {
                    val first = LiveNames.normalize(it).firstOrNull()
                    when (initial) {
                        null -> true
                        "#" -> first == null || first !in 'a'..'z'
                        else -> first == initial.firstOrNull()?.lowercaseChar()
                    }
                }.groupingBy { it }.eachCount().toList()
                .sortedBy { LiveNames.natural(LiveNames.normalize(it.first)) }
        } else null
        val request = PersonalCatalogQuery(source = source, kind = MediaKind.TV, text = query,
            editsKey = live.edits.export(source))
        suspend fun read(start: Int, limit: Int, names: Set<String>?, skip: Set<String>): TvGroupRows {
            if (local == null) return repository.personal.liveGroups(
                request.copy(offset = start, limit = limit), names, skip, initial
            )
            val rows = if (names == null) local.filterNot { it.first in skip } else {
                val counts = local.toMap()
                names.mapNotNull { name -> counts[name]?.let { name to it } }
            }
            return rows.drop(start).take(limit) to rows.size
        }
        if (subset != null || query.isNotBlank() || initial != null)
            return { offset, size -> read(offset, size, subset, hidden) }
        val pins = live.pinned(source)
        val manual = live.tvGroupSlots(source)
        val recent = if (manual.isEmpty()) live.recentGroups(source) else emptyList()
        val special = (pins + recent + manual.keys).toSet() - hidden
        val active = mutableListOf<TvGroupRow>()
        for (batch in special.chunked(200)) {
            active += read(0, batch.size, batch.toSet(), emptySet()).first
        }
        val layout = TvGroupOrder(pins, recent, manual, active)
        order = layout
        val omitted = hidden + layout.excluded
        return { offset, size ->
            layout.page(offset, size) { start, limit -> read(start, limit, null, omitted) }
        }
    }
}
