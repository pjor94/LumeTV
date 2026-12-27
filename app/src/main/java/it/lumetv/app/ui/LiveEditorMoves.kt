package it.lumetv.app.ui

import android.widget.EditText
import android.widget.LinearLayout.LayoutParams
import it.lumetv.app.data.*
import it.lumetv.core.BUILTIN_TV_SOURCE
import it.lumetv.core.Channel
import it.lumetv.core.MediaKind

internal fun LiveEditor.move(channel:Channel,group:String?,top:Boolean) =
    moveSelection(listOf(channel),group,top) {}

private data class MoveScope(
    val total:Int,
    val positions:Map<String,Int>,
    val slots:Map<String,Int>,
    val window:suspend (Int,Int)->List<Channel>
)

internal fun LiveEditor.moveSelection(rows:List<Channel>,group:String?,top:Boolean,finish:()->Unit) {
    val channel=rows.first()
    val source=channel.sourceId
    val query=live.query(PersonalCatalogQuery(source=source,kind=MediaKind.TV,group=group,limit=1))
        .copy(order=LiveOrder.CUSTOM,quality=null,market=null)
    fun revision()=repository.personal.state.value.firstOrNull { it.id==source && it.enabled }?.revision
    val version=revision()
    val hidden=repository.personalization.hiddenIds
    read("Cerco la posizione nella lista…",{
        if(channel.isPersonal){
            val total=repository.personal.catalog(query).total
            val (positions,slots)=repository.personal.liveMovePositions(rows,query)
            MoveScope(total,positions,slots) {offset,count->
                repository.personal.catalog(query.copy(offset=offset,limit=count)).rows
            }
        }else{
            val all=builtinChannels(query)
            val index=all.mapIndexed { i,row->row.id to i }.toMap()
            val active=edits.layout(source).slots(group).filterKeys {it in index}
            val slots=customSlots(active,all.size).entries.associate { (index,id)->id to index+1 }
            MoveScope(all.size,index,slots) {offset,count->
                all.subList(offset.coerceAtMost(all.size),(offset+count).coerceAtMost(all.size))
            }
        }
    }) { context->
        val origins=rows.associate {it.id to ((context.positions[it.id] ?: -1)+1)}
        if(origins.size!=rows.size || origins.values.distinct().size!=rows.size ||
            origins.values.any {it !in 1..context.total}){
            notifyUser("Selezione non più disponibile. Riprova in Tutti.")
            return@read
        }
        val label=if(rows.size==1)channel.name else "${rows.size} canali"
        fun apply(target:Int) {
            if(version!=revision() || (channel.isPersonal && version==null) ||
                edits.export(source)!=query.editsKey || hidden!=repository.personalization.hiddenIds){
                notifyUser("La lista è cambiata. Riapri lo spostamento.")
                return
            }
            finish()
            save("$label · Posizione $target",target-1){
                edits.insert(source,group,LiveInsertion(origins,target),context.slots)
            }
        }
        if(top)apply(1)
        else LiveEditorMovePreview(this,rows,group,origins,context.total,context.window,::apply).show()
    }
}

internal fun LiveEditor.assign(channel:Channel) {
    val source=channel.sourceId
    val current=edits.entry(source,channel.id)
    input("Numero sul telecomando",channel.displayNumber?.toString().orEmpty(),6,true,current.number!=null){text->
        val number=text?.toInt()
        fun assignNumber() {
            save(if(number==null)"Numero originale ripristinato" else "Numero $number assegnato"){
                val changes=mutableMapOf(channel.id to edits.entry(source,channel.id).copy(number=number))
                if(number!=null)edits.entries(source).forEach {(id,item)->
                    if(id!=channel.id && item.number==number)changes[id]=item.copy(number=null)
                }
                edits.setAll(source,changes)
            }
        }
        if(number==null)assignNumber()
        else read("Verifico il numero…",{
            val q=PersonalCatalogQuery(source=source,kind=MediaKind.TV,number=number,limit=2,
                includeHidden=true,includeVariants=true,editsKey=edits.export(source))
            val rows=if(channel.isPersonal)repository.personal.catalog(q).rows
                else repository.backupBuiltins().filter { !it.isRadio && !it.isVod }.map(edits::apply).filter {it.displayNumber==number}
            rows.firstOrNull {it.id!=channel.id}?.name
        }) {existing->
            if(existing==null)assignNumber()
            else confirm("Il numero $number è già in uso",
                "Con il telecomando, ${channel.name} avrà la precedenza su $existing. Il canale attuale resterà nella lista.",
                "Assegna",::assignNumber)
        }
    }
}

internal fun LiveEditor.order(source:String,group:String?) {
    val orders=LiveOrder.entries
    val labels=orders.map {it.label}.toMutableList()
    if(group!=null)labels+="Segui ordine della lista"
    select(group ?: "Ordina canali",labels,orders.indexOf(live.order(source,group))){i->
        save("Ordine salvato",0){
            if(i<orders.size)live.setOrder(source,orders[i],group)
            else if(group!=null)edits.setGroupOrder(source,group,null)
        }
    }
}

internal fun LiveEditor.hidden(source:String) {
    val channels=repository.personalization.hidden.filter {it.kind==MediaKind.TV &&
        (it.source==source || source=="builtin" && it.source==BUILTIN_TV_SOURCE)}
    if(channels.isEmpty()){notifyUser("Nessun canale nascosto in questa lista");return}
    val panel=CatalogPanelStyle.column(activity,mobile,"Canali nascosti"){host.back()}
    val picker=ContinuousPicker(activity,scope,mobile,label={it:HiddenChannel ->it.name}){row->
        confirm("Mostrare ${row.name}?", "Il canale tornerà nelle liste in cui è disponibile.","Mostra"){
            host.back()
            save("Canale ripristinato",reverse={repository.personalization.changeLiveHidden(listOf(row),true)}){
                repository.personalization.changeLiveHidden(listOf(row),false)
            }
        }
    }
    fun reload(text:String) {
        val matches=if(text.isBlank())channels else channels.filter {it.name.contains(text,ignoreCase=true)}
        picker.bind(text){offset->
            matches.subList(offset.coerceAtMost(matches.size),(offset+50).coerceAtMost(matches.size)) to matches.size
        }
    }
    lateinit var search:EditText
    search=CatalogPanelStyle.search(activity,"Cerca nei nascosti",fullWidthFocus=!mobile){reload(search.text.toString())}
    panel.addView(search,LayoutParams(-1,-2))
    picker.resultLabel=::resultCount
    panel.addView(picker.view,LayoutParams(-1,0,1f))
    host.push(panel,picker::close)
    reload("")
}
