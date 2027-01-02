package it.lumetv.app.ui

import it.lumetv.app.data.*
import it.lumetv.core.VodKind
import java.util.Calendar

internal val unifiedOrders = listOf(
    VideoOrder.PLAYLIST, VideoOrder.CUSTOM, VideoOrder.SAVED_AT, VideoOrder.TITLE, VideoOrder.TITLE_DESC,
    VideoOrder.YEAR_DESC, VideoOrder.YEAR_ASC, VideoOrder.ADDED, VideoOrder.LAST_WATCHED,
    VideoOrder.DURATION_ASC, VideoOrder.DURATION_DESC, VideoOrder.RATING, VideoOrder.POPULARITY
)

internal fun VideoOrder.unifiedLabel() = if (this == VideoOrder.PLAYLIST) "Predefinito" else label(VideoQuery())

internal val VideoQuery.hasUnifiedFilters: Boolean
    get() = withCriteria || !genre.isNullOrBlank() || group != null || kind != null


internal val VideoQuery.unifiedSummary: String
    get() = listOfNotNull(
        when (kind) { VodKind.MOVIE -> "Film"; VodKind.EPISODE -> "Serie"; VodKind.VIDEO -> "Video"; null -> null },
        group, genre, periodLabel(), copy(maxRemainingMinutes = null).durationLabel(),
        maxRemainingMinutes?.let { "Restano al massimo $it min" },
        person ?: "Persona selezionata".takeIf { personId != null },
        watchState?.label(), "Solo salvati".takeIf { savedOnly }, minRating?.let { "Voto da ${it.videoScore()}" },
        quality, language?.uppercase(), "Episodi salvati".takeIf { episodeFavoritesOnly },
        "Documentari".takeIf { documentaries }, "Titoli nascosti".takeIf { hiddenOnly }, "Versioni".takeIf { versionKey != null },
        "Saga".takeIf { collectionId != null }, "Titoli selezionati".takeIf { tmdbIds.isNotEmpty() },
        "Puntate".takeIf { series != null }, season?.let { "Stagione $it" }
    ).joinToString(" · ")

internal fun VideoQuery.withSavedOnly(enabled: Boolean): VideoQuery {
    val result = copy(savedOnly = enabled)
    return if (!result.usesFavorites && order in listOf(VideoOrder.CUSTOM, VideoOrder.SAVED_AT))
        result.copy(order = VideoOrder.PLAYLIST) else result
}

/** Preserve the route, source bounds, active search and order when clearing the editable filters. */
internal fun VideoQuery.clearUnifiedFilters(typeLocked: Boolean): VideoQuery = copy(
    group = null, groupAliases = emptyList(), genre = null, kind = kind.takeIf { typeLocked },
    yearFrom = null, yearTo = null, unknownYear = false, minMinutes = null, maxMinutes = null,
    maxRemainingMinutes = null, unknownDuration = false, quality = null, language = null, minRating = null,
    watchState = null, person = null, personId = null, collectionId = null, tmdbIds = emptyList(),
    versionKey = null, offset = 0
).withSavedOnly(false)

internal fun VideoMenu.unifiedOrder(query: VideoQuery, apply: (VideoQuery) -> Unit) {
    val options = unifiedOrders.filter {
        when (it) {
            VideoOrder.CUSTOM, VideoOrder.SAVED_AT -> query.usesFavorites
            VideoOrder.LAST_WATCHED -> query.text.isNotBlank() || query.shelf !in listOf(VideoShelf.CONTINUE, VideoShelf.NEXT)
            else -> true
        }
    }
    val default = when {
        query.text.isNotBlank() -> "Pertinenza"
        query.shelf == VideoShelf.CONTINUE || query.shelf == VideoShelf.NEXT -> "Ultima visione"
        query.shelf == VideoShelf.ADDED -> "Aggiunti di recente"
        else -> null
    }
    val labels = options.map { order ->
        if (order == VideoOrder.PLAYLIST && default != null) "Predefinito · $default" else order.unifiedLabel()
    }
    choices("Ordina i video", labels, options.indexOf(query.order),
        "L’anno indica l’uscita. Aggiunti segue l’ingresso nella lista. I dati mancanti vanno in fondo.") {
        apply(query.copy(order = options[it], offset = 0))
    }
}

