package it.lumetv.app.ui

import android.app.AlertDialog
import android.content.DialogInterface
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.widget.doAfterTextChanged
import it.lumetv.app.MobileActivity
import it.lumetv.app.data.PersonalPlaylistRepository
import it.lumetv.app.data.VideoProfile
import it.lumetv.app.data.VideoProfiles
import it.lumetv.app.data.VideoQuery
import it.lumetv.app.ui.TvStyle.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

/** Companion navigation must never grant itself consent or act behind a profile/PIN dialog. */
internal class VideoProfileAlert(private val activity:ComponentActivity,title:String):
    AlertDialog.Builder(activity,android.R.style.Theme_Material_Dialog_Alert) {
    init {setTitle(title)}
    override fun show():AlertDialog=super.show().withTvNavigation(activity).also {window=WeakReference(it)}
    companion object {
        private var window:WeakReference<AlertDialog>?=null
        val visible get()=window?.get()?.isShowing==true
    }
}

/** Local video profiles. An active child can only switch after entering the adult PIN. */
internal class VideoProfileDialog private constructor(
    private val activity:ComponentActivity,private val scope:CoroutineScope,private val changed:()->Unit
) {
    companion object {
        fun show(activity:ComponentActivity,scope:CoroutineScope,onChanged:()->Unit) =
            VideoProfileDialog(activity,scope,onChanged).home()
    }
    private val profiles=VideoProfiles.get(activity)
    private val repository=PersonalPlaylistRepository.get(activity)
    private val alive get()=!activity.isFinishing && !activity.isDestroyed
    private fun dialog(title:String)=VideoProfileAlert(activity,title)
    private fun message(text:String){if(alive)Toast.makeText(activity,text,Toast.LENGTH_LONG).show()}
    private fun input(label:String,pin:Boolean=false)=EditText(activity).apply {
        hint=label;contentDescription=label
        setTextColor(TvStyle.white);setHintTextColor(TvStyle.muted)
        minimumHeight=activity.dp(48);setSingleLine()
        filters=arrayOf(InputFilter.LengthFilter(if(pin)8 else 36))
        if(pin){
            inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            isSaveEnabled=false
            if(android.os.Build.VERSION.SDK_INT>=26)importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO
        }
    }
    private fun form(title:String,fields:List<View>,label:String,submit:suspend ()->String?) {
        val content=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL
            setPadding(activity.dp(22),activity.dp(8),activity.dp(22),activity.dp(8))
            fields.forEach {addView(it,LinearLayout.LayoutParams(-1,-2))}
        }
        val error=TvStyle.text(activity,"",14f,TvStyle.white).apply {
            visibility=View.GONE;accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        content.addView(error)
        val window=dialog(title).setView(ScrollView(activity).apply {addView(content)})
            .setPositiveButton(label,null).setNegativeButton("Annulla",null).show()
        val ok=window.getButton(DialogInterface.BUTTON_POSITIVE)
        ok.setOnClickListener {
            if(!ok.isEnabled)return@setOnClickListener
            ok.isEnabled=false;window.setCancelable(false);window.getButton(DialogInterface.BUTTON_NEGATIVE).isEnabled=false
            scope.launch {
                val failure=try {submit()}catch(e:CancellationException){throw e}
                    catch(_:Exception){"Impossibile salvare le modifiche. Riprova."}
                if(failure==null)window.dismiss() else {
                    error.text=failure;error.visibility=View.VISIBLE
                    ok.isEnabled=true;window.setCancelable(true);window.getButton(DialogInterface.BUTTON_NEGATIVE).isEnabled=true
                }
            }
        }
        fields.firstOrNull {it is EditText}?.requestFocus()
    }
    private fun home() {
        if(!alive)return
        val current=profiles.active.value
        val actions=mutableListOf<Pair<String,()->Unit>>()
        for(profile in profiles.list()){
            val label=profile.name+(if(profile.kids)" · Bambini" else "")+(if(profile.id==current.id)" · In uso" else "")
            actions+=label to {if(profile!=current)switch(profile)}
        }
        if(!current.kids){
            if(profiles.list().size<10)actions+="Aggiungi profilo" to {edit(null,false)}
            if(profiles.list().size<10)actions+="Aggiungi profilo bambini" to {
                if(profiles.hasPin)edit(null,true) else pin {edit(null,true)}
            }
            actions+="Gestisci profili" to {manage()}
            actions+=(if(profiles.hasPin)"Cambia PIN bambini" else "Imposta PIN bambini") to {pin {home()}}
            actions+=(if(activity is MobileActivity)"Sincronizza con la TV" else "Sincronizza con il telefono") to {
                VideoSyncDialog.show(activity,scope,changed)
            }
        }
        dialog("Profili Video").setItems(actions.map {it.first}.toTypedArray()){_,index->actions[index].second()}
            .setNegativeButton("Chiudi",null).show()
    }
    private fun switch(profile:VideoProfile) {
        if(!profiles.active.value.kids){
            scope.launch {
                val selected=withContext(Dispatchers.IO){profiles.select(profile.id)}
                if(alive && selected)changed() else message("Impossibile cambiare profilo.")
            }
            return
        }
        val code=input("PIN adulto",true)
        form("Passa a ${profile.name}",listOf(code),"Cambia profilo"){
            val digits=code.text.toString();code.text.clear()
            if(withContext(Dispatchers.IO){profiles.select(profile.id,digits)}) {
                if(alive)changed()
                null
            } else pinError()
        }
    }
    private fun pinError():String {
        val seconds=profiles.lockSeconds
        return if(seconds>0)"Troppi tentativi. Riprova tra $seconds secondi." else "PIN errato. Riprova."
    }
    private fun pin(after:()->Unit) {
        val current=if(profiles.hasPin)input("PIN attuale",true) else null
        val first=input("Nuovo PIN da 4 a 8 cifre",true)
        val second=input("Ripeti il nuovo PIN",true)
        val explanation=TvStyle.text(activity,"Conserva il PIN. Serve per uscire da un profilo bambini su questo dispositivo.",15f,TvStyle.muted)
        form("PIN bambini",listOfNotNull(explanation,current,first,second),"Salva"){
            val previous=current?.text?.toString()
            val digits=first.text.toString()
            when {
                digits.length !in 4..8 -> "Scegli un PIN da 4 a 8 cifre."
                digits!=second.text.toString() -> "I PIN non coincidono."
                else->{
                    try {
                        withContext(Dispatchers.IO){profiles.setPin(digits,previous)}
                        if(alive)after()
                        null
                    }catch(_:IllegalStateException){current?.text?.clear();pinError()}
                }
            }
        }
    }
    private fun manage() {
        val list=profiles.list()
        dialog("Gestisci profili").setItems(list.map {it.name}.toTypedArray()){_,index->
            val profile=list[index]
            val actions=mutableListOf("Modifica nome" to {edit(profile,profile.kids)})
            if(profile.kids)actions+="Categorie consentite" to {categories(profile.name,profile)}
            if(profile.id!=VideoProfiles.DEFAULT && profile.id!=profiles.active.value.id)
                actions+="Elimina profilo" to {remove(profile)}
            dialog(profile.name).setItems(actions.map {it.first}.toTypedArray()){_,i->actions[i].second()}
                .setNegativeButton("Indietro"){_,_->manage()}.show()
        }.setNegativeButton("Indietro"){_,_->home()}.show()
    }
    private fun remove(profile:VideoProfile) {
        dialog("Eliminare ${profile.name}?").setMessage("Perderai la cronologia, le raccolte e i preferiti Video di questo profilo. Le playlist restano disponibili.")
            .setNegativeButton("Annulla",null).setPositiveButton("Elimina"){_,_->
                scope.launch {
                    try {withContext(Dispatchers.IO){profiles.delete(profile.id)};home()}
                    catch(e:CancellationException){throw e}
                    catch(_:Exception){message("Impossibile eliminare il profilo. Riprova.")}
                }
            }.show()
    }
    private fun edit(profile:VideoProfile?,kids:Boolean) {
        val name=input("Nome del profilo").apply {setText(profile?.name.orEmpty());setSelection(length())}
        form(if(kids)"Profilo bambini" else "Profilo Video",listOf(name),if(kids && profile==null)"Scegli categorie" else "Salva"){
            val value=name.text.toString().trim()
            when {
                value.isEmpty()->"Inserisci un nome."
                profiles.list().any {it.id!=profile?.id && it.name.equals(value,true)}->"Questo nome è già in uso."
                else->{
                    if(kids && profile==null)categories(value,null) else {
                        withContext(Dispatchers.IO){profiles.save(value,kids,profile?.allowedGroups.orEmpty(),profile?.id)}
                        home()
                    }
                    null
                }
            }
        }
    }
    private fun categories(name:String,profile:VideoProfile?) {
        val loading=dialog("Categorie consentite").setMessage("Carico le categorie Video…").setNegativeButton("Annulla",null).show()
        val task=scope.launch {
            val sources=repository.state.value.associate {it.id to it.name}
            val groups=try {
                repository.videoCategories(VideoQuery()).flatMap {it.origins}.map {it.source to it.name}.distinct()
            }catch(e:CancellationException){throw e}catch(_:Exception){message("Categorie non disponibili. Riprova.");return@launch}
            finally {loading.dismiss()}
            if(!alive)return@launch
            val selected=profile?.allowedGroups.orEmpty().flatMap {(source,groups)->groups.map {source to it}}.toMutableSet()
            val search=input("Cerca categoria")
            val list=ListView(activity).apply {choiceMode=ListView.CHOICE_MODE_MULTIPLE}
            val count=TvStyle.text(activity,"",14f,TvStyle.muted)
            fun describe(){count.text="Selezionate · ${selected.size}. Nessuna selezione blocca tutti i video."}
            fun filter() {
                val text=search.text.toString().trim()
                val visible=groups.filter {it.second.contains(text,true) || sources[it.first]?.contains(text,true)==true}
                list.clearChoices()
                list.adapter=ArrayAdapter(activity,android.R.layout.simple_list_item_multiple_choice,
                    visible.map {"${it.second} · ${sources[it.first].orEmpty()}"})
                visible.forEachIndexed {i,key->if(key in selected)list.setItemChecked(i,true)}
                list.setOnItemClickListener {_,_,i,_->if(list.isItemChecked(i))selected+=visible[i] else selected-=visible[i];describe()}
            }
            describe();filter();search.doAfterTextChanged {filter()}
            val panel=LinearLayout(activity).apply {
                orientation=LinearLayout.VERTICAL
                setPadding(activity.dp(18),activity.dp(4),activity.dp(18),0)
                addView(count);addView(search)
                addView(list,LinearLayout.LayoutParams(-1,activity.dp((activity.resources.configuration.screenHeightDp-310).coerceIn(112,360))))
            }
            dialog("Categorie di $name").setView(panel).setNegativeButton("Annulla",null)
                .setPositiveButton("Salva"){_,_->
                    val allowed=selected.groupBy({it.first},{it.second}).mapValues {it.value.toSet()}
                    scope.launch {
                        try {withContext(Dispatchers.IO){profiles.save(name,true,allowed,profile?.id)};home()}
                        catch(e:CancellationException){throw e}
                        catch(_:Exception){message("Impossibile salvare il profilo.")}
                    }
                }.show()
        }
        loading.setOnDismissListener {if(task.isActive)task.cancel()}
    }
}
