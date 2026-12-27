package it.lumetv.app.ui

import android.app.AlertDialog
import android.text.InputFilter
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import it.lumetv.app.data.BackupIO
import it.lumetv.app.data.ChannelRepository
import it.lumetv.app.data.LiveLayoutTransfer
import it.lumetv.app.data.LiveLocks
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.core.Channel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shared TV and touch controls. Register the document pickers before the activity starts. */
internal class LiveTools(
    private val activity:ComponentActivity,
    private val repository:ChannelRepository,
    private val track:(AlertDialog)->Unit,
    private val changed:()->Unit,
    private val play:(Channel)->Unit,
    private val filter:(String,Int?,String?)->Unit
) {
    private val scope=activity.lifecycleScope
    private val locks=LiveLocks(activity)
    var manageFavorites:(()->Unit)?=null
    private val editor:LiveEditor by lazy { LiveEditor(activity,scope,CatalogPanelHost.get(activity),repository,
        changed,::lock,::transfer,::lockGroup,play,filter,{ask(ok=it)}) }
    val lastEditedChannel:Channel? get()=editor.lastEditedChannel
    fun chooseFilters(source:String,apply:(Int?,String?)->Unit)=editor.chooseFilters(source,apply)
    private var pinDialog:AlertDialog?=null
    private var pending:String?=activity.savedStateRegistry.consumeRestoredStateForKey("live_transfer")?.getString("source")
    init {
        activity.savedStateRegistry.registerSavedStateProvider("live_transfer") {
            android.os.Bundle().apply { putString("source", pending) }
        }
    }
    private val save=activity.registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {uri->
        val id=pending ?: return@registerForActivityResult
        pending=null
        if(uri!=null)task {
            withContext(Dispatchers.IO){
                val data=LiveLayoutTransfer(activity).export(id).toString().toByteArray()
                require(data.size<=BackupIO.MAX_JSON)
                checkNotNull(activity.contentResolver.openOutputStream(uri,"wt")).use {it.write(data)}
            }
            toast("Ordine dei canali esportato.")
        }
    }
    private val read=activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) {uri->
        val id=pending ?: return@registerForActivityResult
        pending=null
        if(uri!=null)task {
            val transfer=LiveLayoutTransfer(activity)
            val (row,preview)=withContext(Dispatchers.IO){
                val value=checkNotNull(activity.contentResolver.openInputStream(uri)).use { BackupIO.json(it) }
                value to transfer.preview(id,value)
            }
            track(AlertDialog.Builder(activity).setTitle("Importa ordine e gruppi")
                .setMessage("Canali riconosciuti · ${preview.count}\nNon associati · ${preview.skipped}\n\nSostituire le personalizzazioni della lista? Le dirette originali restano invariate.")
                .setPositiveButton("Importa"){_,_->task{
                    withContext(Dispatchers.IO){transfer.save(id,row,preview.layout)}
                    editor.clearUndo()
                    changed();toast("Ordine dei canali importato.")
                }}.setNegativeButton("Annulla",null).show())
        }
    }
    private fun toast(text:String)=Toast.makeText(activity,text,Toast.LENGTH_LONG).show()
    private fun task(block:suspend ()->Unit){
        scope.launch {
            try {block()}
            catch(e:CancellationException){throw e}
            catch(_:Exception){toast("Operazione non riuscita. Controlla il file e la lista selezionata.")}
        }
    }
    fun show(source:String,group:String?) {
        editor.manageFavorites=manageFavorites
        if(locks.hasLocks(source))ask {editor.show(source,group)} else editor.show(source,group)
    }
    fun edit(channel:Channel,group:String?) {
        val open = { editor.edit(channel,group,quick=!editor.mobile) }
        if(locks.locked(channel))ask(ok=open) else open()
    }
    fun variants(channel:Channel) {
        if(locks.locked(channel))ask {editor.variants(channel)} else editor.variants(channel)
    }
    fun locked(channel:Channel)=locks.locked(channel)
    fun authorize(channel:Channel,action:()->Unit) {
        if(!locks.locked(channel))action()
        else ask {locks.grant(channel);action()}
    }
    private fun lock(channel:Channel)=ask {
        val added=locks.toggle(channel.sourceId,channel.id,false)
        editor.clearUndo()
        toast(if(added)"Canale protetto dal PIN." else "Blocco del canale rimosso.")
        changed()
    }
    private fun lockGroup(source:String,group:String)=ask {
        val added=locks.toggle(source,group,true)
        editor.clearUndo()
        toast(if(added)"Gruppo protetto dal PIN." else "Blocco del gruppo rimosso.")
        changed()
    }
    private fun transfer(source:String){
        val items=arrayOf("Esporta ordine e gruppi","Importa ordine e gruppi",if(locks.configured)"Cambia PIN di Canali" else "Imposta PIN di Canali")
        track(AlertDialog.Builder(activity).setTitle("Ordine e protezione")
            .setItems(items){_,index->
                if(index==2)ask(true){toast("PIN di Canali salvato su questo dispositivo.")}
                else if(index==1 && locks.hasLocks(source))toast("Prima di importare rimuovi i blocchi della lista.")
                else {
                    pending=source
                    try {
                        if(index==0)save.launch("LumeTV-canali.json")
                        else read.launch(arrayOf("application/json","text/plain","application/octet-stream"))
                    } catch(_:android.content.ActivityNotFoundException){pending=null;toast("Occorre un gestore documenti per scegliere il file.")}
                }
            }.setNegativeButton("Chiudi",null).show())
    }

    private fun ask(change:Boolean=false,ok:()->Unit) {
        if(pinDialog?.isShowing==true || activity.isFinishing || activity.isDestroyed)return
        val configured=locks.configured
        val save=!configured || change
        val form=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL
            setPadding(activity.dp(24),activity.dp(8),activity.dp(24),activity.dp(8))
        }
        fun field(label:String)=EditText(activity).apply {
            hint=label; isSingleLine=true;isSaveEnabled=false
            inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters=arrayOf(InputFilter.LengthFilter(8))
            minHeight=activity.dp(48)
            form.addView(this,LinearLayout.LayoutParams(-1,-2))
        }
        val old=if(configured)field(if(change)"PIN attuale" else "PIN di Canali") else null
        val first=if(save)field("Nuovo PIN da 4 a 8 cifre") else null
        val again=if(save)field("Ripeti il nuovo PIN") else null
        val scroll=android.widget.ScrollView(activity).apply {addView(form)}
        val dialog=AlertDialog.Builder(activity).setTitle(if(save)"Imposta PIN di Canali" else "Canale o gruppo protetto")
            .setView(scroll).setPositiveButton(if(save)"Salva" else "Conferma",null).setNegativeButton("Annulla",null).show()
        pinDialog=dialog
        track(dialog)
        val button=dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        button.setOnClickListener {
            val pin=old?.text?.toString()
            val next=first?.text?.toString().orEmpty()
            if(save && (!next.matches(Regex("[0-9]{4,8}")) || next!=again?.text?.toString())){
                again?.error="Inserisci due volte lo stesso PIN da 4 a 8 cifre.";return@setOnClickListener
            }
            button.isEnabled=false
            task {
                val valid=try{withContext(Dispatchers.IO){if(save)locks.set(next,pin) else locks.verify(pin.orEmpty())}}
                    finally {button.isEnabled=true}
                if(dialog.isShowing) {
                    if(valid){dialog.dismiss();ok()} else {
                        val seconds=locks.waitSeconds
                        old?.text?.clear()
                        old?.error=if(seconds>0)"Riprova tra $seconds secondi." else "PIN errato."
                        old?.requestFocus()
                    }
                }
            }
        }
        (old ?: first)?.requestFocus()
    }
}

/** Positions count the current filtered rows. Channel numbers are a separate operation. */
internal fun showLivePosition(context: android.content.Context, total: Int, jump: (Int) -> Unit): AlertDialog {
    val field = EditText(context).apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        filters = arrayOf(InputFilter.LengthFilter(total.toString().length))
        hint = "Posizione da 1 a " + "%,d".format(java.util.Locale.ITALY, total)
        isSingleLine = true
        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
    }
    val container = android.widget.FrameLayout(context).apply {
        setPadding(context.dp(24), context.dp(8), context.dp(24), 0)
        addView(field, android.widget.FrameLayout.LayoutParams(-1, -2))
    }
    val dialog = AlertDialog.Builder(context).setTitle("Vai alla posizione").setView(container)
        .setNegativeButton("Annulla", null).setPositiveButton("Vai", null).show()
    val go = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
    go.setOnClickListener {
        val n = field.text.toString().toIntOrNull()
        if (n == null || n !in 1..total) field.error = field.hint else {
            dialog.dismiss()
            jump(n - 1)
        }
    }
    field.setOnEditorActionListener { _, action, _ ->
        action == android.view.inputmethod.EditorInfo.IME_ACTION_GO && go.performEditorClick()
    }
    field.requestFocus()
    return dialog
}
