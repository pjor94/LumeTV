package it.lumetv.app.ui

import it.lumetv.app.data.*
import it.lumetv.core.VodKind

/**
 * A saved row is a refinement of this visit, never a way to re-enable a disabled
 * service. In particular older rules with no source meant "all my playlists".
 */
internal fun VideoQuery.forHome(
    playlists: Set<String>, services: Set<OnlineSource>
): VideoQuery? {
    val rule = VideoRules.ruleServices(this)
    val ids = VideoRules.personalSources(rule)
    val personal = playlists.filterTo(linkedSetOf()) { id ->
        (ids == null || id in ids) && allowsList(id)
    }
    val providers = services.filter { rule == null || it.name in rule }
    if (personal.isEmpty() && providers.isEmpty()) return null
    val choices = buildSet {
        providers.forEach { add(it.name) }
        personal.forEach { add(VideoRules.personalKey(it)) }
    }
    return copy(sources = personal, services = choices, offset = 0, details = false)
}

/** The same ordered keys drive the editor, rendering and lazy queries, including hidden rows. */
internal class UnifiedHomeRows(
    val labels: Map<String, String> = emptyMap(),
    val queries: Map<String, VideoQuery> = emptyMap(),
    val hidden: Set<String> = emptySet(),
    val groups: List<VideoCategory> = emptyList()
) {
    val visible = labels.keys.filterNot { it in hidden }

    fun options() = labels.map { it.key to it.value }
}

internal fun unifiedHomeRows(
    playlists: Set<String>,
    services: Set<OnlineSource>,
    rules: List<VideoRule>,
    preferred: List<String>,
    hidden: Set<String>,
    groups: List<VideoCategory> = emptyList(),
    pinned: Set<String> = emptySet(),
    picks: VideoShelfRow? = null
): UnifiedHomeRows {
    val labels = linkedMapOf<String, String>()
    val queries = linkedMapOf<String, VideoQuery>()
    val base = VideoQuery(sources = playlists, details = false)
    fun row(id: String, title: String, query: VideoQuery? = null) {
        labels[id] = title
        if (query != null) queries[id] = query
    }
    val local = playlists.isNotEmpty()
    val shortcuts = services.size + (if (local) 1 else 0)
    row("continue", "Continua a guardare")
    if (local) row("next", "Prossima puntata", base.copy(shelf = VideoShelf.NEXT, collapseSeries = false))
    row("saved", "Preferiti")
    for (rule in rules) {
        val scoped = rule.query.forHome(playlists, services) ?: continue
        row("rule:" + rule.name, rule.name, scoped)
    }
    if (groups.isNotEmpty()) row("browse", BROWSE_LABEL)
    val extras = if (local) discoveryRows(base, emptyList(), groups, null) else emptyList()
    val (first, later) = extras.partition { it.query.group in pinned }
    for (extra in first) row(extra.key, extra.title, extra.query)
    row("picks", picks?.title ?: "Per te", picks?.query)
    if (local) row("arrivals", "Nuovi arrivi", base.copy(kind = VodKind.MOVIE, shelf = VideoShelf.ARRIVALS))
    row("recent", "Aggiunti di recente")
    if (shortcuts > 1) row("services", "Esplora per servizio")
    row("movies", "Film")
    row("series", "Serie")
    row("genres", "Esplora per genere")
    row("docs", "Documentari")
    for (extra in later) row(extra.key, extra.title, extra.query)
    if (local) row("all", "Dalle tue liste", base)
    val order = (preferred.filter(labels::containsKey) + labels.keys).distinct()
    return UnifiedHomeRows(order.associateWith(labels::getValue), queries, hidden, groups)
}

/** Keep intentional memberships and playable editions even when a title is in other rows. */
internal fun previewCards(
    key: String, input: List<VideoEntry.Card>, seen: MutableSet<String>
): List<VideoEntry.Card> {
    val cards = input.distinctBy { it.key }
    val selected = when {
        key in setOf("continue", "next", "saved") || key.startsWith("rule:") -> cards
        else -> cards.filterNot { it.key in seen }.ifEmpty {
            // A full row is preferable to an impossible "Vedi tutti" destination.
            if (key == "picks") emptyList() else cards
        }
    }.take(12)
    selected.forEach { seen.add(it.key) }
    return selected
}
