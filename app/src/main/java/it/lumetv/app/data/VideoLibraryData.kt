package it.lumetv.app.data

import android.content.SharedPreferences
import android.os.CancellationSignal
import android.database.sqlite.SQLiteDatabase
import it.lumetv.core.VodMetadata
import it.lumetv.core.VodKind
import org.json.JSONArray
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
    private val fallbackPrefs:SharedPreferences,private val profiles:VideoProfiles?=null,
    private val metadata:(()->VideoMetadataRepository)?=null,private val progress:(String,Int,Int)->Unit) {
    private val prefs get()=profiles?.prefs ?: fallbackPrefs
    private val active get()=profiles?.active?.value
    private val hidden get()=prefs.getStringSet("vod14.hiddenTitles",emptySet()).orEmpty()
    private data class Facts(val epoch:Long,val revision:Long,val values:Map<String,VideoCatalogFact>)
    private val catalogCache=ConcurrentHashMap<String,Facts>()
    private fun catalogRevision(query:VideoQuery,force:Boolean=false):Long {
        if(!force && !query.needsCatalogFacts)return 0L
        val repository=metadata?.invoke() ?: return 0L
        return query.source?.let {repository.catalogVersion(it)} ?: repository.catalogVersion
    }
    /** Called under the source read lock, after checking the page or category cache. */
    private fun enrich(indexed:List<VideoSource>,snapshot:List<Source>,query:VideoQuery,
                       signal:CancellationSignal,force:Boolean=false):List<VideoSource> {
        if(!force && !query.needsCatalogFacts)return indexed
        val repository=metadata?.invoke() ?: return indexed
        return indexed.mapIndexed {index,source->
            signal.throwIfCanceled()
            val id=source.id
            val epoch=snapshot[index].epoch
            val revision=repository.catalogVersion(id)
            val facts=catalogCache[id]?.takeIf {it.epoch==epoch && it.revision==revision}?.values ?: try {
                VideoPerformance.measure("catalog_facts") {
                    repository.catalogFacts(source.stored,store,epoch,signal).associateBy {it.key}
                }.also {catalogCache[id]=Facts(epoch,revision,it)}
            } catch(_:android.database.sqlite.SQLiteException){emptyMap()}
            if(facts.isEmpty())source else source.copy(facts=facts)
        }
    }
    private suspend fun indexed(snapshot:List<Source>,profile:VideoProfile?,query:VideoQuery):List<VideoSource> {
        val exclusions=hidden
        val ranks=when {
            !query.ordersSaves -> emptyMap()
            query.order==VideoOrder.SAVED_AT -> VideoSaves.dates(prefs)
            else -> VideoSaves.order(prefs).mapIndexed {i,key->key to (Int.MAX_VALUE-i).toLong()}.toMap()
        }
        return snapshot.map {source->
            val id=source.stored.source.id
            val allowed=if(profile?.kids==true)profile.allowedGroups[id].orEmpty() else null
            val info=prepare(source)
            VideoSource(source.stored,info,allowed,hidden=exclusions.asSequence()
                .filter {it.startsWith("$id:")}.map {it.substringAfter(':')}.toSet(),saveRanks=ranks)
        }
    }
    private data class Source(val stored:PlaylistStored,val epoch:Long)
    private data class Ready(val epoch:Long,val bytes:Long,val modified:Long,val info:VideoIndexInfo)
    private data class Request(val sources:List<Pair<String,Long>>,val files:List<Pair<Long,Long>>,val query:VideoQuery,
        val favorites:Set<String>,val series:Set<String>,val history:Long,val preview:Boolean,
        val profile:VideoProfile?,val exclusions:Set<String>,val metadataVersion:Long,val saveRevision:Long)
    private val locks=ConcurrentHashMap<String,ReentrantReadWriteLock>()
    private val work=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val preparing=mutableMapOf<Pair<String,Long>,Deferred<VideoIndexInfo>>()
    private data class Start(val epoch:Long,val profile:VideoProfile?,val rows:List<VideoItem>)
    private val starts=ConcurrentHashMap<String,Start>()
    val initialVersion=MutableStateFlow(0L)
    private val activeProgress=linkedMapOf<String,PlaylistClassificationProgress>()
    private val ready=ConcurrentHashMap<String,Ready>()
    @Volatile private var sources=emptyMap<String,Source>()
    private val _version=MutableStateFlow(0L)
    val version=_version.asStateFlow()
    private val _favorites=MutableStateFlow(0L)
    val favoritesVersion=profiles?.version ?: _favorites.asStateFlow()
    private var epoch=0L
    private val cacheLock=Any()
    private val pages=object:LinkedHashMap<Request,VideoPage>(32,.75f,true){}
    private data class FacetRequest(val request:Request,val genres:Boolean)
    private val facets=LinkedHashMap<FacetRequest,List<VideoCategory>>(8,.75f,true)
    private val counts=object:LinkedHashMap<Request,Int>(64,.75f,true){}
    private val listener=SharedPreferences.OnSharedPreferenceChangeListener {_,key->if(key=="favorites" || key=="video_saved_series" || key=="vod14.savedOrder" || key=="vod14.savedAt")_favorites.value++}
    init {if(profiles==null)prefs.registerOnSharedPreferenceChangeListener(listener)}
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
        catalogCache.keys.retainAll(next.keys)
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
    fun key(query:VideoQuery):Any=listOf(_version.value,active,profiles?.selection,profiles?.version?.value,hidden,
        catalogRevision(query),if(query.usesFavorites)favoritesVersion.value else 0L,
        if(query.usesHistory)history.version.value else 0L)
    private fun selected(q:VideoQuery):List<Source> {
        val profile=active
        return sources.values.filter {source->
            val id=source.stored.source.id
            q.allowsList(id) && (profile?.kids!=true || !profile.allowedGroups[id].isNullOrEmpty())
        }
    }
    private fun valid(snapshot:List<Source>)=snapshot.all {sources[it.stored.source.id]?.epoch==it.epoch}
    private fun request(snapshot:List<Source>,q:VideoQuery,preview:Boolean,files:Boolean=true,forceFacts:Boolean=false):Request = Request(
        snapshot.map {it.stored.source.id to it.epoch},if(files)snapshot.map {store.file(it.stored.source.id).let {f->f.length() to f.lastModified()}} else emptyList(),q,
        prefs.getStringSet("favorites",emptySet()).orEmpty(),prefs.getStringSet("video_saved_series",emptySet()).orEmpty(),
        if(q.usesHistory)history.version.value else 0L,preview,active,hidden,catalogRevision(q,forceFacts),
        if(q.ordersSaves)favoritesVersion.value else 0L)
    private fun countKey(r:Request)=r.copy(query=r.query.copy(offset=0,limit=0,details=false,order=VideoOrder.PLAYLIST),
        favorites=if(r.query.usesFavorites)r.favorites else emptySet(),series=if(r.query.usesFavorites)r.series else emptySet(),preview=false)
    fun cached(q:VideoQuery,preview:Boolean=false):VideoPage? {
        val r=request(selected(q),q,preview,false)
        // File metadata is deliberately not touched by the UI thread. The read path validates it before publishing.
        val page=synchronized(cacheLock){pages.entries.lastOrNull {it.key.copy(files=emptyList())==r}?.value} ?: return null
        val positions=history.cachedPositions() ?: return null
        return decorate(page,positions).takeIf {r.profile==active}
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

    private fun VideoItem.previewAllowed(profile:VideoProfile?,exclusions:Set<String>):Boolean =
        profile?.allows(source,groups)!=false && "$source:$id" !in exclusions &&
            (seriesId.isEmpty() || "$source:$seriesId" !in exclusions)

    /** Read a bounded set of committed rows, even while the old VOD index is being
     * replaced. A child profile seeks into its own categories using the playlist
     * membership index. Never fall back to the unrestricted query on an empty match. */
    private fun seed(source:Source,db:SQLiteDatabase) {
        val stored=source.stored
        if(stored.source.count<2048)return
        val id=stored.source.id
        val profile=active
        val allowed=if(profile?.kids==true)profile.allowedGroups[id].orEmpty() else null
        if(allowed?.isEmpty()==true)return
        val exclusions=hidden
        val filter=if(stored.settings.contentOverride==null)" AND r.content='VOD'" else ""
        val films=mutableListOf<VideoItem>()
        val other=mutableListOf<VideoItem>()
        val seen=hashSetOf<String>()
        val fields="r.id,r.payload,r.groups_json"
        var remaining=64
        fun read(sql:String,args:Array<String>?) {
            db.rawQuery(sql,args).use {c->
                while(remaining>0 && films.size<16 && c.moveToNext()) {
                    remaining--
                    val channel=c.getString(0)
                    if(!seen.add(channel) || "$id:$channel" in exclusions)continue
                    val groups=JSONArray(c.getString(2)).let {array->List(array.length()){array.getString(it)}}
                    if(profile?.allows(id,groups)==false)continue
                    val entry=store.decodeEntry(JSONObject(PlaylistPayload.read(c,1)),stored.descriptor)
                    if(profile?.allows(id,entry.groups)==false)continue
                    val v=VodMetadata.from(entry)
                    val target=if(v.kind==VodKind.MOVIE)films else other
                    val item=VideoItem(channel,id,v.title,v.kind,seriesTitle=v.seriesTitle,seriesId=v.seriesKey,
                        season=v.season,episode=v.episode,year=v.year,duration=v.duration,description=v.description,
                        genres=v.genres,groups=if(allowed==null)groups else groups.filter {it in allowed})
                    if(target.size<16 && item.previewAllowed(profile,exclusions))target+=item
                }
            }
        }
        if(allowed==null)read("SELECT $fields FROM records r WHERE r.active=1$filter ORDER BY r.position LIMIT 64",null)
        else for(group in allowed.take(16)) {
            if(remaining==0 || films.size==16)break
            read("""SELECT $fields FROM (SELECT position FROM record_groups
                WHERE group_name=? ORDER BY position LIMIT 64) g
                CROSS JOIN records r ON r.position=g.position WHERE r.active=1$filter ORDER BY g.position""",arrayOf(group))
        }
        val rows=films.ifEmpty {other}
        if(rows.isEmpty() || !valid(listOf(source)) || active!=profile)return
        history.snapshot()
        starts[id]=Start(source.epoch,profile,rows)
        synchronized(starts){initialVersion.value++}
    }

    fun initial(q:VideoQuery):VideoPage? {
        if(q!=VideoQuery(source=q.source,details=q.details,sources=q.sources,services=q.services,unified=q.unified))return null
        val profile=active
        val exclusions=hidden
        val snapshot=selected(q)
        if(snapshot.all {ready[it.stored.source.id]?.epoch==it.epoch})return null
        val items=snapshot.sortedBy {it.stored.source.id}.flatMap {source->
            val id=source.stored.source.id
            starts[id]?.takeIf {it.epoch==source.epoch && it.profile==profile && ready[id]?.epoch!=it.epoch}?.rows.orEmpty()
        }.filter {it.previewAllowed(profile,exclusions)}.take(16)
        if(items.isEmpty())return null
        val favorites=prefs.getStringSet("favorites",emptySet()).orEmpty()
        return positions(VideoPage(items.map {it.copy(saved=it.id in favorites)},items.size,false))
            .takeIf {active==profile && exclusions==hidden && valid(snapshot)}
    }

    /** Return only ready sources while another list is still preparing. */
    fun availableDuringBuild(q:VideoQuery):List<PersonalPlaylistSource> {
        val snapshot=selected(q)
        if(snapshot.size<2)return emptyList()
        return snapshot.filter {ready[it.stored.source.id]?.epoch==it.epoch}
            .takeIf {it.size<snapshot.size}.orEmpty().map {it.stored.source}
    }

    fun provisionalDetail(item:VideoItem):VideoItem? {
        val profile=active
        val exclusions=hidden
        val source=sources[item.source] ?: return null
        if(ready[item.source]?.epoch==source.epoch)return null
        val raw=starts[item.source]?.takeIf {it.epoch==source.epoch && it.profile==profile}?.rows?.find {it.id==item.id} ?: return null
        if(!raw.previewAllowed(profile,exclusions))return null
        val saved=item.id in prefs.getStringSet("favorites",emptySet()).orEmpty()
        return positions(VideoPage(listOf(raw.copy(saved=saved)),1)).rows.single()
            .takeIf {profile==active && exclusions==hidden && valid(listOf(source))}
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
                ready.remove(id)
                val info=try {
                    VideoPerformance.measure("prepare") {
                        val check={operation.ensureActive()}
                        val notify={name:String,n:Int,total:Int->report(id,PlaylistClassificationProgress(name,n,total))}
                        val checkpoint={
                            // Let metadata-only writers and raw artwork reads through at durable boundaries.
                            lock.unlock()
                            lock.lock()
                            operation.ensureActive()
                            if(!valid(listOf(source)))throw CancellationException("Video source changed")
                        }
                        val start={db:SQLiteDatabase->seed(source,db)}
                        VideoIndexMigration.migrate(store,source.stored,check,notify,checkpoint,start)
                            ?: VideoCatalogIndex.build(store,source.stored,file,check,notify,
                                betweenChunks=checkpoint,onStart=start)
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
    /** A result computed for a previous visit is invalid even if the viewer selected A → B → A.
     * Capture before dispatch and check again after returning to the caller's dispatcher. */
    private suspend fun <T> readVisit(empty:T, block:suspend (Long?)->T):T {
        val visit=profiles?.selection
        val value=withContext(Dispatchers.IO) {
            if(visit==profiles?.selection)block(visit) else empty
        }
        return if(visit==profiles?.selection)value else empty
    }
    suspend fun page(q:VideoQuery,preview:Boolean=false):VideoPage = readVisit(VideoPage(emptyList(),0,!preview)) { visit ->
        for(attempt in 0..2) {
            val snapshot=selected(q)
            if(snapshot.isEmpty() || q.group=="" || q.usesFavorites && prefs.getStringSet("favorites",emptySet()).isNullOrEmpty() && prefs.getStringSet("video_saved_series",emptySet()).isNullOrEmpty() ||
                q.shelf==VideoShelf.NEXT && history.snapshot().none {(key,p)->p.completed && snapshot.any {it.stored.source.id==key.first}} ||
                q.shelf==VideoShelf.CONTINUE && history.snapshot().none {(key,p)->p.position>=5000 && !p.completed && !p.hidden && snapshot.any {it.stored.source.id==key.first}})return@readVisit VideoPage(emptyList(),0,!preview)
            val profile=active
            val indexed=indexed(snapshot,profile,q)
            val value=sql {signal->readLocked(snapshot.map {it.stored.source.id},signal) {
                if(!valid(snapshot) || profile!=active)return@readLocked null
                val request=request(snapshot,q,preview)
                val cached=synchronized(cacheLock){pages[request]}
                val raw=if(cached!=null){VideoPerformance.count("page_cache_hit");cached} else {
                    val known=synchronized(cacheLock){counts[countKey(request)]}
                    if(known!=null)VideoPerformance.count("count_cache_hit")
                    val selected=enrich(indexed,snapshot,q,signal)
                    val result=store.videoPage(selected,q,history.database(),request.favorites,request.series,signal,known,preview)
                    if(valid(snapshot) && profile==active && request.profile==profile && visit==profiles?.selection)remember(request,result);result
                }
                if(!valid(snapshot) || profile!=active)return@readLocked null
                val positions=history.snapshot()
                decorate(raw,positions).takeIf {profile==active}
            }}
            if(value!=null)return@readVisit value
        }
        throw java.io.IOException("La lista è cambiata. Riapri i video.")
    }
    private fun decorate(page:VideoPage,positions:Map<Pair<String,String>,WatchPosition>)=page.copy(rows=page.rows.map {item->
        positions[item.source to item.id]?.let {p->item.copy(position=p.position,watchedDuration=p.duration,completed=p.completed,hiddenFromContinue=p.hidden)} ?: item.copy(position=0,watchedDuration=0,completed=false,hiddenFromContinue=false)
    })
    /** Visible cards can remain mounted while the viewer changes a favorite on a detail screen.
     * Refresh the flags alongside cached progress without querying the playlist or the network. */
    fun positions(page:VideoPage):VideoPage {
        val progress=history.cachedPositions()?.let {decorate(page,it)} ?: page
        val preferences=prefs
        val favorites=preferences.getStringSet("favorites",emptySet()).orEmpty()
        val series=preferences.getStringSet("video_saved_series",emptySet()).orEmpty()
        return progress.copy(rows=progress.rows.map {item->
            val follows=item.seriesId.isNotBlank() && "${item.source}:${item.seriesId}" in series
            val saved=if(item.isSeries)follows else item.id in favorites
            val episode=!item.isSeries && item.kind==VodKind.EPISODE && saved
            if(item.saved==saved && item.seriesSaved==follows && item.episodeSaved==episode)item
            else item.copy(saved=saved,seriesSaved=follows,episodeSaved=episode)
        })
    }
    suspend fun <T> readSource(id:String,indexed:Boolean=true,action:(PlaylistStored,CancellationSignal)->T):T? = readVisit<T?>(null) {
        val profile=active
        val snapshot=sources[id] ?: return@readVisit null;if(indexed)prepare(snapshot)
        sql {signal->readLocked(listOf(id),signal){if(profile==active && valid(listOf(snapshot)))action(snapshot.stored,signal).takeIf {active==profile} else null}}
    }
    suspend fun categories(q:VideoQuery,genres:Boolean):List<VideoCategory> = readVisit(emptyList()) { visit ->
        val snapshot=selected(q)
        if(snapshot.isEmpty())return@readVisit emptyList()
        val profile=active
        val indexed=indexed(snapshot,profile,q)
        sql {signal->readLocked(snapshot.map {it.stored.source.id},signal) {
            if(!valid(snapshot) || active!=profile)return@readLocked emptyList()
            // The snapshot includes every source ID and epoch, its file, profile and exclusions.
            // "All lists" with just one list selected has the same plain categories as that list.
            val scope=if(!genres && !q.needsCatalogFacts && snapshot.size==1)
                q.copy(source=snapshot.single().stored.source.id) else q
            val r=countKey(request(snapshot,scope,false,forceFacts=genres))
            val key=FacetRequest(r,genres)
            synchronized(cacheLock){facets[key]}?.let {
                VideoPerformance.count("category_cache_hit")
                return@readLocked it
            }
            val selected=enrich(indexed,snapshot,q,signal,force=genres)
            val derived=mutableMapOf<FacetRequest,List<VideoCategory>>()
            val result=store.videoCategories(selected,q,genres,history.database(),r.favorites,r.series,signal) {kind,choices->
                derived[FacetRequest(r.copy(query=r.query.copy(kind=kind)),false)]=choices
            }
            // Bound retained choices, particularly on TVs with small heaps.
            if(profile!=active || r.profile!=profile || visit!=profiles?.selection)return@readLocked emptyList()
            if(result.size<=3000 && valid(snapshot))synchronized(cacheLock) {
                facets.putAll(derived)
                facets[key]=result
                while(facets.size>8 || facets.values.sumOf {it.size}>6000)facets.remove(facets.keys.first())
            }
            result
        }}
    }
    suspend fun years(q:VideoQuery):List<VideoYearCount> =
        options(q.copy(yearFrom=null,yearTo=null,unknownYear=false),VideoFacet.YEAR)
            .map {VideoYearCount(it.key.toIntOrNull(),it.value)}.sortedByDescending {it.year}
    suspend fun languages(q:VideoQuery):List<String> =
        options(q.copy(language=null),VideoFacet.LANGUAGE).keys.sorted()
    suspend fun qualities(q:VideoQuery):List<String> =
        options(q.copy(quality=null),VideoFacet.QUALITY).keys.sortedBy {listOf("4K","FHD","HD","SD").indexOf(it)}
    private suspend fun options(q:VideoQuery,facet:VideoFacet):Map<String,Int> = readVisit(emptyMap()) {
        val profile=active
        val snapshot=selected(q)
        if(snapshot.isEmpty())return@readVisit emptyMap()
        val indexed=indexed(snapshot,profile,q)
        sql {signal->readLocked(snapshot.map {it.stored.source.id},signal) {
            if(!valid(snapshot) || active!=profile)return@readLocked emptyMap()
            val r=request(snapshot,q,false)
            val selected=enrich(indexed,snapshot,q,signal,force=facet==VideoFacet.YEAR)
            val result=store.videoOptions(selected,q,facet,history.database(),r.favorites,r.series,signal)
            if(active==profile && r.profile==profile)result else emptyMap()
        }}
    }
    suspend fun groups(q:VideoQuery,limit:Int=6):List<String> = readVisit(emptyList()) {
        if(active?.kids==true || hidden.isNotEmpty())return@readVisit categories(q,false).map {it.name}.take(limit)
        val snapshot=selected(q);val profile=active
        val indexed=indexed(snapshot,profile,q)
        sql {signal->readLocked(snapshot.map {it.stored.source.id},signal){
            if(!valid(snapshot) || active!=profile)return@readLocked emptyList()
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
