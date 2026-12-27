package it.lumetv.app.ui

import it.lumetv.app.data.*
import it.lumetv.core.BUILTIN_TV_SOURCE
import it.lumetv.core.Channel
import it.lumetv.core.MediaKind

private fun isBuiltin(source:String)=source=="builtin" || source==BUILTIN_TV_SOURCE

/** Check a single proposed group without ever fetching the 200k-channel list. */
private fun LiveEditor.groupName(source:String,initial:String="",save:(String)->Unit) {
    input(if(initial.isBlank())"Nome del nuovo gruppo" else "Rinomina gruppo",initial,80,false){value->
        val name=value ?: return@input
        if(name==initial)return@input
        read("Verifico il nome…",{
            val state=edits.layout(source)
            locks.groupLocked(source,name) || name in state.groups || name in state.aliases || name in live.hidden(source) ||
                name in setOf("Tutti","Tutti i gruppi","Preferiti","Recenti") ||
                if(isBuiltin(source))repository.backupBuiltins().any {!it.isRadio && (it.family==name || name in it.groups)}
                else repository.personal.liveGroups(PersonalCatalogQuery(source=source,kind=MediaKind.TV,
                    includeHidden=true,limit=1),names=setOf(name)).second>0
        }) {taken->
            if(taken)notifyUser("Nome già in uso. Scegline un altro.")
            else save(name)
        }
    }
}

internal fun LiveEditor.createGroup(source:String,channel:Channel?=null,includes:Set<String> = emptySet()) {
    groupName(source) {name->
        if(includes.any {locks.groupLocked(source,it)} || channel!=null && locks.locked(channel)){
            notifyUser("Prima disattiva il blocco con PIN del canale o del gruppo.")
            return@groupName
        }
        save(if(channel==null)"Gruppo creato · $name" else "${channel.name} aggiunto a $name"){
            edits.group(source,name,includes)
            if(channel!=null) {
                val entry=edits.entry(source,channel.id)
                edits.set(source,channel.id,entry.copy(groups=entry.groups+name))
            }
            if(includes.isNotEmpty()){
                // Merging two personal groups also includes their direct, sparse memberships.
                val linked=edits.entries(source).filterValues {item->item.groups.any(includes::contains)}
                    .mapValues {(_,entry)->entry.copy(groups=entry.groups+name)}
                if(linked.isNotEmpty())edits.setAll(source,linked)
            }
        }
    }
}

internal fun LiveEditor.membership(channel:Channel) {
    val source=channel.sourceId
    if(locks.locked(channel)){
        notifyUser("Prima disattiva il blocco con PIN del canale o del gruppo.")
        return
    }
    val names=edits.layout(source).merged.keys.sorted()
    val current=edits.entry(source,channel.id)
    val items=mutableListOf<Pair<String,()->Unit>>()
    items+="Crea gruppo e aggiungi" to {createGroup(source,channel)}
    for(name in names){
        val add=name !in current.groups
        items+=(if(add)"Aggiungi a $name" else "Rimuovi da $name") to {
            if(locks.groupLocked(source,name))notifyUser("Prima disattiva il blocco con PIN del gruppo.")
            else save(if(add)"Aggiunto a $name" else "Rimosso da $name"){
                val item=edits.entry(source,channel.id)
                edits.set(source,channel.id,item.copy(groups=if(add)item.groups+name else item.groups-name))
            }
        }
    }
    options("Gruppi di ${channel.name}",items)
}

internal fun LiveEditor.hideChannels(rows:List<Channel>) {
    require(rows.none {it.isRadio || it.isVod})
    val hidden=rows.map {HiddenChannel(it.id,it.sourceId,it.name.take(160),it.kind)}
    save(if(rows.size==1)"Canale nascosto" else "${rows.size} canali nascosti",
        reverse={repository.personalization.changeLiveHidden(hidden,false)}) {
        repository.personalization.changeLiveHidden(hidden,true)
    }
}

internal fun LiveEditor.batchActions(rows:List<Channel>,source:String,group:String?,finish:()->Unit) {
    if(rows.isEmpty() || rows.any {it.isRadio || it.isVod ||
            it.sourceId!=source && !(isBuiltin(source) && isBuiltin(it.sourceId))})return
    val label=if(rows.size==1)"1 canale" else "${rows.size} canali"
    fun add(name:String,create:Boolean) {
        if(locks.groupLocked(source,name) || rows.any(locks::locked)){
            notifyUser("Prima disattiva il blocco con PIN del canale o del gruppo.")
            return
        }
        finish()
        save("Gruppo aggiornato · $name") {
            val entries=edits.entries(source)
            val updates=rows.associate { row->
                val old=entries[row.id] ?: LiveEdit()
                row.id to old.copy(groups=old.groups+name)
            }
            edits.setAll(source,updates,newGroup=name.takeIf {create})
        }
    }
    val actions=mutableListOf<Pair<String,()->Unit>>()
    actions+="Sposta in ordine di selezione" to {moveSelection(rows,group,false,finish)}
    actions+="Aggiungi a un gruppo" to {
        val names=edits.layout(source).merged.keys.sorted()
        select("Aggiungi $label",listOf("Crea un gruppo")+names,-1) {index->
            if(index==0)groupName(source){add(it,true)} else add(names[index-1],false)
        }
    }
    actions+="Nascondi" to {
        confirm("Nascondere $label?","I canali saranno nascosti in tutti i gruppi di questa lista.","Nascondi") {
            finish()
            hideChannels(rows)
        }
    }
    options("$label · ${group ?: sourceName(source)}",actions)
}

