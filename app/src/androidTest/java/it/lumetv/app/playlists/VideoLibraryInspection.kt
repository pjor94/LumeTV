package it.lumetv.app.playlists

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.MobileActivity
import it.lumetv.app.TvActivity
import it.lumetv.app.data.*
import it.lumetv.app.playback.TvPlayer
import it.lumetv.app.ui.VideoEntry
import it.lumetv.app.ui.VideoRules
import it.lumetv.core.PlaybackMode
import it.lumetv.core.PlaybackTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** Owned synthetic artwork and media; called only by the emulator-guarded test instrumentation. */
object VideoLibraryInspection {
    fun run(runner:Instrumentation,args:Bundle):JSONObject {
        val context=runner.targetContext;val fixture=requireNotNull(args.getString("fixtureRoot"));require(Uri.parse(fixture).host=="10.0.2.2")
        val mobile=args.getString("mode")=="phone";val checks=mutableListOf<String>()
        var diagnose:(()->JSONObject)?=null
        fun <T> main(block:()->T):T {val value=AtomicReference<Result<T>>();runner.runOnMainSync {value.set(runCatching(block))};return value.get().getOrThrow()}
        fun <T> io(block:suspend()->T)=runBlocking(Dispatchers.IO){block()}
        fun capture(name:String){runner.waitForIdleSync();Thread.sleep(450);val directory=File(context.cacheDir,"video-library").apply {mkdirs()};diagnose?.invoke()?.let {directory.resolve("$name-state.json").writeText(it.toString())};runner.uiAutomation.takeScreenshot()?.let {b->directory.resolve("$name.png").outputStream().use {b.compress(Bitmap.CompressFormat.PNG,100,it)};b.recycle()}}
        fun record(label:String){checks+=label;File(context.cacheDir,"video-library-progress.json").writeText(JSONArray(checks).toString())}
        fun verify(label:String,test:()->Boolean){if(!test()){capture("failure");error(label)};record(label)}
        fun await(label:String,test:()->Boolean){val end=System.currentTimeMillis()+45_000;while(System.currentTimeMillis()<end){if(test()){record(label);return};Thread.sleep(75)};capture("failure");error(label)}
        val repo=PersonalPlaylistRepository.get(context)
        val source=io {
            repo.local();repo.state.value.forEach {repo.delete(it.id)}
            val list=buildString {
                appendLine("#EXTM3U")
                for(i in 1..220){appendLine("#EXTINF:-1 type=\"live\",Diretta $i");appendLine("$fixture/video.mp4?live=$i")}
                for(i in 1..180){
                    val year=when(i){4,6->2018;8->2025;else->2023}
                    appendLine("#EXTINF:-1 type=\"movie\" tvg-id=\"film-$i\" group-title=\"${if(i%2==0)"Avventura" else "Dramma"}\" year=\"$year\" genre=\"Avventura\" plot=\"Un viaggio tra stelle e oceani. Contenuto sintetico per il collaudo.\" poster=\"https://posters.example.org/movie-$i.png\" backdrop=\"https://posters.example.org/scene-$i.png\",Orizzonte ${i.toString().padStart(3,'0')}");appendLine("$fixture/video.mp4?movie=$i")}
                for((season,episode) in listOf(2 to 2,1 to 1,2 to 1)){appendLine("#EXTINF:-1 type=\"series\" group-title=\"Fantascienza\" poster=\"https://posters.example.org/orbita.png\" plot=\"Una serie sintetica in due stagioni.\",Orbita S0${season}E0${episode}");appendLine("$fixture/video.mp4?episode=$season-$episode")}
                appendLine("#EXTINF:-1 type=\"episode\" series-name=\"Orbita\" poster=\"https://posters.example.org/orbita.png\",Orbita - Extra");appendLine("$fixture/video.mp4?episode=extra")
                appendLine("#EXTINF:-1 type=\"vod\" group-title=\"Musica\",Concerto senza copertina");appendLine("$fixture/video.mp4?concert=1")
            }
            repo.prepareFile(list.toByteArray(),allowHttp=true,settings=PlaylistSettings(artworkHttp=true)).use {repo.save("Cinema di prova",it)}
        }
        val second=io {repo.prepareFile("#EXTM3U\n#EXTINF:-1 type=\"movie\",Alfa\n$fixture/video.mp4?second=1\n".toByteArray(),allowHttp=true).use {repo.save("Seconda lista",it)}}
        val all=io {repo.videos(VideoQuery(source=source,collapseSeries=false,limit=200)).rows}
        val movie=all.first {it.title=="Orizzonte 001"};val history=PersonalPlaybackStore.get(context)
        history.write(source,PlaybackTarget(movie.id,PlaybackMode.VOD),21_000,180_000)
        context.getSharedPreferences("lume",0).edit().putString("catalog_source",source).remove("last_channel").putStringSet("favorites",setOf(all.first {it.title=="Orizzonte 002"}.id)).commit()
        // Populate the real cache with locally authored bitmap fixtures; no external image server is contacted.
        val directory=File(context.filesDir,"video-artwork").apply {mkdirs()}
        val artwork=mutableMapOf<Triple<Int,Boolean,Boolean>,ByteArray>()
        io {for((index,item) in all.withIndex())for(backdrop in listOf(false,true)) {
            val art=repo.videoArtwork(item,backdrop) ?: continue
            val bytes=artwork.getOrPut(Triple(index%4,backdrop,item.title.startsWith("Orbita"))) {
                val bitmap=Bitmap.createBitmap(if(backdrop)1024 else 512,if(backdrop)576 else 768,Bitmap.Config.ARGB_8888)
                val canvas=Canvas(bitmap);val paint=Paint(Paint.ANTI_ALIAS_FLAG)
                val colors=listOf(Color.rgb(25,59,78),Color.rgb(78,45,51),Color.rgb(48,62,52),Color.rgb(47,45,75))
                canvas.drawColor(colors[index%colors.size]);paint.color=Color.rgb(203,172,119)
                canvas.drawCircle(bitmap.width*.68f,bitmap.height*.29f,bitmap.width*.20f,paint)
                paint.color=Color.argb(130,9,17,27);canvas.drawRect(0f,bitmap.height*.57f,bitmap.width.toFloat(),bitmap.height.toFloat(),paint)
                paint.color=Color.WHITE;paint.textSize=if(backdrop)55f else 44f;paint.typeface=android.graphics.Typeface.create("sans-serif-medium",0)
                canvas.drawText(if(item.title.startsWith("Orbita"))"ORBITA" else "ORIZZONTE",32f,bitmap.height*.78f,paint)
                paint.textSize=25f;canvas.drawText("CATALOGO DI PROVA",32f,bitmap.height*.88f,paint)
                java.io.ByteArrayOutputStream().use {out->
                    bitmap.compress(Bitmap.CompressFormat.PNG,100,out)
                    bitmap.recycle()
                    out.toByteArray()
                }
            }
            File(directory,"${item.source}-${art.cacheKey}-${if(backdrop)"b" else "p"}.image").writeBytes(bytes)
        }}
        var activity=runner.startActivitySync(Intent(context,if(mobile)MobileActivity::class.java else TvActivity::class.java).setAction(Intent.ACTION_VIEW).setData(Uri.parse("lumetv://catalog")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        var content=main {activity.findViewById<View>(android.R.id.content)}
        fun allViews(v:View):List<View> = listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap {allViews(v.getChildAt(it))} else emptyList()
        fun visible()=allViews(content).filter {it.isShown}
        diagnose={main {
            val home=content.catalogGrid()
            val manager=home?.layoutManager as? LinearLayoutManager
            fun describe(v:View?)=JSONObject().put("class",v?.javaClass?.simpleName.orEmpty()).put("text",(v as? TextView)?.text?.toString().orEmpty()).put("description",v?.contentDescription?.toString().orEmpty()).put("shown",v?.isShown==true).put("enabled",v?.isEnabled==true).put("top",v?.top ?: -1)
            JSONObject().put("focus",describe(activity.currentFocus)).put("first",manager?.findFirstVisibleItemPosition() ?: -1)
                .put("rows",JSONArray(home?.videoRows()?.map {it.rowKey}.orEmpty()))
                .put("more",JSONArray(visible().filter {it.contentDescription?.toString()?.startsWith("Vedi tutti ·")==true}.map(::describe)))
                .put("children",JSONArray(home?.let {h->(0 until h.childCount).map {i->val child=h.getChildAt(i);describe(child).put("position",h.getChildViewHolder(child).bindingAdapterPosition)}}.orEmpty()))
        }}
        fun text(value:String)=main {visible().filterIsInstance<TextView>().any {it.text.toString().contains(value)}}
        fun matches(v:View,label:String)=v.isClickable && v !is EditText && (v is TextView && v.text.toString()==label || v.contentDescription?.toString()?.let {it==label || it.startsWith("$label:") || it.startsWith("$label,")}==true)
        fun button(tag:String)=await("action $tag is reachable"){main {content.pressVideoButton(tag)}}
        fun dialog(tag:String)=await("dialog action $tag is reachable"){main {pressVideoDialog(tag)}}
        fun click(label:String) {
            if(label.startsWith("Mostra tutto:")) {
                val target=label.substringAfter(":").trim()
                await("collection $target is available"){main {content.openVideoRow(target)}}
                return
            }
            await("action $label is reachable"){main {
                val views=visible()
                val library=views.firstOrNull {it.tag=="lume_video_catalog"}
                val actions=library?.let(::allViews)?.takeIf {list->list.any {it.isShown && matches(it,label)}} ?: views
                val action=actions.lastOrNull {it.isShown && matches(it,label) && it.isEnabled}
                if(action==null) {
                    if(!mobile && label=="Dall’inizio" && library?.let(::allViews)?.any {it.tag=="video_restart" && !it.isShown}==true)
                        views.firstOrNull {it.tag=="video_more_actions" && !it.isSelected}?.performClick()
                    false
                } else {action.requestRectangleOnScreen(android.graphics.Rect(0,0,action.width,action.height),true);if(!mobile)action.requestFocus();action.performClick()}
            }}
        }
        fun back()=main {
            // Navigation intent: dismiss the VOD transport before leaving the playing title.
            val transport=visible().filterIsInstance<it.lumetv.app.ui.OnDemandControls>().any {it.isShown}
            activity.onBackPressedDispatcher.onBackPressed()
            val catalog=activity.javaClass.getDeclaredField("showingCatalog").apply {isAccessible=true}.getBoolean(activity)
            if(transport && !catalog)activity.onBackPressedDispatcher.onBackPressed()
        }
        fun grid()=main {visible().filterIsInstance<RecyclerView>().firstOrNull {it.tag=="video_grid_results"} ?: content.catalogGrid()}
        fun player()=main {activity.javaClass.getDeclaredField(if(mobile)"player" else "tvPlayer").apply {isAccessible=true}.get(activity) as TvPlayer}
        fun posterAt(list:RecyclerView,position:Int)=main {list.personalVideoAt(position)}
        await("source is loaded beyond the bounded live preview"){repo.videoSources.value==setOf(source,second)}
        click("Video")
        await("home contains continue watching films series and saved collections"){main {
            content.videoHome() && content.catalogGrid()?.videoRows()?.map {it.rowKey}.orEmpty()
                .containsAll(listOf("continue","saved","movies","series"))
        }}
        if(mobile) {
            // Compact landscape intentionally hides the brand and navigation labels.
            main {activity.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE}
            await("landscape keeps Film, Serie and Categorie directly accessible"){main {
                activity.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE &&
                    listOf("online_tab_MOVIE","online_tab_TV","online_categories").all {tag->
                        content.findViewWithTag<View>(tag)?.let {
                            it.isShown && it.isClickable && it.isEnabled && it.width>0 && it.height>0
                        }==true
                    }
            }}
            main {activity.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT}
            await("portrait restores the full navigation"){main {activity.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT}}
            await("the phone home offers a featured title and its details"){main {
                val hero=content.findViewWithTag<View>("video_featured") ?: return@main false
                hero.isShown && !hero.findViewWithTag<TextView>("video_featured_title")?.text.isNullOrBlank() &&
                    allViews(hero).any {it.isShown && it.isEnabled && it.isClickable && it.tag=="video_featured_info" && it.contentDescription?.startsWith("Dettagli di ")==true}
            }}
        }
        await("app brand and original navigation remain visible around Video"){main {visible().filterIsInstance<ImageView>().any {it.contentDescription=="Lume TV"} && visible().any {matches(it,"Canali")}}}
        if(!mobile)await("the focused shelf leaves the featured title fully visible"){main {
            val title=content.findViewWithTag<TextView>("video_featured_title") ?: return@main false
            val text=title.text.toString()
            if(text.isBlank() || title.height==0)return@main false
            val bounds=android.graphics.Rect()
            val glyph=android.graphics.Rect()
            val origin=IntArray(2)
            title.paint.getTextBounds(text,0,text.length,glyph)
            title.getLocationOnScreen(origin)
            val baseline=origin[1]+title.baseline
            title.getGlobalVisibleRect(bounds) && bounds.top<=baseline+glyph.top && bounds.bottom>=baseline+glyph.bottom
        }}
        await("movie artwork is rendered above channel-logo resolution"){main {
            visible().any {view->
                val bitmap=when(view) {
                    is ImageView->(view.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
                    is it.lumetv.app.ui.VideoHighlightArt->{
                        val frame=view.javaClass.getDeclaredField("current").apply {isAccessible=true}.get(view)
                        frame?.javaClass?.getDeclaredField("image")?.apply {isAccessible=true}?.get(frame) as? Bitmap
                    }
                    else->null
                }
                bitmap!=null && !bitmap.isRecycled && bitmap.width>256 && view.getGlobalVisibleRect(android.graphics.Rect())
            }
        }}
        await("the spotlight and Continue show two different choices with a direct save action"){main {
            val hero=content.findViewWithTag<View>("video_featured") ?: return@main false
            val title=hero.findViewWithTag<TextView>("video_featured_title")?.text?.toString()
            !title.isNullOrBlank() && title!=movie.title && hero.findViewWithTag<View>("video_featured_save")?.isClickable==true
        }}
        capture("00-home")
        // Category identity must survive both entry points, submit, ordering and the return from a title.
        val expectedAdventure=all.filter {it.title.startsWith("Orizzonte ") && it.title.substringAfterLast(" ").toInt()%2==0}.map {it.id}.toSet()
        check(expectedAdventure.size==90)
        fun adventureGrid(label:String,ordered:(List<VideoItem>)->Boolean={true}) {
            await(label) {main {
                val results=content.catalogGrid() ?: return@main false
                val rows=results.videoEntries()
                if(rows.size<90) {
                    results.showVideoAt(89)
                    return@main false
                }
                val titles=rows.indices.mapNotNull {results.personalVideoAt(it)}
                titles.size==90 && titles.map {it.id}.toSet()==expectedAdventure &&
                    ordered(titles) && results.showVideoAt(0)
            }}
        }
        fun searchFor(text:String)=main {
            val field=visible().filterIsInstance<EditText>().single {it.tag=="online_search"}
            field.requestFocus()
            field.setText(text)
            field.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH)
        }
        click("Mostra tutto: Avventura")
        adventureGrid("the Avventura home collection contains the expected 90 distinct IDs")
        button("online_find")
        searchFor("Orizzonte")
        // Observe the search submission before moving the viewport through the rest of the pages.
        if(!mobile)await("submitting a title search focuses the first TV poster") {
            grid()?.let {results->main {results.findContainingViewHolder(activity.currentFocus ?: results)?.bindingAdapterPosition==0}}==true
        }
        adventureGrid("searching from Mostra tutto preserves all 90 category IDs")
        capture("07-category-search")
        button("online_sort")
        // The native TV dialog and phone sheet are separate windows. A nested picker can
        // have the same labels as controls that remain visible behind it.
        fun dialogViews()=WindowInspector.getGlobalWindowViews()
            .filter {it!==activity.window.decorView && it.isShown && it.hasWindowFocus()}
            .flatMap(::allViews).filter {it.isShown}
        fun menu(label:String) {
            await("dialog action $label is reachable"){main {
                val control=dialogViews().singleOrNull {it.isEnabled && (matches(it,label) || label=="2018" && matches(it,"2018 · 2 titoli"))} ?: return@main false
                if(control.width<=0 || control.height<=0)return@main false
                control.requestRectangleOnScreen(android.graphics.Rect(0,0,control.width,control.height),true)
                if(!mobile)control.requestFocus()
                control.performClick()
            }}
        }
        await("the order dialog identifies relevance as the active search order"){main {
            dialogViews().any {it.isClickable && it.contentDescription?.toString()=="Predefinito · Pertinenza: Selezionato"}
        }}
        menu("Titolo A–Z")
        val titleOrder=all.filter {it.id in expectedAdventure}.map {it.title}.sorted()
        adventureGrid("title order sorts all ninety category results and preserves their IDs") {rows->
            rows.map {it.title}==titleOrder
        }
        fun byYear(descending:Boolean) {
            val label=if(descending)"Anno · più recenti" else "Anno · meno recenti"
            button("online_sort")
            menu(label)
            val years=all.filter {it.id in expectedAdventure}.map {it.year!!}.sorted()
            adventureGrid("$label retains all 90 scoped IDs in year order") {rows->
                rows.map {it.year}==(if(descending)years.reversed() else years)
            }
        }
        byYear(true)
        byYear(false)
        capture("11-year-order")
        val selectedIds=all.filter {it.year==2018 && it.id in expectedAdventure}.map {it.id}.toSet()
        check(selectedIds.size==2)
        fun exactYear(label:String) {
            await(label) {grid()?.let {results->main {
                results.videoEntries().size==2 && (0..1).map {results.personalVideoAt(it)?.id}.toSet()==selectedIds &&
                    visible().any {it.tag=="online_filters" && it.contentDescription?.contains("2018")==true}
            }}==true}
        }
        button("online_filters")
        menu("Anno di uscita");menu("Anni disponibili");menu("2018")
        await("the draft updates the preview before applying the year"){main {
            dialogViews().any {it.tag=="video_filters_apply" && matches(it,"Mostra 2 titoli")}
        }}
        verify("editing the filter leaves the current results in place"){grid()?.adapter?.itemCount==90}
        capture("12-year-filter")
        menu("Mostra 2 titoli")
        exactYear("the chosen year keeps exactly the matching films")
        val ruleName="Avventura 2018 "+source.takeLast(5)
        fun rule()=VideoRules.collections(VideoProfiles.get(context).prefs).singleOrNull {it.name==ruleName}
        button("online_collections");menu("Salva raccolta")
        await("the collection name can be entered in the dialog"){main {
            val field=dialogViews().filterIsInstance<EditText>().singleOrNull {it.contentDescription=="Nome della raccolta"} ?: return@main false
            field.setText(ruleName)
            true
        }}
        menu("Salva")
        await("the saved collection retains its category, text, year and order"){
            rule()?.query?.let {it.group=="Avventura" && it.text=="Orizzonte" && it.yearFrom==2018 &&
                it.yearTo==2018 && it.order==VideoOrder.YEAR_ASC}==true
        }
        button("online_filters")
        menu("Anno di uscita");menu("Tutti gli anni");dialog("video_filters_apply")
        adventureGrid("clearing just the year restores the 90 scoped films")
        button("online_sort");menu("Titolo A–Z")
        adventureGrid("the restored result can be reordered"){rows->rows.map {it.title}==titleOrder}
        await("a scoped title opens from the reordered results"){grid()?.let {main {it.findViewHolderForAdapterPosition(0)?.itemView?.performClick()}}==true}
        await("the category result opens its own details"){main {visible().any {it.tag=="video_detail"}}}
        back();adventureGrid("Back restores the scoped results and title IDs");back()
        button("online_collections");menu(ruleName)
        exactYear("reopening a collection reconstructs the exact two IDs")
        capture("13-collection")
        button("online_filters");menu("Azzera filtri");dialog("video_filters_apply")
        await("resetting all filters keeps the search and restores all matching films"){
            main {
                val results=content.catalogGrid() ?: return@main false
                results.showVideoAt(179) && results.videoEntries().size==180 &&
                    results.videoEntries().indices.map {results.personalVideoAt(it)?.id}.toSet()==
                        all.filter {it.title.startsWith("Orizzonte ")}.map {it.id}.toSet() &&
                    results.personalVideoAt(0)?.year==2018 && results.personalVideoAt(179)?.year==2025 &&
                    visible().none {it.tag=="online_filters" && (it.contentDescription?.contains("2018")==true ||
                        it.contentDescription?.contains("Avventura")==true)}
            }
        }
        back()
        // Change profiles through the native picker with an active collection and progress.
        val profileStore=VideoProfiles.get(context)
        val original=profileStore.active.value
        val guest=io {profileStore.save("Ospite "+source.takeLast(5),false)}
        fun switchProfile(target:String) {
            button("online_profiles")
            await("the native profile picker opens"){main {
                dialogViews().filterIsInstance<android.widget.ListView>().any {it.childCount>0}
            }}
            if(target==guest.name)capture("14-profiles")
            await("profile $target can be selected"){main {
                val list=dialogViews().filterIsInstance<android.widget.ListView>().singleOrNull() ?: return@main false
                val position=(0 until list.count).firstOrNull {list.getItemAtPosition(it).toString()==target} ?: return@main false
                val row=list.getChildAt(position-list.firstVisiblePosition)
                if(row==null){list.setSelection(position);return@main false}
                list.performItemClick(row,position,list.getItemIdAtPosition(position))
            }}
        }
        fun profileRows()=main {
            val home=content.catalogGrid()
            home?.videoRows()?.map {it.rowKey}.orEmpty()
        }
        switchProfile(guest.name)
        await("a new profile has no saved rule, progress or favorites and can browse the same films"){
            profileStore.active.value.id==guest.id && rule()==null && profileRows().let {
                "movies" in it && "continue" !in it && "saved" !in it && "rule:$ruleName" !in it
            }
        }
        switchProfile(original.name)
        await("the original profile recovers progress, favorites and the saved collection"){
            profileStore.active.value.id==original.id && rule()!=null && profileRows().containsAll(listOf("continue","saved","rule:$ruleName"))
        }
        io {profileStore.delete(guest.id)}
        button("online_collections");menu("Gestisci raccolte");menu(ruleName);menu("Elimina raccolta");menu("Elimina")
        await("removing the collection deletes its saved rule"){rule()==null}
        button("online_categories")
        await("the category selector excludes the reset action from its count"){main {
            visible().filterIsInstance<RecyclerView>().any {it.tag=="video_categories" && it.adapter?.itemCount==4} &&
                visible().filterIsInstance<TextView>().any {it.text.toString()=="4 categorie"}
        }}
        capture("08-categories")
        click("Avventura")
        adventureGrid("one tap in the category picker returns the same 90 distinct IDs")
        button("online_find")
        await("empty search offers voice and profile history"){main {
            visible().any {it.tag=="video_voice_search"} && visible().any {it.tag=="video_recent_search"}
        }}
        if(!mobile) {
            // Software keyboards own the D-pad until dismissed. Keep the edit field focused.
            runner.waitForIdleSync()
            var dispatched=false
            await("Down in an empty search reaches Voice"){
                val ready=main {
                    val field=content.findViewWithTag<EditText>("online_search")
                    val ime=androidx.core.view.WindowInsetsCompat.Type.ime()
                    val shown=androidx.core.view.ViewCompat.getRootWindowInsets(field)?.isVisible(ime)==true
                    if(shown) {
                        // The IME can finish opening after the initial idle event and consume Down.
                        dispatched=false
                        activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                            ?.hideSoftInputFromWindow(field.windowToken,0)
                    }
                    !shown && field.hasFocus()
                }
                if(ready && !dispatched) {
                    runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_DOWN)
                    dispatched=true
                }
                main {activity.currentFocus?.tag=="video_voice_search"}
            }
            repeat(2){runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)}
            await("recent searches are reachable without a keyboard"){main {activity.currentFocus?.tag=="video_recent_search"}}
        }
        searchFor("Orizzonte")
        adventureGrid("search from the category picker returns the same IDs as Mostra tutto")
        searchFor("Alfa")
        await("zero results offer an action to edit the current query"){main {content.catalogGrid()?.videoEntries()?.isEmpty()==true && visible().any {it.tag=="online_search" && it.isFocusable}}}
        capture("09-empty-search")
        button("video_search_all")
        await("global search removes category constraints without losing the text"){grid()?.let {it.adapter?.itemCount==1 && posterAt(it,0)?.title=="Alfa"}==true}
        button("video_search_return")
        await("the scoped query can be restored after searching everywhere"){main {
            visible().any {it.tag=="video_search_all"} && content.catalogGrid()?.videoEntries()?.isEmpty()==true && visible().any {it.tag=="online_search" && it.isFocusable} &&
                visible().filterIsInstance<EditText>().any {it.text.toString()=="Alfa"}
        }}
        button("video_search_all")
        searchFor("Xlfa")
        await("an error at the beginning still offers the intended title"){main {
            visible().any {it.tag=="video_spelling_suggestion" && matches(it,"Intendevi Alfa?")}
        }}
        main {visible().single {it.tag=="video_spelling_suggestion"}.performClick()}
        await("accepting the correction keeps the user in search"){grid()?.let {
            it.adapter?.itemCount==1 && posterAt(it,0)?.title=="Alfa"
        }==true}
        await("editing and correcting the global search retains the original scope"){main {
            visible().any {it.tag=="video_search_return"}
        }}
        val requestedEpisode=all.single {it.title=="Orbita S02E01"}
        searchFor("orbita 2x1")
        await("episode shorthand returns the exact episode without collapsing it into a series") {
            grid()?.let {results->results.adapter?.itemCount==1 && posterAt(results,0)?.let {
                !it.isSeries && it.source==requestedEpisode.source && it.id==requestedEpisode.id
            }==true}==true
        }
        await("the exact episode opens from the search grid"){grid()?.let {main {it.findViewHolderForAdapterPosition(0)?.itemView?.performClick()}}==true}
        await("the episode action identifies season 2 episode 1 and offers a way to the series"){main {
            visible().any {it.tag=="video_play" && it.isEnabled && (it as? TextView)?.text?.toString()=="Guarda S2 E1"} &&
                visible().any {it.tag=="video_open_series" && it.isEnabled}
        }}
        capture("10-explicit-episode")
        click("Salva episodio")
        await("the episode has an independent remove action"){text("Rimuovi episodio")}
        click("Vai alla serie")
        await("the series link opens all four episodes including extras"){text("4 episodi") && text("Stagioni ed episodi")}
        click("Segui serie")
        await("the series now offers to stop following"){main {
            visible().any {it.tag=="video_saved" && it.contentDescription=="Non seguire più la serie" && it.isEnabled}
        }}
        click("Serie seguita")
        await("unfollowing the series restores the follow action"){text("Segui serie")}
        back()
        await("Back from the series restores the requested episode"){text("Guarda S2 E1")}
        await("unfollowing a series keeps the separate saved episode"){text("Rimuovi episodio")}
        click("Rimuovi episodio")
        await("the episode can be removed separately"){text("Salva episodio")}
        back()
        await("Back from episode details restores its one search result"){grid()?.let {it.adapter?.itemCount==1 && posterAt(it,0)?.id==requestedEpisode.id}==true}
        back()
        await("Back after editing a global search restores the original scoped search"){main {
            visible().any {it.tag=="video_search_all"} && content.catalogGrid()?.videoEntries()?.isEmpty()==true && visible().any {it.tag=="online_search" && it.isFocusable} &&
                visible().filterIsInstance<EditText>().any {it.tag=="online_search" && it.text.toString()=="Alfa"}
        }}
        back()
        back()
        await("leaving the category restores the home"){main {content.videoHome()}}
        click("Mostra tutto: Film")
        await("film collection exposes every result with poster cards"){main {
            val results=content.catalogGrid() ?: return@main false
            results.showVideoAt(180) && results.videoEntries().size==181 &&
                results.videoEntries().indices.mapNotNull {results.personalVideoAt(it)?.id}.distinct().size==181
        }}
        var list=grid()!!
        if(!mobile)await("the last poster is reachable with remote focus"){main {
            list.findViewHolderForAdapterPosition(180)?.itemView?.requestFocus()==true
        }}
        main {if(mobile){content.isFocusableInTouchMode=true;content.requestFocus()}else content.findViewWithTag<View>("online_find").requestFocus();(list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(155,0)}
        await("poster grid crosses three blocks without pagination"){posterAt(list,155)!=null && main {list.findViewHolderForAdapterPosition(155)!=null}}
        verify("poster grid keeps its display cache bounded"){main {list.childCount<150 && repo.videoReadCacheState().getValue("rows")<=600}}
        if(!mobile) {
            val navigationPosition=main {if(155%(list.layoutManager as androidx.recyclerview.widget.GridLayoutManager).spanCount==0)156 else 155}
            await("deep poster is ready for directional navigation"){main {list.findViewHolderForAdapterPosition(navigationPosition)!=null}}
            main {list.findViewHolderForAdapterPosition(navigationPosition)!!.itemView.requestFocus()}
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_LEFT)
            await("D-pad moves between deep poster cards"){main {list.findContainingViewHolder(activity.currentFocus ?: list)?.bindingAdapterPosition==navigationPosition-1}}
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
            await("D-pad returns to the selected movie"){main {list.findContainingViewHolder(activity.currentFocus ?: list)?.bindingAdapterPosition==navigationPosition}}
        }
        capture("01-films")
        val selected=posterAt(list,155)!!
        main {list.findViewHolderForAdapterPosition(155)!!.itemView.apply {requestFocus();performClick()}}
        await("selecting a poster opens its title details before playback"){text(selected.title) && text("2023") && text("Un viaggio") && text("Guarda")}
        verify("browsing a movie does not automatically start its stream"){player().snapshot.channel==null}
        verify("play and save have priority, with management actions inside More"){main {
            val visibleTags=visible().map {it.tag}
            listOf("video_play","video_saved","video_more_actions").all {it in visibleTags} &&
                "video_watched" !in visibleTags && "video_hide_title" !in visibleTags
        }}
        capture("02-details")
        click("Aggiungi alla mia lista")
        val savedLabel=if(mobile)"Rimuovi dalla mia lista" else "Nella mia lista"
        await("saved status updates on the details page"){text(savedLabel)}
        click("Guarda")
        await("movie plays through the existing VOD player"){player().snapshot.let {it.channel?.id==selected.id && it.mode==PlaybackMode.VOD && it.playing}}
        back();await("Back from playback restores the movie details"){text(savedLabel)}
        back();await("Back from details restores the deep poster-grid position"){main {list.isShown && list.findViewHolderForAdapterPosition(155)!=null}}
        if(!mobile)await("Back restores D-pad focus to the same poster"){main {list.findContainingViewHolder(activity.currentFocus ?: list)?.bindingAdapterPosition==155}}
        val monitor=runner.addMonitor(activity.javaClass.name,null,false);main {activity.recreate()}
        activity=monitor.waitForActivityWithTimeout(20_000) as? ComponentActivity ?: error("Activity recreation timed out");runner.removeMonitor(monitor);content=main {activity.findViewById(android.R.id.content)}
        await("recreation restores the Video route and its poster-grid anchor"){grid()?.let {main {it.personalVideoAt(155)?.key==selected.key && it.findViewHolderForAdapterPosition(155)!=null}}==true}
        list=grid()!!
        if(mobile) {
            main {activity.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE}
            await("landscape adapts poster columns and keeps an accessible row"){main {activity.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE && (list.layoutManager as LinearLayoutManager).findFirstCompletelyVisibleItemPosition()>=0}}
            capture("03-landscape")
            main {activity.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT}
            await("portrait returns to the selected title in a usable poster grid"){main {activity.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT && list.findViewHolderForAdapterPosition(155)?.itemView?.isShown==true}}
        }
        back();button("online_tab_TV")
        await("series appear as one title rather than separate channel rows"){grid()?.adapter?.itemCount==1}
        list=grid()!!;await("series poster is loaded"){posterAt(list,0)?.displayTitle=="Orbita" && main {list.findViewHolderForAdapterPosition(0)!=null}}
        main {list.findViewHolderForAdapterPosition(0)!!.itemView.performClick()}
        await("series detail identifies its episode count"){text("4 episodi") && text("Stagioni ed episodi")}
        capture("04-series")
        verify("episode rows are displayed inside the series details"){grid()?.let {main {it.isShown && content.findViewWithTag<View>("video_detail")?.isShown==true}}==true}
        fun selectedSeason(tag:String)=main {visible().any {it.tag==tag && it.isSelected}}
        await("series opens its first numbered season with visible season choices"){grid()?.let {it.adapter?.itemCount==1 && posterAt(it,0)?.title=="Orbita S01E01"}==true && selectedSeason("video_season_1") && text("Stagione 2")}
        capture("05-seasons")
        if(!mobile) {
            list=grid()!!
            await("first-season episode is ready for D-pad navigation"){main {list.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()==true}}
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_UP)
            await("D-pad up reaches the visible season choices"){main {activity.currentFocus?.tag?.toString()?.startsWith("video_season_")==true}}
        }
        click("Stagione 2")
        await("selecting a season returns exactly its episodes"){grid()?.adapter?.itemCount==2}
        list=grid()!!;await("selected season starts from its first episode"){posterAt(list,0)?.title=="Orbita S02E01" && main {list.findViewHolderForAdapterPosition(0)!=null}}
        if(!mobile)await("choosing a season returns remote focus to its episodes"){main {list.findContainingViewHolder(activity.currentFocus ?: list)!=null}}
        verify("episode information is reachable separately from playback"){main {
            val row=list.findViewHolderForAdapterPosition(0)!!.itemView
            if(mobile)row.findViewWithTag<View>("video_episode_info")?.let {it.isShown && it.performClick()}==true
            else row.performLongClick()
        }}
        await("information opens the selected episode details without starting its stream"){
            text("Guarda S2 E1") && player().snapshot.channel?.id!=requestedEpisode.id
        }
        back()
        await("Back from episode details keeps the selected season"){selectedSeason("video_season_2") && grid()?.adapter?.itemCount==2}
        click("Altri episodi")
        await("episodes without season numbers stay in their own collection"){selectedSeason("video_season_0") && grid()?.let {it.adapter?.itemCount==1 && posterAt(it,0)?.title=="Orbita - Extra"}==true && !text("Stagione 0")}
        capture("05-unseasoned")
        click("Tutte le stagioni")
        await("all seasons remains an explicit choice"){selectedSeason("video_season_all") && grid()?.adapter?.itemCount==4}
        val seasonMonitor=runner.addMonitor(activity.javaClass.name,null,false);main {activity.recreate()}
        activity=seasonMonitor.waitForActivityWithTimeout(20_000) as? ComponentActivity ?: error("Season recreation timed out")
        runner.removeMonitor(seasonMonitor);content=main {activity.findViewById(android.R.id.content)}
        await("recreation preserves an explicit all-seasons selection"){selectedSeason("video_season_all") && grid()?.adapter?.itemCount==4}
        capture("05-all-episodes")
        click("Stagione 2")
        val continued=all.first {it.title=="Orbita S02E01"}
        io {history.write(source,PlaybackTarget(continued.id,PlaybackMode.VOD),21_000,180_000)}
        await("series details receive the episode in progress"){text("Riprendi da 0:21")}
        await("the selected season remains visible alongside the resume action"){selectedSeason("video_season_2") && grid()?.adapter?.itemCount==2}
        list=grid()!!;await("resumed season is ready for episode selection"){main {list.findViewHolderForAdapterPosition(0)!=null}}
        capture("05-episodes")
        if(mobile) {
            main {activity.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE}
            await("landscape keeps the selected season and its episodes"){selectedSeason("video_season_2") && grid()?.adapter?.itemCount==2 && main {activity.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE}}
            capture("05-season-landscape")
            main {activity.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT}
            await("portrait restores the same season and an accessible episode"){selectedSeason("video_season_2") && main {activity.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT && list.findViewHolderForAdapterPosition(0)?.itemView?.isShown==true}}
        }
        if(mobile)await("one tap on the episode row after resizing"){main {
            val row=list.findViewHolderForAdapterPosition(0)?.itemView ?: return@main false
            row.requestRectangleOnScreen(android.graphics.Rect(0,0,row.width,row.height),true)
            row.getGlobalVisibleRect(android.graphics.Rect()) && row.performClick()
        }} else {
            await("the resumed episode receives D-pad focus"){main {list.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()==true}}
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
        }
        await("the selected episode resumes directly in VOD mode with its stable ID"){player().snapshot.let {
            it.channel?.id==continued.id && it.mode==PlaybackMode.VOD && it.playing && it.position>=21_000
        }}
        back()
        await("one Back from playback restores the same episode in the series"){
            selectedSeason("video_season_2") && grid()===list && posterAt(list,0)?.id==continued.id &&
                main {list.findViewHolderForAdapterPosition(0)?.itemView?.let {it.isShown && (mobile || it.hasFocus())}==true}
        }
        repeat(2){back()}
        await("return from episodes restores the Video home"){main {content.videoHome()}}
        fun movieIndex(list:RecyclerView)=list.videoEntries().indices.firstOrNull {
            list.personalVideoAt(it)?.key==movie.key
        }
        click("Mostra tutto: Continua a guardare")
        await("continue watching includes the previously saved progress"){main {
            val grid=content.catalogGrid() ?: return@main false
            val index=movieIndex(grid) ?: return@main false
            grid.personalVideoAt(index)?.resume==21_000L && grid.showVideoAt(index)
        }}
        list=grid()!!
        if(mobile){
            await("the phone has a separate accessible play button for Continue"){main {
                val index=movieIndex(list) ?: return@main false
                val play=list.findViewHolderForAdapterPosition(index)?.itemView?.findViewWithTag<View>("video_card_play")
                play?.isShown==true && play.height>=48*context.resources.displayMetrics.density &&
                    play.contentDescription?.startsWith("Riprendi")==true && play.performClick()
            }}
            await("a single tap on Continue resumes the movie"){player().snapshot.let {it.channel?.id==movie.id && it.playing && it.position>=21_000}}
            back()
            await("the phone can still open details by tapping the same cover"){main {
                val index=movieIndex(list) ?: return@main false
                list.isShown && list.findViewHolderForAdapterPosition(index)?.itemView?.performClick()==true
            }}
        }else{
            await("the continue watching movie card receives focus"){main {
                val index=movieIndex(list) ?: return@main false
                list.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus()==true
            }}
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
            await("one OK on Continue resumes the movie"){player().snapshot.let {it.channel?.id==movie.id && it.playing && it.position>=21_000}}
            back()
            await("Back from direct resume restores the same card"){main {
                val index=list.findContainingViewHolder(activity.currentFocus ?: list)?.bindingAdapterPosition ?: -1
                list.personalVideoAt(index)?.key==movie.key
            }}
            button("online_tab_MOVIE")
            await("a movie can still be opened from Film"){main {
                val index=movieIndex(list) ?: return@main false
                list.videoEntries().size>3 && list.showVideoAt(index) &&
                    list.findViewHolderForAdapterPosition(index)?.itemView?.performClick()==true
            }}
        }
        click("Dall’inizio")
        await("starting a different video from the beginning clears its stored position"){player().snapshot.let {it.channel?.id==movie.id && it.playing && it.position<10_000}}
        val activePlayer=player();main {activePlayer.seek(17_000)}
        await("the shared VOD player can seek before restarting the same title"){player().snapshot.position>=16_000}
        back();await("return to the playing title offers its actual resume position"){
            if(mobile)text("Dall’inizio") else text("Riprendi")
        }
        main {activePlayer.pauseForCatalog();activePlayer.seek(42_000)}
        await("paused video reaches the passive progress fixture"){player().snapshot.position>=41_000}
        val playBeforeProgress=main {visible().first {it.tag=="video_play"}}
        io {history.write(source,PlaybackTarget(movie.id,PlaybackMode.VOD),42_000,180_000)}
        await("visible details receive passive progress changes"){
            if(mobile)text("Riprendi da 0:42")
            else main {content.findViewWithTag<android.widget.ProgressBar>("video_detail_progress")?.progress==233}
        }
        verify("passive detail progress keeps the existing action views"){main {visible().first {it.tag=="video_play"}===playBeforeProgress}}
        click("Dall’inizio")
        await("restarting the current video begins from zero without a second selection"){player().snapshot.let {it.channel?.id==movie.id && it.playing && it.position<10_000}}
        back()
        if(!mobile && main {visible().any {it.tag=="video_more_actions" && it.isSelected}})back()
        back()
        back()
        if(!mobile) {
            io {history.write(source,PlaybackTarget(selected.id,PlaybackMode.VOD),40_000,180_000)}
            await("the home reopens after leaving movie details"){main {content.videoHome()}}
            val home=main {checkNotNull(content.catalogGrid())}
            fun continued()=home.videoEntries().filterIsInstance<VideoEntry.Shelf>().firstOrNull {it.id=="CONTINUE"}
            fun updated(position:Long)=main {
                continued()?.items?.any {card->card.personal.any {it.key==selected.key && it.position==position}}==true
            }
            await("continue shelf receives a passive progress update"){updated(40_000L)}
            fun posters()=home.findViewWithTag<RecyclerView>("online_shelf_CONTINUE")
            await("updated title can receive focus"){main {
                val row=continued() ?: return@main false
                val index=row.items.indexOfFirst {card->card.personal.any {it.key==selected.key}}
                if(index<0)return@main false
                val shelf=posters()
                if(shelf==null || !shelf.getGlobalVisibleRect(android.graphics.Rect())) {
                    (home.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(home.videoEntries().indexOf(row),0)
                    return@main false
                }
                val poster=shelf.findViewHolderForAdapterPosition(index)
                if(poster==null)shelf.scrollToPosition(index)
                poster?.itemView?.requestFocus()==true
            }}
            io {history.write(source,PlaybackTarget(selected.id,PlaybackMode.VOD),41_000,180_000)}
            await("continue shelf refreshes the changed progress"){updated(41_000L)}
            runner.waitForIdleSync()
            verify("a passive progress update preserves the focused continue poster"){main {
                val shelf=posters() ?: return@main false
                val position=shelf.findContainingViewHolder(activity.currentFocus ?: shelf)?.bindingAdapterPosition ?: -1
                continued()?.items?.getOrNull(position)?.personal?.any {it.key==selected.key}==true
            }}
        }
        button("online_find")
        searchFor("Concerto senza copertina")
        await("search finds generic VOD without artwork or movie metadata"){grid()?.adapter?.itemCount==1 && grid()?.let {posterAt(it,0)?.title=="Concerto senza copertina"}==true}
        capture("06-no-cover")
        if(mobile)await("a submitted search leaves a touch target above any mini player"){main {
            val poster=content.catalogGrid()
                ?.findViewHolderForAdapterPosition(0)?.itemView ?: return@main false
            val rect=android.graphics.Rect()
            val playerTop=visible().filterIsInstance<it.lumetv.app.ui.mobile.MobileMiniPlayer>().firstOrNull()
                ?.let {v->android.graphics.Rect().also {r->v.getGlobalVisibleRect(r)}.top} ?: Int.MAX_VALUE
            poster.isClickable && poster.getGlobalVisibleRect(rect) &&
                minOf(rect.bottom,playerTop)-rect.top>=48*activity.resources.displayMetrics.density
        }}
        main {visible().filterIsInstance<EditText>().single {it.tag=="online_search"}.setText("")}
        await("clearing search restores the Video home"){main {content.videoHome()}}
        back()
        button("online_settings")
        dialog("video_service_lists")
        dialog("video_service_personal:$source")
        dialog("video_lists_apply")
        dialog("video_services_apply")
        await("source filter scopes the home collections"){main {
            val cards=content.catalogGrid()?.videoEntries()?.filterIsInstance<VideoEntry.Shelf>().orEmpty()
                .flatMap {it.items}.flatMap {it.personal}
            content.videoHome() && cards.isNotEmpty() && cards.all {it.source==second && it.title=="Alfa"}
        }}
        button("online_tab_MOVIE")
        await("source filter applies to the full catalog"){grid()?.let {it.adapter?.itemCount==1 && posterAt(it,0)?.title=="Alfa"}==true}
        io {repo.setEnabled(second,false);repo.setEnabled(source,false)}
        await("disabling all VOD sources restores the live catalog shell"){main {content.findViewWithTag<View>("lume_video_catalog")==null && visible().none {matches(it,"Video")}}}
        verify("navigation remains available after the last Video source disappears"){main {visible().any {matches(it,"Canali")}}}
        return JSONObject().put("passed",true).put("checks",JSONArray(checks)).put("mode",if(mobile)"phone" else "tv")
    }
}
