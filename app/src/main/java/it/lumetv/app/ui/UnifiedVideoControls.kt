package it.lumetv.app.ui

import it.lumetv.app.data.VideoOrder
import it.lumetv.app.data.VideoQuery
import java.util.Calendar

internal val unifiedOrders = listOf(
    VideoOrder.PLAYLIST, VideoOrder.TITLE, VideoOrder.TITLE_DESC,
    VideoOrder.YEAR_DESC, VideoOrder.YEAR_ASC, VideoOrder.DURATION_ASC, VideoOrder.DURATION_DESC
)

internal fun VideoOrder.unifiedLabel() = if (this == VideoOrder.PLAYLIST) "Predefinito" else label(VideoQuery())

internal val VideoQuery.hasUnifiedFilters: Boolean
    get() = unknownYear || yearFrom != null || yearTo != null || unknownDuration || minMinutes != null || maxMinutes != null ||
        !genre.isNullOrBlank() || !person.isNullOrBlank()

internal val VideoQuery.unifiedSummary: String
    get() = listOfNotNull(genre, periodLabel(), durationLabel(), person).joinToString(" · ")

internal fun VideoMenu.unifiedOrder(query: VideoQuery, apply: (VideoQuery) -> Unit) {
    choices("Ordina i video", unifiedOrders.map { it.unifiedLabel() }, unifiedOrders.indexOf(query.order)) {
        apply(query.copy(order = unifiedOrders[it], offset = 0))
    }
}

/** Work from calendar decades, so changing the year never scans the catalogue or fetches details. */
internal fun VideoMenu.unifiedPeriod(query: VideoQuery, apply: (VideoQuery) -> Unit) {
    fun period(from: Int?, to: Int?, unknown: Boolean = false) =
        apply(query.copy(yearFrom = from, yearTo = to, unknownYear = unknown))

    val latest = Calendar.getInstance().get(Calendar.YEAR) / 10 * 10
    fun decade(current: Int?, earliest: Int = 1880, pick: (Int) -> Unit) {
        val options = (latest downTo earliest / 10 * 10 step 10).toList()
        choices("Scegli il decennio", options.map { "$it–${it + 9}" },
            options.indexOfFirst { current != null && current in it..it + 9 }) { pick(options[it]) }
    }
    fun year(title: String, current: Int?, earliest: Int = 1888, pick: (Int) -> Unit) {
        decade(current, earliest) { start ->
            val options = (start + 9 downTo maxOf(start, earliest)).toList()
            choices(title, options.map(Int::toString), options.indexOfFirst { it == current }) { pick(options[it]) }
        }
    }
    val selected = when {
        query.unknownYear -> 4
        query.yearFrom == null && query.yearTo == null -> 0
        query.yearFrom == query.yearTo -> 1
        query.yearFrom != null && query.yearFrom % 10 == 0 && query.yearTo == query.yearFrom + 9 -> 3
        else -> 2
    }
    choices("Anno di uscita", listOf("Tutti gli anni", "Anno preciso", "Intervallo di anni", "Decennio", "Senza anno"),
        selected) { index ->
        when (index) {
            0 -> period(null, null)
            1 -> year("Anno", query.yearFrom) { period(it, it) }
            2 -> year("Dal", query.yearFrom) { from ->
                year("Fino al", query.yearTo?.takeIf { it >= from }, from) { period(from, it) }
            }
            3 -> decade(query.yearFrom) { period(it, it + 9) }
            4 -> period(null, null, unknown = true)
        }
    }
}

internal fun VideoMenu.unifiedGenre(query: VideoQuery, genres: List<String>, apply: (VideoQuery) -> Unit) {
    val values = (genres + listOfNotNull(query.genre)).filter(String::isNotBlank).distinct()
    fun show(options: List<String>) {
        val labels = listOf("Tutti i generi") + options
        choices("Genere", labels, if (query.genre == null) 0 else labels.indexOf(query.genre),
            if (options.isEmpty()) "Nessun genere disponibile per i servizi selezionati." else "") {
            apply(query.copy(genre = options.getOrNull(it - 1)))
        }
    }
    // A personal library can supply hundreds of labels. Build only one group of native rows at a time.
    if (values.size <= 60) return show(values)
    val groups = values.groupBy { it.first().uppercase() }.toSortedMap()
    val initials = listOf("Tutti i generi") + groups.keys
    choices("Iniziale del genere", initials, query.genre?.firstOrNull()?.let { initials.indexOf(it.uppercase()) } ?: 0) {
        if (it == 0) apply(query.copy(genre = null)) else show(groups.getValue(initials[it]))
    }
}

internal fun VideoMenu.chooseDuration(query: VideoQuery, unified: Boolean = false, apply: (VideoQuery) -> Unit) {
    val values = listOf(null to null, null to 30, null to 60, null to 90, null to 120, 91 to 120, 121 to null)
    val labels = listOf("Qualsiasi durata", "Entro 30 minuti", "Entro 60 minuti", "Entro 90 minuti",
        "Entro 2 ore", "Da 91 a 120 minuti", "Da 121 minuti") + if (unified) listOf("Senza durata") else emptyList()
    val selected = if (unified && query.unknownDuration) labels.lastIndex else values.indexOf(query.minMinutes to query.maxMinutes)
    choices("Durata", labels, selected,
        "Con un limite di tempo sono esclusi i video di durata sconosciuta.") { i ->
        val range = values.getOrNull(i)
        apply(query.copy(minMinutes = range?.first, maxMinutes = range?.second, maxRemainingMinutes = null,
            unknownDuration = range == null))
    }
}

internal fun VideoMenu.choosePerson(query: VideoQuery, apply: (VideoQuery) -> Unit) {
    fun editPerson() {
        prompt("Cast e regia", "Nome della persona", query.person.orEmpty(), "Cerca") {
            apply(query.copy(person = it, personId = null))
        }
    }
    if (query.person == null && query.personId == null) editPerson()
    else choices("Cast e regia", listOf("Cambia persona", "Rimuovi persona")) { index ->
        if (index == 0) editPerson() else apply(query.copy(person = null, personId = null))
    }
}
