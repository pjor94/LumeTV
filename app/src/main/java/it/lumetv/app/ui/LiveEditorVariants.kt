package it.lumetv.app.ui

import android.app.AlertDialog
import it.lumetv.app.data.*
import it.lumetv.core.BUILTIN_TV_SOURCE
import it.lumetv.core.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun variantLabel(row:Channel)=listOfNotNull(
    row.displayNumber?.toString(),
    row.name,
    row.groups.firstOrNull(),
).joinToString(" · ")

internal fun LiveEditor.manageVariants(channel:Channel,playback:Boolean=false) {
    val source=channel.sourceId
    read("Cerco le varianti di ${channel.name}…",{repository.liveVariants(channel)}){matches->
        val entries=edits.entries(source)
        val grouped=matches.any {entries[it.id]?.hiddenVariant==true}
        if(matches.size<2 && (!grouped || playback)){
            notifyUser("Nessuna altra variante in questa lista.")
            return@read
        }
        val ordered=matches.sortedByDescending {LiveMatching.quality(it.name)}
        val labels=ordered.map(::variantLabel)
        val preferred=ordered.firstNotNullOfOrNull {entries[it.id]?.variant} ?: channel.id
        fun canChange():Boolean {
            if(ordered.any {locks.locked(it)}){
                notifyUser("Prima disattiva il blocco con PIN delle varianti.")
                return false
            }
            if(ordered.any {repository.personalization.isHidden(it)} || edits.entries(source)!=entries){
                notifyUser("La lista è cambiata. Riapri le varianti.")
                return false
            }
            return true
        }
        fun separate(){
            if(!canChange())return
            save("Varianti separate"){
                edits.setAll(source,ordered.associate {it.id to edits.entry(source,it.id).copy(variant=null,hiddenVariant=false)})
            }
        }
        fun group(primary:Channel) {
            if(!canChange())return
            confirm("Raggruppare ${ordered.size} varianti?",
                "Resterà visibile ${primary.name}. Le altre saranno disponibili da Varianti e qualità. Puoi separarle in qualsiasi momento.",
                "Raggruppa"){
                if(!canChange())return@confirm
                save("Variante preferita · ${primary.name}"){
                    edits.setAll(source,ordered.associate {row->
                        val other=row.id!=primary.id
                        row.id to edits.entry(source,row.id).copy(variant=primary.id.takeIf {other},hiddenVariant=other)
                    })
                }
            }
        }
        fun watch(){
            val choices=ordered.filter {it.id!=channel.id}
            if(choices.isEmpty()){notifyUser("Nessuna altra variante in questa lista.");return}
            select("Guarda un’altra variante",choices.map(::variantLabel),-1){index->
                if(repository.personalization.isHidden(choices[index])) {
                    notifyUser("La variante è stata nascosta.")
                    return@select
                }
                if(!playback && host.isOpen)host.back()
                play(choices[index])
            }
        }
        if(playback)watch()
        else if(ordered.size==1){
            confirm("Variante preferita non disponibile","Vuoi mantenere visibile ${channel.name} anche quando torna la variante preferita?",
                "Separa",::separate)
        }
        else {
            val actions=mutableListOf<Pair<String,()->Unit>>()
            actions+="Guarda un’altra variante" to ::watch
            actions+=(if(grouped)"Cambia variante preferita" else "Raggruppa e scegli la preferita") to {
                select("Variante da mostrare",labels,ordered.indexOfFirst {it.id==preferred}){index->group(ordered[index])}
            }
            if(grouped)actions+="Mostra tutte le varianti" to ::separate
            options("${channel.name} · ${matches.size} varianti",actions)
        }
    }
}