internal fun LiveEditor.chooseGroup(source:String,choose:(String?)->Unit) {
    if(!mobile) {
        openTvLiveGroups(activity,scope,host,repository,source,onChange=::groupsUpdated) {name->
            choose(name.takeIf(String::isNotBlank))
        }
    } else if(isBuiltin(source)){
        read("Carico i gruppi…",{
            val rows=repository.personalization.visible(repository.backupBuiltins()).filter { !it.isRadio && !it.isVod }
            val groups=rows.flatMap {row->listOf(row.family)+edits.apply(row).groups}.distinct()
            (groups+edits.groups(source).keys).distinct().filterNot {it in live.hidden(source)}
        }) {names->
            select("Scegli il gruppo",listOf("Tutti i gruppi")+names,-1){index->choose(names.getOrNull(index-1))}
        }
    } else openLiveGroups(activity,scope,host,repository.personal,
        PersonalCatalogQuery(source=source,kind=MediaKind.TV,editsKey=edits.export(source))) {name->
        choose(name.takeIf(String::isNotBlank))
    }
}

internal fun LiveEditor.manageGroups(source:String) {
    val items=mutableListOf<Pair<String,()->Unit>>()
    items+="Crea gruppo" to {createGroup(source)}
    items+="Scegli un gruppo della lista" to {
        chooseGroup(source){name->if(name!=null)groupOptions(source,name)}
    }
    val custom=edits.layout(source).groups.keys
    if(custom.isNotEmpty())items+="Gruppi personali e rinominati" to {
        val names=custom.sorted()
        select("Gruppi personali e rinominati",names,-1){groupOptions(source,names[it])}
    }
    val hidden=live.hidden(source)
    if(hidden.isNotEmpty())items+="Gruppi nascosti" to {
        select("Mostra di nuovo",hidden,-1){i->save("Gruppo visibile"){live.hide(source,hidden[i],false)}}
    }
    options("Gestisci gruppi",items)
}

private fun LiveEditor.groupOptions(source:String,name:String) {
    val items=mutableListOf<Pair<String,()->Unit>>()
    val locked=locks.groupLocked(source,name)
    val alias=edits.aliases(source).entries.firstOrNull {it.value==name}
    val original=alias?.key
    val isCustom=name in edits.layout(source).merged
    items+="Apri nell’editor" to {applyGroup(name)}
    items+="Ordina canali nel gruppo" to {order(source,name)}
    items+=(if(locked)"Rimuovi blocco con PIN" else "Blocca con PIN") to {lockGroup(source,name)}
    if(!locked){
        // Built-in families are navigation labels, never rename their stable filter keys.
        if(!isBuiltin(source) || isCustom)items+="Rinomina gruppo" to {
            groupName(source,name){replacement->
                save("Gruppo rinominato"){
                    edits.renameGroup(source,name,replacement)
                    groupReplaced(name,replacement)
                }
            }
        }
        items+="Unisci con un altro gruppo" to {
            chooseGroup(source) {other->
                if(other==name || other==null)notifyUser("Scegli due gruppi diversi.")
                else if(locks.groupLocked(source,other))notifyUser("Prima disattiva il blocco del gruppo.")
                else createGroup(source,includes=linkedSetOf(name,other))
            }
        }
        if(isCustom || original!=null){
            val action=if(isCustom)"Elimina gruppo personale" else "Ripristina nome"
            items+=action to {
                confirm(action,"I canali rimarranno nella lista originale.","Conferma"){
                    save("Gruppo aggiornato"){
                        if(original==null)edits.removeGroup(source,name) else edits.renameGroup(source,name,original)
                        groupReplaced(name,original)
                    }
                }
            }
        }
    }
    val pins=live.pinned(source)
    if(!mobile || !isBuiltin(source)){
        if(name in pins)items+="Rimuovi dai fissati" to {save("Gruppo rimosso dai fissati"){live.savePins(source,pins-name)}}
        else if(pins.size<50)items+="Fissa gruppo" to {save("Gruppo fissato"){live.savePins(source,pins+name)}}
    }
    if(!mobile || !isBuiltin(source) || isCustom)items+="Nascondi gruppo" to {
        save("Gruppo nascosto"){
            live.hide(source,name,true)
            groupReplaced(name,null)
        }
    }
    options(name,items)
}
