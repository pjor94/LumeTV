package it.lumetv.app.ui

import android.app.AlertDialog
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import it.lumetv.app.MobileActivity
import it.lumetv.app.data.LivePreferences
import it.lumetv.app.data.PersonalCatalogQuery
import it.lumetv.app.data.PersonalPlaylistRepository
import it.lumetv.app.ui.TvStyle.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay

private enum class GroupList(val label:String) {
    ALL("Elenco"), PINNED("Fissati"), RECENT("Recenti"), HIDDEN("Nascosti")
}

/** The reset action is separate from real names, including a provider's own "Tutti i gruppi". */
internal fun openLiveGroups(
    activity: ComponentActivity,
    scope: CoroutineScope,
    host: CatalogPanelHost,
    repository: PersonalPlaylistRepository,
    query: PersonalCatalogQuery,
    choose: (String) -> Unit
) {
    val source = query.source ?: return
    val live = LivePreferences(activity)
    val mobile = activity is MobileActivity
    val panel = CatalogPanelStyle.column(activity, mobile, "Scegli il gruppo") { host.back() }
    val controls = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    var mode = if(live.pinned(source).isEmpty())GroupList.ALL else GroupList.PINNED
    var initial: String? = null
    var revision = 0
    var pins = live.pinned(source)
    val selected = live.group(source)
    var dialog: AlertDialog? = null
    lateinit var search: EditText
    lateinit var picker: ContinuousPicker<Pair<String, Int>>
    val modes = mutableMapOf<GroupList, TextView>()
    var modeButton: TextView? = null
    lateinit var initialButton: TextView

    fun pick(name: String) {
        host.back()
        choose(name)
    }

    fun reload(typing:Boolean = false) {
        val text = search.text.toString().trim()
        if(typing && text.isNotEmpty() && mode==GroupList.PINNED)mode=GroupList.ALL
        val letter = initial
        val hidden = live.hidden(source).toSet()
        pins = live.pinned(source)
        val names = when (mode) {
            GroupList.ALL -> null
            GroupList.PINNED -> pins.toSet()
            GroupList.RECENT -> live.recentGroups(source).toSet()
            GroupList.HIDDEN -> hidden
        }
        val omit = if (mode == GroupList.HIDDEN) emptySet() else hidden
        modes.forEach { (value, button) -> TvStyle.setButtonSelected(button, mode == value) }
        modeButton?.text = "${mode.label} ▾"
        modeButton?.contentDescription = "Mostra gruppi · ${mode.label}"
        initialButton.text = letter ?: "A–Z"
        initialButton.contentDescription = letter?.let { "Iniziale $it. Cambia o rimuovi" } ?: "Filtra per iniziale"
        picker.bind(++revision) { offset ->
            if (typing && text.isNotEmpty() && offset == 0) delay(150)
            repository.liveGroups(query.copy(text=text,offset=offset,limit=50,editsKey=live.edits.export(source)), names, omit, letter)
        }
    }

    fun options(name: String) {
        val hidden = mode == GroupList.HIDDEN
        val position = pins.indexOf(name)
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (hidden) {
            items += "Mostra di nuovo" to { live.hide(source, name, false) }
        } else {
            if (position < 0) {
                items += "Fissa gruppo" to {
                    if (pins.size < 50) live.savePins(source, pins + name)
                    else Toast.makeText(activity,"Puoi fissare fino a 50 gruppi",Toast.LENGTH_SHORT).show()
                }
            } else {
                items += "Rimuovi dai fissati" to { live.savePins(source, pins - name) }
                fun move(to: Int) {
                    live.savePins(source, pins.toMutableList().apply { removeAt(position); add(to, name) })
                    mode = GroupList.PINNED
                }
                if (position > 0) items += "Sposta al primo posto" to {move(0)}
                if (position > 0) items += "Sposta su nei fissati" to { move(position - 1) }
                if (position < pins.lastIndex) items += "Sposta giù nei fissati" to { move(position + 1) }
            }
            items += "Nascondi gruppo" to {
                live.hide(source, name, true)
                if (name == selected) pick("")
            }
        }
        dialog = navigationAlert(activity).setTitle(name)
            .setItems(items.map { it.first }.toTypedArray()) { _, index ->
                items[index].second()
                if (host.currentView === panel) reload()
            }.setNegativeButton("Annulla", null).show()
    }

    fun control(label:String, weight:Float, action:()->Unit) =
        CatalogPanelStyle.button(activity, mobile, label, action).apply {
            minWidth = activity.dp(48)
            setPadding(activity.dp(5), 0, activity.dp(5), 0)
            controls.addView(this, LinearLayout.LayoutParams(0, activity.dp(48), weight))
        }

    fun showMode(value:GroupList) {
        mode = value
        initial = null
        reload()
    }
    val reset = control("Tutti i gruppi", 1.5f) { pick("") }
    if (!mobile && activity.resources.configuration.screenWidthDp >= 620) {
        GroupList.entries.forEach { value ->
            modes[value] = control(value.label, 1f) { showMode(value) }
        }
    } else {
        modeButton = control(mode.label, 1.2f) {
            val choices = GroupList.entries
            val labels = arrayOf("Tutti i gruppi visibili","Fissati","Recenti","Nascosti")
            dialog = navigationAlert(activity).setTitle("Mostra gruppi")
                .setSingleChoiceItems(labels,mode.ordinal) { d, index ->
                    d.dismiss()
                    showMode(choices[index])
                }.setNegativeButton("Annulla", null).show()
        }
    }
    initialButton = control("A–Z", .75f) {
        val choices = listOf("Tutte le iniziali", "#") + ('A'..'Z').map { it.toString() }
        dialog = navigationAlert(activity).setTitle("Iniziale del gruppo")
            .setSingleChoiceItems(choices.toTypedArray(), choices.indexOf(initial).coerceAtLeast(0)) { d, index ->
                d.dismiss()
                initial = choices[index].takeIf { index > 0 }
                reload()
            }.setNegativeButton("Annulla", null).show()
    }
    panel.addView(controls, LinearLayout.LayoutParams(-1,-2))
    search = CatalogPanelStyle.search(activity, "Cerca gruppo", fullWidthFocus = !mobile) { reload(typing = true) }
    panel.addView(search, LinearLayout.LayoutParams(-1,activity.dp(48)))
    val hint = if (mobile) "Tieni premuto per fissare, spostare o nascondere" else "Tieni premuto OK per fissare, spostare o nascondere un gruppo"
    panel.addView(TvStyle.text(activity,hint,12f,TvStyle.muted), LinearLayout.LayoutParams(-1,-2).apply {
        topMargin = activity.dp(7)
    })
    picker = ContinuousPicker(activity,scope,mobile,0L,{ (name,count) ->
        val marker = when {
            name == selected -> "✓  "
            name in pins -> "★  "
            else -> ""
        }
        "$marker$name  ·  ${activity.liveChannelCount(count)}"
    }) { (name,_) ->
        if (mode == GroupList.HIDDEN) options(name) else pick(name)
    }
    picker.description = { it.first }
    picker.onLongClick = { options(it.first) }
    search.setOnEditorActionListener { _, action, _ ->
        if (action != EditorInfo.IME_ACTION_SEARCH) false else {
            activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(search.windowToken,0)
            picker.list.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
            true
        }
    }
    panel.addView(picker.view, LinearLayout.LayoutParams(-1,0,1f))
    host.push(panel) { dialog?.dismiss(); picker.close() }
    if (!mobile) panel.post { if (host.currentView === panel) (modes[mode] ?: reset).requestFocus() }
    reload()
}
