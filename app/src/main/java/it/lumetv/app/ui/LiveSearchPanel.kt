package it.lumetv.app.ui

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.speech.RecognizerIntent
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.MobileActivity
import it.lumetv.app.data.ChannelRepository
import it.lumetv.app.data.DiscoveryProgramme
import it.lumetv.app.data.GuideRepository
import it.lumetv.app.data.Programme
import it.lumetv.app.data.ProgrammeReminders
import it.lumetv.app.data.LiveMatching
import it.lumetv.app.data.LiveProgrammeHit
import it.lumetv.app.data.LiveSearchSlice
import it.lumetv.app.data.LiveTimeFilter
import it.lumetv.app.data.isBuiltinTv
import it.lumetv.app.data.liveChannelMatches
import it.lumetv.app.data.liveGroupMatches
import it.lumetv.app.data.liveNumber
import it.lumetv.app.data.liveSchedule
import it.lumetv.app.data.liveSuggestions
import it.lumetv.app.data.searchableBuiltins
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.core.Channel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun openLiveSearch(
    activity:ComponentActivity, scope:CoroutineScope, host:CatalogPanelHost,
    repository:ChannelRepository, guide:GuideRepository, reminders:ProgrammeReminders,
    source:String, group:String?, initial:String,
    apply:(String,String?)->Unit, watch:(Channel)->Unit,
    editFilters:((String,()->Unit)->Unit)?=null,
) {
    LiveSearchPanel(activity,scope,host,repository,guide,reminders,source,group,apply,watch,editFilters).show(initial)
}

internal class LiveSearchBack(val restore:()->Boolean)

private enum class Matches(val label:String,val time:LiveTimeFilter?=null) {
    ALL("Tutto"), CHANNELS("Canali"), GROUPS("Gruppi"),
    NOW("In onda",LiveTimeFilter.NOW), NEXT("Dopo",LiveTimeFilter.NEXT),
    STARTED("Appena iniziati",LiveTimeFilter.JUST_STARTED),
    SOON("Inizia entro 15 min",LiveTimeFilter.STARTING_SOON)
}

private data class SearchScope(val source:String?,val group:String?=null)
private data class SearchStep(val scope:SearchScope,val type:Matches,val text:String,
    val exact:Boolean,val ignoreFilters:Boolean,val offset:Int,val instant:Long)

