package it.lumetv.app.data

import android.content.SharedPreferences
import android.os.CancellationSignal
import android.database.sqlite.SQLiteDatabase
import it.lumetv.core.VodMetadata
import it.lumetv.core.VodKind
import org.json.JSONObject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Read snapshots are protected per source; an import never queues all Video reads behind its global state mutex. */
internal class VideoLibraryData(private val store:PersonalPlaylistStore,private val history:PersonalPlaybackStore,
    private val prefs:SharedPreferences,private val progress:(String,Int,Int)->Unit) {
    private data class Source(val stored:PlaylistStored,val epoch:Long)
    private data class Ready(val epoch:Long,val bytes:Long,val modified:Long,val info:VideoIndexInfo)
    private data class Request(val sources:List<Pair<String,Long>>,val files:List<Pair<Long,Long>>,val query:VideoQuery,
        val favorites:Set<String>,val series:Set<String>,val history:Long,val preview:Boolean)
    private val locks=ConcurrentHashMap<String,ReentrantReadWriteLock>()
    private val work=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val preparing=mutableMapOf<Pair<String,Long>,Deferred<VideoIndexInfo>>()
    private data class Start(val epoch:Long,val rows:List<VideoItem>)
    private val starts=ConcurrentHashMap<String,Start>()
    val initialVersion=MutableStateFlow(0L)
    private val activeProgress=linkedMapOf<String,PlaylistClassificationProgress>()
    private val ready=ConcurrentHashMap<String,Ready>()
    @Volatile private var sources=emptyMap<String,Source>()
    private val _version=MutableStateFlow(0L)
    val version=_version.asStateFlow()
    private val _favorites=MutableStateFlow(0L)
    val favoritesVersion=_favorites.asStateFlow()
    private var epoch=0L
    private val cacheLock=Any()
    private val pages=object:LinkedHashMap<Request,VideoPage>(32,.75f,true){}
    private data class FacetRequest(val request:Request,val genres:Boolean)
    private val facets=LinkedHashMap<FacetRequest,List<VideoCategory>>(8,.75f,true)
    private val counts=object:LinkedHashMap<Request,Int>(64,.75f,true){}
    private val listener=SharedPreferences.OnSharedPreferenceChangeListener {_,key->if(key=="favorites" || key=="video_saved_series")_favorites.value++}
    init {prefs.registerOnSharedPreferenceChangeListener(listener)}
    fun update(all:Collection<PlaylistStored>,available:Set<String>,changed:Set<String>) {
        val old=sources
        val next=all.filter {it.source.id in available}.associate {stored->
            val previous=old[stored.source.id]
            val same=previous!=null && stored.source.id !in changed && previous.stored.source.allowHttp==stored.source.allowHttp &&
                previous.stored.source.updated==stored.source.updated && previous.stored.source.count==stored.source.count && previous.stored.settings==stored.settings
            stored.source.id to Source(stored,if(same)previous.epoch else ++epoch)
        }
        sources=next
        if(old.mapValues {it.value.epoch}!=next.mapValues {it.value.epoch}) {
            synchronized(cacheLock){pages.clear();counts.clear();facets.clear()};_version.value++
        }
        ready.keys.retainAll(next.keys)
        starts.keys.retainAll(next.keys)
        // Do not block opening the live catalog, or index tiny unused playlists.
        for((id,source) in next)if(old[id]?.epoch!=source.epoch && (source.stored.source.count>=2048 || next.size>1 && next.values.any {it.stored.source.count>=2048})) {
            work.launch {
                try {prepare(source)}
                catch(cancelled:CancellationException){throw cancelled}
                catch(_:Exception){VideoPerformance.count("prepare_failed")} // foreground requests can retry
            }
        }
    }
    fun epoch(source:String):Long?=sources[source]?.epoch
    internal fun clearReadCache()=synchronized(cacheLock){pages.clear();counts.clear();facets.clear()}
    internal fun cacheState()=synchronized(cacheLock){mapOf("pages" to pages.size,"rows" to pages.values.sumOf {it.rows.size},"counts" to counts.size)}
    fun key(query:VideoQuery):Any=listOf(_version.value,if(query.shelf==VideoShelf.SAVED)_favorites.value else 0L,if(query.shelf==VideoShelf.CONTINUE)history.version.value else 0L)
    private fun selected(q:VideoQuery)=sources.values.filter {q.source==null || q.source==it.stored.source.id}
    private fun valid(snapshot:List<Source>)=snapshot.all {sources[it.stored.source.id]?.epoch==it.epoch}
    private fun request(snapshot:List<Source>,q:VideoQuery,preview:Boolean,files:Boolean=true):Request = Request(
        snapshot.map {it.stored.source.id to it.epoch},if(files)snapshot.map {store.file(it.stored.source.id).let {f->f.length() to f.lastModified()}} else emptyList(),q,
        prefs.getStringSet("favorites",emptySet()).orEmpty(),prefs.getStringSet("video_saved_series",emptySet()).orEmpty(),
        if(q.shelf==VideoShelf.CONTINUE)history.version.value else 0L,preview)
    private fun countKey(r:Request)=r.copy(query=r.query.copy(offset=0,limit=0,details=false,order=VideoOrder.PLAYLIST),favorites=if(r.query.shelf==VideoShelf.SAVED)r.favorites else emptySet(),series=if(r.query.shelf==VideoShelf.SAVED)r.series else emptySet(),preview=false)
    fun cached(q:VideoQuery,preview:Boolean=false):VideoPage? {
        val r=request(selected(q),q,preview,false)
        // File metadata is deliberately not touched by the UI thread. The read path validates it before publishing.
        val page=synchronized(cacheLock){pages.entries.lastOrNull {it.key.copy(files=emptyList())==r}?.value} ?: return null
        val positions=history.cachedPositions() ?: return null
        return decorate(page,positions)
    }
    private fun remember(r:Request,page:VideoPage) = synchronized(cacheLock) {
        pages[r]=page
        while(pages.size>40 || pages.values.sumOf {it.rows.size}>600)pages.remove(pages.keys.first())
        if(page.countKnown){counts[countKey(r)]=page.total;while(counts.size>64)counts.remove(counts.keys.first())}
    }
    private fun lock(id:String)=locks.getOrPut(id){ReentrantReadWriteLock(true)}
    private fun <T> readLocked(ids:List<String>,signal:CancellationSignal,action:()->T):T {
        val acquired=mutableListOf<java.util.concurrent.locks.Lock>()
        try {
            for(id in ids.sorted()) {
                val lock=lock(id).readLock()
                VideoPerformance.measure("read_wait"){while(!lock.tryLock(25,TimeUnit.MILLISECONDS))signal.throwIfCanceled()}
                acquired+=lock;signal.throwIfCanceled()
            }
            return action()
        }finally {acquired.asReversed().forEach {it.unlock()}}
    }
    fun <T> withPrevious(id:String,action:()->T):T {
        val read=lock(id).readLock()
        read.lock()
        return try {action()}finally {read.unlock()}
    }

    fun <T> write(id:String,interrupt:Boolean=true,action:()->T):T {
        if(interrupt)synchronized(preparing){preparing.filterKeys {it.first==id}.values.forEach {it.cancel()};preparing.keys.removeAll {it.first==id}}
        val sourceLock=lock(id);val lock=sourceLock.writeLock();lock.lock()
        try {
            val file=store.file(id)
            val prior=ready[id]?.takeIf {!interrupt && it.epoch==epoch(id) && it.bytes==file.length() && it.modified==file.lastModified()}
            if(prior==null)ready.remove(id)
            val result=action()
            // Metadata updates change the file timestamp, but not the indexed rows. A reader
            // must not queue for an exclusive lock behind a long-running draft replacement.
            if(prior!=null && prior.epoch==epoch(id))ready[id]=prior.copy(bytes=file.length(),modified=file.lastModified())
            return result
        }finally {lock.unlock();if(id !in sources)locks.remove(id,sourceLock)}
    }
    private fun report(id:String,state:PlaylistClassificationProgress?)=synchronized(activeProgress) {
        if(state==null)activeProgress.remove(id) else activeProgress[id]=state
        val current=activeProgress.values.firstOrNull()
        if(current==null)progress("",0,-1) else progress(current.name,current.processed,current.total)
    }

    /** Bounded preview from committed records. No credentials or stream addresses leave the store. */
    private fun seed(source:Source,db:SQLiteDatabase) {
        val stored=source.stored
        if(stored.source.count<2048)return
        val filter=if(stored.settings.contentOverride==null)" AND content='VOD'" else ""
        val films=mutableListOf<VideoItem>()
        val other=mutableListOf<VideoItem>()
        db.rawQuery("SELECT id,payload FROM records WHERE active=1$filter ORDER BY position LIMIT 64",null).use {c->
            while(films.size<16 && c.moveToNext()) {
                val entry=store.decodeEntry(JSONObject(c.getString(1)),stored.descriptor)
                val v=VodMetadata.from(entry)
                val target=if(v.kind==VodKind.MOVIE)films else other
                if(target.size<16)target+=VideoItem(c.getString(0),stored.source.id,v.title,v.kind,
                    season=v.season,episode=v.episode,year=v.year,duration=v.duration,description=v.description,
                    genres=v.genres,groups=entry.groups.toList())
            }
        }
        val rows=films.ifEmpty {other}
        if(rows.isEmpty() || !valid(listOf(source)))return
        history.snapshot()
        starts[stored.source.id]=Start(source.epoch,rows)
        synchronized(starts){initialVersion.value++}
    }

    fun initial(q:VideoQuery):VideoPage? {
        if(q!=VideoQuery(source=q.source,details=q.details))return null
        val snapshot=selected(q)
        if(snapshot.all {ready[it.stored.source.id]?.epoch==it.epoch})return null
        val items=snapshot.sortedBy {it.stored.source.id}.flatMap {source->
            val id=source.stored.source.id
            starts[id]?.takeIf {it.epoch==source.epoch && ready[id]?.epoch!=it.epoch}?.rows.orEmpty()
        }.take(16)
        if(items.isEmpty())return null
        val favorites=prefs.getStringSet("favorites",emptySet()).orEmpty()
        return positions(VideoPage(items.map {it.copy(saved=it.id in favorites)},items.size,false))
    }

    /** Return only ready sources while another list is still preparing. */
    fun availableDuringBuild(q:VideoQuery):List<PersonalPlaylistSource> {
        val snapshot=selected(q)
        if(snapshot.size<2)return emptyList()
        return snapshot.filter {ready[it.stored.source.id]?.epoch==it.epoch}
            .takeIf {it.size<snapshot.size}.orEmpty().map {it.stored.source}
    }

    fun provisionalDetail(item:VideoItem):VideoItem? {
        val source=sources[item.source] ?: return null
        if(ready[item.source]?.epoch==source.epoch)return null
        val raw=starts[item.source]?.takeIf {it.epoch==source.epoch}?.rows?.find {it.id==item.id} ?: return null
        val saved=item.id in prefs.getStringSet("favorites",emptySet()).orEmpty()
        return positions(VideoPage(listOf(raw.copy(saved=saved)),1)).rows.single()
    }

    private suspend fun prepare(source:Source):VideoIndexInfo {
        val id=source.stored.source.id;val file=store.file(id)
        ready[id]?.takeIf {it.epoch==source.epoch && it.bytes==file.length() && it.modified==file.lastModified()}?.let {return it.info}
        val key=id to source.epoch
        val task=synchronized(preparing) {preparing[key]?.takeIf {it.isActive} ?: work.async(start=CoroutineStart.LAZY) {
            val operation=currentCoroutineContext();val lock=lock(id).writeLock()
            while(!lock.tryLock(25,TimeUnit.MILLISECONDS))operation.ensureActive()
            try {
                operation.ensureActive();if(!valid(listOf(source)))throw CancellationException("Video source changed")
                ready[id]?.takeIf {it.epoch==source.epoch && it.bytes==file.length() && it.modified==file.lastModified()}?.let {return@async it.info}
                val info=try {
                    VideoPerformance.measure("prepare") {
                        VideoCatalogIndex.build(store,source.stored,file,{operation.ensureActive()},
                            {name,n,total->report(id,PlaylistClassificationProgress(name,n,total))},
                            betweenChunks={
                                // Let metadata-only writers and raw artwork reads through at durable boundaries.
                                lock.unlock()
                                lock.lock()
                                operation.ensureActive()
                                if(!valid(listOf(source)))throw CancellationException("Video source changed")
                            },onStart={db->seed(source,db)})
                    }
                }finally {report(id,null)}
                ready[id]=Ready(source.epoch,file.length(),file.lastModified(),info)
                starts.remove(id)
                if(sources.size>1)synchronized(starts){initialVersion.value++}
                info
            }finally {lock.unlock()}
        }.also {created->
            preparing[key]=created
            created.invokeOnCompletion {synchronized(preparing){if(preparing[key]===created)preparing.remove(key)}}
            created.start()
        }}
        return task.await()
    }
    private suspend fun <T> sql(action:(CancellationSignal)->T):T = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine {continuation->
            val signal=CancellationSignal();continuation.invokeOnCancellation {signal.cancel()}
            try {signal.throwIfCanceled();val value=action(signal);if(continuation.isActive)continuation.resume(value)}
            catch(error:Exception){if(continuation.isActive)continuation.resumeWithException(error)}
        }
    }
    suspend fun page(q:VideoQuery,preview:Boolean=false):VideoPage = withContext(Dispatchers.IO) {
        for(attempt in 0..2) {
            val snapshot=selected(q)
            if(snapshot.isEmpty() || q.group=="" || q.shelf==VideoShelf.SAVED && prefs.getStringSet("favorites",emptySet()).isNullOrEmpty() && prefs.getStringSet("video_saved_series",emptySet()).isNullOrEmpty() ||
                q.shelf==VideoShelf.CONTINUE && history.snapshot().none {(key,p)->p.position>=5000 && !p.completed && !p.hidden && snapshot.any {it.stored.source.id==key.first}})return@withContext VideoPage(emptyList(),0,!preview)
            val indexed=snapshot.map {VideoSource(it.stored,prepare(it))}
            val value=sql {signal->readLocked(snapshot.map {it.stored.source.id},signal) {
                if(!valid(snapshot))return@readLocked null
                val request=request(snapshot,q,preview)
                val cached=synchronized(cacheLock){pages[request]}
                val raw=if(cached!=null){VideoPerformance.count("page_cache_hit");cached} else {
                    val known=synchronized(cacheLock){counts[countKey(request)]}
                    if(known!=null)VideoPerformance.count("count_cache_hit")
                    val result=store.videoPage(indexed,q,history.database(),request.favorites,request.series,signal,known,preview)
                    if(valid(snapshot))remember(request,result);result
                }
                if(!valid(snapshot))return@readLocked null
                val positions=history.snapshot()
                decorate(raw,positions)
            }}
            if(value!=null)return@withContext value
        }
        throw java.io.IOException("La lista è cambiata. Riapri i video.")
    }
    private fun decorate(page:VideoPage,positions:Map<Pair<String,String>,WatchPosition>)=page.copy(rows=page.rows.map {item->
        positions[item.source to item.id]?.let {p->item.copy(position=p.position,watchedDuration=p.duration,completed=p.completed,hiddenFromContinue=p.hidden)} ?: item.copy(position=0,watchedDuration=0,completed=false,hiddenFromContinue=false)
    })
    fun positions(page:VideoPage)=history.cachedPositions()?.let {decorate(page,it)} ?: page
    suspend fun <T> readSource(id:String,indexed:Boolean=true,action:(PlaylistStored,CancellationSignal)->T):T? = withContext(Dispatchers.IO) {
        val snapshot=sources[id] ?: return@withContext null;if(indexed)prepare(snapshot)
        sql {signal->readLocked(listOf(id),signal){if(valid(listOf(snapshot)))action(snapshot.stored,signal) else null}}
    }
    suspend fun categories(q:VideoQuery,genres:Boolean):List<VideoCategory> = withContext(Dispatchers.IO) {
        val snapshot=selected(q)
        if(snapshot.isEmpty())return@withContext emptyList()
        val indexed=snapshot.map {VideoSource(it.stored,prepare(it))}
        sql {signal->readLocked(snapshot.map {it.stored.source.id},signal) {
            if(!valid(snapshot))return@readLocked emptyList()
            val r=countKey(request(snapshot,q,false))
            val key=FacetRequest(r,genres)
            synchronized(cacheLock){facets[key]}?.let {return@readLocked it}
            val result=store.videoCategories(indexed,q,genres,history.database(),r.favorites,r.series,signal)
            // Bound retained choices, particularly on TVs with small heaps.
            if(result.size<=3000 && valid(snapshot))synchronized(cacheLock) {
                facets[key]=result
                while(facets.size>8 || facets.values.sumOf {it.size}>6000)facets.remove(facets.keys.first())
            }
            result
        }}
    }
    suspend fun groups(q:VideoQuery,limit:Int=6):List<String> = withContext(Dispatchers.IO) {
        val snapshot=selected(q);val indexed=snapshot.map {VideoSource(it.stored,prepare(it))}
        sql {signal->readLocked(snapshot.map {it.stored.source.id},signal){
            if(!valid(snapshot))return@readLocked emptyList()
            indexed.flatMap {source->android.database.sqlite.SQLiteDatabase.openDatabase(store.file(source.id).path,null,android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use {db->
                db.rawQuery("SELECT g.name FROM video_groups g WHERE g.id<>0 AND EXISTS(SELECT 1 FROM video_titles t WHERE t.scope=? AND t.group_id=g.id) ORDER BY g.name COLLATE NOCASE,g.name LIMIT ?",arrayOf(source.scope.toString(),limit.toString()),signal).use {c->buildList {while(c.moveToNext())add(c.getString(0))}}
            }}.distinct().sortedWith(::groupOrder).take(limit)
        }}
    }
    /** SQLite NOCASE folds ASCII only; compare code points to preserve its UTF-8 ordering across sources. */
    private fun groupOrder(a:String,b:String):Int {
        var i=0;var j=0
        while(i<a.length && j<b.length) {
            val left=a.codePointAt(i);val right=b.codePointAt(j)
            val x=if(left in 65..90)left+32 else left;val y=if(right in 65..90)right+32 else right
            if(x!=y)return x.compareTo(y)
            i+=Character.charCount(left);j+=Character.charCount(right)
        }
        return if(i<a.length)1 else if(j<b.length)-1 else a.compareTo(b)
    }
}
