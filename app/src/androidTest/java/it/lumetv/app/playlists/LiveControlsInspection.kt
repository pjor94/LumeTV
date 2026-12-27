package it.lumetv.app.playlists

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.activity.ComponentActivity
import it.lumetv.app.MobileActivity
import it.lumetv.app.TvActivity
import it.lumetv.app.data.PersonalPlaylistRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** Native touch, D-pad and persistence checks. Executed manually on disposable emulators. */
object LiveControlsInspection {
    fun run(runner: Instrumentation,args: Bundle):JSONObject {
        val ctx=runner.targetContext
        val phone=args.getString("mode")=="phone"
        val o=JSONObject().put("phone",phone)
        val controls=args.getString("phase")=="controls"
        if(controls){
            val repo=PersonalPlaylistRepository.get(ctx)
            runBlocking(Dispatchers.IO){repo.local()}
            val source=repo.state.value.single {it.count==200000 && it.name=="Dirette sintetiche"}
            ctx.getSharedPreferences("lume",0).edit().putString("catalog_source",source.id).remove("last_channel").commit()
        }
        val reopen=args.getString("phase")=="reopen"
        val intent=Intent(ctx,if(phone)MobileActivity::class.java else TvActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if(reopen) {
            check(phone)
            check(ctx.getSharedPreferences("lume",0).contains("last_channel"))
        } else intent.setAction(Intent.ACTION_VIEW).setData(Uri.parse("lumetv://catalog"))
        val startAt=System.nanoTime()
        val activity=runner.startActivitySync(intent) as ComponentActivity
        fun <T> main(block:()->T):T {val result=AtomicReference<Result<T>>();runner.runOnMainSync {result.set(runCatching(block))};return result.get().getOrThrow()}
        fun views(v:View):List<View> = listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap {views(v.getChildAt(it))} else emptyList()
        fun shown()=views(activity.window.decorView).filter{it.isShown}
        fun capture(title:String) {
            runner.waitForIdleSync()
            runner.uiAutomation.takeScreenshot()?.let {b->File(ctx.cacheDir,title+".png").outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)}; b.recycle()}
        }
        fun field(a:Any,name:String)=a.javaClass.getDeclaredField(name).apply{isAccessible=true}.get(a)
        val end=System.currentTimeMillis()+18000
        while(System.currentTimeMillis()<end && main{shown().filterIsInstance<TextView>().none{it.text.toString().contains("Canale nazionale")}})Thread.sleep(20)
        o.put("firstLiveMs",(System.nanoTime()-startAt)/1000000.0)
        Thread.sleep(1700)
        o.put("live",main{shown().filterIsInstance<TextView>().any{it.text.toString().contains("Canale nazionale")}})
        capture("loaded")
        check(o.getBoolean("live"))
        if(reopen) {
            val last = main { field(activity,"current") as it.lumetv.core.Channel }
            check(last.name=="Faro Sport")
            o.put("restored",last.name)
            main { activity.finish() }
            return o
        }
        if(controls) {
            if(phone){
                val browse=main{field(activity,"browse")}!!
                val filters=main{field(browse,"filterButton") as View}
                val manage=main{field(browse,"liveManage") as TextView}
                check(main {manage.isShown && manage.text=="Gestisci" && manage.isClickable})
                o.put("manageShortcut",true)
                o.put("button",main{filters.isShown && filters.performClick()})
                Thread.sleep(500)
                o.put("expanded",main{field(browse,"filtersExpanded")})
                check(main {
                    val quality=field(browse,"qualityButton") as TextView
                    quality.isShown && quality.text.startsWith("Qualità e lingua") &&
                        (field(browse,"navigation") as View).importantForAccessibility==View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                })
                o.put("qualityShortcut",true)
                capture("filters")
                main {activity.onBackPressedDispatcher.onBackPressed()}
                Thread.sleep(450)
                o.put("finishing",main{activity.isFinishing || activity.isDestroyed})
                o.put("expandedAfter",main{field(browse,"filtersExpanded")})
            } else {
                main {activity.javaClass.getDeclaredMethod("openCatalogSearch").apply{isAccessible=true}.invoke(activity)}
                Thread.sleep(320)
                val edit=main{field(activity,"catalogSearchField") as EditText}
                o.put("focus",main{edit.hasFocus() && edit.isShown})
                runner.sendKeyDownUpSync(KeyEvent.KEYCODE_0)
                o.put("text",main{edit.text.toString()})
                o.put("digits",main{field(activity,"digits")})
                capture("digits")
            }
            main{if(!activity.isFinishing)activity.finish()}
            if(phone) check(!o.getBoolean("finishing") && !o.getBoolean("expandedAfter"))
            else check(o.getString("text")=="0" && o.getString("digits").isEmpty())
            return o
        }
        val owner=if(phone)main{field(activity,"browse")}!! else activity
        if(args.getString("phase")=="flow") {
            val repo=PersonalPlaylistRepository.get(ctx)
            val source=repo.state.value.single {it.count==200000 && it.name=="Dirette sintetiche"}.id
            val prefs=it.lumetv.app.data.LivePreferences(ctx)
            fun waitFor(label:String,condition:()->Boolean) {
                val timeout=System.currentTimeMillis()+8000
                while(System.currentTimeMillis()<timeout) {
                    if(main(condition)){o.put(label,true);return}
                    Thread.sleep(35)
                }
                capture("flow-error")
                error(label)
            }
            fun showFilters() {
                if(phone && main{field(owner,"filtersExpanded")!=true}) {
                    main { check((field(owner,"filterButton") as View).performClick()) }
                    Thread.sleep(180)
                }
            }
            fun clickField(name:String) {
                main { val button=field(owner,name) as View; check(button.isShown && button.performClick()){name} }
                Thread.sleep(200)
            }
            fun tvView(value: String) {
                val tag = "tv_live_view_$value"
                waitFor("choice$value") { shown().any { it.tag == tag } }
                main { check(shown().single { it.tag == tag }.performClick()) }
            }
            fun hasCount(n:Int)=shown().filterIsInstance<androidx.recyclerview.widget.RecyclerView>().any {it.adapter?.itemCount==n}
            fun modal()=(field(activity,"catalogDialogs") as Set<*>)
                .filterIsInstance<android.app.AlertDialog>().single {it.isShowing}
            try {
                if(phone) {
                    // Exercise the real async editor callback, including pages that have left the
                    // three-block window. Keep this independent of live streams and network I/O.
                    val browse=owner as it.lumetv.app.ui.mobile.MobileBrowseView
                    val rows=main {field(owner,"list") as androidx.recyclerview.widget.RecyclerView}
                    val layout=main {rows.layoutManager as androidx.recyclerview.widget.LinearLayoutManager}
                    val adapter=main {rows.adapter as it.lumetv.app.ui.mobile.MobileChannelAdapter}
                    val index=149999
                    val offset=-17
                    fun atAnchor(name:String):Boolean {
                        val row=layout.findViewByPosition(index) ?: return false
                        return row.contentDescription?.contains(name)==true &&
                            layout.getDecoratedTop(row)-rows.paddingTop==offset
                    }
                    main {layout.scrollToPositionWithOffset(index,offset)}
                    waitFor("phoneDeepAnchor"){atAnchor("Canale nazionale 150000")}
                    val channel=main {checkNotNull(adapter.itemAt(index)).channel}
                    val previous=prefs.edits.export(source)
                    try {
                        main {
                            prefs.edits.set(source,channel.id,it.lumetv.app.data.LiveEdit(name="Sport locale"))
                            browse.liveEdited(channel)
                        }
                        waitFor("phoneRenamedAnchor"){atAnchor("Sport locale")}
                        main {
                            browse.rememberPlaybackPosition()
                            layout.scrollToPositionWithOffset(0,0)
                        }
                        waitFor("phoneAnchorEvicted"){layout.findFirstVisibleItemPosition()==0 && adapter.itemAt(index)==null}
                        main {browse.restorePlaybackPosition()}
                        waitFor("phoneReturnsToSameOffset"){atAnchor("Sport locale")}
                        main {
                            prefs.edits.set(source,channel.id,it.lumetv.app.data.LiveEdit(hiddenVariant=true))
                            browse.liveEdited(channel)
                        }
                        waitFor("phoneHiddenFallsBackToNeighbour"){
                            adapter.itemCount==199999 && atAnchor("Canale nazionale 150001")
                        }
                    }finally {
                        main {prefs.edits.restore(source,previous);browse.liveEdited(channel)}
                    }
                    waitFor("phoneRestoredAfterEdit"){adapter.itemCount==200000 && adapter.itemAt(index)?.channel?.id==channel.id}
                    check(main {(adapter.catalog?.cachedRows ?: Int.MAX_VALUE)<=600})
                }
                showFilters()
                clickField(if(phone)"orderButton" else "sortButton")
                main { check(modal().getButton(android.app.AlertDialog.BUTTON_NEUTRAL).performClick()) }
                Thread.sleep(250)
                main {
                    val dialog=modal()
                    views(dialog.window!!.decorView).filterIsInstance<EditText>().single().setText("200000")
                    check(dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick())
                }
                waitFor("jumpToEnd") {shown().filterIsInstance<TextView>().any {"Faro Sport" in it.text}}
                capture("jump")
                if (!phone) {
                    val liveGrid = main { field(activity, "grid") as androidx.recyclerview.widget.RecyclerView }
                    val liveAdapter = main { liveGrid.adapter as it.lumetv.app.ui.ChannelAdapter }
                    val selected = main { liveAdapter.channelAt(199999)!!.id }
                    val catalog = main { liveAdapter.catalog!! }
                    fun atEnd() = liveGrid.findViewHolderForAdapterPosition(199999)?.itemView?.hasFocus() == true &&
                        liveAdapter.channelAt(199999)?.id == selected && liveAdapter.catalog === catalog &&
                        catalog.size == 200000 && catalog.cachedRows in 1..600
                    waitFor("focusedAtEnd", ::atEnd)
                    clickField("viewButton")
                    main { activity.onBackPressedDispatcher.onBackPressed() }
                    check(main { liveAdapter.channelAt(199999)?.id == selected })
                    val times = JSONArray()
                    val draws = JSONArray()
                    val rounds = args.getString("switchRounds")?.toIntOrNull()?.coerceIn(1, 20) ?: 1
                    repeat(rounds) { round ->
                        for (view in listOf("NOW_NEXT", "GROUPS", "GRID")) {
                            clickField("viewButton")
                            val tag = "tv_live_view_$view"
                            waitFor("choice$view") { shown().any { it.tag == tag } }
                            val frame = java.util.concurrent.CountDownLatch(1)
                            var start = 0L
                            var ready = 0L
                            main {
                                val choice = shown().single { it.tag == tag }
                                liveGrid.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                                    override fun onPreDraw(): Boolean {
                                        if (atEnd()) {
                                            liveGrid.viewTreeObserver.removeOnPreDrawListener(this)
                                            ready = System.nanoTime()
                                            frame.countDown()
                                        }
                                        return true
                                    }
                                })
                                start = System.nanoTime()
                                check(choice.performClick())
                            }
                            check(frame.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "View $view never regained focus" }
                            draws.put((ready-start) / 1000000.0)
                            runner.waitForIdleSync()
                            waitFor("keepEnd$view", ::atEnd)
                            times.put((System.nanoTime()-start) / 1000000.0)
                            if (view == "GROUPS" && round == 0) {
                                waitFor("groupRail") { shown().any { it.tag == "tv_live_groups" } }
                                capture("rail")
                                runner.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
                                waitFor("groupFocus") { shown().any { it.tag == "tv_live_groups" && it.hasFocus() } }
                                runner.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
                                waitFor("leaveGroup", ::atEnd)
                            }
                        }
                    }
                    o.put("layoutSelectableMs", draws)
                    o.put("layoutIdleMs", times)
                    // The settings route must use the same choice, including confirmation of the
                    // already active view. No second catalogue and no phantom click on playback.
                    main { check(shown().single { it.tag == "Opzioni" }.performClick()) }
                    waitFor("settingsVisible") { shown().any { it.tag == "tv_option_VIEW" } }
                    main { check(shown().single { it.tag == "tv_option_VIEW" }.performClick()) }
                    tvView("GRID")
                    waitFor("settingsFocusEnd", ::atEnd)
                    // Visit both sides of page boundaries after the starting blocks were evicted.
                    if (args.getString("edges") == "true") {
                        for (number in listOf(1, 199, 200, 201, 399, 400, 401, 150001, 200000)) {
                            clickField("sortButton")
                            main { check(modal().getButton(android.app.AlertDialog.BUTTON_NEUTRAL).performClick()) }
                            Thread.sleep(250)
                            main {
                                val dialog = modal()
                                views(dialog.window!!.decorView).filterIsInstance<EditText>().single().setText(number.toString())
                                check(dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick())
                            }
                            waitFor("position$number") {
                                liveGrid.findViewHolderForAdapterPosition(number - 1)?.itemView?.hasFocus() == true &&
                                    liveAdapter.channelAt(number - 1)?.displayNumber == number &&
                                    liveAdapter.catalog === catalog && catalog.cachedRows in 1..600
                            }
                        }
                    }
                }
                showFilters()
                clickField("groupButton")
                waitFor("groupLoaded") { shown().any {it.contentDescription=="Gruppo 1" && it.isClickable} }
                main {check(shown().first {it.contentDescription=="Gruppo 1" && it.isClickable}.performClick())}
                waitFor("groupSelected") { prefs.group(source)=="Gruppo 1" && hasCount(200) }
                showFilters()
                clickField(if(phone)"compactButton" else "viewButton")
                if (!phone) tvView("NOW_NEXT")
                waitFor("compactMode") {
                    val compact = if (phone) field(owner,"compactRows") == true
                        else ctx.getSharedPreferences("lume",0).getString("tv_live_view",null) == "NOW_NEXT"
                    compact && hasCount(200)
                }
                Thread.sleep(200)
                capture("compact")
                showFilters()
                clickField(if(phone)"orderButton" else "sortButton")
                main {
                    val list=modal().listView
                    val index=it.lumetv.app.data.LiveOrder.AZ.ordinal
                    check(list.performItemClick(list.getChildAt(index),index,list.adapter.getItemId(index)))
                }
                waitFor("ordered") { prefs.order(source,"Gruppo 1")==it.lumetv.app.data.LiveOrder.AZ && hasCount(200) }
                Thread.sleep(450)
                capture("sorted")
                if(!phone) main {activity.javaClass.getDeclaredMethod("openCatalogSearch").apply{isAccessible=true}.invoke(activity)}
                val search=main {field(owner,if(phone)"search" else "catalogSearchField") as EditText}
                main {search.setText("Rai1")}
                waitFor("normalizedSearch") {hasCount(1) && shown().filterIsInstance<TextView>().any {it.text.contains("Rai 1")}}
                Thread.sleep(250)
                capture("search")
                if(phone){
                    val browse=owner as it.lumetv.app.ui.mobile.MobileBrowseView
                    val label=main {field(owner,"scopeLabel") as TextView}
                    val oldQuality=prefs.quality(source)
                    val oldMarket=prefs.market(source)
                    try {
                        main {browse.applyLiveFilters(source,0,null)}
                        waitFor("phoneUnknownQuality"){hasCount(1) && "Non indicata" in label.text && search.text.toString()=="Rai1"}
                        main {browse.applyLiveFilters(source,576,null)}
                        waitFor("phoneSDQuality"){
                            val action=field(owner,"emptyAction") as TextView
                            "SD" in label.text && "576p" !in label.text && action.isShown && action.text=="Ricerca completa"
                        }
                    }finally {
                        main {browse.applyLiveFilters(source,oldQuality,oldMarket)}
                    }
                }
                main {search.setText("")}
                waitFor("groupPreserved") {hasCount(200) && prefs.group(source)=="Gruppo 1"}
            } finally {
                main {activity.finish()}
                prefs.edits.setGroupOrder(source,"Gruppo 1",null)
                prefs.setOrder(source,it.lumetv.app.data.LiveOrder.ORIGINAL)
                prefs.setGroup(source,null)
                prefs.selectGroupForZap(source,null)
                ctx.getSharedPreferences("live_channels",0).edit().commit()
                if (phone) ctx.getSharedPreferences("mobile_channels",0).edit().putBoolean("compact", false).commit()
                else ctx.getSharedPreferences("lume",0).edit().remove("tv_live_view").putBoolean("tv_live_list",false).commit()
            }
            return o
        }
        val times=JSONArray()
        repeat(3){i->
            if(phone){
                val filters=main{field(owner,"filterButton") as View}
                if(main{field(owner,"filtersExpanded")!=true})main{filters.performClick()}
                Thread.sleep(300)
            }
            val group=main{field(owner,"groupButton") as TextView}
            check(main{group.isShown})
            val start=System.nanoTime()
            main{group.performClick()}
            val timeout=System.currentTimeMillis()+8000
            fun ready()=main{shown().any{it.contentDescription=="Gruppo 0" && it.isClickable && it.width>0}}
            while(System.currentTimeMillis()<timeout && !ready())Thread.sleep(15)
            val ms=(System.nanoTime()-start)/1000000.0
            if(i==0){Thread.sleep(150);capture("groups");o.put("countLabel",main{shown().filterIsInstance<TextView>().find{it.text.toString().contains("risultati")}?.text?.toString()})}
            if(ready())times.put(ms) else times.put(-1)
            main{activity.onBackPressedDispatcher.onBackPressed()}
            Thread.sleep(300)
        }
        o.put("groupsVisibleMs",times)
        check(o.getString("countLabel")=="1000 risultati" && (0..2).all { times.getDouble(it)>0 })
        main{if(!activity.isFinishing)activity.finish()}
        return o
    }
}
