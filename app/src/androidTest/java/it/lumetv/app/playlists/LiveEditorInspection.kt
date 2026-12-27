package it.lumetv.app.playlists

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.MobileActivity
import it.lumetv.app.TvActivity
import it.lumetv.app.data.*
import it.lumetv.core.MediaKind
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/** Use only the disposable 200k live-channels fixture. No HTTP, real playlists or playback. */
object LiveEditorInspection {
    fun run(runner:Instrumentation,args:Bundle):JSONObject {
        val ctx=runner.targetContext
        val phone=args.getString("mode")=="phone"
        val repo=PersonalPlaylistRepository.get(ctx)
        runBlocking(Dispatchers.IO){repo.local()}
        val source=repo.state.value.single {it.count==200000 && it.name=="Dirette sintetiche"}.id
        val prefs=LivePreferences(ctx)
        val store=ctx.getSharedPreferences("live_channels",0)
        val shared=ctx.getSharedPreferences("lume",0)
        val previousLayout=shared.getString("channel_layout",null)
        val original=store.all.filterKeys {it.startsWith("$source/")}
        val q=PersonalCatalogQuery(source=source,kind=MediaKind.TV)
        val result=JSONObject().put("phone",phone)
        val ui=runner.uiAutomation
        var opened:ComponentActivity?=null
        fun open() {
            val intent=Intent(ctx,if(phone)MobileActivity::class.java else TvActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .setAction(Intent.ACTION_VIEW).setData(Uri.parse("lumetv://catalog"))
            opened=runner.startActivitySync(intent) as ComponentActivity
        }
        fun finish() {
            runner.runOnMainSync {opened?.finish()}
            runner.waitForIdleSync()
            opened=null
        }
        fun capture(name:String) {
            runner.waitForIdleSync()
            ui.takeScreenshot()?.let {bitmap->
                File(ctx.cacheDir,"editor-$name.png").outputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
                bitmap.recycle()
            }
        }
        fun walk(node:AccessibilityNodeInfo?,rows:MutableList<AccessibilityNodeInfo>){
            if(node==null)return
            if(node.isVisibleToUser)rows+=node
            for(i in 0 until node.childCount)walk(node.getChild(i),rows)
        }
        fun nodes()=buildList {walk(ui.rootInActiveWindow,this)}
        fun label(node:AccessibilityNodeInfo)=node.text?.toString()?.ifBlank {null} ?: node.contentDescription?.toString().orEmpty()
        fun wait(label:String,ready:()->Boolean) {
            val start=System.nanoTime()
            while((System.nanoTime()-start)/1000000<16000){
                if(ready())return
                Thread.sleep(80)
            }
            error("$label · ${nodes().map(::label).filter(String::isNotBlank).take(16)}")
        }
        fun visible(text:String)=nodes().any {label(it).contains(text,true)}
        fun click(text:String,part:Boolean=false) {
            wait(text){
                // UiAutomation includes non-important views: the modal host is drawn above
                // the phone's underlying channel list and has its own search field.
                val matches=nodes().filter {
                    if(part)label(it).contains(text,true)
                    else listOf(it.text,it.contentDescription).any {s->s?.toString()?.equals(text,true)==true}
                }
                var item=if(part)matches.lastOrNull() else matches.firstOrNull()
                while(item!=null && !item.isClickable)item=item.parent
                item?.performAction(AccessibilityNodeInfo.ACTION_CLICK)==true
            }
            Thread.sleep(220)
        }
        fun enter(text:String) {
            wait("Campo · $text"){
                nodes().lastOrNull {it.isEditable}?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                    Bundle().apply {putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,text)})==true
            }
            Thread.sleep(180)
        }
        fun back() {
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            Thread.sleep(260)
        }
        fun dragUp() {
            val handle=nodes().single {it.contentDescription?.startsWith("Trascina per spostare")==true}
            val bounds=Rect().also(handle::getBoundsInScreen)
            val down=SystemClock.uptimeMillis()
            fun send(action:Int,delta:Float) {
                val event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,
                    bounds.exactCenterX(),bounds.exactCenterY()-bounds.height()*delta,0)
                event.source=InputDevice.SOURCE_TOUCHSCREEN
                try {check(ui.injectInputEvent(event,true))} finally {event.recycle()}
                Thread.sleep(60)
            }
            send(MotionEvent.ACTION_DOWN,0f)
            send(MotionEvent.ACTION_MOVE,0.3f)
            send(MotionEvent.ACTION_MOVE,1.25f)
            send(MotionEvent.ACTION_UP,1.25f)
        }
        fun editor(){
            wait("Catalogo"){visible("Canale nazion")}
            if(phone)click("Filtri") else click("Altro")
            click("Gestisci canali")
            wait("Editor"){visible("Strumenti") && visible("Rai 1")}
        }
        fun navigation(){
            val activity=opened as TvActivity
            fun key(code:Int){
                val down=SystemClock.uptimeMillis()
                for(action in listOf(KeyEvent.ACTION_DOWN,KeyEvent.ACTION_UP)){
                    val event=KeyEvent(down,SystemClock.uptimeMillis(),action,code,0,0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD,0,0,InputDevice.SOURCE_DPAD)
                    check(ui.injectInputEvent(event,true))
                }
            }
            fun focus(expected:String,matches:(View)->Boolean){
                wait("Focus · $expected"){
                    var ok=false
                    runner.runOnMainSync {
                        val v=activity.currentFocus
                        ok=activity.hasWindowFocus() && v!=null && v.getGlobalVisibleRect(Rect()) && matches(v)
                    }
                    ok
                }
            }
            fun button(vararg labels:String):String {
                var name=""
                focus(labels.joinToString("/")){
                    name=(it as? TextView)?.text?.toString().orEmpty()
                    name in labels
                }
                return name
            }
            fun row(n:Int)=focus("Canale $n"){v->
                val list=v.parent as? RecyclerView ?: return@focus false
                list.adapter?.itemCount==200000 && list.getChildAdapterPosition(v)==n-1 &&
                    v.contentDescription?.startsWith("Numero $n · ")==true
            }
            wait("Griglia canali"){visible("Canale nazionale 2")}
            ui.waitForIdle(400,5000)
            focus("Rai 1"){it.contentDescription?.contains("Rai 1")==true}
            key(KeyEvent.KEYCODE_DPAD_LEFT)
            button("Lista")
            for(label in listOf("Gruppi","Ordina")){key(KeyEvent.KEYCODE_DPAD_RIGHT);button(label)}
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            focus("Vista") { it.tag == "tv_live_view" }
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            val more=button("Gestisci","Altro")=="Altro"
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            if(more){
                wait("Altro"){visible("Gestisci canali")}
                key(KeyEvent.KEYCODE_DPAD_CENTER)
            }
            button("Indietro")
            val controls=listOf("Lista","Gruppi","Filtri","Strumenti")
            key(KeyEvent.KEYCODE_DPAD_DOWN)
            val start=controls.indexOf(button(*controls.toTypedArray()))
            for(i in start-1 downTo 0){key(KeyEvent.KEYCODE_DPAD_LEFT);button(controls[i])}
            for(label in controls.drop(1)){key(KeyEvent.KEYCODE_DPAD_RIGHT);button(label)}
            fun search()=focus("Ricerca"){it.contentDescription?.toString()=="Cerca per nome o numero"}
            key(KeyEvent.KEYCODE_DPAD_DOWN)
            search()
            enter("inesistente-xyz")
            wait("Elenco vuoto"){visible("Nessun risultato")}
            key(KeyEvent.KEYCODE_DPAD_DOWN)
            search()
            enter("")
            wait("Prima pagina"){nodes().any {it.contentDescription?.startsWith("Numero 1 · Rai 1")==true}}
            key(KeyEvent.KEYCODE_DPAD_DOWN)
            row(1)
            key(KeyEvent.KEYCODE_DPAD_UP)
            search()
            for(n in 1..51){key(KeyEvent.KEYCODE_DPAD_DOWN);row(n)}
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            wait("Azioni canale 51"){visible("Sposta canale") && visible("Canale nazionale 51")}
            back()
            row(51)
            key(KeyEvent.KEYCODE_DPAD_UP)
            row(50)
            back()
            button(if(more)"Altro" else "Gestisci")
            result.put("navigation",true).put("more",more)
        }
        fun fixtureRefresh(){
            val file=File(ctx.cacheDir,"editor-200k.m3u")
            try {
                file.bufferedWriter().use {w->
                    w.appendLine("#EXTM3U")
                    for(i in 1..200000){
                        val name=when(i){1->"Rai 1";200000->"Faro Sport";else->"Canale nazionale $i"}
                        w.appendLine("#EXTINF:-1 type=\"live\" tvg-id=\"ch$i\" tvg-chno=\"$i\" group-title=\"Gruppo ${i%1000}\",$name")
                        w.appendLine("https://example.invalid/live/$i")
                    }
                }
                runBlocking(Dispatchers.IO) {
                    repo.prepareFile(file).use {check(repo.save("Dirette sintetiche",it,replacing=source)==source)}
                }
            }finally{file.delete()}
        }
        try {
            prefs.edits.reset(source)
            prefs.setFilters(source,null,null)
            ctx.getSharedPreferences("lume",0).edit().putString("catalog_source",source)
                .remove("last_channel").remove("recent_channels").commit()
            val last=runBlocking(Dispatchers.IO){repo.catalog(q.copy(offset=199999,limit=1)).rows.single()}
            check(last.name=="Faro Sport")
            open()
            if(!phone && args.getString("phase")=="navigation"){
                navigation()
                return result
            }
            editor()
            capture("list")
            if(phone){
                val firstTwo=runBlocking(Dispatchers.IO){repo.catalog(q.copy(limit=2)).rows.map {it.id}}
                check(firstTwo.size==2)
                fun selection(){
                    wait("Primi due"){visible("1 · Rai 1") && visible("2 · Canale nazionale 2")}
                    click("Seleziona")
                    click("2 · Canale nazionale 2",true)
                    click("1 · Rai 1",true)
                    wait("Selezione multipla"){visible("Azioni (2)")}
                }
                selection()
                capture("multi")
                click("Azioni (2)")
                click("Nascondi")
                click("Nascondi")
                val layout=ChannelPersonalization.get(ctx)
                wait("Nascosti"){layout.hiddenIds.containsAll(firstTwo) && visible("Annulla modifica")}
                click("Annulla modifica")
                wait("Ripristino visibilità"){firstTwo.none(layout.hiddenIds::contains)}
                result.put("multiHide",true)
                selection()
                click("Azioni (2)")
                click("Aggiungi a un gruppo")
                click("Crea un gruppo")
                enter("Campione")
                click("Salva")
                wait("Gruppo"){firstTwo.all {"Campione" in prefs.edits.entry(source,it).groups}}
                click("Annulla modifica")
                wait("Annulla gruppo"){"Campione" !in prefs.edits.groups(source)}
                result.put("multiGroup",true)
                selection()
                click("Azioni (2)")
                click("Sposta in ordine di selezione")
                wait("Selezione"){visible("Posizione da")}
                enter("10")
                click("Salva")
                wait("Blocco di due canali"){prefs.order(source)==LiveOrder.CUSTOM && visible("Annulla modifica")}
                val moved=runBlocking(Dispatchers.IO){repo.catalog(prefs.query(q).copy(offset=9,limit=2)).rows}
                check(moved.map {it.displayNumber}==listOf(2,1))
                click("Annulla modifica")
                wait("Annulla spostamento multiplo"){prefs.order(source)==LiveOrder.ORIGINAL}
                result.put("multiMove",true)
            }
            enter("Faro Sport")
            wait("Risultati"){visible("200000 · Faro Sport")}
            click("200000 · Faro Sport",true)
            click("Sposta canale")
            wait("Spostamento"){visible("Posizione da")}
            capture("move")
            if(!phone){
                runner.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
                back()
                wait("Spostamento annullato"){visible("200000 · Faro Sport") && !visible("Posizione da")}
                check(prefs.edits.position(source,last.id)==null)
                result.put("backCancels",true)
                click("200000 · Faro Sport",true)
                click("Sposta canale")
                wait("Nuovo spostamento"){visible("Posizione da")}
            }
            if(phone)dragUp() else runner.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
            wait("Un posto indietro"){nodes().any {it.isEditable && it.text?.toString()=="199999"}}
            if(phone)click("Salva") else runner.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            wait("Posizione 199999"){prefs.edits.position(source,last.id)==199999 && visible("Annulla modifica")}
            result.put(if(phone)"drag" else "dpad",true)
            click("Annulla modifica")
            wait("Annullamento"){prefs.order(source)==LiveOrder.ORIGINAL && prefs.edits.position(source,last.id)==null}
            result.put("undo",true)
            enter("Faro Sport")
            click("200000 · Faro Sport",true)
            click("Sposta canale")
            wait("Spostamento diretto"){visible("Posizione da")}
            enter("2")
            wait("Vicini"){visible("Rai 1") && visible("Posto 2 · n. 200000") && visible("Canale nazionale 2")}
            capture("preview")
            click("Salva")
            wait("Posizione 2"){prefs.edits.position(source,last.id)==2 && visible("Faro Sport")}
            result.put("move",true)
            click("200000 · Faro Sport",true)
            click("Assegna numero")
            wait("Numero"){visible("Numero sul telecomando")}
            enter("450001")
            click("Salva")
            wait("Numero assegnato"){prefs.edits.entry(source,last.id).number==450001 && visible("450001 · Faro Sport")}
            result.put("number",true)
            click("450001 · Faro Sport",true)
            click("Rinomina")
            wait("Rinomina"){visible("Nome del canale")}
            enter("Faro Test")
            click("Salva")
            wait("Rinominato"){visible("450001 · Faro Test")}
            result.put("rename",true)
            capture("edited")
            back()
            finish()
            if(args.getString("phase")=="replace"){
                fixtureRefresh()
                result.put("replacement",true)
            }
            val fresh=LivePreferences(ctx)
            runBlocking(Dispatchers.IO){
                val order=fresh.query(q)
                check(order.order==LiveOrder.CUSTOM)
                val page=repo.catalog(order.copy(limit=3))
                check(page.total==200000 && page.rows[1].id==last.id && page.rows[1].name=="Faro Test")
                check(repo.catalog(order.copy(number=450001)).rows.single().id==last.id)
                check(repo.catalog(order.copy(text="Faro Test")).rows.single().id==last.id)
                check(repo.next(page.rows.first(),1,query=order)?.id==last.id)
                check(repo.next(page.rows[2],-1,query=order)?.id==last.id)
                check(repo.catalogPosition(last,query=order)==1)
            }
            result.put("zap",true)
            open()
            wait("Rientro"){visible("Faro Test")}
            capture("return")
            result.put("reopened",true)
        }catch(e:Throwable){
            capture("error")
            throw e
        }finally{
            finish()
            if(phone)shared.edit().putString("channel_layout",previousLayout).commit()
            val writer=store.edit()
            store.all.keys.filter {it.startsWith("$source/")}.forEach(writer::remove)
            original.forEach {(key,value)->when(value){
                is String->writer.putString(key,value)
                is Boolean->writer.putBoolean(key,value)
                is Int->writer.putInt(key,value)
                is Long->writer.putLong(key,value)
            }}
            writer.commit()
        }
        return result
    }
}
