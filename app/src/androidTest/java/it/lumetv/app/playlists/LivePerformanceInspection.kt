package it.lumetv.app.playlists
import android.app.Instrumentation
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.CancellationSignal
import it.lumetv.app.data.*
import it.lumetv.core.MediaKind
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONObject
import org.json.JSONArray
/** Emulator-only regression for the 200k live catalogue, including 0.14 snapshots. */
object LivePerformanceInspection {
    fun run(runner: Instrumentation, args:Bundle):JSONObject = runBlocking(Dispatchers.IO){
        val context=runner.targetContext
        val personal=PersonalPlaylistRepository.get(context)
        personal.local()
        val out=JSONObject().put("mode",args.getString("mode"))
        val n=200000
        val count=1000
        fun phase(name:String){File(context.cacheDir,"ch.json").writeText(out.put("stage",name).toString())}
        val previous=personal.state.value.singleOrNull()
        if(previous!=null)check(previous.name=="Dirette sintetiche" && previous.count==n)
        val source=if(previous!=null && args.getString("phase")!="fresh")previous.id else{
            if (previous!=null) personal.delete(previous.id)
            phase("fixture")
            val input=File(context.cacheDir,"bench.m3u")
            input.bufferedWriter().use { w->
                w.appendLine("#EXTM3U")
                for(i in 1..n){
                    val label=when(i){1->"Rai 1";n->"Faro Sport";else->"Canale nazionale "+i}
                    w.appendLine("#EXTINF:-1 type=\"live\" tvg-id=\"ch$i\" tvg-chno=\"$i\" group-title=\"Gruppo ${i%count}\",$label")
                    w.appendLine("https://example.invalid/live/$i")
                }
            }
            phase("import")
            val t=System.nanoTime()
            val id=personal.prepareFile(input).use {personal.save("Dirette sintetiche",it)}
            out.put("import_ms",(System.nanoTime()-t)/1000000.0)
            input.delete()
            id
        }
        context.getSharedPreferences("lume",0).edit().putString("catalog_source",source).remove("last_channel").commit()
        val q=PersonalCatalogQuery(source=source,kind=MediaKind.TV,limit=200)
        phase("first")
        val t0=System.nanoTime()
        val first=personal.catalog(q)
        out.put("first_ms",(System.nanoTime()-t0)/1000000.0)
        out.put("total",first.total)
        check(first.total==n && first.rows.size==200)
        val current=first.rows.first()
        val next=personal.next(current,1)!!
        out.put("firstGroups",JSONArray(current.groups)).put("nextGroups",JSONArray(next.groups))
        suspend fun measure(name:String,block:suspend ()->Unit){
            val arr=JSONArray()
            out.put(name,arr)
            phase(name)
            repeat(6){
                val t=System.nanoTime()
                block()
                arr.put((System.nanoTime()-t)/1000000.0)
            }
        }
        measure("top"){check(personal.catalog(q).rows.size==200)}
        measure("last"){check(personal.catalog(q.copy(offset=199800)).rows.last().name=="Faro Sport")}
        measure("rare"){check(personal.catalog(q.copy(text="Faro Sport")).total==1)}
        measure("prefixPreview"){
            val slice=personal.catalog(q.copy(text="canale",limit=6,boundedSearch=true))
            check(slice.rows.map {it.number}==(2..7).toList())
        }
        measure("prefixFull"){
            val page=personal.catalog(q.copy(text="canale"))
            check(page.total==n-2 && page.rows.last().number==201)
        }
        measure("infixPreview"){
            val slice=personal.catalog(q.copy(text="nazionale",limit=6,boundedSearch=true))
            check(slice.rows.map {it.number}==(2..7).toList())
        }
        measure("newest"){
            check(personal.catalog(q.copy(order=LiveOrder.NEWEST,limit=5)).rows.size==5)
        }
        measure("number"){check(personal.catalog(q.copy(number=199999)).total==1)}
        measure("next"){check(personal.next(current,1)?.id==next.id)}
        measure("groupContents"){check(personal.catalog(q.copy(group="Gruppo 1")).total==200)}
        val selected=first.rows.map{it.id}.toSet()
        measure("nextFavorites"){check(personal.next(current,1,selected)?.id==next.id)}
        measure("groups"){val r=personal.groups(q.copy(limit=50));out.put("groupCount",r.second);check(r.first.size==50 && r.second==count)}
        for(x in listOf("Rai1","Rai 1","01","Faro Sport","Sport Faro"))out.put("search_"+x,personal.catalog(q.copy(text=x)).total)
        check(personal.catalog(q.copy(text="01")).rows.first().id==current.id)
        check(personal.catalog(q.copy(text="Rai1")).rows.single().id==current.id)
        check(personal.catalog(q.copy(text="Sport Faro")).rows.single().name=="Faro Sport")
        val group=q.copy(group="Gruppo 1")
        val adjacent=personal.next(current,1,query=group)!!
        check(adjacent.number==1001 && personal.next(adjacent,-1,query=group)?.id==current.id)
        check(personal.catalogPosition(adjacent,query=group)==1)
        check(personal.liveGroups(q.copy(limit=50)).first.all { it.second==200 })
        measure("groupZap"){check(personal.next(current,1,query=group)?.id==adjacent.id)}
        measure("az"){check(personal.catalog(q.copy(order=LiveOrder.AZ)).rows.size==200)}
        measure("numberOrder"){check(personal.catalog(q.copy(order=LiveOrder.NUMBER)).rows.first().number==1)}
        measure("noFeed"){check(personal.guideInputs(source).isEmpty())}
        val lag=JSONArray()
        repeat(4){
            val loading=async {personal.groups(q.copy(limit=50))}
            delay(25)
            val t=System.nanoTime()
            check(personal.next(current,1)?.id==next.id)
            lag.put((System.nanoTime()-t)/1000000.0)
            loading.await()
        }
        out.put("nextWhileGroups",lag)
        val duringSearch=JSONArray()
        repeat(6){
            val loading=async {personal.catalog(q.copy(text="nazionale 999"))}
            delay(10)
            val t=System.nanoTime()
            check(personal.next(current,1)?.id==next.id)
            duringSearch.put((System.nanoTime()-t)/1000000.0)
            loading.await()
        }
        out.put("nextWhileSearching",duringSearch)
        // A 150,000 → 10 move must cross page boundaries without re-importing the provider.
        val live=LivePreferences(context)
        val edits=live.edits
        val initial=edits.export(source)
        val order=live.order(source)
        try {
            phase("custom")
            val distant=personal.catalog(q.copy(offset=149999,limit=1)).rows.single()
            val firstGroup=personal.catalog(group).rows
            check(distant.number==150000)
            edits.move(source,distant.id,10,previous=150000)
            edits.set(source,distant.id,LiveEdit(name="Faro personale",number=900001))
            val custom=live.query(q)
            measure("customPage"){
                val page=personal.catalog(custom)
                check(page.total==n && page.rows[9].id==distant.id && page.rows[10].number==10)
            }
            measure("customNumber"){
                check(personal.catalog(q.copy(number=900001)).rows.single().id==distant.id)
            }
            check(personal.catalog(q.copy(number=150000)).total==0)
            check(personal.catalog(q.copy(text="01")).rows.single().id==current.id)
            check(personal.catalog(q.copy(text="personale faro")).rows.single().id==distant.id)
            check(personal.catalogPosition(distant,query=custom)==9)
            measure("customZap"){
                check(personal.next(distant,1,query=custom)?.number==10)
            }
            val deep=personal.catalog(custom.copy(offset=199999,limit=1)).rows.single()
            measure("customZapDeep"){check(personal.next(deep,-1,query=custom)?.number==199999)}
            check(personal.next(deep,1,query=custom)?.id==current.id)
            edits.move(source,firstGroup.last().id,1,group.group,firstGroup.size)
            val groupOrder=live.query(group)
            check(personal.catalog(groupOrder).rows.first().id==firstGroup.last().id)
            measure("customGroupZap"){
                check(personal.next(firstGroup.last(),1,query=groupOrder)?.id==firstGroup.first().id)
            }
            check(personal.catalogPosition(firstGroup.first(),query=groupOrder)==1)
            check(personal.catalog(custom).rows[9].id==distant.id)
            check(edits.export(source).length<2000)

            // Exercise a large sparse layout without writing thousands of hidden IDs
            // into application preferences. Only the synthetic fixture is read here.
            val store=PersonalPlaylistStore(File(context.filesDir,"personal-playlists"))
            val saved=checkNotNull(store.read(source))
            val ids=SQLiteDatabase.openDatabase(store.file(source).path,null,SQLiteDatabase.OPEN_READONLY).use {db->
                out.put("hasAddedIndex",db.rawQuery("SELECT 1 FROM sqlite_master WHERE name='live_added'",null).use {it.moveToFirst()})
                db.rawQuery("SELECT id FROM records WHERE active=1 ORDER BY position LIMIT 5000",null).use {cur->
                    buildList {while(cur.moveToNext())add(cur.getString(0))}
                }
            }
            val positions=ids.drop(4000).reversed().withIndex().associate {it.value to it.index+1}
            edits.restore(source,LiveLayout(moves=mapOf("" to positions)).write())
            val queries=LiveCatalogQueries(store,context.cacheDir,edits)
            val hidden=q.copy(excluded=ids.take(4000).toSet(),order=LiveOrder.CUSTOM,offset=149999,limit=1)
            val signal=CancellationSignal()
            check(queries.page(saved,hidden.copy(offset=0),1,signal){}.rows.single().number==5000)
            measure("deepWith4000Hidden1000Moves"){
                val page=queries.page(saved,hidden,1,signal){}
                check(page.total==n-4000 && page.rows.single().number==154000)
            }
            val batch=queries.page(saved,hidden.copy(offset=149999,limit=100),1,signal){}.rows
            measure("batch100Positions"){
                val (indices,actualMoves)=queries.movePositions(saved,batch,hidden,signal)
                check(actualMoves==positions)
                check(batch.withIndex().all {indices[it.value.id]==149999+it.index})
            }
        }finally {
            edits.restore(source,initial)
            live.setOrder(source,order)
            // Instrumentation can terminate the process before pending apply() writes finish.
            context.getSharedPreferences("live_channels",0).edit().commit()
        }
        check(personal.catalog(q.copy(number=150000)).rows.single().number==150000)
        if(args.getString("phase")=="prepare-reopen") {
            val last=personal.catalog(q.copy(offset=n-1)).rows.single()
            check(last.name=="Faro Sport")
            context.getSharedPreferences("lume",0).edit().putString("last_channel",last.id).commit()
        }
        phase("done")
        out
    }
}
