// SPDX-License-Identifier: GPL-3.0-or-later
package it.lumetv.app.data

import android.content.SharedPreferences
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleMatcher

// A name-only query must not match words in the title or span two different people.
private const val CREDIT_SEPARATOR = "\u001f"
internal fun onlineSearchKey(title: String, people: List<String>) = buildString {
    append(VodTitleMatcher.fold(title))
    for (name in people) append(CREDIT_SEPARATOR).append(VodTitleMatcher.fold(name))
}

/** Neither the search key nor the association fingerprint needs to survive grid construction. */
internal data class OnlineEdition(
    val title: OnlineTitle,
    val fingerprint: String? = null,
    val searchKey: String? = null
)

internal class OnlineCatalogFacts(
    val current: () -> Boolean,
    private val automatic: Map<String, VideoCatalogFact> = emptyMap(),
    private val selected: Map<Pair<String, Int>, VideoCatalogFact> = emptyMap(),
    private val preferences: SharedPreferences? = null
) {
    val empty get() = automatic.isEmpty() && selected.isEmpty()

    fun get(title: OnlineTitle, fingerprint: String?): VideoCatalogFact? {
        if (empty) return null
        // Cold rows and legacy bookmarks predate the persisted fingerprint.
        val key = fingerprint ?: OnlineMetadataLookup.from(title)?.query?.fingerprint ?: return null
        val fact = automatic[key]?.takeIf { it.type == title.type.name }
        if (preferences == null || fact == null && selected.isEmpty()) return fact
        val choice = OnlineMetadataLookup.choice(title, key, preferences) ?: return fact
        return if (choice > 0) selected[title.type.name to choice] else null
    }
}

/** Match SQLite NOCASE: fold only ASCII A–Z and compare Unicode in UTF-8 byte order. */
internal fun compareCatalogTitles(a: String, b: String): Int {
    fun lower(code: Int) = if (code in 65..90) code + 32 else code
    var i = 0
    while (i < a.length && i < b.length) {
        val x = lower(a.codePointAt(i))
        val y = lower(b.codePointAt(i))
        if (x != y) return x.compareTo(y)
        i += Character.charCount(x)
    }
    return a.length.compareTo(b.length)
}

private class OnlineFilter(private val query: VideoQuery) {
    private val words = VodTitleMatcher.fold(query.text.take(200)).split(' ').filter(String::isNotEmpty)
    private val genre = query.genre?.trim()?.takeIf(String::isNotBlank)
    private val person = query.person?.let(VodTitleMatcher::fold)?.takeIf(String::isNotBlank)

    fun apply(row: OnlineEdition, extra: VideoCatalogFact?): OnlineTitle? {
        val title = row.title
        val year = title.year ?: extra?.year ?: title.facts.startYear
        if (query.unknownYear) {
            if (year != null) return null
        } else {
            if (query.yearFrom != null && (year == null || year < query.yearFrom)) return null
            if (query.yearTo != null && (year == null || year > query.yearTo)) return null
        }
        // TMDB's series runtime describes an episode, not the complete programme.
        val duration = title.facts.seconds?.takeIf { it > 0 }?.times(1_000L)
            ?: extra?.duration?.takeIf { title.type == VodMediaType.MOVIE } ?: 0L
        if (query.unknownDuration) {
            if (duration > 0) return null
        } else {
            if (query.minMinutes != null && (duration <= 0 || duration < query.minMinutes * 60_000L)) return null
            if (query.maxMinutes != null && (duration <= 0 || duration > query.maxMinutes * 60_000L)) return null
        }
        if (genre != null && title.genres.none { it.equals(genre, true) } &&
            extra?.genres.orEmpty().none { it.equals(genre, true) }) return null
        if (person != null || words.isNotEmpty()) {
            val native = row.searchKey ?: onlineSearchKey(title.title, title.facts.people)
            val more = extra?.let { onlineSearchKey(it.genres.joinToString(" "), it.people) }.orEmpty()
            if (person != null && person !in native.substringAfter(CREDIT_SEPARATOR, "") &&
                person !in more.substringAfter(CREDIT_SEPARATOR, "")) return null
            if (words.any { it !in native && it !in more }) return null
        }
        return if (title.catalogYear == year && title.catalogDuration == duration) title
            else title.copy(catalogYear = year, catalogDuration = duration)
    }
}

