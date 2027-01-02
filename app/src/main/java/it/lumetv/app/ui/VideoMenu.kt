package it.lumetv.app.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.InsetDrawable
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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

    /** A null filter follows newly enabled services. An explicit selection stays with those services. */
    fun services(
        options: Map<String, String>,
        selected: Set<String>?,
        manage: () -> Unit,
        apply: (Set<String>?) -> Unit
    ) {
        val sheet = Sheet("Seleziona servizi")
        val draft = options.keys.filterTo(linkedSetOf()) { selected == null || it in selected }
        var dynamic = selected == null
        val rowHeight = if (mobile) 52 else 48
        fun colors(checked: Int, normal: Int) = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(if (mobile) TvStyle.white else TvStyle.background, checked, normal)
        )
        fun choice(key: String, label: String) = CheckBox(activity).apply {
            id = View.generateViewId()
            tag = "video_service_$key"
            text = label
            textSize = if (mobile) 16f else 17f
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            isSaveEnabled = false
            isFocusable = true
            minimumHeight = activity.dp(rowHeight)
            buttonDrawable = InsetDrawable(buttonDrawable, activity.dp(10), 0, 0, 0)
            buttonTintList = colors(TvStyle.accent, TvStyle.muted)
            setTextColor(colors(TvStyle.white, TvStyle.muted))
            background = if (mobile) MobileStyle.ripple(activity) else TvStyle.focusBackground(activity)
            setPadding(activity.dp(12), activity.dp(8), activity.dp(10), activity.dp(8))
            sheet.items.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
        val all = choice("all", "Tutti i servizi").apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isEnabled = options.isNotEmpty()
        }
        sheet.items.addView(View(activity).apply { setBackgroundColor(TvStyle.raised) },
            LinearLayout.LayoutParams(-1, activity.dp(1)))
        val rows = options.mapValues { (key, label) -> choice(key, label) }
        if (rows.isEmpty()) sheet.note("Attiva un servizio per vedere i suoi titoli.")

        fun action(label: String, primary: Boolean, run: () -> Unit) =
            (if (mobile) MobileStyle.button(activity, label, primary, run)
             else TvVideoStyle.action(activity, label, quiet = !primary, choose = run)).apply {
                id = View.generateViewId()
                minimumHeight = activity.dp(48)
            }
        val confirm = action("Mostra risultati", true) {
            if (draft.isNotEmpty()) {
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
        // Keep confirmation within reach even when the last services require scrolling.
        sheet.column.addView(confirm, LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(6) })
        val compact = mobile && activity.resources.configuration.screenHeightDp < 320
        (if (compact) sheet.items else sheet.column).addView(settings, LinearLayout.LayoutParams(-1, -2))

        fun update() {
            all.isChecked = draft.isNotEmpty() && draft.size == rows.size
            rows.forEach { (key, row) -> row.isChecked = key in draft }
            confirm.isEnabled = draft.isNotEmpty()
            confirm.alpha = if (confirm.isEnabled) 1f else 0.45f
            if (!mobile) {
                val controls = listOf(all) + rows.values + listOfNotNull(confirm.takeIf { it.isEnabled }, settings)
                controls.zipWithNext { upper, lower ->
                    upper.nextFocusDownId = lower.id
                    lower.nextFocusUpId = upper.id
                }
            }
        }
        all.setOnClickListener {
            dynamic = all.isChecked
            draft.clear()
            if (dynamic) draft.addAll(rows.keys)
            update()
        }
        rows.forEach { (key, row) ->
            row.setOnClickListener {
                dynamic = false
                if (row.isChecked) draft.add(key) else draft.remove(key)
                update()
            }
        }
        update()
        sheet.show(if (rows.isEmpty()) settings else all, 202 + (rows.size + 1) * rowHeight)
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

    fun order(query:VideoQuery,apply:(VideoQuery)->Unit) {
        val options=buildList {
            add(VideoOrder.PLAYLIST)
            if(query.usesFavorites) {
                add(VideoOrder.CUSTOM)
                add(VideoOrder.SAVED_AT)
            }
            add(VideoOrder.YEAR_DESC);add(VideoOrder.YEAR_ASC)
            add(VideoOrder.TITLE);add(VideoOrder.TITLE_DESC)
            add(VideoOrder.ADDED)
            if(query.text.isNotBlank() || query.shelf !in listOf(VideoShelf.CONTINUE,VideoShelf.NEXT))
                add(VideoOrder.LAST_WATCHED)
            add(VideoOrder.DURATION_ASC);add(VideoOrder.DURATION_DESC)
            add(VideoOrder.RATING);add(VideoOrder.POPULARITY)
        }
        choices("Ordina i video",options.map {it.label(query)},options.indexOf(query.order),
            "L’anno indica l’uscita. «Aggiunti» segue l’ingresso nella lista.") {
            apply(query.copy(order=options[it],offset=0))
        }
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

    fun unifiedFilters(query: VideoQuery, genres: suspend () -> List<String>, apply: (VideoQuery) -> Unit) {
        val sheet = Sheet("Filtri video")
        var draft = query.copy(offset = 0, details = false)
        val rows = mutableListOf<Pair<OptionsRowView, () -> String>>()
        fun update(next: VideoQuery) {
            draft = next
            rows.forEach { (row, label) -> row.bind(row.label, label()) }
        }
        fun field(title: String, label: () -> String, action: () -> Unit) {
            rows += sheet.row(title, label(), action) to label
        }
        field("Anno di uscita", { draft.periodLabel() ?: "Tutti gli anni" }) { unifiedPeriod(draft, ::update) }
        field("Durata", { draft.durationLabel() ?: "Qualsiasi durata" }) { chooseDuration(draft, true, ::update) }
        field("Genere", { draft.genre ?: "Tutti i generi" }) {
            sheet.load(genres) { unifiedGenre(draft, it, ::update) }
        }
        field("Cast e regia", { draft.person ?: "Tutte le persone" }) { choosePerson(draft, ::update) }
        sheet.row("Azzera filtri") {
            update(draft.copy(yearFrom = null, yearTo = null, unknownYear = false, minMinutes = null,
                maxMinutes = null, unknownDuration = false, genre = null, person = null))
        }
        sheet.note("Alcuni titoli non indicano l’anno, la durata, il genere o il cast.")
        sheet.filterButton { apply(draft) }
        sheet.show(rows.first().first)
    }

    fun filters(query:VideoQuery,repository:PersonalPlaylistRepository,apply:(VideoQuery)->Unit) {
        val sheet=Sheet("Filtri video")
        var draft=query.copy(offset=0,details=false)
        val confirm=sheet.filterButton {apply(draft)}
        val rows=mutableListOf<Pair<OptionsRowView,()->String>>()
        fun update() {
            rows.forEach {(row,label)->row.bind(row.label,label())}
            sheet.job?.cancel()
            confirm.text="Mostra risultati"
            sheet.job=scope.launch {
                delay(180)
                val count=try {repository.videos(draft.copy(limit=1)).total}
                    catch(e:CancellationException){throw e}
                    catch(_:Exception){return@launch}
                ensureActive()
                confirm.text="Mostra "+videoCount(count)
            }
        }
        fun field(title:String,label:()->String,action:()->Unit) {
            rows+=sheet.row(title,label(),action) to label
        }
        fun period(from:Int?,to:Int?,unknown:Boolean=false) {
            draft=draft.copy(yearFrom=from,yearTo=to,unknownYear=unknown);update()
        }
        fun chooseYear(title:String,values:List<VideoYearCount>,picked:(Int)->Unit){
            val valid=values.filter {it.year!=null}
            if(valid.isEmpty()){toast("Nessun anno disponibile per questi filtri");return}
            val decades=valid.groupBy {it.year!!/10*10}.toSortedMap(reverseOrder())
            fun years(list:List<VideoYearCount>){
                val selected=if(title=="Fino al")draft.yearTo else draft.yearFrom
                choices(title,list.map {"${it.year} · ${videoCount(it.count)}"},list.indexOfFirst {it.year==selected}) {picked(list[it].year!!)}
            }
            if(valid.size<=18)years(valid)
            else choices("Scegli il decennio",decades.keys.map {"$it–${it+9}"}) {years(decades.values.elementAt(it))}
        }
        field("Anno di uscita",{draft.periodLabel() ?: "Tutti gli anni"}) {
            val options=listOf("Tutti gli anni","Anno preciso","Intervallo di anni","Dal 2020","2010–2019","2000–2009","Anni ’90","Prima del 1990","Senza anno")
            val selected=when {
                draft.unknownYear->8
                draft.yearFrom==null && draft.yearTo==null->0
                draft.yearFrom==draft.yearTo->1
                draft.yearFrom==2020 && draft.yearTo==null->3
                draft.yearFrom==2010 && draft.yearTo==2019->4
                draft.yearFrom==2000 && draft.yearTo==2009->5
                draft.yearFrom==1990 && draft.yearTo==1999->6
                draft.yearFrom==null && draft.yearTo==1989->7
                else->2
            }
            choices("Anno di uscita",options,selected){i->
                when(i) {
                    0->period(null,null)
                    1,2->sheet.load({repository.videoYears(draft.copy(yearFrom=null,yearTo=null,unknownYear=false))}) {list->
                        chooseYear(if(i==1)"Anno" else "Dal",list){from->
                            if(i==1)period(from,from) else chooseYear("Fino al",list.filter {(it.year ?: 0)>=from}){period(from,it)}
                        }
                    }
                    3->period(2020,null)
                    4->period(2010,2019)
                    5->period(2000,2009)
                    6->period(1990,1999)
                    7->period(null,1989)
                    else->period(null,null,true)
                }
            }
        }
        if(draft.shelf!=VideoShelf.ARRIVALS && !draft.episodeFavoritesOnly) {
            val types=listOf(null,VodKind.MOVIE,VodKind.EPISODE)
            val labels=listOf("Tutti i video","Film","Serie")
            fun selectedType()=types.indexOf(draft.kind)
            field("Tipo di video",{labels.getOrNull(selectedType()) ?: "Altro"}) {
                choices("Tipo di video",labels,selectedType()) {i->
                    draft=draft.copy(kind=types[i]);update()
                }
            }
        }
        field("Durata",{draft.durationLabel() ?: "Qualsiasi durata"}) {
            chooseDuration(draft) { draft=it;update() }
        }
        field("Visione",{draft.watchState?.label() ?: "Tutti"}) {
            val values=listOf(null)+VideoWatchState.entries
            choices("Visione",values.map {it?.label() ?: "Tutti"},values.indexOf(draft.watchState)){
                draft=draft.copy(watchState=values[it]);update()
            }
        }
        field("La mia lista",{if(draft.savedOnly || draft.shelf==VideoShelf.SAVED)"Solo salvati" else "Anche non salvati"}) {
            draft=draft.toggleSaved();update()
        }
        field("Valutazione minima",{draft.minRating?.let {"★ $it / 10"} ?: "Qualsiasi voto"}) {
            val values=listOf(null,5.0,6.0,7.0,7.5,8.0,8.5,9.0)
            choices("Valutazione",values.map {it?.let {"Almeno $it / 10"} ?: "Qualsiasi voto"},values.indexOf(draft.minRating),
                "I voti sono disponibili per i titoli con metadati associati.") {
                draft=draft.copy(minRating=values[it]);update()
            }
        }
        fun attribute(language:Boolean) {
            val q=if(language)draft.copy(language=null) else draft.copy(quality=null)
            sheet.load({if(language)repository.videoLanguages(q) else repository.videoQualities(q)}) {values->
                val options=listOf(null)+values
                choices(if(language)"Lingua" else "Qualità",options.map {it?.uppercase() ?: "Tutte"},
                    options.indexOf(if(language)draft.language else draft.quality),
                    if(values.isEmpty())"La lista non dichiara questo dato per i titoli selezionati." else "Dati dichiarati dalla lista.") {
                    draft=if(language)draft.copy(language=options[it]) else draft.copy(quality=options[it])
                    update()
                }
            }
        }
        field("Qualità",{draft.quality ?: "Tutte"}){attribute(false)}
        field("Lingua",{draft.language?.uppercase() ?: "Tutte"}){attribute(true)}
        field("Cast e regia",{draft.person ?: if(draft.personId!=null)"Persona selezionata" else "Tutte le persone"}) {
            choosePerson(draft) { draft=it;update() }
        }
        sheet.row("Azzera filtri") {draft=draft.allVideos();update()}
        sheet.show(rows.first().first)
        update()
    }

    fun toast(text:String){Toast.makeText(activity,text,Toast.LENGTH_SHORT).show()}
}
