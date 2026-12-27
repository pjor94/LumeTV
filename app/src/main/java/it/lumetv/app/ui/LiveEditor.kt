package it.lumetv.app.ui

import android.app.AlertDialog
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.recyclerview.widget.LinearLayoutManager
import it.lumetv.app.MobileActivity
import it.lumetv.app.data.*
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.core.BUILTIN_TV_SOURCE
import it.lumetv.core.Channel
import it.lumetv.core.MediaKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Edits are scoped to a playlist and addressed by channel id, never a transient adapter position. */
internal class LiveEditor(
    internal val activity: ComponentActivity,
    internal val scope: CoroutineScope,
    internal val host: CatalogPanelHost,
    internal val repository: ChannelRepository,
    private val changed: () -> Unit,
    private val lock: (Channel) -> Unit,
    private val transfer: (String) -> Unit,
    internal val lockGroup: (String,String) -> Unit,
    internal val play: (Channel) -> Unit,
    private val filter: (String,Int?,String?) -> Unit,
    private val authorizeUndo: (()->Unit) -> Unit,
) {
    internal val mobile=activity is MobileActivity
    internal val live get()=repository.live
    internal val edits get()=live.edits
    internal val locks=LiveLocks(activity)
    private var page:Page?=null
    private var pending:Job?=null
    internal var manageFavorites:(()->Unit)?=null
    internal var lastEditedChannel:Channel?=null
        private set
    private var editing:Channel?=null
    private data class Undo(
        val source:String,val before:LiveEditCheckpoint,val after:LiveEditCheckpoint,
        val group:String?,val previousGroup:String?,val channel:Channel?,
        val reverse:(()->Unit)?,val message:String
    )
    private var undo:Undo?=null
    internal fun clearUndo() {
        undo=null
        page?.updateUndo()
    }

    private fun undoLast() {
        val saved=undo ?: return
        fun applyUndo() {
            if(undo!==saved)return
            clearUndo()
            try {
                if(!edits.undo(saved.source,saved.before,saved.after)){
                    notifyUser("La lista è cambiata. Modifica conservata.")
                    return
                }
                saved.reverse?.invoke()
            } catch(_:Exception) {
                notifyUser("Impossibile annullare la modifica.")
                return
            }
            page?.let {
                if(it.group==saved.group)it.group=saved.previousGroup
                it.refresh(null)
            }
            refreshHost(saved.channel)
            notifyUser("Modifica annullata")
        }
        if(locks.hasLocks(saved.source))authorizeUndo(::applyUndo) else applyUndo()
    }

    private fun refreshHost(channel:Channel?) {
        lastEditedChannel=channel
        try {changed()}finally {lastEditedChannel=null}
    }

    fun show(source:String,group:String?=null) {
        val key=if(source==BUILTIN_TV_SOURCE)"builtin" else source
        if(key!="builtin" && !key.startsWith("user_"))return
        editing=null
        page=Page(key,group)
    }

    internal fun applyGroup(group:String?) {
        page?.let { it.group=group;it.reload() }
    }

    internal fun groupsUpdated() {
        page?.let { if(it.group in live.hidden(it.source))applyGroup(null) }
        refreshHost(null)
    }

    private inner class Page(var source:String,var group:String?) {
        val panel=CatalogPanelStyle.column(activity,mobile,"Gestisci canali") { host.back() }
        val controls=LinearLayout(activity).apply { gravity=Gravity.CENTER_VERTICAL }
        val summary=TvStyle.text(activity,"",14f,TvStyle.muted)
        private val undoButton=CatalogPanelStyle.button(activity,mobile,"Annulla modifica",::undoLast)
        private val selected=linkedMapOf<String,Channel>()
        private var selecting=false
        private val selectButton=CatalogPanelStyle.button(activity,mobile,"Seleziona") {
            if(!selecting || selected.isEmpty())setSelection(!selecting)
            else batchActions(selected.values.toList(),source,group) {setSelection(false)}
        }
        private val stopButton=CatalogPanelStyle.button(activity,mobile,"Fine"){setSelection(false)}
        private val favorites=CatalogPanelStyle.button(activity,mobile,"Preferiti"){
            host.back()
            manageFavorites?.invoke()
        }
        val picker=ContinuousPicker<Channel>(activity,scope,mobile,90L,{row->
            val no=row.displayNumber?.let {"n. $it · "}.orEmpty()
            val flag=if(repository.isFavorite(row))" · Preferito" else ""
            val marker=if(selecting)selected.keys.indexOf(row.id).let {if(it<0)"□  " else "✓ ${it+1}   "} else ""
            marker+no+row.name+flag
        }) {if(selecting)toggle(it) else edit(it,group)}
        private var changingText=false
        val search=CatalogPanelStyle.search(activity,"Cerca per nome o numero",fullWidthFocus=!mobile){if(!changingText)reload()}
        var quality=live.quality(source)
        var market=live.market(source)
        var revision=0L
        var closed=false

        fun updateUndo(){
            val saved=undo?.takeIf {it.source==source}
            val show=saved!=null && !selecting
            if(!mobile){
                if(!show && undoButton.isFocused)search.requestFocus()
                search.nextFocusDownId=if(show)undoButton.id else View.NO_ID
            }
            undoButton.visibility=if(show)View.VISIBLE else View.GONE
            undoButton.contentDescription=saved?.let {"Annulla modifica · ${it.message}"}
        }

        fun setSelection(enable:Boolean) {
            selecting=enable
            selected.clear()
            editing=null
            controls.visibility=if(enable)View.GONE else View.VISIBLE
            stopButton.visibility=if(enable)View.VISIBLE else View.GONE
            favorites.visibility=if(enable || manageFavorites==null)View.GONE else View.VISIBLE
            updateUndo()
            renderSelection()
        }

        private fun toggle(row:Channel) {
            if(selected.remove(row.id)==null) {
                if(selected.size>=100){notifyUser("Seleziona fino a 100 canali alla volta.");return}
                selected[row.id]=row
            }
            renderSelection()
        }

        private fun renderSelection(){
            selectButton.text=when {
                !selecting -> "Seleziona"
                selected.isEmpty() -> "Tocca i canali"
                else -> "Azioni (${selected.size})"
            }
            picker.catalog.forEachLoadedRange {start,count->picker.list.adapter?.notifyItemRangeChanged(start,count)}
        }

        private fun control(label:String,action:()->Unit) {
            val button=CatalogPanelStyle.button(activity,mobile,label,action)
            if(!mobile)button.nextFocusDownId=search.id
            button.setPadding(activity.dp(3),0,activity.dp(3),0)
            controls.addView(button,LayoutParams(0,activity.dp(48),1f))
        }

        init {
            if(!mobile){
                search.id=View.generateViewId()
                undoButton.id=View.generateViewId()
                undoButton.nextFocusUpId=search.id
            }
            control("Lista",::sources)
            control("Gruppi"){chooseGroup(source){group=it;reload()}}
            control("Filtri",::filterOptions)
            control("Strumenti",::tools)
            panel.addView(controls,LayoutParams(-1,-2))
            if(mobile){
                val actions=LinearLayout(activity)
                actions.addView(selectButton,LayoutParams(0,-2,1f))
                actions.addView(favorites,LayoutParams(0,-2,1f))
                actions.addView(stopButton,LayoutParams(0,-2,1f))
                panel.addView(actions,LayoutParams(-1,-2))
                setSelection(false)
                selectButton.accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            panel.addView(search,LayoutParams(-1,activity.dp(48)))
            summary.maxLines=2
            summary.ellipsize=android.text.TextUtils.TruncateAt.END
            summary.gravity=Gravity.CENTER_VERTICAL
            summary.minimumHeight=activity.dp(32)
            val status=LinearLayout(activity).apply {gravity=Gravity.CENTER_VERTICAL}
            status.addView(summary,LayoutParams(0,-2,1f))
            status.addView(undoButton,LayoutParams(-2,-2))
            panel.addView(status,LayoutParams(-1,-2))
            picker.description={row->
                val state=if(!selecting)"" else if(row.id in selected)"Selezionato · " else "Non selezionato · "
                state+row.displayNumber?.let {"Numero $it · "}.orEmpty()+row.name+
                    (if(repository.isFavorite(row))" · Preferito" else "")
            }
            picker.onLongClick={if(selecting)toggle(it) else edit(it,group)}
            panel.addView(picker.view,LayoutParams(-1,0,1f))
            host.push(panel){
                closed=true
                picker.close()
                if(page===this){page=null;pending?.cancel()}
            }
            search.setOnEditorActionListener { _,action,_ ->
                if(action!=EditorInfo.IME_ACTION_SEARCH)false else {
                    activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                        ?.hideSoftInputFromWindow(search.windowToken,0)
                    picker.list.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    true
                }
            }
            reload()
        }

        fun reload(position:Int=0) {
            if(closed)return
            updateUndo()
            val label=sourceName(source)
            val chosen=live.order(source,group)
            summary.text=listOfNotNull(label,group,chosen.label,quality?.let {LiveMatching.qualityLabel(it)},market?.let {markets[it]})
                .joinToString(" · ")
            val q=live.query(PersonalCatalogQuery(source=source,kind=MediaKind.TV,group=group,
                text=search.text.toString().trim(),limit=50)).copy(quality=quality,market=market)
            picker.rowSummary=if(q.text.isBlank() && quality==null && market==null && chosen==LiveOrder.CUSTOM) {
                { _,index->"Posto ${index+1}" }
            }else null
            // Return the first page before the full COUNT. The picker's normal neighbour
            // prefetch gets an exact total, and cancellation stops both reads on new input.
            var firstSearch=position<=0 && q.source!="builtin" && q.text.isNotBlank()
            var provisional=false
            picker.resultLabel={if(provisional)"Più di 50 risultati" else resultCount(it)}
            picker.bind(++revision,position.coerceAtLeast(0)) {offset->
                if(q.source=="builtin") {
                    val results=builtinChannels(q)
                    results.drop(offset).take(50) to results.size
                } else if(firstSearch && offset==0){
                    val result=repository.personal.catalog(q.copy(limit=51,boundedSearch=true))
                    firstSearch=false
                    provisional=result.rows.size>50
                    result.rows.take(50) to result.total
                } else {
                    val result=repository.personal.catalog(q.copy(offset=offset))
                    provisional=false
                    result.rows to result.total
                }
            }
        }

        fun refresh(target:Int?) {
            // Moving is relative to the complete personalised sequence, not a transient search.
            if(target!=null){
                quality=null
                market=null
                resetSearch()
            }
            val layout=picker.list.layoutManager as LinearLayoutManager
            val saved=layout.findFirstVisibleItemPosition().coerceAtLeast(0)
            // The adapter is briefly empty on refresh. Keep focus inside the editor even
            // when the edit removes the only search result.
            val row=if(!mobile && picker.list.hasFocus()) {
                val position=layout.focusedChild?.let(layout::getPosition)?.takeIf {it>=0}
                search.requestFocus()
                position
            } else null
            reload(target ?: saved)
            (target ?: row)?.let(picker::focusOnLoad)
        }

        private fun resetSearch(){
            if(search.text.isEmpty())return
            changingText=true
            try {search.setText("")}finally {changingText=false}
        }

        private fun sources() {
            val keys=listOf("builtin")+repository.personal.state.value.filter {it.enabled}.map {it.id}
            select("Lista da organizzare",keys.map(::sourceName),keys.indexOf(source)){index->
                val next=keys[index]
                if(next!=source && locks.hasLocks(next)) {
                    notifyUser("Per questa lista protetta, scegli la lista in Canali e apri di nuovo Gestisci canali.")
                    return@select
                }
                source=next
                group=null
                quality=live.quality(source)
                market=live.market(source)
                resetSearch()
                reload()
            }
        }

        private fun filterOptions() {
            filterChoices(quality,market,{
                val key=source
                host.back()
                filter(key,quality,market)
            }){ nextQuality,nextMarket->
                quality=nextQuality
                market=nextMarket
                reload()
            }
        }

        private fun tools() {
            editing=null
            val items=mutableListOf<Pair<String,()->Unit>>()
            items+="Ordina canali" to {order(source,group)}
            if(!mobile)manageFavorites?.let { open ->
                items+="Preferiti e nascosti TV e radio" to {
                    host.back()
                    open()
                }
            }
            items+="Crea gruppo" to {createGroup(source)}
            items+="Gestisci gruppi" to {manageGroups(source)}
            items+="Numerazione italiana" to {numbering(source)}
            items+="Canali nascosti" to {hidden(source)}
            items+="Trasferisci ordine e gestisci PIN" to {transfer(source)}
            items+="Ripristina lista" to {
                if(locks.hasLocks(source))notifyUser("Prima disattiva i blocchi con PIN della lista.")
                else confirm("Ripristinare ${sourceName(source)}?",
                    "Verranno rimossi nomi, numeri, gruppi personalizzati, raggruppamenti e ordinamenti. Preferiti e canali nascosti resteranno invariati.",
                    "Ripristina") {
                    save("Lista ripristinata",0){edits.reset(source);live.setFilters(source,null,null);group=null}
                }
            }
            options(sourceName(source),items)
        }
    }

    internal fun sourceName(source:String)=repository.personal.state.value.firstOrNull {it.id==source}?.name ?: "Catalogo Lume"
    internal fun resultCount(total:Int)=if(total==1)"1 risultato" else "$total risultati"

    internal suspend fun builtinChannels(q:PersonalCatalogQuery):List<Channel> {
        val visible=repository.personalization.visible(repository.backupBuiltins()).filter { !it.isRadio && !it.isVod }
        return live.rows(visible,"builtin",q.text,group=q.group,quality=q.quality,market=q.market,order=q.order)

    }

    fun edit(channel:Channel,group:String?=null,quick:Boolean=false) {
        if(channel.isVod || channel.isRadio)return
        editing=channel
        val source=channel.sourceId
        val id=channel.id
        val current=edits.entry(source,id)
        // A long press can come from favourites or a global result outside the
        // browser's last group. Never write a position to an unrelated group.
        val scopeGroup=group?.takeIf {it in edits.apply(channel).groups || !channel.isPersonal && channel.family==it}
        val items=mutableListOf<Pair<String,()->Unit>>()
        items+=(if(repository.isFavorite(channel))"Rimuovi dai preferiti" else "Aggiungi ai preferiti") to {
            val wasFavorite=repository.isFavorite(channel)
            val personalization=repository.personalization
            val oldOrder=personalization.order
            save(if(wasFavorite)"Rimosso dai preferiti" else "Aggiunto ai preferiti",reverse={
                if(repository.isFavorite(channel)!=wasFavorite){
                    val restoreOrder=wasFavorite && channel.id in oldOrder && personalization.order==oldOrder-channel.id
                    repository.toggleFavorite(channel)
                    if(restoreOrder)personalization.reorder(oldOrder,oldOrder,personalization.revision.value,
                        mapOf(channel.id to channel.sourceId))
                }
            }){repository.toggleFavorite(channel)}
        }
        items+="Sposta canale" to {move(channel,scopeGroup,false)}
        val shortcuts=if(quick)items.toMutableList().also {items.clear()} else null
        items+="Assegna numero" to {assign(channel)}
        items+="Rinomina" to {
            input("Nome del canale",channel.name,160,false,current.name!=null){text->
                save("Nome salvato"){edits.set(source,id,edits.entry(source,id).copy(name=text))}
            }
        }
        items+="Fissa in cima" to {move(channel,scopeGroup,true)}
        items+="Gruppi personali" to {membership(channel)}
        val primary=shortcuts ?: items
        primary+="Varianti e qualità" to {manageVariants(channel)}
        items+=(if(locks.channelLocked(channel))"Rimuovi blocco con PIN" else "Blocca con PIN") to {lock(channel)}
        items+="Nascondi canale" to {
            confirm("Nascondere ${channel.name}?","Puoi ripristinarlo da Gestisci canali → Strumenti → Canali nascosti.","Nascondi"){
                hideChannels(listOf(channel))
            }
        }
        items+="Ripristina canale" to {
            if(locks.locked(channel))notifyUser("Prima disattiva il blocco con PIN.")
            else confirm("Ripristinare ${channel.name}?","Rimuovi nome, numero, posizioni, varianti e associazioni personali di questo canale.","Ripristina"){
                save("Canale ripristinato"){edits.reset(source,id)}
            }
        }
        if(shortcuts!=null)shortcuts+="Altre azioni" to {options(channel.name,items)}
        if(undo?.source==editorKey(source))primary+="Annulla ultima modifica" to ::undoLast
        options(channel.name,primary)
    }

    fun variants(channel:Channel) {
        if(!channel.isRadio && !channel.isVod)manageVariants(channel,playback=true)
    }

    internal fun notifyUser(message:String)=Toast.makeText(activity,message,Toast.LENGTH_SHORT).show()

    private fun editorKey(id:String)=if(id==BUILTIN_TV_SOURCE)"builtin" else id

    internal fun save(message:String,target:Int?=null,reverse:(()->Unit)?=null,operation:()->Unit) {
        val source=editorKey(page?.source ?: editing?.sourceId ?: return)
        val before=edits.checkpoint(source)
        val oldGroup=page?.group
        try {
            operation()
        }catch(_:Exception) {
            notifyUser("Modifica non salvata. Controlla la lista e riprova.")
            return
        }
        val after=edits.checkpoint(source)
        undo=if(before!=after || reverse!=null)Undo(source,before,after,page?.group,oldGroup,editing,reverse,message) else null
        page?.refresh(target)
        refreshHost(editing)
        editing=null
        notifyUser(message)
    }

    internal fun groupReplaced(old:String,replacement:String?) {
        page?.let {if(it.group==old)it.group=replacement}
    }

    internal fun current(action:()->Unit) {if(!activity.isFinishing && !activity.isDestroyed)action()}

    internal fun <T> read(message:String,load:suspend ()->T,ready:(T)->Unit) {
        pending?.cancel()
        pending=scope.launch {
            val job=coroutineContext[Job]
            val wait=navigationAlert(activity).setMessage(message).setNegativeButton("Annulla",null)
                .setOnCancelListener {job?.cancel()}.create()
            val open=Runnable {
                current {
                    wait.show()
                    wait.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {job?.cancel()}
                }
            }
            val decor=activity.window.decorView
            decor.postDelayed(open,240)
            val value=try {load()}
            catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){current {notifyUser("Impossibile leggere i canali. Aggiorna la lista e riprova.")};return@launch}
            finally {decor.removeCallbacks(open);wait.dismiss()}
            current {ready(value)}
        }
    }

    internal fun options(title:String,items:List<Pair<String,()->Unit>>) {
        if(items.isEmpty()){notifyUser("Nessuna opzione disponibile");return}
        navigationAlert(activity).setTitle(title).setItems(items.map {it.first}.toTypedArray()){_,index->
            items[index].second()
        }.setNegativeButton("Annulla",null).show()
    }

    internal fun select(title:String,items:List<String>,index:Int,choose:(Int)->Unit) {
        navigationAlert(activity).setTitle(title).setSingleChoiceItems(items.toTypedArray(),index){d,selected->
            d.dismiss()
            choose(selected)
        }.setNegativeButton("Annulla",null).show()
    }

    internal fun confirm(title:String,message:String,positive:String,action:()->Unit) {
        navigationAlert(activity).setTitle(title).setMessage(message)
            .setPositiveButton(positive){_,_->action()}.setNegativeButton("Annulla",null).show()
    }

    internal fun input(title:String,initial:String,limit:Int,numeric:Boolean,restore:Boolean=false,save:(String?)->Unit) {
        val field=EditText(activity).apply {
            isSingleLine=true
            contentDescription=title
            inputType=if(numeric)InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters=arrayOf(InputFilter.LengthFilter(limit))
            imeOptions=EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setText(initial)
            selectAll()
            minimumHeight=activity.dp(48)
        }
        val dialog=navigationAlert(activity).setTitle(title).setView(field)
            .setNegativeButton("Annulla",null).setPositiveButton("Salva",null).apply {
                if(restore)setNeutralButton("Originale"){_,_->save(null)}
            }.show()
        val ok=dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        ok.setOnClickListener {
            val value=field.text.toString().trim()
            if(value.isBlank() || '\u0000' in value || numeric && value.toIntOrNull() !in 1..999999){
                field.error=if(numeric)"Scegli un numero da 1 a 999999" else "Inserisci un nome"
                field.requestFocus()
            } else {
                dialog.dismiss()
                save(value)
            }
        }
        field.setOnEditorActionListener {_,action,_ ->if(action==EditorInfo.IME_ACTION_DONE)ok.performEditorClick() else false}
        field.requestFocus()
    }

    internal fun chooseFilters(source:String,apply:(Int?,String?)->Unit) =
        filterChoices(live.quality(source),live.market(source),null,apply)

    private fun filterChoices(quality:Int?,market:String?,commit:(()->Unit)?,apply:(Int?,String?)->Unit) {
        val qualities=listOf(null,2160,1080,720,576,0)
        val languages=listOf<String?>(null)+markets.keys
        val items=mutableListOf<Pair<String,()->Unit>>()
        items+="Qualità · ${quality?.let {LiveMatching.qualityLabel(it)} ?: "Tutte"}" to {
            select("Qualità indicata nel nome",qualities.map {it?.let(LiveMatching::qualityLabel) ?: "Tutte"},
                qualities.indexOf(quality)){apply(qualities[it],market)}
        }
        items+="Paese o lingua · ${markets[market] ?: "Tutti"}" to {
            select("Etichetta nel nome del canale",languages.map {markets[it] ?: "Tutti"},
                languages.indexOf(market)){apply(quality,languages[it])}
        }
        items+="Azzera filtri" to {apply(null,null)}
        if(commit!=null)items+="Applica alla lista" to commit
        options("Filtri canali",items)
    }

    private val markets=linkedMapOf(
        "it" to "Italia", "en" to "Inglese", "fr" to "Francia", "de" to "Germania",
        "es" to "Spagna", "pt" to "Portoghese", "pl" to "Polonia", "tr" to "Turchia", "ar" to "Arabo"
    )
}
