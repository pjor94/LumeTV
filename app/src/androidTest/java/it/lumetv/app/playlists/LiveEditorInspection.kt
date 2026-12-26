package it.lumetv.app.playlists

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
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
        fun editor(){
            wait("Catalogo"){visible("Canale nazion")}
            if(phone)click("Filtri")
            click("Gestisci canali")
            wait("Editor"){visible("Strumenti") && visible("Rai 1")}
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
            editor()
            capture("list")
            enter("Faro Sport")
            wait("Risultati"){visible("200000 · Faro Sport")}
            click("200000 · Faro Sport",true)
            click("Sposta canale")
            wait("Spostamento"){visible("Posizione da")}
            capture("move")
            enter("2")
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
