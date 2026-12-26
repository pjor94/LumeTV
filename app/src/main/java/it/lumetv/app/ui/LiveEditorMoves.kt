package it.lumetv.app.ui

import android.app.AlertDialog
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import it.lumetv.app.data.*
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.core.BUILTIN_TV_SOURCE
import it.lumetv.core.Channel
import it.lumetv.core.MediaKind

internal fun LiveEditor.move(channel:Channel,group:String?,top:Boolean) {
    val source=channel.sourceId
    val query=live.query(PersonalCatalogQuery(source=source,kind=MediaKind.TV,group=group,limit=1))
        .copy(order=LiveOrder.CUSTOM,quality=null,market=null)
    read("Cerco la posizione nella lista…",{
        if(channel.isPersonal){
            val first=repository.personal.catalog(query)
            val position=repository.personal.catalogPosition(channel,query=query)
            // catalogPosition also returns zero for a stale selection after a refresh.
            val missing=position==0 && first.rows.firstOrNull()?.id!=channel.id
            (if(missing)-1 else position) to first.total
        }else{
            val rows=builtinChannels(query)
            rows.indexOfFirst {it.id==channel.id} to rows.size
        }
    }) { (index,count)->
        if(index !in 0 until count){
            notifyUser("Canale non presente nella selezione. Riprova in Tutti.")
            return@read
        }
        val origin=index+1
        val label=group ?: sourceName(source)
        fun apply(target:Int) {
            save("${channel.name} · Posizione $target",target-1){
                edits.move(source,channel.id,target,group,origin)
            }
        }
        if(top){
            apply(1)
            return@read
        }
        val row=LinearLayout(activity).apply {
            gravity=Gravity.CENTER_VERTICAL
            setPadding(activity.dp(12),0,activity.dp(12),0)
        }
        val field=EditText(activity).apply {
            contentDescription="Posizione"
            inputType=InputType.TYPE_CLASS_NUMBER
            filters=arrayOf(InputFilter.LengthFilter(7))
            imeOptions=EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            gravity=Gravity.CENTER
            setSingleLine()
            setText(origin.toString())
            minimumHeight=activity.dp(48)
        }
        fun step(amount:Int) {
            val value=field.text.toString().toIntOrNull() ?: origin
            field.setText((value+amount).coerceIn(1,count).toString())
            field.selectAll()
        }
        row.addView(CatalogPanelStyle.button(activity,mobile,"Su"){step(-1)},LayoutParams(-2,-2))
        row.addView(field,LayoutParams(0,-2,1f))
        row.addView(CatalogPanelStyle.button(activity,mobile,"Giù"){step(1)},LayoutParams(-2,-2))
        val window=AlertDialog.Builder(activity).setTitle("Sposta ${channel.name}")
            .setMessage("$label · Ordine personalizzato\nPosizione da 1 a $count. Il numero sul telecomando rimane invariato.")
            .setView(row).setPositiveButton("Salva",null).setNegativeButton("Annulla",null).show()
        val ok=window.getButton(AlertDialog.BUTTON_POSITIVE)
        ok.setOnClickListener {
            val target=field.text.toString().toIntOrNull()
            if(target==null || target !in 1..count) {
                field.error="Scegli una posizione da 1 a $count"
                field.requestFocus()
            } else {
                window.dismiss()
                apply(target)
            }
        }
        field.setOnEditorActionListener {_,action,_ ->if(action==EditorInfo.IME_ACTION_DONE)ok.performClick() else false}
        field.requestFocus()
        field.selectAll()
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
            save("Canale ripristinato"){repository.personalization.restore(row.id)}
        }
    }
    fun reload(text:String) {
        val matches=if(text.isBlank())channels else channels.filter {it.name.contains(text,ignoreCase=true)}
        picker.bind(text){offset->
            matches.subList(offset.coerceAtMost(matches.size),(offset+50).coerceAtMost(matches.size)) to matches.size
        }
    }
    lateinit var search:EditText
    search=CatalogPanelStyle.search(activity,"Cerca nei nascosti"){reload(search.text.toString())}
    panel.addView(search,LayoutParams(-1,-2))
    panel.addView(picker.view,LayoutParams(-1,0,1f))
    host.push(panel,picker::close)
    reload("")
}