/** Keep saved order and edition-specific fields. Never reuse metadata from a recycled ID. */
internal fun List<OnlineEdition>.savedEditions(saved: List<OnlineTitle>, sources: Set<OnlineSource>,
                                              type: VodMediaType?): List<OnlineEdition> {
    val byId = associateBy { row ->
        val ref = row.title.nativeIds.entries.single()
        Triple(row.title.type, ref.key, ref.value)
    }
    return buildList {
        for (item in saved) {
            if (type != null && item.type != type) continue
            val allowed = item.sources.intersect(sources)
            if (allowed.isEmpty()) continue
            if (item.nativeIds.isEmpty()) {
                add(OnlineEdition(item.copy(sources = allowed)))
                continue
            }
            for (source in allowed) {
                val id = item.nativeIds[source] ?: continue
                val row = byId[Triple(item.type, source, id)] ?: continue
                if (row.title.year == item.year && row.title.title.equals(item.title, true)) add(row)
            }
        }
    }.distinctBy { Triple(it.title.type, it.title.nativeIds, it.title.key) }
}

/** Apply every predicate to a single edition before collapsing compatible offers. */
internal fun List<OnlineEdition>.orderedTitles(query: VideoQuery, cache: OnlineCatalogFacts,
                                              checkActive: () -> Unit): List<OnlineTitle> {
    val filter = OnlineFilter(query)
    val result = ArrayList<OnlineTitle>(size)
    val first = hashMapOf<String, Int>()
    val duplicates = hashMapOf<Int, MutableList<OnlineEdition>>()
    val skip = BooleanArray(size)
    forEachIndexed { index, row ->
        if (index % 128 == 0) checkActive()
        val title = row.title
        if (title.nativeIds.size != 1) return@forEachIndexed
        val key = OnlineIndexStore.identity(title.type, title.title, title.year) ?: return@forEachIndexed
        val prior = first.getOrPut(key) { index }
        if (prior != index) {
            duplicates.getOrPut(prior) { mutableListOf(get(prior)) }.add(row)
            skip[index] = true
        }
    }

    fun single(row: OnlineEdition) {
        filter.apply(row, cache.get(row.title, row.fingerprint))?.let(result::add)
    }

    forEachIndexed { index, row ->
        if (index % 128 == 0) checkActive()
        if (skip[index]) return@forEachIndexed
        val group = duplicates[index]
        if (group == null) {
            single(row)
        } else {
            // Different IDs sharing one provider cannot safely be joined through another service.
            val counts = group.groupingBy { it.title.sources.single() }.eachCount()
            val (unique, ambiguous) = group.partition { counts[it.title.sources.single()] == 1 }
            ambiguous.forEach(::single)
            if (unique.isEmpty()) return@forEachIndexed
            val refs = unique.flatMap { it.title.nativeIds.toList() }.toMap()
            val combined = unique.first().title.copy(sources = refs.keys, nativeIds = refs)
            val extra = cache.get(combined, unique.first().fingerprint)
            val matches = unique.mapNotNull { filter.apply(it, extra) }
            if (matches.isEmpty()) return@forEachIndexed
            val best = matches.firstOrNull { it.catalogDuration > 0 } ?: matches.first()
            val offers = best.nativeIds + matches.flatMap { it.nativeIds.toList() }
            result.add(best.copy(sources = offers.keys, nativeIds = offers))
        }
    }
    checkActive()
    when (query.order) {
        VideoOrder.TITLE -> result.sortWith { a, b -> compareCatalogTitles(a.title, b.title) }
        VideoOrder.TITLE_DESC -> result.sortWith { a, b -> compareCatalogTitles(b.title, a.title) }
        VideoOrder.YEAR_ASC -> result.sortBy { it.catalogYear ?: Int.MAX_VALUE }
        VideoOrder.YEAR_DESC -> result.sortByDescending { it.catalogYear }
        VideoOrder.DURATION_ASC -> result.sortBy { it.catalogDuration.takeIf { ms -> ms > 0 } ?: Long.MAX_VALUE }
        VideoOrder.DURATION_DESC -> result.sortByDescending { it.catalogDuration }
        else -> Unit
    }
    return result
}
