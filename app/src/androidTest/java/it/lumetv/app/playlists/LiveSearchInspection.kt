package it.lumetv.app.playlists

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.activity.ComponentActivity
import it.lumetv.app.MobileActivity
import it.lumetv.app.TvActivity
import it.lumetv.app.data.PersonalPlaylistRepository
import it.lumetv.app.data.ChannelRepository
import it.lumetv.app.data.HttpClient
import it.lumetv.app.data.liveGroupMatches
import it.lumetv.app.data.searchableBuiltins
import it.lumetv.app.ui.TvGroupPages
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/** Disposable emulator only. Run after the live-channels fresh fixture, before custom edits. */
object LiveSearchInspection {
    fun run(runner:Instrumentation,args:Bundle):JSONObject {
        val ctx=runner.targetContext
        val phone=args.getString("mode")=="phone"
        val repo=PersonalPlaylistRepository.get(ctx)
        runBlocking(Dispatchers.IO){repo.local()}
        val source=repo.state.value.single {it.count==200000 && it.name=="Dirette sintetiche"}
        check(ctx.getSharedPreferences("lume",0).getString("catalog_source",null)==source.id)
        val prefs=it.lumetv.app.data.LivePreferences(ctx)
        val oldQuality=prefs.quality(source.id)
        val oldMarket=prefs.market(source.id)
        val out=JSONObject().put("phone",phone)
        val intent=Intent(ctx,if(phone)MobileActivity::class.java else TvActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .setAction(Intent.ACTION_VIEW).setData(Uri.parse("lumetv://catalog"))
        val activity=runner.startActivitySync(intent) as ComponentActivity
        fun <T> main(block:()->T):T {
            val result=AtomicReference<Result<T>>()
            runner.runOnMainSync { result.set(runCatching(block)) }
            return result.get().getOrThrow()
        }
        fun views(v:View):List<View> {
            if(!v.isShown)return emptyList()
            return listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()
        }
        fun shown()=views(activity.window.decorView)
        fun capture(title:String) {
            runner.waitForIdleSync()
            // UI assertions inspect the view tree. Allow the emulator compositor to present it
            // before taking evidence, outside the measured response interval.
            Thread.sleep(200)
            runner.uiAutomation.takeScreenshot()?.let { b->
                File(ctx.cacheDir,"live-search-$title.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG,100,it) }
                b.recycle()
            }
        }
        fun waitFor(label:String,ready:()->Boolean) {
            val end=System.currentTimeMillis()+15000
            while(System.currentTimeMillis()<end) {
                if(main(ready)) { out.put(label,true);return }
                Thread.sleep(25)
            }
            capture("failure")
            error(label)
        }
        fun edit()=shown().filterIsInstance<EditText>().firstOrNull { it.hint=="Canale, gruppo o programma" }
        // The channel catalogue is retained behind the search pane to preserve its scroll position.
        fun has(label:String):Boolean {
            val pane=edit()?.parent?.parent as? View ?: return false
            return views(pane).filterIsInstance<TextView>().any { it !is EditText && it.text.toString()==label }
        }
        fun type(text:String) { main { checkNotNull(edit()).setText(text) } }
        try {
            waitFor("catalog") { shown().filterIsInstance<TextView>().any { "Canale nazionale" in it.text } }
            main {
                val owner=if(phone)activity.javaClass.getDeclaredField("browse").apply { isAccessible=true }.get(activity) else activity
                owner.javaClass.getDeclaredMethod(if(phone)"openLiveSearch" else "searchOptions").apply { isAccessible=true }.invoke(owner)
            }
            waitFor("panel") { edit()!=null && has("Appena iniziati") }
            if(!phone)waitFor("voiceAndListFilters") { has("Voce") && (has("Filtri lista") || has("Filtri")) }
            capture("empty")
            val start=System.nanoTime()
            type("01")
            waitFor("exactNumber") { has("1 · Rai 1") && has("Cerca anche nel nome") }
            out.put("exactNumberMs",(System.nanoTime()-start)/1_000_000)
            capture("number")
            val common=System.nanoTime()
            type("canale")
            waitFor("common") { has("2 · Canale nazionale 2") }
            out.put("commonMs",(System.nanoTime()-common)/1_000_000)
            type("Canale nazionale")
            type("Sport Faro")
            waitFor("rareSearch") { has("200000 · Faro Sport") && !has("1 · Rai 1") }
            capture("rare")
            if(!phone && ctx.resources.configuration.let { it.screenWidthDp>=830*it.fontScale }) {
                main {
                    val pane=checkNotNull(edit()).parent.parent as View
                    check(views(pane).filterIsInstance<TextView>().first {it.text=="Tutte le liste"}.performClick())
                }
                waitFor("allLists") { !has("Filtri lista") && has("200000 · Faro Sport") }
                type("01")
                waitFor("numberAllLists") { has("1 · Rai 1") }
                main {activity.onBackPressedDispatcher.onBackPressed()}
                waitFor("originAndTextRestored") {
                    has("Filtri lista") && edit()?.text.toString()=="Sport Faro" && has("200000 · Faro Sport")
                }
            }
            type("Gruppo 10")
            waitFor("groups") { has("Gruppo 10") && !has("200000 · Faro Sport") }
            capture("groups")
            type("")
            waitFor("shortcuts") { has("Inizia entro 15 min") && has("Appena iniziati") }
            // All fixture names have unknown quality. A temporary override must leave
            // the permanent filter and typed number alone even on repeated searches.
            prefs.setFilters(source.id,720,null)
            type("01")
            waitFor("filtered") { has("Cerca senza filtri") && has("HD") }
            main { check(shown().filterIsInstance<TextView>().first { it.text=="Cerca senza filtri" }.performClick()) }
            waitFor("bypassQuality") { has("Riapplica filtri") && has("1 · Rai 1") && edit()?.text.toString()=="01" }
            check(prefs.quality(source.id)==720)
            capture("filter")
            prefs.setFilters(source.id,oldQuality,oldMarket)
            main { activity.onBackPressedDispatcher.onBackPressed() }
            waitFor("closed") { edit()==null && !activity.isFinishing }
            // This check needs the actual bundled catalogue and radio assets.
            runBlocking(Dispatchers.IO) {
                val channels=ChannelRepository(ctx,HttpClient())
                if(!phone) {
                    val checkpoint=prefs.edits.checkpoint(source.id)
                    try {
                        prefs.savePins(source.id,listOf("Gruppo 32","Gruppo 55"))
                        prefs.hide(source.id,"Gruppo 33",true)
                        prefs.saveTvGroupSlots(source.id,mapOf("Gruppo 90" to 53))
                        val pages=TvGroupPages(channels,source.id)
                        val (head,total)=pages.page(0,50)
                        check(total==999 && head.take(2).map {it.first}==listOf("Gruppo 32","Gruppo 55"))
                        val (tail,rest)=pages.page(50,50)
                        val rows=(head+tail).map {it.first}
                        check(total==rest && rows.size==100 && rows.distinct().size==100)
                        check(rows[54]=="Gruppo 90" && "Gruppo 33" !in rows)
                        check(pages.page(950,50).first.size==49)
                        prefs.saveTvGroupSlots(source.id,emptyMap())
                        prefs.setGroup(source.id,"Gruppo 88")
                        val automatic=TvGroupPages(channels,source.id)
                        val first=automatic.page(0,50).first
                        check(first[2].first=="Gruppo 88")
                        prefs.setGroup(source.id,"Gruppo 96")
                        check(automatic.page(0,50).first==first)
                        check(TvGroupPages(channels,source.id).page(0,50).first[2].first=="Gruppo 96")
                        out.put("stableGroupPages",true)
                    } finally {
                        check(prefs.edits.undo(source.id,checkpoint,prefs.edits.checkpoint(source.id)))
                    }
                }
                val before=channels.liveGroupMatches("builtin","",0,15).rows
                val quality=channels.live.quality("builtin")
                val market=channels.live.market("builtin")
                try {
                    check(before.isNotEmpty())
                    channels.live.setFilters("builtin",720,"no-such-market")
                    check(channels.searchableBuiltins(null).isEmpty())
                    check(before==channels.liveGroupMatches("builtin","",0,15).rows)
                    check(channels.searchableBuiltins(before.first().first,ignoreFilters=true).isNotEmpty())
                    out.put("groupWhenFiltered",true)
                } finally {
                    channels.live.setFilters("builtin",quality,market)
                }
            }
        } finally {
            prefs.setFilters(source.id,oldQuality,oldMarket)
            main { if(!activity.isFinishing)activity.finish() }
            // Instrumentation terminates the process right after this call. Wait for
            // the restored filter to reach disk before the next 200k test starts.
            check(ctx.getSharedPreferences("live_channels",0).edit().commit())
        }
        return out
    }
}