/** Build only a preview. The user must choose which proposals to save. */
internal fun LiveEditor.numbering(source:String) {
    read("Carico la numerazione italiana…",{
        repository.backupBuiltins().filter {it.sourceId==BUILTIN_TV_SOURCE && !it.isRadio && !it.isVod}
    }) {reference->
        val regionals=reference.filter {it.name.startsWith("Rai 3 TGR ",true)}.map {it.name}.sorted()
        val choices=listOf("Rai 3 nazionale")+regionals
        fun preview(region:String?) {
            val stored=edits.entries(source)
            val hidden=repository.personalization.hiddenIds
            val skip=stored.filterValues {it.hiddenVariant && it.variant !in hidden}.keys
            val version=repository.personal.state.value.firstOrNull {it.id==source}?.revision
            read("Confronto i nomi con il catalogo italiano…",{
                if(source.startsWith("user_"))repository.personal.numberingPreview(source,reference,region,skip)
                else withContext(Dispatchers.Default){
                    val wizard=ItalianNumbering(reference,region)
                    for(row in repository.personalization.visible(reference))if(row.id !in skip)
                        wizard.accept(row.id,row.name,row.displayNumber)
                    wizard.result()
                }
            }) proposal@{proposals->
                val valid=proposals.filter {it.number in 1..999999}
                if(valid.isEmpty()){
                    notifyUser("Nessuna corrispondenza con i canali italiani. Numeri invariati.")
                    return@proposal
                }
                val occupied=stored.values.mapNotNull {it.number}.toSet()
                val checked=BooleanArray(valid.size){i->
                    val p=valid[i]
                    stored[p.id]?.number==null && p.number !in occupied
                }
                val names=valid.map {p->
                    val old=stored[p.id]?.number ?: p.previous
                    val note=if(p.number in occupied && stored[p.id]?.number!=p.number)" · già assegnato" else ""
                    "${p.number} · ${p.name}"+(old?.takeIf {it!=p.number}?.let {" (ora $it)"} ?: "")+note
                }.toTypedArray()
                val window=AlertDialog.Builder(activity).setTitle("Anteprima italiana · ${names.size} canali")
                    .setMultiChoiceItems(names,checked){_,i,value->checked[i]=value}
                    .setNegativeButton("Annulla",null).setPositiveButton("Applica",null).show()
                window.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val chosen=valid.filterIndexed {index,_->checked[index]}
                    if(chosen.isEmpty()){
                        notifyUser("Seleziona almeno un canale.")
                        return@setOnClickListener
                    }
                    val currentVersion=repository.personal.state.value.firstOrNull {it.id==source}?.revision
                    if(currentVersion!=version || edits.entries(source)!=stored) {
                        window.dismiss()
                        notifyUser("La lista è cambiata. Riapri l’anteprima.")
                        return@setOnClickListener
                    }
                    val updates=chosen.associate {p->p.id to p.number}
                    val used=updates.values.toSet()
                    val collisions=stored.filter { (id,item)->id !in updates && item.number in used }
                    fun applySelection(){
                        window.dismiss()
                        save("Numerazione applicata a ${chosen.size} canali",0){
                            val changes=collisions.mapValues {it.value.copy(number=null)}+
                                updates.mapValues {(id,number)->edits.entry(source,id).copy(number=number)}
                            edits.setAll(source,changes)
                            live.setOrder(source,LiveOrder.NUMBER)
                        }
                    }
                    if(collisions.isEmpty())applySelection()
                    else confirm("Numeri già assegnati","Ripristinare il numero originale di ${collisions.size} canali e applicare le nuove assegnazioni?",
                        "Applica",::applySelection)
                }
            }
        }
        val explanation="Confronta i nomi con il catalogo Lume e propone la qualità migliore indicata. Scegli l’edizione di Rai 3 e verifica i numeri prima di salvare. I canali non riconosciuti restano in lista."
        confirm("Numerazione italiana",explanation,"Continua"){
            if(regionals.isEmpty())preview(null)
            else select("Edizione di Rai 3, se disponibile",choices,0){index->preview(regionals.getOrNull(index-1))}
        }
    }
}
