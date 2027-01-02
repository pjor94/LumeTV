package it.lumetv.app.ui

import androidx.activity.ComponentActivity
import it.lumetv.app.data.*
import it.lumetv.core.VodKind

/** Rule management uses the same query as the visible catalogue, never a page of posters. */
internal class UnifiedVideoCollections(
    activity: ComponentActivity,
    private val menu: VideoMenu,
    private val current: () -> VideoQuery,
    private val open: (VideoQuery, String, Boolean) -> Unit,
    private val rows: () -> List<Pair<String, String>>,
    private val changed: () -> Unit,
    private val genres: () -> Unit,
    private val personal: () -> Boolean,
    private val active: () -> Boolean
) {
    private val profiles = VideoProfiles.get(activity)
    private val prefs get() = profiles.prefs

    fun show() {
        val visit = profiles.selection
        val rules = VideoRules.collections(prefs)
        val q = current()
        val base = VideoQuery(sources = q.sources, details = false)
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        fun entry(name: String, run: () -> Unit) { actions += name to run }
        fun collection(label: String, query: VideoQuery) = entry(label) { open(query, label, true) }
        if (!q.hiddenOnly && (!q.isHome || q.documentaries || q.services != null)) {
            entry("Salva raccolta") { save(q, rules) }
        }
        for (rule in rules) collection(rule.name, rule.query)
        if (rules.isNotEmpty()) entry("Gestisci raccolte") { manage(rules) }
        entry("Personalizza la home", ::customize)
        if (personal()) {
            entry("Generi delle liste", genres)
            collection("Stasera · Commedie entro 90 min", base.copy(kind = VodKind.MOVIE, genre = "Commedia",
                yearFrom = 2020, maxMinutes = 90, watchState = VideoWatchState.UNWATCHED, order = VideoOrder.YEAR_DESC))
            collection("Finisci in 30 minuti", base.copy(shelf = VideoShelf.CONTINUE,
                collapseSeries = false, maxRemainingMinutes = 30))
            collection("Episodi salvati", base.copy(shelf = VideoShelf.SAVED, kind = VodKind.EPISODE,
                collapseSeries = false, episodeFavoritesOnly = true))
            collection("Cronologia di visione", base.copy(watchState = VideoWatchState.WATCHED,
                order = VideoOrder.LAST_WATCHED, collapseSeries = false))
            collection("Nuovi arrivi", base.copy(kind = VodKind.MOVIE, shelf = VideoShelf.ARRIVALS))
        }
        if (prefs.getStringSet("vod14.hiddenTitles", null).orEmpty().isNotEmpty()) {
            collection("Titoli nascosti", VideoQuery(includeHidden = true, hiddenOnly = true, details = false))
        }
        menu.choices("Raccolte", actions.map { it.first }) {
            if (visit == profiles.selection && active()) actions[it].second()
        }
    }

    private fun save(query: VideoQuery, rules: List<VideoRule>) {
        menu.prompt("Salva raccolta", "Nome della raccolta") { input ->
            val name = input.trim().take(60)
            fun store() {
                if (!active()) return
                if (rules.size >= 24 && rules.none { it.name == name }) {
                    menu.toast("Hai già 24 raccolte. Rimuovine una prima di continuare.")
                    return
                }
                val next = VideoRule(name, query.copy(offset = 0, limit = 50, details = false))
                VideoRules.save(prefs, listOf(next) + rules)
                changed()
                menu.toast("Raccolta salvata · $name")
            }
            if (rules.any { it.name == name })
                menu.choices(name, listOf("Sostituisci raccolta", "Annulla")) { if (it == 0) store() }
            else store()
        }
    }

    private fun manage(rules: List<VideoRule>) {
        menu.choices("Gestisci raccolte", rules.map { it.name }) { index ->
            val rule = rules[index]
            fun change(name: String?) {
                if (!active()) return
                if (name != null && rules.any { it.name == name }) {
                    menu.toast("Nome già in uso")
                    return
                }
                val updated = rules.toMutableList()
                if (name == null) updated.removeAt(index) else updated[index] = rule.copy(name = name)
                val old = "rule:" + rule.name
                fun replace(key: String) = if (key == old) name?.let { "rule:$it" } else key
                VideoRules.setLayout(prefs, VideoRules.layout(prefs).mapNotNull(::replace),
                    VideoRules.hidden(prefs).mapNotNullTo(mutableSetOf(), ::replace))
                VideoRules.save(prefs, updated)
                changed()
            }
            menu.choices(rule.name, listOf("Rinomina", "Elimina raccolta", "Annulla")) { action ->
                if (action == 0) menu.prompt("Rinomina", "Nome della raccolta", rule.name) { change(it.trim().take(60)) }
                if (action == 1) menu.choices("Eliminare la raccolta?", listOf("Elimina", "Annulla")) {
                    if (it == 0) change(null)
                }
            }
        }
    }

    private fun customize() {
        val hidden = VideoRules.hidden(prefs)
        val original = VideoRules.layout(prefs)
        val sorted = rows().sortedBy { original.indexOf(it.first).takeIf { i -> i >= 0 } ?: Int.MAX_VALUE }
        val labels = sorted.map { (id, label) -> if (id in hidden) "$label · nascosta" else label }
        menu.choices("Personalizza home", labels + "Ripristina ordine e visibilità") { index ->
            if (!active()) return@choices
            if (index == sorted.size) {
                VideoRules.setLayout(prefs, emptyList(), emptySet())
                changed()
            } else {
                val (id, label) = sorted[index]
                val choices = listOf("Sposta in cima", "Sposta su", "Sposta giù", if (id in hidden) "Mostra" else "Nascondi")
                menu.choices(label, choices) action@{ action ->
                    if (!active()) return@action
                    val keys = sorted.map { it.first }.toMutableList()
                    var removed = hidden
                    if (action == 3) {
                        removed = if (id in hidden) hidden - id else hidden + id
                        if (keys.filter { it in setOf("all", "movies", "series") }.all { it in removed }) {
                            menu.toast("Mantieni almeno una riga tra Film, Serie e Dalle tue liste")
                            return@action
                        }
                    } else {
                        keys.removeAt(index)
                        keys.add(when (action) { 0 -> 0; 1 -> maxOf(index - 1, 0); else -> minOf(index + 1, keys.size) }, id)
                    }
                    // A temporarily missing list must retain its row position.
                    val visible = keys.iterator()
                    val merged = original.map { if (it in keys && visible.hasNext()) visible.next() else it }
                    VideoRules.setLayout(prefs, merged + visible.asSequence().toList(), removed)
                    changed()
                }
            }
        }
    }
}
