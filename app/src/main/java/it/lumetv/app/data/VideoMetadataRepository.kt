package it.lumetv.app.data

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.CancellationSignal
import it.lumetv.app.BuildConfig
import it.lumetv.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal enum class VideoMetadataStatus { DISABLED, UNAVAILABLE, LOADING, READY, AMBIGUOUS, NOT_FOUND, EXCLUDED, ERROR }
internal data class VideoMetadataState(val status:VideoMetadataStatus,val details:TmdbMetadata?=null,
    val candidates:List<VodTitleCandidate> = emptyList(),val message:String="")

/** Network work is observed only by title details. Catalog queries and artwork only read the cache. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class VideoMetadataRepository(context:Context,private val playlists:PersonalPlaylistRepository,
    private val service:TmdbService=TmdbClient(BuildConfig.TMDB_READ_ACCESS_TOKEN),
    private val store:VideoMetadataStore=VideoMetadataStore(context),private val now:()->Long=System::currentTimeMillis) {
    private val prefs=context.applicationContext.getSharedPreferences("video-metadata",Context.MODE_PRIVATE)
    private val profiles by lazy { VideoProfiles.get(context.applicationContext) }
    private val services by lazy { OnlineSettings.get(context.applicationContext) }
    private val work=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val generation=AtomicLong()
    private val portraits=TmdbPortraits()
    internal suspend fun portrait(path:String):android.graphics.Bitmap? {
        val epoch=generation.get()
        fun valid()=enabled && epoch==generation.get()
        return portraits.load(path,::valid)?.takeIf {valid()}
    }
    private val artworkGeneration=AtomicLong()
    private val serial=AtomicLong()
    private val catalogEpoch=AtomicLong()
    private class Projection {
        @Volatile var rows:Map<String,VideoFactRow> = emptyMap()
        var revision=-1L
        var epoch=-1L
        val titles=mutableMapOf<String,String>()
    }
    private val projections=ConcurrentHashMap<String,Projection>()
    private val changes=ConcurrentHashMap<String,Long>()
    @Volatile private var clearedAt=0L
    val catalogVersion:Long get()=catalogEpoch.get()
    fun catalogVersion(source:String):Long=maxOf(clearedAt,changes[source] ?: 0L)
    /** A provider may reuse an ID on refresh. Validate only associated IDs once per import. */
    internal fun catalogFacts(source:PlaylistStored,store:PersonalPlaylistStore,epoch:Long,
                              signal:CancellationSignal?=null):List<VideoCatalogFact> {
        if(!enabled)return emptyList()
        val id=source.source.id
        val projection=projections.getOrPut(id){Projection()}
        return synchronized(projection) {
            signal?.throwIfCanceled()
            val revision=catalogVersion(id)
            if(projection.revision!=revision){
                projection.rows=this.store.associated(id,projection.rows,signal)
                projection.revision=revision
            }
            if(projection.epoch!=epoch){
                projection.titles.clear()
                projection.epoch=epoch
            }
            val titles=projection.titles
            val rows=projection.rows
            titles.keys.retainAll(rows.keys)
            val needed=rows.keys.filterNot {it in titles}
            if(needed.isNotEmpty()){
                SQLiteDatabase.openDatabase(store.file(id).path,null,SQLiteDatabase.OPEN_READONLY).use {db->
                    for((series,keys) in needed.groupBy {it.startsWith("s:")})for(batch in keys.chunked(256)) {
                        val args=batch.map {it.drop(2)}.toTypedArray()
                        val slots=args.joinToString { "?" }
                        val sql=if(series)"""SELECT s.series_key,r.payload FROM
                            (SELECT series_key,MIN(position) AS position FROM video_metadata
                             WHERE series_key IN ($slots) GROUP BY series_key) s
                            JOIN video_metadata v ON v.position=s.position JOIN records r ON r.id=v.id AND r.active=1"""
                        else "SELECT id,payload FROM records WHERE active=1 AND id IN ($slots)"
                        db.rawQuery(sql,args,signal).use {cursor->
                            while(cursor.moveToNext()){
                                signal?.throwIfCanceled()
                                val key=(if(series)"s:" else "i:")+cursor.getString(0)
                                titles[key]=runCatching {
                                    val record=store.decodeEntry(org.json.JSONObject(PlaylistPayload.read(cursor,1)),source.descriptor)
                                    VodTitleMatcher.from(record)?.fingerprint.orEmpty()
                                }.getOrDefault("")
                            }
                        }
                        batch.forEach {if(it !in titles)titles[it]=""}
                    }
                }
            }
            if(!enabled || revision!=catalogVersion(id))emptyList()
            else rows.values.mapNotNull {row->row.fact.takeIf {titles[it.key]==row.fingerprint}}
        }
    }
    private val revisions=ConcurrentHashMap<String,Long>()
    private val failures=ConcurrentHashMap<String,Pair<Long,String>>()
    private val gate=Any()
    private val requests=mutableMapOf<String,Flight>()
    private val _updates=MutableStateFlow(0L)
    val updates:StateFlow<Long> = _updates.asStateFlow()
    val configured get()=service.configured
    val enabled get()=prefs.getBoolean("enabled",true)
    private val listener=SharedPreferences.OnSharedPreferenceChangeListener {_,key->if(key=="enabled")invalidate()}
    init {prefs.registerOnSharedPreferenceChangeListener(listener)}
    private class Flight(val task:Deferred<Result>,var readers:Int=0)
    private data class Result(val id:Int?,val candidates:List<VodTitleCandidate>,val details:TmdbMetadata?,val downloaded:Boolean=false)

    fun setEnabled(value:Boolean){prefs.edit().putBoolean("enabled",value).apply()}
    fun artworkRevision(item:VideoItem)="${generation.get()}:${artworkGeneration.get()}:${revisions[item.source+"|"+localKey(item)] ?: 0L}"
    @Volatile private var observedEviction=0L
    private fun touch(input:VideoLookup,updated:TmdbMetadata?=null) {
        val revision=catalogEpoch.incrementAndGet()
        if(observedEviction!=store.eviction) {
            observedEviction=store.eviction
            clearedAt=revision
            projections.clear()
        }
        changes[input.source]=revision
        if(updated!=null)for((id,projection) in projections) {
            if(id!=input.source && projection.rows.values.any {row->
                row.fact.tmdbId==updated.id && row.fact.type==updated.type.name
            })changes[id]=revision
        }
        if(revisions.size>=2048){artworkGeneration.incrementAndGet();revisions.clear()}
        revisions[input.source+"|"+input.key]=serial.incrementAndGet()
    }
    private fun invalidate() {
        clearedAt=catalogEpoch.incrementAndGet();projections.clear();changes.clear()
        generation.incrementAndGet();portraits.clear()
        synchronized(gate){requests.values.forEach {it.task.cancel()};requests.clear()}
        failures.clear();_updates.update {it+1}
    }
    private fun valid(input:VideoLookup,epoch:Long)=enabled && generation.get()==epoch && playlists.validVideoLookup(input)

    fun observe(input:VideoLookup):Flow<VideoMetadataState> = updates.transformLatest {
        if(!enabled){emit(VideoMetadataState(VideoMetadataStatus.DISABLED));return@transformLatest}
        val epoch=generation.get()
        resolve(input, store.match(input), online = false) { valid(input,epoch) }
    }.flowOn(Dispatchers.IO)

    private fun onlineChanges() = combine(updates, profiles.active, services.enabled) { _, _, _ -> Unit }

    private fun allowed(title: OnlineTitle, visit: Long, epoch: Long) =
        enabled && generation.get() == epoch && profiles.selection == visit && !profiles.active.value.kids &&
            title.sources.isNotEmpty() && title.sources.all(services::active)

    fun observe(title: OnlineTitle): Flow<VideoMetadataState> {
        val visit = profiles.selection
        return onlineChanges().transformLatest {
            val epoch = generation.get()
            if (!allowed(title, visit, epoch)) {
                emit(VideoMetadataState(VideoMetadataStatus.DISABLED))
                return@transformLatest
            }
            val lookup = OnlineMetadataLookup.from(title)
            if (lookup == null) {
                emit(VideoMetadataState(VideoMetadataStatus.UNAVAILABLE))
                return@transformLatest
            }
            val preferences = profiles.prefs
            val choice = lookup.choice(preferences)
            val match = lookup.match(store, choice)
            if (!allowed(title, visit, epoch)) return@transformLatest
            // A merged title may have two different explicit matches. Never silently pick one.
            if (match?.manual == true && match.id == null && !match.excluded) {
                emit(VideoMetadataState(VideoMetadataStatus.AMBIGUOUS))
                return@transformLatest
            }
            resolve(lookup.cacheKey(choice), match, online = true) {
                allowed(title, visit, epoch) && lookup.choice(preferences) == choice
            }
        }.flowOn(Dispatchers.IO)
    }

    private suspend fun FlowCollector<VideoMetadataState>.resolve(input: VideoLookup, match: VideoStoredMatch?,
                                                                 online: Boolean, current: () -> Boolean) {
        val job = currentCoroutineContext().job
        fun valid() = job.isActive && current()
        if(match?.excluded==true){emit(VideoMetadataState(VideoMetadataStatus.EXCLUDED));return}
        val cached=match?.id?.let {store.details(input.query.type,it)}
        val candidates=match?.candidates.orEmpty()
        if (online && !valid()) return
        if(!configured){emit(VideoMetadataState(VideoMetadataStatus.UNAVAILABLE,cached?.value,candidates));return}
        val fresh=if(match?.id!=null)cached!=null && cached.expires>now() && cached.value.trailersLoaded && cached.value.discoveryLoaded else match!=null && match.expires>now()
        if(fresh){emit(state(match?.id,candidates,cached?.value));return}
        val failureKey = if (online) input.key else input.query.fingerprint
        val failure=failures[failureKey]?.takeIf {it.first>now()}
        if(failure!=null){emit(VideoMetadataState(VideoMetadataStatus.ERROR,cached?.value,candidates,failure.second));return}
        emit(VideoMetadataState(VideoMetadataStatus.LOADING,cached?.value,candidates))
        try {
            val result=shared(input.query,match?.id ?: input.query.tmdbId,strictYear = online)
            if(!valid())return
            val selected=VideoStoredMatch(result.id,result.candidates,!online && match?.manual==true,false,
                if(result.id!=null)Long.MAX_VALUE else now()+VideoMetadataStore.DAY)
            store.save(input,selected,result.details.takeIf {result.downloaded},now(),::valid)
            if(valid()){touch(input,result.details.takeIf {result.downloaded});emit(state(result.id,result.candidates,result.details))}
        }catch(cancelled:CancellationException){throw cancelled}
        catch(error:Exception) {
            if(!valid())return
            val status=(error as? TmdbException)?.status
            val message=when(status) {
                401,403->"Le informazioni online non sono disponibili in questa versione."
                429->"Il servizio richiede una pausa. Riprova più tardi."
                else->"Informazioni online non disponibili. Puoi continuare a guardare il video."
            }
            if(failures.size>=256)failures.clear()
            failures[failureKey]=(if(status==401 || status==403)Long.MAX_VALUE else maxOf(now()+60_000,(error as? TmdbException)?.retryAt ?: 0)) to message
            emit(VideoMetadataState(VideoMetadataStatus.ERROR,cached?.value,candidates,message))
        }
    }

    private fun state(id:Int?,candidates:List<VodTitleCandidate>,details:TmdbMetadata?)=VideoMetadataState(
        if(id!=null && details!=null)VideoMetadataStatus.READY else if(candidates.isNotEmpty())VideoMetadataStatus.AMBIGUOUS else VideoMetadataStatus.NOT_FOUND,details,candidates)

    private suspend fun shared(query:VodLookupQuery,known:Int?,strictYear:Boolean):Result {
        val key=query.fingerprint+":"+known+if (strictYear && known == null) ":online" else ""
        val flight=synchronized(gate) {
            (requests[key] ?: Flight(work.async(start=CoroutineStart.LAZY) {
                val candidates=if(known!=null)emptyList() else VodTitleMatcher.ranked(query,service.search(query))
                val id=known ?: (if(query.imdbId.isNotBlank())candidates.singleOrNull() else VodTitleMatcher.automatic(query,candidates))
                    ?.takeIf { !strictYear || query.year == null || query.year == it.year }?.id
                if(id==null)return@async Result(null,candidates,null)
                val cached=store.details(query.type,id)
                if(cached!=null && cached.expires>now() && cached.value.trailersLoaded && cached.value.discoveryLoaded)Result(id,candidates,cached.value)
                else Result(id,candidates,service.details(query.type,id),true)
            }).also {requests[key]=it;it.task.start()}).also {it.readers++}
        }
        return try {flight.task.await()}finally {synchronized(gate) {
            flight.readers--
            if(flight.readers==0 && requests[key]===flight){requests.remove(key);if(flight.task.isActive)flight.task.cancel()}
        }}
    }

    suspend fun suggestions(input:VideoLookup,text:String):List<VodTitleCandidate> = withContext(Dispatchers.IO) {
        val epoch=generation.get()
        if(!enabled || !configured || !playlists.validVideoLookup(input))return@withContext emptyList()
        delay(300)
        if(!valid(input,epoch))return@withContext emptyList()
        if(text.isBlank())store.match(input)?.candidates?.takeIf {it.isNotEmpty()}?.let {return@withContext it}
        val query=input.query.copy(title=if(text.isBlank())input.query.title else VodTitleMatcher.clean(text),
            year=if(text.isBlank())input.query.year else null,tmdbId=null,imdbId="")
        if(query.title.isBlank())return@withContext emptyList()
        val result=VodTitleMatcher.ranked(query,service.search(query))
        if(valid(input,epoch))result else emptyList()
    }
    suspend fun choose(input:VideoLookup,candidate:VodTitleCandidate?)=withContext(Dispatchers.IO) {
        val epoch=generation.get();check(valid(input,epoch))
        require(candidate==null || candidate.id>0 && candidate.type==input.query.type)
        store.save(input,VideoStoredMatch(candidate?.id,listOfNotNull(candidate),true,candidate==null,Long.MAX_VALUE),null,now()){valid(input,epoch)}
        failures.remove(input.query.fingerprint);touch(input);_updates.update {it+1}
    }
    /** Read corrections and exclusions even if the corresponding detail page was never downloaded. */
    internal suspend fun storedMatch(input:VideoLookup):VideoStoredMatch?=withContext(Dispatchers.IO) {
        if(playlists.validVideoLookup(input)) store.match(input) else null
    }
    suspend fun cached(input:VideoLookup):TmdbMetadata?=withContext(Dispatchers.IO) {
        if(!enabled || !playlists.validVideoLookup(input))return@withContext null
        val match=store.match(input)?.takeUnless {it.excluded} ?: return@withContext null
        match.id?.let {store.details(input.query.type,it)?.value}
    }

    suspend fun suggestions(title: OnlineTitle, text: String): List<VodTitleCandidate> {
        val visit = profiles.selection
        val epoch = generation.get()
        val lookup = OnlineMetadataLookup.from(title) ?: return emptyList()
        val query = if (text.isBlank()) lookup.query.copy(tmdbId = null) else
            VodLookupQuery(OnlineMetadataLookup.safeTitle(text) ?: return emptyList(), title.type)
        return onlineChanges().mapLatest {
            if (!configured || !allowed(title, visit, epoch)) return@mapLatest emptyList()
            delay(300)
            if (!allowed(title, visit, epoch)) return@mapLatest emptyList()
            val saved = if (text.isBlank()) lookup.match(store, lookup.choice(profiles.prefs))?.candidates else null
            val candidates = saved?.takeIf { it.isNotEmpty() } ?: VodTitleMatcher.ranked(query, service.search(query))
            if (allowed(title, visit, epoch)) candidates else emptyList()
        }.flowOn(Dispatchers.IO).first()
    }

    /** A null candidate excludes the title. A later selection replaces the exclusion for each shown edition. */
    suspend fun choose(title: OnlineTitle, candidate: VodTitleCandidate?) {
        val visit = profiles.selection
        val epoch = generation.get()
        val lookup = requireNotNull(OnlineMetadataLookup.from(title))
        require(candidate == null || candidate.id > 0 && candidate.type == title.type)
        withContext(Dispatchers.IO) {
            val job = currentCoroutineContext().job
            synchronized(profiles) {
                job.ensureActive()
                check(allowed(title, visit, epoch))
                lookup.choose(profiles.prefs, candidate?.id)
            }
            failures.remove(lookup.cacheKey(candidate?.id).key)
            catalogEpoch.incrementAndGet()
            _updates.update { it + 1 }
        }
    }

    private suspend fun <T> readOnline(title: OnlineTitle, read: (VideoStoredMatch?) -> T?): T? {
        val visit = profiles.selection
        val epoch = generation.get()
        return withContext(Dispatchers.IO) {
            if (!allowed(title, visit, epoch)) return@withContext null
            val lookup = OnlineMetadataLookup.from(title) ?: return@withContext null
            val preferences = profiles.prefs
            val choice = lookup.choice(preferences)
            val result = read(lookup.match(store, choice))
            if (allowed(title, visit, epoch) && choice == lookup.choice(preferences)) result else null
        }
    }

    internal fun onlineFingerprints() = if (enabled && !profiles.active.value.kids)
        store.onlineFingerprints() else emptySet()

    /** Only confirmed local matches. No observe(), service calls or per-card database lookups. */
    internal fun onlineCatalogFacts(): OnlineCatalogFacts {
        val visit = profiles.selection
        val epoch = generation.get()
        val revision = updates.value
        val useCache = enabled
        fun current() = visit == profiles.selection && !profiles.active.value.kids &&
            useCache == enabled && epoch == generation.get() && revision == updates.value
        if (!useCache || !current()) return OnlineCatalogFacts(::current)
        return try {
            val prefs = profiles.prefs
            val choices = prefs.all.asSequence().filter { it.key.startsWith(OnlineMetadataLookup.PREFIX) }
                .mapNotNull { it.value as? Int }.toSet()
            val automatic = store.associated("@online-tmdb").values
                .filter { it.fact.key == "query/${it.fingerprint}" }.associate { it.fingerprint to it.fact }
            val selected = store.selectedFacts(choices.filterTo(hashSetOf()) { it > 0 })
            OnlineCatalogFacts(::current, automatic, selected, prefs.takeIf { choices.isNotEmpty() })
        } catch (_: SQLiteException) {
            OnlineCatalogFacts(::current)
        }
    }

    internal suspend fun storedMatch(title: OnlineTitle): VideoStoredMatch? = readOnline(title) { it }

    suspend fun cached(title: OnlineTitle): TmdbMetadata? = readOnline(title) { match ->
        match?.id?.let { store.details(title.type, it)?.value }
    }

    suspend fun applyStorageLimit()=withContext(Dispatchers.IO) {
        try {store.applyStorageLimit()} finally {
            clearedAt=catalogEpoch.incrementAndGet()
            projections.clear()
            _updates.update {it+1}
        }
    }
    suspend fun clearCache()=withContext(Dispatchers.IO) {
        invalidate()
        val reclaimed=store.clear()
        clearedAt=catalogEpoch.incrementAndGet()
        projections.clear()
        playlists.clearOnlineArtwork()
        VideoArtworkRepository.resetDiskIndex()
        _updates.update {it+1}
        reclaimed
    }
    fun removeSource(source:String) {store.removeSource(source);changes[source]=catalogEpoch.incrementAndGet();projections.remove(source);revisions.keys.removeAll {it.startsWith("$source|")};_updates.update {it+1}}
    internal fun refreshFromStore()=invalidate()
    internal fun close(){prefs.unregisterOnSharedPreferenceChangeListener(listener);work.cancel();portraits.clear();projections.clear();store.close()}

    companion object {
        internal fun localKey(item:VideoItem)=if(item.seriesId.isNotBlank())"s:${item.seriesId}" else "i:${item.id}"
    }
}