/** Work from calendar decades, so changing the year never scans the catalogue or fetches details. */
internal fun VideoMenu.unifiedPeriod(query: VideoQuery, available: ((Boolean) -> Unit)? = null,
                                     apply: (VideoQuery) -> Unit) {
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
        query.yearFrom == 2020 && query.yearTo == null -> 5
        query.yearFrom == null && query.yearTo == 1989 -> 6
        query.yearFrom != null && query.yearFrom % 10 == 0 && query.yearTo == query.yearFrom + 9 -> 3
        else -> 2
    }
    val options = listOf("Tutti gli anni", "Anno preciso", "Intervallo di anni", "Decennio", "Senza anno",
        "Dal 2020", "Prima del 1990", "2010–2019", "2000–2009", "Anni ’90") +
        if (available == null) emptyList() else listOf("Anni disponibili", "Intervallo tra gli anni disponibili")
    choices("Anno di uscita", options, selected) { index ->
        when (index) {
            0 -> period(null, null)
            1 -> year("Anno", query.yearFrom) { period(it, it) }
            2 -> year("Dal", query.yearFrom) { from ->
                year("Fino al", query.yearTo?.takeIf { it >= from }, from) { period(from, it) }
            }
            3 -> decade(query.yearFrom) { period(it, it + 9) }
            4 -> period(null, null, unknown = true)
            5 -> period(2020, null)
            6 -> period(null, 1989)
            7 -> period(2010, 2019)
            8 -> period(2000, 2009)
            9 -> period(1990, 1999)
            10, 11 -> available?.invoke(index == 11)
        }
    }
}

internal fun VideoMenu.availableYears(query: VideoQuery, values: List<VideoYearCount>, interval: Boolean,
                                      apply: (VideoQuery) -> Unit) {
    val valid = values.filter { it.year != null }
    if (valid.isEmpty()) return toast("Nessun anno disponibile per questi filtri")
    fun choose(title: String, candidates: List<VideoYearCount>, current: Int?, picked: (Int) -> Unit) {
        fun years(rows: List<VideoYearCount>) {
            val labels = rows.map { if (it.count < 0) it.year.toString() else "${it.year} · ${videoCount(it.count)}" }
            choices(title, labels, rows.indexOfFirst { it.year == current }) { picked(requireNotNull(rows[it].year)) }
        }
        if (candidates.size <= 18) years(candidates) else {
            val decades = candidates.groupBy { requireNotNull(it.year) / 10 * 10 }.toSortedMap(reverseOrder())
            choices("Scegli il decennio", decades.keys.map { "$it–${it + 9}" },
                decades.keys.indexOfFirst { current != null && current in it..it + 9 }) { years(decades.values.elementAt(it)) }
        }
    }
    choose(if (interval) "Dal" else "Anno", valid, query.yearFrom) { from ->
        fun finish(to: Int) = apply(query.copy(yearFrom = from, yearTo = to, unknownYear = false))
        if (!interval) finish(from)
        else choose("Fino al", valid.filter { requireNotNull(it.year) >= from }, query.yearTo, ::finish)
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

internal fun VideoMenu.chooseDuration(query: VideoQuery, apply: (VideoQuery) -> Unit) {
    val values = listOf(null to null, null to 30, null to 60, null to 90, null to 120, 91 to 120, 121 to null)
    val labels = listOf("Qualsiasi durata", "Entro 30 minuti", "Entro 60 minuti", "Entro 90 minuti",
        "Entro 2 ore", "Da 91 a 120 minuti", "Da 121 minuti", "Senza durata")
    val selected = if (query.unknownDuration) labels.lastIndex else values.indexOf(query.minMinutes to query.maxMinutes)
    choices("Durata", labels, selected,
        "Con un limite di tempo sono esclusi i video di durata sconosciuta.") { i ->
        val range = values.getOrNull(i)
        apply(query.copy(minMinutes = range?.first, maxMinutes = range?.second,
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
