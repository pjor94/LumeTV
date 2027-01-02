package it.lumetv.app.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.InsetDrawable
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import it.lumetv.app.data.*
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.app.ui.mobile.MobileStyle
import it.lumetv.core.VodKind
import kotlinx.coroutines.*

/** Small native menus. Phone sheets and TV menus share the same actions and back semantics. */
internal class VideoMenu(private val activity:ComponentActivity,private val mobile:Boolean,private val scope:CoroutineScope) {
    private val dialogs=mutableSetOf<ComponentDialog>()
    fun close(){dialogs.toList().forEach {it.dismiss()}}
    private inner class Sheet(title:String) {
        val dialog=ComponentDialog(activity,android.R.style.Theme_Material_Dialog_NoActionBar)
        val column=CatalogPanelStyle.column(activity,mobile,title){dialog.dismiss()}
        val items=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL}
        val scroll=ScrollView(activity).apply { isFillViewport=true;addView(items) }
        var job:Job?=null
        private var pending: Sheet? = null
        init {
            column.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
            dialog.setContentView(column)
            dialog.setOnDismissListener {job?.cancel();pending?.dialog?.dismiss();dialogs.remove(dialog)}
        }
        fun <T> load(block: suspend () -> T, done: (T) -> Unit) {
            val loading = Sheet("Cerco nel catalogo")
            pending = loading
            loading.note("Calcolo le opzioni per i filtri selezionati…")
            loading.show(height = 190)
            loading.job = scope.launch {
                try {
                    val data = block()
                    ensureActive()
                    if (dialog.isShowing && loading.dialog.isShowing) {
                        loading.dialog.dismiss()
                        done(data)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (dialog.isShowing && loading.dialog.isShowing) toast("Opzioni non disponibili. Riprova.")
                } finally {
                    loading.dialog.dismiss()
                    if (pending === loading) pending = null
                }
            }
        }
        fun show(focus:View?=null,height:Int=560) {
            if(activity.isDestroyed || activity.isFinishing || !scope.isActive)return
            dialogs+=dialog
            dialog.withTvNavigation(activity).show()
            dialog.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                val config=activity.resources.configuration
                setLayout(activity.dp((config.screenWidthDp-(if(mobile)0 else 56)).coerceIn(200,560)),
                    activity.dp((config.screenHeightDp-(if(mobile)64 else 40)).coerceIn(168,height)))
                if(mobile)setGravity(Gravity.BOTTOM)
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            if(focus!=null)focus.post {if(focus.isShown && !mobile)focus.requestFocus()}
        }
        fun row(label:String,info:String="",action:()->Unit):OptionsRowView =
            OptionsRowView(activity,mobile,label,info,action).also {items.addView(it,LinearLayout.LayoutParams(-1,-2))}
        fun note(text:String)=TvStyle.text(activity,text,14f,TvStyle.muted).apply {
            setPadding(activity.dp(8),activity.dp(8),activity.dp(8),activity.dp(12))
            items.addView(this)
        }
    }

    /** Long year lists are partitioned by decade. No keyboard is opened for a finite set. */
    fun choices(title:String,options:List<String>,selected:Int=-1,description:String="",
                selectedLabel:String="Selezionato",pick:(Int)->Unit) {
        val sheet=Sheet(title)
        if(description.isNotBlank())sheet.note(description)
        var focus:View?=null
        options.forEachIndexed {index,label->
            val row=sheet.row(label,if(index==selected)selectedLabel else "") {
                sheet.dialog.dismiss();pick(index)
            }
            row.minimumHeight=activity.dp(if(mobile)54 else 48)
            if(index==selected || index==0)focus=row
        }
        sheet.show(focus, (120+options.size*64+(if(description.isBlank())0 else 70)).coerceIn(220,560))
    }

