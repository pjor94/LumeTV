package it.lumetv.app.ui

import android.app.AlertDialog
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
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
) {
    internal val mobile=activity is MobileActivity
    internal val live get()=repository.live
    internal val edits get()=live.edits
    internal val locks=LiveLocks(activity)
    private var page:Page?=null
    private var pending:Job?=null

    fun show(source:String,group:String?=null) {
        val key=if(source==BUILTIN_TV_SOURCE)"builtin" else source
        if(key!="builtin" && !key.startsWith("user_"))return
        page=Page(key,group)
    }

    internal fun applyGroup(group:String?) {
        page?.let { it.group=group;it.reload() }
    }

    private inner class Page(var source:String,var group:String?) {
        val panel=CatalogPanelStyle.column(activity,mobile,"Gestisci canali") { host.back() }
        val controls=LinearLayout(activity).apply { gravity=Gravity.CENTER_VERTICAL }
        val summary=TvStyle.text(activity,"",14f,TvStyle.muted)
        val picker=ContinuousPicker<Channel>(activity,scope,mobile,90L,{row->
            val no=row.displayNumber?.let {"$it · "}.orEmpty()
            val flag=if(repository.isFavorite(row))" · Preferito" else ""
            no+row.name+flag
        }) {edit(it,group)}
        val search=CatalogPanelStyle.search(activity,"Cerca per nome o numero"){reload()}
        var quality=live.quality(source)
        var market=live.market(source)
        var revision=0L
        var closed=false

        private fun control(label:String,action:()->Unit) {
            val button=CatalogPanelStyle.button(activity,mobile,label,action)
            button.setPadding(activity.dp(3),0,activity.dp(3),0)
            controls.addView(button,LayoutParams(0,activity.dp(48),1f))
        }

        init {
            control("Lista",::sources)
            control("Gruppi"){chooseGroup(source){group=it;reload()}}
            control("Filtri",::filterOptions)
            control("Strumenti",::tools)
            panel.addView(controls,LayoutParams(-1,-2))
            panel.addView(search,LayoutParams(-1,activity.dp(48)))
            summary.maxLines=2
            summary.ellipsize=android.text.TextUtils.TruncateAt.END
            summary.gravity=Gravity.CENTER_VERTICAL
            summary.minimumHeight=activity.dp(32)
            panel.addView(summary,LayoutParams(-1,-2))
            picker.onLongClick={edit(it,group)}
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
            val label=sourceName(source)
            val chosen=live.order(source,group)
            summary.text=listOfNotNull(label,group,chosen.label,quality?.let {LiveMatching.qualityLabel(it)},market?.let {markets[it]})
                .joinToString(" · ")
            val q=live.query(PersonalCatalogQuery(source=source,kind=MediaKind.TV,group=group,
                text=search.text.toString().trim(),limit=50)).copy(quality=quality,market=market)
            picker.bind(++revision,position.coerceAtLeast(0)) {offset->
                if(q.source=="builtin") {
                    val results=builtinChannels(q)
                    results.drop(offset).take(50) to results.size
                } else {
                    val result=repository.personal.catalog(q.copy(offset=offset))
                    result.rows to result.total
                }
            }
        }

        fun refresh(target:Int?) {
            // Moving is relative to the complete personalised sequence, not a transient search.
            if(target!=null){
                quality=null
                market=null
                if(search.text.isNotEmpty())search.setText("")
            }
            val saved=(picker.list.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()
            reload(target ?: saved)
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
                search.setText("")
                reload()
            }
        }

        private fun filterOptions() {
            val qualities=listOf(null,2160,1080,720,576,0)
            val languages=listOf<String?>(null)+markets.keys
            val items=mutableListOf<Pair<String,()->Unit>>()
            items+="Qualità · ${quality?.let {LiveMatching.qualityLabel(it)} ?: "Tutte"}" to {
                select("Qualità indicata nel nome",qualities.map {it?.let(LiveMatching::qualityLabel) ?: "Tutte"},
                    qualities.indexOf(quality)){quality=qualities[it];reload()}
            }
            items+="Paese o lingua · ${markets[market] ?: "Tutti"}" to {
                select("Etichetta nel nome del canale",languages.map {markets[it] ?: "Tutti"},
                    languages.indexOf(market)){market=languages[it];reload()}
            }
            items+="Azzera filtri" to {quality=null;market=null;reload()}
            items+="Applica alla lista" to {
                val key=source
                host.back()
                filter(key,quality,market)
            }
            options("Filtri canali",items)
        }

        private fun tools() {
            val items=mutableListOf<Pair<String,()->Unit>>()
            items+="Ordina canali" to {order(source,group)}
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

    internal suspend fun builtinChannels(q:PersonalCatalogQuery):List<Channel> {
        val visible=repository.personalization.visible(repository.backupBuiltins()).filter { !it.isRadio && !it.isVod }
        return live.rows(visible,"builtin",q.text,group=q.group,quality=q.quality,market=q.market,order=q.order)

    }

    fun edit(channel:Channel,group:String?=null) {
        if(channel.isVod || channel.isRadio)return
        val source=channel.sourceId
        val id=channel.id
        val current=edits.entry(source,id)
        // A long press can come from favourites or a global result outside the
        // browser's last group. Never write a position to an unrelated group.
        val scopeGroup=group?.takeIf {it in edits.apply(channel).groups || !channel.isPersonal && channel.family==it}
        val items=mutableListOf<Pair<String,()->Unit>>()
        items+=(if(repository.isFavorite(channel))"Rimuovi dai preferiti" else "Aggiungi ai preferiti") to {
            save(if(repository.isFavorite(channel))"Rimosso dai preferiti" else "Aggiunto ai preferiti"){repository.toggleFavorite(channel)}
        }
        items+="Sposta canale" to {move(channel,scopeGroup,false)}
        items+="Assegna numero" to {assign(channel)}
        items+="Rinomina" to {
            input("Nome del canale",channel.name,160,false,current.name!=null){text->
                save("Nome salvato"){edits.set(source,id,edits.entry(source,id).copy(name=text))}
            }
        }
        items+="Fissa in cima" to {move(channel,scopeGroup,true)}
        items+="Gruppi personali" to {membership(channel)}
        items+="Varianti e qualità" to {manageVariants(channel)}
        items+=(if(locks.channelLocked(channel))"Rimuovi blocco con PIN" else "Blocca con PIN") to {lock(channel)}
        items+="Nascondi canale" to {
            confirm("Nascondere ${channel.name}?","Puoi ripristinarlo da Gestisci canali → Strumenti → Canali nascosti.","Nascondi"){
                save("Canale nascosto"){repository.personalization.hide(channel)}
            }
        }
        items+="Ripristina canale" to {
            if(locks.locked(channel))notifyUser("Prima disattiva il blocco con PIN.")
            else confirm("Ripristinare ${channel.name}?","Rimuovi nome, numero, posizioni, varianti e associazioni personali di questo canale.","Ripristina"){
                save("Canale ripristinato"){edits.reset(source,id)}
            }
        }
        options(channel.name,items)
    }

    fun variants(channel:Channel) {
        if(!channel.isRadio && !channel.isVod)manageVariants(channel,playback=true)
    }

    internal fun notifyUser(message:String)=Toast.makeText(activity,message,Toast.LENGTH_SHORT).show()

    internal fun save(message:String,target:Int?=null,operation:()->Unit) {
        try {
            operation()
        }catch(_:Exception) {
            notifyUser("Modifica non salvata. Controlla la lista e riprova.")
            return
        }
        page?.refresh(target)
        changed()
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
            val wait=AlertDialog.Builder(activity).setMessage(message).setNegativeButton("Annulla",null)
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
        AlertDialog.Builder(activity).setTitle(title).setItems(items.map {it.first}.toTypedArray()){_,index->
            items[index].second()
        }.setNegativeButton("Annulla",null).show()
    }

    internal fun select(title:String,items:List<String>,index:Int,choose:(Int)->Unit) {
        AlertDialog.Builder(activity).setTitle(title).setSingleChoiceItems(items.toTypedArray(),index){d,selected->
            d.dismiss()
            choose(selected)
        }.setNegativeButton("Annulla",null).show()
    }

    internal fun confirm(title:String,message:String,positive:String,action:()->Unit) {
        AlertDialog.Builder(activity).setTitle(title).setMessage(message)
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
        val dialog=AlertDialog.Builder(activity).setTitle(title).setView(field)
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
        field.setOnEditorActionListener {_,action,_ ->if(action==EditorInfo.IME_ACTION_DONE)ok.performClick() else false}
        field.requestFocus()
    }

    private val markets=linkedMapOf(
        "it" to "Italia", "en" to "Inglese", "fr" to "Francia", "de" to "Germania",
        "es" to "Spagna", "pt" to "Portoghese", "pl" to "Polonia", "tr" to "Turchia", "ar" to "Arabo"
    )
}
