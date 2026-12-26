package it.lumetv.app.ui

import androidx.activity.ComponentActivity
import it.lumetv.app.MobileActivity
import it.lumetv.app.companion.CompanionFailure
import it.lumetv.app.companion.CompanionPeer
import it.lumetv.app.companion.CompanionStore
import it.lumetv.app.companion.CompanionVideoSync
import it.lumetv.app.companion.SavedTelevision
import it.lumetv.app.data.VideoProfile
import it.lumetv.app.data.VideoProfiles
import it.lumetv.app.data.VideoSyncResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class VideoSyncDialog private constructor(
    private val activity:ComponentActivity,private val scope:CoroutineScope,private val changed:()->Unit
) {
    companion object {
        fun show(activity:ComponentActivity,scope:CoroutineScope,onChanged:()->Unit) {
            VideoSyncDialog(activity,scope,onChanged).choose()
        }
    }
    private val profiles=VideoProfiles.get(activity)
    private val profile:VideoProfile=profiles.active.value
    private val selection=profiles.selection
    private val alive get()=!activity.isDestroyed && !activity.isFinishing
    private fun dialog(title:String)=VideoProfileAlert(activity,title)
    private fun info(text:String){
        if(alive)dialog("Sincronizzazione Video").setMessage(text).setPositiveButton("Chiudi",null).show()
    }
    private fun choose() {
        if(profile.kids)return
        val store=CompanionStore(activity)
        scope.launch {
            if(activity is MobileActivity){
                val devices=withContext(Dispatchers.IO){store.saved()}
                if(!alive)return@launch
                if(devices.isEmpty()){info("Abbina prima la TV dal telecomando di Lume.");return@launch}
                dialog("Scegli la TV").setItems(devices.map {it.endpoint.name+" · "+it.endpoint.host}.toTypedArray()){_,i->
                    val tv=devices[i]
                    confirm(tv.endpoint.name,false){send(tv)}
                }.setNegativeButton("Annulla",null).show()
            }else{
                val peers=withContext(Dispatchers.IO){if(store.enabled)store.peers() else emptyList()}
                if(!alive)return@launch
                if(peers.isEmpty()){info("Attiva il telecomando nelle opzioni della TV e abbina il telefono.");return@launch}
                val dates=java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT)
                dialog("Scegli il telefono").setItems(peers.map {it.name+" · "+dates.format(java.util.Date(it.pairedAt))}.toTypedArray()){_,i->
                    val peer=peers[i]
                    confirm(peer.name,true){receive(peer)}
                }.setNegativeButton("Annulla",null).show()
            }
        }
    }
    private fun confirm(device:String,television:Boolean,action:()->Unit) {
        val help=if(television)"Consenti per 5 minuti a $device di sincronizzare il profilo attivo con «${profile.name}»."
            else "Sulla TV $device apri Video, poi Profili e autorizza questo telefono. Verrà sincronizzato «${profile.name}» con il profilo attivo della TV."
        dialog("Unisci i due profili Video?").setMessage(help+
            "\n\nPer le liste corrispondenti vale l’avanzamento più recente. Preferiti e serie vengono uniti. Le raccolte con lo stesso nome restano invariate. PIN e cronologia delle ricerche restano sul dispositivo.")
            .setPositiveButton(if(television)"Consenti" else "Sincronizza"){_,_->
                if(profiles.selection==selection && profiles.active.value==profile && !profile.kids)action()
                else info("Il profilo è cambiato. Apri di nuovo Profili Video.")
            }.setNegativeButton("Annulla",null).show()
    }
    private fun receive(peer:CompanionPeer) {
        val grant=CompanionVideoSync.allow(activity,scope,peer,profile)
        val window=dialog("Attendo ${peer.name}").setMessage("Apri Profili Video sul telefono e scegli Sincronizza con la TV. Lascia aperta questa finestra.")
            .setNegativeButton("Annulla",null).show()
        val task=scope.launch {
            try {
                while(grant.approved && !grant.delivered)delay(350)
                if(!alive || !window.isShowing)return@launch
                window.dismiss()
                val result=grant.result
                if(result!=null)success(result)
                else info(if(grant.expired)"Tempo scaduto. Avvia una nuova sincronizzazione." else "Sincronizzazione interrotta. Verifica il collegamento e riprova.")
            }finally {CompanionVideoSync.close(grant)}
        }
        window.setOnDismissListener {CompanionVideoSync.close(grant);task.cancel()}
    }
    private fun send(tv:SavedTelevision) {
        val window=dialog("Sincronizzazione con ${tv.endpoint.name}").setMessage("Confronto i titoli nelle due librerie…")
            .setNegativeButton("Annulla",null).show()
        val task=scope.launch {
            try {
                val result=CompanionVideoSync.synchronize(activity,tv,profile)
                if(alive && window.isShowing)success(result)
            }catch(_:TimeoutCancellationException){info("Tempo scaduto. Avvia una nuova sincronizzazione.")}
            catch(e:CancellationException){throw e}
            catch(e:CompanionFailure){info(when(e.code){
                "video_sync_not_approved"->"Sulla TV apri Profili Video e autorizza questo telefono. Poi riprova."
                "not_found"->"Aggiorna Lume sulla TV per sincronizzare Video."
                else->"Verifica l’abbinamento e autorizza la sincronizzazione sulla TV."
            })}
            catch(_:Exception){info("Sincronizzazione non completata. Verifica la rete locale e il collegamento alla TV.")}
            finally {window.dismiss()}
        }
        window.setOnDismissListener {task.cancel()}
    }
    private fun success(result:VideoSyncResult) {
        changed()
        info("Profilo aggiornato su questo dispositivo.\n\n"+result.summary())
    }
}