private class LiveSearchPanel(
    private val activity:ComponentActivity, private val scope:CoroutineScope, private val host:CatalogPanelHost,
    private val repository:ChannelRepository, private val guide:GuideRepository,
    private val reminders:ProgrammeReminders, private val origin:String, private val originalGroup:String?,
    private val applyToCatalog:(String,String?)->Unit, private val watch:(Channel)->Unit,
    private val editFilters:((String,()->Unit)->Unit)?,
) {
    private val mobile=activity is MobileActivity
    private val compact=activity.resources.configuration.let { it.screenWidthDp<830*it.fontScale }
    private val panel=CatalogPanelStyle.column(activity,mobile,"Cerca in Canali"){if(!restorePrevious())host.back()}
    private val rowHeight=activity.dp(48)
    private val results=LiveSearchList(mobile)
    private val list=RecyclerView(activity).apply {
        layoutManager=LinearLayoutManager(activity)
        adapter=results
        itemAnimator=null
    }
    private var restoring=false
    private val previous=ArrayDeque<SearchStep>()
    private var voiceLauncher:ActivityResultLauncher<Intent>?=null
    private val search=CatalogPanelStyle.search(activity,"Canale, gruppo o programma",fullWidthFocus=!mobile) {
        if(!restoring)refresh(typing=true)
    }
    private val clear=button("Cancella"){ search.setText("");search.requestFocus() }
    private val scopeButton=button("Lista"){ changeScope() }
    private val typeButton=button("Tutto"){ chooseType() }
    private var allLists:TextView?=null
    private var recentButton:TextView?=null
    private var listFilters:TextView?=null
    private var ignoreFilters=false
    private var anyGuide=false
    private val filterAction=button("Cerca senza filtri") {
        ignoreFilters=!ignoreFilters
        refresh()
    }
    private val filterSummary=TvStyle.text(activity,"",14f,TvStyle.muted).apply {
        gravity=Gravity.CENTER_VERTICAL
        maxLines=2
        ellipsize=android.text.TextUtils.TruncateAt.END
    }
    private val filters=LinearLayout(activity).apply {
        gravity=Gravity.CENTER_VERTICAL
        addView(filterSummary,LayoutParams(0,-2,1f))
        addView(filterAction,LayoutParams(-2,rowHeight))
    }
    private val quick=mutableMapOf<Matches,TextView>()
    private val progress=TvStyle.text(activity,"",14f,TvStyle.muted).apply {
        minimumHeight=activity.dp(28)
        gravity=Gravity.CENTER_VERTICAL
        visibility=View.GONE
    }
    private var dialog:AlertDialog?=null
    private var job:Job?=null
    private var selected=SearchScope(origin,originalGroup)
    private var mode=Matches.ALL
    private var byNumber=true
    private var at=System.currentTimeMillis()
    private var offset=0
    private var generation=0
    private val time=SimpleDateFormat("HH:mm",Locale.ITALY)
    private val day=SimpleDateFormat("dd MMM",Locale.ITALY)
    private val sources get()=buildMap {
        put("builtin","Catalogo Lume")
        repository.personal.state.value.filter { it.enabled }.forEach { put(it.id,it.name) }
    }
    private fun sourceName(id:String)=if(id.isBuiltinTv)"Catalogo Lume" else sources[id] ?: "Lista personale"
    private fun term()=search.text.toString().trim()
    private fun button(label:String, action:()->Unit)=CatalogPanelStyle.button(activity,mobile,label,action)
    private fun hideKeyboard() {
        (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(search.windowToken,0)
    }
    // Keep only small navigation snapshots. Each return reuses the bounded query, never old rows.
    private fun keepStep() {
        if(mobile)return
        val step=SearchStep(selected,mode,term(),byNumber,ignoreFilters,offset,at)
        if(step==previous.lastOrNull())return
        if(previous.size==12)previous.removeFirst()
        previous.addLast(step)
    }

    private fun restorePrevious():Boolean {
        val step=previous.removeLastOrNull() ?: return false
        hideKeyboard()
        selected=step.scope
        mode=step.type
        byNumber=step.exact
        ignoreFilters=step.ignoreFilters
        offset=step.offset
        at=step.instant
        restoring=true
        try {fill(step.text)} finally {restoring=false}
        refresh(paging=true)
        return true
    }

    private fun voice() {
        hideKeyboard()
        try {
            val launcher=voiceLauncher ?: activity.activityResultRegistry.register("live_channel_voice",
                ActivityResultContracts.StartActivityForResult()) { result->
                if(host.currentView!==panel || !host.isOpen || result.resultCode!=android.app.Activity.RESULT_OK)return@register
                result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
                    ?.trim()?.takeIf(String::isNotBlank)?.let { fill(it.take(300)) }
            }.also {voiceLauncher=it}
            launcher.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PROMPT,"Nome del canale, gruppo o programma"))
        } catch (_:ActivityNotFoundException) {
            voiceUnavailable()
        } catch (_:SecurityException) {
            voiceUnavailable()
        }
    }

    private fun voiceUnavailable() {
        Toast.makeText(activity,"Ricerca vocale non disponibile. Usa la tastiera.",Toast.LENGTH_SHORT).show()
        search.requestFocus()
    }
    private fun choose(title:String, labels:List<String>, active:Int, onSelection:(Int)->Unit) {
        hideKeyboard()
        dialog?.dismiss()
        dialog=navigationAlert(activity).setTitle(title).setSingleChoiceItems(labels.toTypedArray(),active) { window,i->
            window.dismiss()
            onSelection(i)
        }.setNegativeButton("Annulla",null).show()
    }

    private fun changeScope() {
        val choices=linkedMapOf<SearchScope,String>()
        if(originalGroup!=null)choices[SearchScope(origin,originalGroup)]="Solo $originalGroup"
        selected.group?.let { choices[selected]="Solo $it" }
        if(sources.size>1)choices[SearchScope(null)]="Tutte le liste"
        for((id,name) in sources) {
            choices[SearchScope(id)]=if(id==selected.source && selected.group!=null)"$name · Tutti i gruppi" else name
        }
        choose("Dove cercare",choices.values.toList(),choices.keys.indexOf(selected)) { i->
            selectScope(choices.keys.elementAt(i))
        }
    }

    private fun selectScope(next:SearchScope) {
        if(next==selected)return
        keepStep()
        hideKeyboard()
        selected=next
        if(!mobile)search.requestFocus()
        refresh()
    }

    private fun chooseType() {
        val choices=Matches.entries
        choose("Cosa cerchi?",choices.map { it.label },choices.indexOf(mode)) { i-> switch(choices[i]) }
    }

    private fun switch(next:Matches,source:String?=selected.source,page:Int=0,exact:Boolean=byNumber,expand:Boolean=false) {
        if(expand)keepStep()
        hideKeyboard()
        selected=if(source==selected.source)selected else SearchScope(source)
        mode=next
        byNumber=exact
        offset=page
        refresh(paging=page!=0)
    }

    fun show(initial:String) {
        val input=LinearLayout(activity)
        input.addView(search,LayoutParams(0,rowHeight,1f))
        input.addView(clear,LayoutParams(-2,rowHeight))
        if(!mobile) {
            panel.tag=LiveSearchBack(::restorePrevious)
            fun action(label:String,click:()->Unit) = button(label,click).apply {
                setPadding(activity.dp(12),0,activity.dp(12),0)
                input.addView(this,LayoutParams(-2,rowHeight))
            }
            action("Voce",::voice)
            if(!compact) {
                recentButton=action("Recenti") {
                    val terms=repository.live.history(origin)
                    if(terms.isNotEmpty())choose("Ricerche recenti",terms,-1) { index->
                        keepStep()
                        fill(terms[index])
                    }
                }
                allLists=action("Tutte le liste") {selectScope(SearchScope(null))}
            }
            if(editFilters!=null)listFilters=action(if(compact)"Filtri" else "Filtri lista") {
                selected.source?.let { id ->
                    hideKeyboard()
                    editFilters.invoke(id) {
                        if(host.currentView===panel && host.isOpen) {
                            ignoreFilters=false
                            refresh()
                        }
                    }
                }
            }
        }
        panel.addView(input)
        val options=LinearLayout(activity)
        if(!mobile) {
            val shortcuts=if(compact) listOf(Matches.ALL,Matches.CHANNELS,Matches.GROUPS)
                else listOf(Matches.ALL,Matches.CHANNELS,Matches.GROUPS,Matches.NOW,Matches.NEXT)
            for(value in shortcuts) {
                val control=button(value.label){ switch(value) }
                control.setPadding(activity.dp(10),0,activity.dp(10),0)
                options.addView(control,LayoutParams(-2,rowHeight))
                quick[value]=control
            }
        }
        options.addView(typeButton,LayoutParams(0,rowHeight,1f))
        options.addView(scopeButton,LayoutParams(0,rowHeight,1f))
        panel.addView(options)
        panel.addView(filters)
        panel.addView(list,LayoutParams(-1,0,1f))
        panel.addView(progress)
        search.setOnEditorActionListener { _,action,_->
            if(action!=EditorInfo.IME_ACTION_SEARCH)false else {
                hideKeyboard()
                repository.live.remember(origin,term())
                list.requestFocus()
                true
            }
        }
        host.push(panel) {
            generation++
            job?.cancel()
            voiceLauncher?.unregister()
            panel.tag=null
            dialog?.dismiss()
            list.adapter=null
        }
        search.setText(initial)
        search.setSelection(search.length())
        panel.post { if(host.currentView===panel && !mobile)search.requestFocus() }
    }

    private fun selectChannel(channel:Channel) {
        repository.live.remember(origin,term())
        repository.live.selectGroupForZap(channel.sourceId,selected.group,ignoreFilters)
        host.back()
        watch(channel)
    }

    private fun openGroup(source:String,name:String) {
        repository.live.remember(origin,term())
        if(source==origin && !source.isBuiltinTv && !ignoreFilters &&
            repository.live.quality(source)==null && repository.live.market(source)==null) {
            host.back()
            applyToCatalog("",name)
        } else {
            // Search across lists without replacing the user's selected list on return.
            keepStep()
            hideKeyboard()
            selected=SearchScope(source,name)
            mode=Matches.CHANNELS
            search.setText("")
        }
    }

    private fun fill(value:String) {
        search.setText(value)
        search.setSelection(search.length())
        search.requestFocus()
    }

    private fun history() {
        val terms=repository.live.history(origin)
        if(terms.isNotEmpty()) {
            results.append(LiveResult("Ricerche recenti"))
            terms.take(3).forEach { value->results.append(LiveResult(value){ fill(value) }) }
        }
        results.append(LiveResult("Nella guida TV"))
        results.append(LiveResult(Matches.STARTED.label,"Programmi iniziati negli ultimi 15 minuti"){switch(Matches.STARTED)})
        results.append(LiveResult(Matches.SOON.label){switch(Matches.SOON)})
        results.append(LiveResult(Matches.NOW.label){switch(Matches.NOW)})
        results.append(LiveResult(Matches.NEXT.label,"Il prossimo programma per ogni canale"){switch(Matches.NEXT)})
        if(terms.size>3) {
            results.append(LiveResult("Altre ricerche recenti"))
            terms.drop(3).forEach { value->results.append(LiveResult(value){ fill(value) }) }
        }
        if(terms.isNotEmpty())results.append(LiveResult("Cancella cronologia") { repository.live.clearHistory(origin);refresh() })
    }

    private fun showFilters(requested:List<String>) {
        val active=requested.mapNotNull { id ->
            val choices=listOfNotNull(repository.live.quality(id)?.let(LiveMatching::qualityLabel),
                repository.live.market(id)?.uppercase(Locale.ROOT))
            if(choices.isEmpty())null else
                (if(selected.source==null)sourceName(id)+" · " else "")+choices.joinToString(" · ")
        }
        filters.visibility=if(active.isEmpty() || mode==Matches.GROUPS)View.GONE else View.VISIBLE
        if(active.isEmpty())ignoreFilters=false
        if(filters.visibility!=View.VISIBLE)return
        val applied=active.joinToString("   /   ")
        filterSummary.text=if(ignoreFilters)"Filtri sospesi" else applied
        filterSummary.contentDescription=if(ignoreFilters)"Filtri sospesi · $applied" else "Filtri attivi · $applied"
        filterAction.text=if(ignoreFilters)"Riapplica filtri" else "Cerca senza filtri"
        filterAction.contentDescription="${filterAction.text} · $applied"
        if(active.size>1)filterSummary.setOnClickListener {
            dialog?.dismiss()
            dialog=navigationAlert(activity).setTitle("Filtri per lista").setMessage(active.joinToString("\n"))
                .setPositiveButton("Chiudi",null).show()
        } else filterSummary.setOnClickListener(null)
        filterSummary.isClickable=active.size>1
        filterSummary.isFocusable=active.size>1
        filterSummary.background=if(active.size>1)TvStyle.focusBackground(activity) else null
    }

    private fun refresh(typing:Boolean=false,paging:Boolean=false) {
        job?.cancel()
        val version=++generation
        val text=term()
        if(typing)byNumber=true
        if(!paging) { at=System.currentTimeMillis();offset=0 }
        val numeric=liveNumber(text)
        val exact=byNumber && numeric!=null
        recentButton?.visibility=if(repository.live.history(origin).isNotEmpty())View.VISIBLE else View.GONE
        allLists?.visibility=if(sources.size>1 && selected.source!=null)View.VISIBLE else View.GONE
        listFilters?.apply {
            val id=selected.source
            visibility=if(id==null)View.GONE else View.VISIBLE
            contentDescription=id?.let { "Qualità e lingua della lista · ${sourceName(it)}" }
        }
        clear.visibility=if(search.length()==0)View.GONE else View.VISIBLE
        quick.forEach { (type,button)->TvStyle.setButtonSelected(button,type==mode) }
        typeButton.text=when {
            !mobile && mode in quick -> "Altri filtri"
            mode==Matches.ALL -> "Filtra · Tutto"
            mode==Matches.SOON -> "Entro 15 min"
            else -> mode.label
        }
        typeButton.contentDescription="Filtra risultati · ${mode.label}"
        scopeButton.text=selected.group ?: selected.source?.let(::sourceName) ?: "Tutte le liste"
        scopeButton.contentDescription="Dove cercare · ${scopeButton.text}"
        scopeButton.visibility=if(selected.group==null && originalGroup==null && sources.size==1)View.GONE else View.VISIBLE
        if(list.hasFocus())typeButton.requestFocus()
        results.clear()
        list.scrollToPosition(0)
        progress.visibility=View.GONE
        progress.text="Cerco…"
        progress.visibility=View.VISIBLE
        val requested=selected.source?.let { listOf(it) } ?: sources.keys.sortedBy { it!=origin }
        showFilters(requested)
        anyGuide=false
        if(mode==Matches.ALL && text.isBlank()) { progress.visibility=View.GONE;history();return }
        val sections=if(mode!=Matches.ALL)listOf(mode) else buildList {
            add(Matches.CHANNELS)
            if(!exact)add(Matches.GROUPS)
            if(!exact && text.length>=2) { add(Matches.NOW);add(Matches.NEXT) }
        }
        job=scope.launch {
            try {
                if(typing)delay(if(exact)65 else 150)
                var any=false
                var errors=false
                for(kind in sections) {
                    if(kind==Matches.NOW && mode==Matches.ALL)delay(160)
                    if(version!=generation)return@launch
                    progress.text=if(kind.time!=null)"Cerco nella guida…" else "Cerco nei canali…"
                    for(id in requested) {
                        try {
                            val items=load(kind,id,text,exact)
                            currentCoroutineContext().ensureActive()
                            if(version!=generation)return@launch
                            if(items.isNotEmpty()) {
                                results.append(items)
                                any=true
                            }
                        } catch(cancelled:CancellationException) {
                            throw cancelled
                        } catch(_:Exception) {
                            errors=true
                        }
                    }
                    if(kind==Matches.CHANNELS) {
                        if(exact)results.append(LiveResult("Cerca anche nel nome","Mostra le corrispondenze con «$text»"){switch(Matches.ALL,exact=false,expand=true)})
                        if(!any && !exact && text.length>=3 && !errors) {
                            try { suggest(text) }
                            catch(cancelled:CancellationException) { throw cancelled }
                            catch(_:Exception) { /* Optional local suggestions never replace a valid group or guide match. */ }
                        }
                        if(selected.source==origin && mode!=Matches.GROUPS && text.isNotBlank() && any && byNumber && !ignoreFilters) {
                            results.append(LiveResult("Mostra in Canali","Mantieni ricerca e gruppo") {
                                repository.live.remember(origin,text)
                                host.back()
                                applyToCatalog(text,selected.group)
                            })
                        }
                    }
                }
                if(version!=generation)return@launch
                if(errors)results.append(LiveResult("Riprova la ricerca","Alcuni risultati non sono disponibili"){ refresh() })
                if(!any && !errors) {
                    results.append(LiveResult(when {
                        mode.time!=null -> guideMessage()
                        exact && mode!=Matches.GROUPS -> "Nessun canale con il numero $numeric"
                        else -> "Nessun risultato"
                    }))
                }
                if(!any || text.isNotEmpty()) {
                    if(selected.group!=null)results.append(LiveResult("Cerca in tutti i gruppi") {
                        selectScope(SearchScope(selected.source))
                    })
                    if(selected.source!=null && sources.size>1)results.append(LiveResult("Cerca in tutte le liste") {
                        selectScope(SearchScope(null))
                    })
                }
            } catch(cancelled:CancellationException) {
                currentCoroutineContext().ensureActive()
                if(version==generation)results.append(LiveResult("Aggiorna i risultati","La lista è cambiata."){refresh()})
            } finally {
                if(version==generation)progress.visibility=View.GONE
            }
        }
    }

    private suspend fun suggest(text:String) {
        val history=repository.live.history(origin)+repository.live.pinned(origin)
        val id=selected.source
        val group=selected.group
        val suggestions=withContext(Dispatchers.IO) {
            val sample=when {
                id==null -> emptyList()
                id.isBuiltinTv -> repository.searchableBuiltins(group,ignoreFilters).map { it.name }
                else -> repository.liveChannelMatches(id,group,"",false,0,32,ignoreFilters).rows.map { it.name }
            }
            liveSuggestions(text,history.asSequence()+sample.asSequence())
        }
        for(value in suggestions)results.append(LiveResult("Forse cercavi «$value»?"){keepStep();fill(value)})
    }

    private fun guideMessage():String {
        val statuses=guide.personal.state.value.filter { selected.source==null || it.sourceId==selected.source }
        val status=statuses.singleOrNull()?.takeIf { selected.source!=null }
        return when {
            statuses.any { it.refreshing } -> "La guida si sta aggiornando. Riprova tra poco."
            !anyGuide -> "Guida non disponibile. Controlla la guida della lista."
            status?.matched==0 -> "Nessun canale associato alla guida. Controlla la guida della lista."
            else -> "Nessun programma trovato nella guida disponibile."
        }
    }

    private suspend fun load(kind:Matches,id:String,text:String,exact:Boolean):List<LiveResult> {
        val group=selected.group
        val preview=mode==Matches.ALL || selected.source==null
        val size=if(preview)if(kind==Matches.CHANNELS)5 else 3 else 40
        val skip=offset
        val instant=at
        val source=sourceName(id)
        val rows=mutableListOf<LiveResult>()
        val page:LiveSearchSlice<*> = when(kind) {
            Matches.CHANNELS -> withContext(Dispatchers.IO) {
                repository.liveChannelMatches(id,group,text,exact,skip,size,ignoreFilters)
            }.also { page->
                page.rows.forEach { channel->
                    val label=channelLabel(channel)
                    val detail=listOfNotNull(source,channel.groups.firstOrNull() ?: channel.group.takeIf(String::isNotBlank)).joinToString(" · ")
                    rows+=LiveResult(label,detail,text){selectChannel(channel)}
                }
            }
            Matches.GROUPS -> withContext(Dispatchers.IO) {
                repository.liveGroupMatches(id,text,skip,size)
            }.also { page->
                page.rows.forEach { (name,count)->
                    rows+=LiveResult(name,"$source · $count ${if(count==1)"canale" else "canali"}",text) { openGroup(id,name) }
                }
            }
            else -> withContext(Dispatchers.IO) {
                repository.liveSchedule(guide,id,group,text,requireNotNull(kind.time),instant,skip,size,ignoreFilters=ignoreFilters)
            }.also { page->
                if(page.guideAvailable)anyGuide=true
                page.rows.forEach { hit-> rows+=programme(hit,source,text) }
            }
        }
        if(rows.isEmpty() && skip==0)return emptyList()
        val numbered=kind==Matches.CHANNELS && exact
        val heading=if(numbered)"Numero esatto" else kind.label
        val count=page.total?.takeUnless { numbered && it==1 }?.let { " · $it" }.orEmpty()
        val prefix=if(selected.source==null)" · $source" else ""
        return buildList {
            add(LiveResult("$heading$prefix$count"))
            if(skip>0)add(LiveResult("Risultati precedenti") {switch(kind,id,(skip-size).coerceAtLeast(0))})
            addAll(rows)
            if(page.more)add(LiveResult(if(preview)"Mostra altri risultati" else "Risultati successivi",kind.label+prefix){
                switch(kind,id,if(preview)0 else skip+size,expand=preview)
            })
        }
    }

    private fun channelLabel(channel:Channel)=channel.displayNumber?.let { "$it · ${channel.name}" } ?: channel.name

    private fun programme(hit:LiveProgrammeHit,source:String,text:String):LiveResult {
        val prefix=if(day.format(Date(hit.start))==day.format(Date(at)))"" else day.format(Date(hit.start))+" · "
        val clock=prefix+time.format(Date(hit.start))+"–"+time.format(Date(hit.end))
        val label=channelLabel(hit.channel)
        return LiveResult(hit.title,"$clock · $label · $source",text) {
            if(hit.start>System.currentTimeMillis()) {
                val item=DiscoveryProgramme(hit.channel,Programme(hit.title,hit.start,hit.end))
                val alert=if(reminders.contains(item))"Rimuovi avviso" else "Avvisami prima dell’inizio"
                dialog=navigationAlert(activity).setTitle(hit.title)
                    .setMessage("$label · $clock\nIl programma deve ancora iniziare.")
                    .setNeutralButton(alert) { _,_->
                        val saved=reminders.toggle(item,System.currentTimeMillis())
                        val message=if(saved)"Avviso salvato. Lo vedrai mentre Lume TV è aperta." else "Avviso non attivo."
                        Toast.makeText(activity,message,Toast.LENGTH_SHORT).show()
                    }
                    .setPositiveButton("Guarda la diretta") { _,_-> selectChannel(hit.channel) }
                    .setNegativeButton("Indietro",null).show()
            } else selectChannel(hit.channel)
        }
    }
}