    private fun Sheet.choice(key: String, label: String, parentView: LinearLayout = items): CheckBox = CheckBox(activity).apply {
        fun colors(checked: Int, normal: Int) = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(if (mobile) TvStyle.white else TvStyle.background, checked, normal)
        )
        id = View.generateViewId()
        tag = "video_service_$key"
        text = label
        textSize = if (mobile) 16f else 17f
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        isSaveEnabled = false
        isFocusable = true
        minimumHeight = activity.dp(if (mobile) 52 else 48)
        buttonDrawable = InsetDrawable(buttonDrawable, activity.dp(10), 0, 0, 0)
        buttonTintList = colors(TvStyle.accent, TvStyle.muted)
        setTextColor(colors(TvStyle.white, TvStyle.muted))
        background = if (mobile) MobileStyle.ripple(activity) else TvStyle.focusBackground(activity)
        setPadding(activity.dp(12), activity.dp(8), activity.dp(10), activity.dp(8))
        parentView.addView(this, LinearLayout.LayoutParams(-1, -2))
    }

    private fun action(label: String, primary: Boolean, run: () -> Unit) =
        (if (mobile) MobileStyle.button(activity, label, primary, run)
         else TvVideoStyle.action(activity, label, quiet = !primary, choose = run)).apply {
            id = View.generateViewId()
            minimumHeight = activity.dp(48)
        }

    /** This nested selection is a draft. Returning from either sheet never writes preferences. */
    private fun pickLists(names: Map<String, String>, selected: Set<String>?, choose: (Set<String>) -> Unit) {
        val sheet = Sheet("Scegli liste")
        val draft = (selected ?: names.keys).toMutableSet()
        val duplicates = names.values.groupingBy { it.lowercase() }.eachCount()
        val positions = mutableMapOf<String, Int>()
        val labels = names.mapValuesTo(linkedMapOf()) { (_, name) ->
            val key = name.lowercase()
            if (duplicates[key] == 1) name else {
                val n = 1 + (positions[key] ?: 0)
                positions[key] = n
                "$name · $n"
            }
        }
        draft.filterNot { it in labels }.forEachIndexed { index, id ->
            labels[id] = "Lista non disponibile · ${index + 1}"
        }
        val confirm = action("Usa selezione", true) { sheet.dialog.dismiss(); choose(draft.toSet()) }
        confirm.tag = "video_lists_apply"
        sheet.column.addView(confirm, LinearLayout.LayoutParams(-1, -2))
        val summary = sheet.note("")
        val all = sheet.choice("lists_all", "Seleziona le liste attuali")
        val rows = mutableMapOf<String, CheckBox>()
        fun update() {
            val available = draft.count { it in names }
            val missing = draft.size - available
            summary.text = "$available di ${names.size} selezionate" +
                if (missing > 0) " · $missing non disponibili" else ""
            all.isChecked = available > 0 && available == names.size
            rows.forEach { (id, box) -> box.isChecked = id in draft }
        }
        all.isEnabled = names.isNotEmpty()
        all.setOnClickListener {
            if (all.isChecked) draft.addAll(names.keys) else draft.removeAll(names.keys)
            update()
        }
        val pageSize = 50
        lateinit var search: EditText
        val pages = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        fun render(page: Int = 0, restoreFocus: Boolean = false) {
            pages.removeAllViews()
            rows.clear()
            val query = search.text.toString().trim()
            val matches = labels.entries.filter { it.value.contains(query, ignoreCase = true) }
            val start = page * pageSize
            val end = minOf(start + pageSize, matches.size)
            fun nextPage(title: String, page: Int) {
                pages.addView(CatalogPanelStyle.button(activity, mobile, title) { render(page, true) },
                    LinearLayout.LayoutParams(-1, -2))
            }
            if (page > 0) nextPage("Pagina precedente", page - 1)
            if (matches.isEmpty()) pages.addView(TvStyle.text(activity, "Nessuna lista trovata", 15f, TvStyle.muted))
            for ((id, name) in matches.subList(start, end)) {
                val box = sheet.choice(VideoRules.personalKey(id), name, pages)
                rows[id] = box
                box.setOnClickListener {
                    if (box.isChecked) draft.add(id) else draft.remove(id)
                    update()
                }
            }
            if (end < matches.size) nextPage("Altre liste · $end di ${matches.size}", page + 1)
            update()
            if (restoreFocus) {
                sheet.scroll.scrollTo(0, 0)
                if (!mobile) rows.values.firstOrNull()?.requestFocus()
            }
        }
        search = CatalogPanelStyle.search(activity, "Cerca una lista", !mobile) { render() }.apply {
            tag = "video_lists_search"
            setOnEditorActionListener { _, action, _ ->
                if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
                activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                    ?.hideSoftInputFromWindow(windowToken, 0)
                if (!mobile) rows.values.firstOrNull()?.requestFocus()
                true
            }
        }
        sheet.items.addView(search, LinearLayout.LayoutParams(-1, activity.dp(48)))
        sheet.items.addView(pages, LinearLayout.LayoutParams(-1, -2))
        render()
        sheet.show(if (all.isEnabled) all else rows.values.firstOrNull())
    }

    fun services(options: Map<String, String>, selected: Set<String>?, manage: () -> Unit,
                 apply: (Set<String>?) -> Unit) = services(options, selected, emptyMap(), manage, apply)

    /** Null follows new services. A checked parent follows new lists. Named children stay fixed. */
    fun services(
        options: Map<String, String>,
        selected: Set<String>?,
        lists: Map<String, String>,
        manage: () -> Unit,
        apply: (Set<String>?) -> Unit
    ) {
        val sheet = Sheet("Seleziona servizi")
        val draft = (selected ?: options.keys).toMutableSet()
        var dynamic = selected == null
        val all = sheet.choice("all", "Tutte le fonti disponibili").apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isEnabled = options.isNotEmpty()
        }
        sheet.items.addView(View(activity).apply { setBackgroundColor(TvStyle.raised) },
            LinearLayout.LayoutParams(-1, activity.dp(1)))
        val unavailable = draft.filterNot { it in options || it.startsWith(VideoRules.PERSONAL + ":") }
        val rows = options.mapValuesTo(linkedMapOf()) { (key, label) -> sheet.choice(key, label) }
        for (key in unavailable) {
            val label = if (key == VideoRules.PERSONAL) "Le mie liste"
                else OnlineSource.entries.firstOrNull { it.name == key }?.label ?: "Servizio"
            rows[key] = sheet.choice(key, "$label · non disponibile")
        }
        val named = lists.keys.mapTo(hashSetOf(), VideoRules::personalKey)
        val confirm = action("Mostra risultati", true) {
            if (draft.any { it in options || it in named }) {
                sheet.dialog.dismiss()
                apply(if (dynamic) null else draft.toSet())
            }
        }
        confirm.tag = "video_services_apply"
        val settings = action("Gestisci servizi e accessi", false) {
            sheet.dialog.dismiss()
            manage()
        }
        settings.tag = "video_services_manage"
        sheet.column.addView(confirm, LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(6) })
        lateinit var update: () -> Unit
        fun clearPersonal() {
            draft.removeAll { it == VideoRules.PERSONAL || it.startsWith(VideoRules.PERSONAL + ":") }
        }
        val children = if (lists.isEmpty() && VideoRules.personalSources(draft).isNullOrEmpty()) null
            else sheet.row("Scegli liste") {
                pickLists(lists, VideoRules.personalSources(draft)) { ids ->
                    dynamic = false
                    clearPersonal()
                    ids.mapTo(draft, VideoRules::personalKey)
                    update()
                }
            }.apply { tag = "video_service_lists" }
        if (options.isEmpty()) sheet.note("Attiva un servizio o importa una lista per vedere i video.")
        val compact = mobile && activity.resources.configuration.screenHeightDp < 320
        (if (compact) sheet.items else sheet.column).addView(settings, LinearLayout.LayoutParams(-1, -2))
        update = {
            all.isChecked = dynamic && options.isNotEmpty()
            rows.forEach { (key, row) -> row.isChecked = key in draft }
            if (children != null) {
                val ids = VideoRules.personalSources(draft)
                val missing = ids.orEmpty().count { it !in lists }
                val state = when {
                    ids == null -> "Tutte, anche quelle future"
                    ids.isEmpty() -> "Nessuna lista selezionata"
                    else -> "${ids.size - missing} di ${lists.size} selezionate" +
                        if (missing > 0) " · $missing non disponibili" else ""
                }
                children.bind("Scegli liste", state)
                rows[VideoRules.PERSONAL]?.let { box ->
                    box.text = if (ids.isNullOrEmpty()) "Le mie liste" else "Le mie liste · selezione manuale"
                    box.contentDescription = "Le mie liste, $state"
                }
            }
            confirm.isEnabled = draft.any { it in options || it in named }
            confirm.alpha = if (confirm.isEnabled) 1f else 0.45f
            if (!mobile) {
                val controls = listOf(all) + rows.values + listOfNotNull(children, confirm.takeIf { it.isEnabled }, settings)
                controls.zipWithNext { upper, lower ->
                    upper.nextFocusDownId = lower.id
                    lower.nextFocusUpId = upper.id
                }
            }
        }
        all.setOnClickListener {
            dynamic = all.isChecked
            draft.clear()
            if (dynamic) draft.addAll(options.keys)
            update()
        }
        rows.forEach { (key, row) ->
            row.setOnClickListener {
                dynamic = false
                if (key == VideoRules.PERSONAL) clearPersonal()
                if (row.isChecked) draft.add(key) else draft.remove(key)
                update()
            }
        }
        update()
        sheet.show(if (rows.isEmpty()) settings else all, 202 + (rows.size + 1) * 52 + if (children != null) 72 else 0)
    }

    fun prompt(title:String,hint:String,initial:String="",confirm:String="Salva",onSave:(String)->Unit) {
        val sheet=Sheet(title)
        val field=CatalogPanelStyle.search(activity,hint,fullWidthFocus=!mobile){}.apply {
            filters=arrayOf(InputFilter.LengthFilter(60));setText(initial)
            imeOptions=android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            setSelection(length())
        }
        sheet.items.addView(field,LinearLayout.LayoutParams(-1,activity.dp(52)))
        fun save() {
            val text=field.text.toString().trim()
            if(text.isBlank()){field.error=hint;return}
            sheet.dialog.dismiss();onSave(text)
        }
        field.setOnEditorActionListener {_,a,_->if(a==android.view.inputmethod.EditorInfo.IME_ACTION_DONE){save();true}else false}
        sheet.row(confirm){save()}
        sheet.show(field,260)
        if(mobile)field.requestFocus()
    }

    private fun Sheet.filterButton(confirm: () -> Unit): TextView {
        val button = if (mobile) MobileStyle.button(activity, "Mostra risultati", true) {}
            else TvVideoStyle.action(activity, "Mostra risultati", it.lumetv.app.R.drawable.ic_mobile_search) {}
        button.tag = "video_filters_apply"
        button.setOnClickListener { dialog.dismiss(); confirm() }
        column.addView(button, LinearLayout.LayoutParams(-1, activity.dp(48)))
        return button
    }

    fun unifiedFilters(query: VideoQuery, genres: List<String>, apply: (VideoQuery) -> Unit) =
        unifiedFilters(query, { genres }, apply)

    fun unifiedFilters(query: VideoQuery, genres: suspend () -> List<String>, apply: (VideoQuery) -> Unit) =
        showFilters(query, genres, null, false, apply)

    fun unifiedFilters(query: VideoQuery, genres: suspend () -> List<String>,
                       repository: PersonalPlaylistRepository, services: Set<OnlineSource>, catalog: OnlineCatalog,
                       typeLocked: Boolean = false, apply: (VideoQuery) -> Unit) =
        showFilters(query, genres, UnifiedVideoFacets(activity, repository, services, catalog), typeLocked, apply)

    private fun showFilters(query: VideoQuery, genres: suspend () -> List<String>, facets: UnifiedVideoFacets?,
                            typeLocked: Boolean, apply: (VideoQuery) -> Unit) {
        val sheet = Sheet("Filtri video")
        var draft = query.copy(offset = 0, details = false)
        val fixedType = typeLocked || query.shelf == VideoShelf.ARRIVALS || query.episodeFavoritesOnly ||
            query.series != null
        val rows = mutableListOf<Pair<OptionsRowView, () -> String>>()
        val confirm = sheet.filterButton { apply(draft) }
        val countNote = sheet.note("").apply { visibility = View.GONE }
        fun update(next: VideoQuery) {
            draft = next
            rows.forEach { (row, label) -> row.bind(row.label, label()) }
            if (facets == null) return
            sheet.job?.cancel()
            confirm.text = "Mostra risultati"
            countNote.visibility = View.GONE
            sheet.job = scope.launch {
                delay(180)
                val count = try {
                    facets.count(next)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                ensureActive()
                if (!sheet.dialog.isShowing) return@launch
                if (count != null) confirm.text = "Mostra " + videoCount(count)
                else {
                    countNote.text = "Il totale dei titoli distinti non è disponibile per questa selezione."
                    countNote.visibility = View.VISIBLE
                }
            }
        }
        fun field(title: String, label: () -> String, action: () -> Unit) {
            rows += sheet.row(title, label(), action) to label
        }
        field("Anno di uscita", { draft.periodLabel() ?: "Tutti gli anni" }) {
            val available: ((Boolean) -> Unit)? = if (facets == null) null else { interval ->
                sheet.load({ facets.years(draft) }) { years -> availableYears(draft, years, interval, ::update) }
            }
            unifiedPeriod(draft, available, ::update)
        }
        if (!fixedType) {
            val types = listOf(null, VodKind.MOVIE, VodKind.EPISODE)
            val labels = listOf("Tutti i video", "Film", "Serie")
            field("Tipo di video", { labels.getOrNull(types.indexOf(draft.kind)) ?: "Altro" }) {
                choices("Tipo di video", labels, types.indexOf(draft.kind)) { update(draft.copy(kind = types[it])) }
            }
        }
        field("Durata", { draft.copy(maxRemainingMinutes = null).durationLabel() ?: "Qualsiasi durata" }) {
            chooseDuration(draft, ::update)
        }
        if (draft.shelf == VideoShelf.CONTINUE || draft.maxRemainingMinutes != null) {
            field("Tempo residuo", { draft.maxRemainingMinutes?.let { "Entro $it minuti" } ?: "Qualsiasi durata" }) {
                val values = listOf(null, 10, 15, 20, 30, 45, 60, 90, 120)
                choices("Tempo residuo", values.map { it?.let { "Entro $it minuti" } ?: "Qualsiasi durata" },
                    values.indexOf(draft.maxRemainingMinutes)) { update(draft.copy(maxRemainingMinutes = values[it])) }
            }
        }
        field("Genere", { draft.genre ?: "Tutti i generi" }) {
            sheet.load(genres) { unifiedGenre(draft, it, ::update) }
        }
        field("Cast e regia", { draft.person ?: if (draft.personId != null) "Persona selezionata" else "Tutte le persone" }) {
            choosePerson(draft, ::update)
        }
        if (draft.shelf != VideoShelf.CONTINUE) {
            field("Visione", { draft.watchState?.label() ?: "Tutti" }) {
                val values = listOf(null) + VideoWatchState.entries
                choices("Visione", values.map { it?.label() ?: "Tutti" }, values.indexOf(draft.watchState),
                    "Lo stato è disponibile solo per le fonti che registrano la visione.") {
                    update(draft.copy(watchState = values[it]))
                }
            }
        }
        if (draft.shelf != VideoShelf.SAVED && !draft.episodeFavoritesOnly) {
            field("Preferiti", { if (draft.savedOnly) "Solo salvati" else "Anche non salvati" }) {
                update(draft.withSavedOnly(!draft.savedOnly))
            }
        }
        field("Valutazione minima", { draft.minRating?.let { "★ ${it.videoScore()} / 10" } ?: "Qualsiasi voto" }) {
            val values = listOf(null, 5.0, 6.0, 7.0, 7.5, 8.0, 8.5, 9.0)
            choices("Valutazione", values.map { it?.let { "Almeno ${it.videoScore()} / 10" } ?: "Qualsiasi voto" },
                values.indexOf(draft.minRating), "Una soglia esclude i titoli senza voto disponibile.") {
                update(draft.copy(minRating = values[it]))
            }
        }
        if (facets != null) {
            fun attribute(language: Boolean) {
                val label = if (language) "Lingua" else "Qualità"
                sheet.load({ facets.versions(draft, language) }) { values ->
                    val current = if (language) draft.language else draft.quality
                    val options = listOf(null) + (values + listOfNotNull(current)).distinct()
                    choices(label, options.map { it?.uppercase() ?: "Tutte" }, options.indexOf(current),
                        if (values.isEmpty()) "Dato non disponibile per i titoli selezionati."
                        else "Dati dichiarati dalle fonti per le singole versioni.") {
                        val value = options[it]
                        update(if (language) draft.copy(language = value) else draft.copy(quality = value))
                    }
                }
            }
            field("Qualità", { draft.quality ?: "Tutte" }) { attribute(false) }
            field("Lingua", { draft.language?.uppercase() ?: "Tutte" }) { attribute(true) }
        }
        sheet.row("Azzera filtri") { update(draft.clearUnifiedFilters(fixedType)) }
        sheet.note("Alcuni titoli non indicano l’anno, la durata, il genere o il cast.")
        sheet.show(rows.first().first)
        update(draft)
    }

    fun toast(text:String){Toast.makeText(activity,text,Toast.LENGTH_SHORT).show()}
}
