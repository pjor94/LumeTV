package it.lumetv.app.data

import android.content.Context
import android.util.AtomicFile
import it.lumetv.app.integration.IntegrationStore
import it.lumetv.core.Channel
import it.lumetv.core.MediaKind
import it.lumetv.core.ResolvedStream
import it.lumetv.core.PlaylistDescriptor
import it.lumetv.core.PlaylistDiagnostic
import it.lumetv.core.PlaylistDiagnosticCode
import it.lumetv.core.PlaylistDocument
import it.lumetv.core.PlaylistEntry
import it.lumetv.core.PlaylistContentKind
import it.lumetv.core.PlaylistContentClassifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class PlaylistLocation { URL, FILE }
data class PersonalPlaylistSource(val id: String, val name: String, val location: PlaylistLocation,
    val enabled: Boolean, val count: Int, val updated: Long, val checked: Long, val revision: Long,
    val defaultKind: MediaKind, val error: String = "", val refreshing: Boolean = false, val nextRetry: Long = 0,
    val allowHttp: Boolean = false, val metadataComplete: Boolean = true)
data class PlaylistPreview(val count: Int, val sample: List<String>, val excluded: Int, val duplicates: Int,
    val warnings: List<String>, val httpEntries: Int, val drmEntries: Int,
    val diagnostics: List<PlaylistDiagnostic> = emptyList(), val diagnosticCounts: Map<PlaylistDiagnosticCode,Int> = emptyMap()) {
    val recovered get()=diagnosticCounts[PlaylistDiagnosticCode.RECOVERED_ENTRY] ?: 0
    val ignoredLines get()=diagnosticCounts[PlaylistDiagnosticCode.IGNORED_TEXT] ?: 0
    val structuralIssues get()=(diagnosticCounts[PlaylistDiagnosticCode.MISSING_STREAM] ?: 0)+(diagnosticCounts[PlaylistDiagnosticCode.MALFORMED_METADATA] ?: 0)
    fun requiresReview(previousCount:Int)=structuralIssues>0 || ignoredLines>0 && count<previousCount
}
data class PlaylistImportProgress(val bytes: Long, val entries: Int)
data class PlaylistClassificationProgress(val name:String,val processed:Int,val total:Int)
enum class PlaylistSavePhase { PREPARING, SAVING }

class PlaylistDraft internal constructor(internal val location: PlaylistLocation, internal val address: String,
    internal val defaultKind: MediaKind, val report: PlaylistPreview, internal val file: File,
    val allowHttp: Boolean, internal val etag: String? = null, internal val modified: String? = null,
    internal val settings: PlaylistSettings = PlaylistSettings(), internal val descriptor: PlaylistDescriptor = PlaylistDescriptor(),
    internal var context: PersonalRequestContext? = null) : Closeable {
    override fun close() { file.delete(); File(file.path + "-journal").delete(); context?.invalidate(); context=null }
    override fun toString() = "PlaylistDraft(location=$location, count=${report.count})"
}

/** Private URLs, headers and keys stay on disk. Catalog state contains only channel display metadata. */
class PersonalPlaylistRepository(context: Context, private val fetcher: PlaylistFetcher? = null,
    private val now: () -> Long = System::currentTimeMillis) {
    companion object {
        const val MAX_SOURCES = 10
        const val MAX_TOTAL = 1_000_000
        const val CATALOG_WINDOW = 200
        private val instances = java.util.WeakHashMap<Context, PersonalPlaylistRepository>()
        fun get(context: Context): PersonalPlaylistRepository = synchronized(instances) {
            val app = context.applicationContext
            instances.getOrPut(app) { PersonalPlaylistRepository(app) }
        }
    }
    private val app = context.applicationContext
    private val directory = File(app.filesDir, "personal-playlists")
    private val index = AtomicFile(File(directory, "index.json"))
    private val store = PersonalPlaylistStore(directory) { VideoStorageProfile.effective(app)==VideoStorageProfile.SAVER }
    private val watchCatalog=WatchCatalog(store)
    private val mutex = Mutex()
    private val imports = Semaphore(1)
    private val sources = linkedMapOf<String, PlaylistStored>()
    private val registered = linkedSetOf<String>()
    private val catalogs = linkedMapOf<String,List<Channel>>()
    private val contentKinds=mutableMapOf<String,Set<PlaylistContentKind>>()
    private val busy = hashSetOf<String>()
    private val _state = MutableStateFlow<List<PersonalPlaylistSource>>(emptyList())
    val state: StateFlow<List<PersonalPlaylistSource>> = _state.asStateFlow()
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()
    private val _videoSources=MutableStateFlow<Set<String>>(emptySet())
    val videoSources:StateFlow<Set<String>> = _videoSources.asStateFlow()
    private val _classification=MutableStateFlow<PlaylistClassificationProgress?>(null)
    val classification:StateFlow<PlaylistClassificationProgress?> = _classification.asStateFlow()
    private val _videoProgress=MutableStateFlow<PlaylistClassificationProgress?>(null)
    val videoProgress=_videoProgress.asStateFlow()
    private val profiles=VideoProfiles.get(app)
    private fun allowedGroups(source:String)=profiles.active.value.let { if(it.kids)it.allowedGroups[source].orEmpty() else null }
    private fun allowedVideo(channel:Channel)=!channel.isVod || profiles.active.value.allows(channel.sourceId,channel.groups)
    private val videoData=VideoLibraryData(store,PersonalPlaybackStore.get(app),app.getSharedPreferences("lume",Context.MODE_PRIVATE),profiles=profiles,metadata={videoMetadata}) {name,done,total->_videoProgress.value=if(total<0)null else PlaylistClassificationProgress(name,done,total)}
    val videoCatalogVersion=videoData.version
    val videoFavoritesVersion=videoData.favoritesVersion
    fun videoCacheKey(query:VideoQuery):Any=videoData.key(query)
    internal fun clearVideoReadCache()=videoData.clearReadCache()
    internal fun videoReadCacheState()=videoData.cacheState()
    fun cachedVideos(query:VideoQuery,preview:Boolean=false):VideoPage?=videoData.cached(if(preview)query.copy(offset=0,limit=16) else query,preview)
    internal fun videoPositions(page:VideoPage)=videoData.positions(page)
    // Revalidate access after a profile switch, before reusing a reference or a decoded image.
    internal fun videoArtworkEpoch(source:String):String?=videoData.epoch(source)?.let {epoch->
        requestContext(source)?.let {"$epoch:${it.token}:${profiles.selection}"}
    }
    private var metadataServiceOverride:TmdbService?=null
    private val metadataDelegate=lazy {metadataServiceOverride?.let {VideoMetadataRepository(app,this,it)} ?: VideoMetadataRepository(app,this)}
    internal fun configureVideoMetadataForTests(service:TmdbService){check(!metadataDelegate.isInitialized());metadataServiceOverride=service}
    internal val videoMetadata get()=metadataDelegate.value
    internal fun metadataRestored(){if(metadataDelegate.isInitialized())videoMetadata.refreshFromStore()}
    internal fun videoArtworkRevision(item:VideoItem)=when {
        !metadataDelegate.isInitialized() -> "0:0"
        !videoMetadata.enabled -> "disabled"
        else -> videoMetadata.artworkRevision(item)
    }
    internal fun validVideoLookup(input:VideoLookup)=videoData.epoch(input.source)==input.epoch && requestContext(input.source)!=null
    internal suspend fun videoLookup(item:VideoItem):VideoLookup? {
        load()
        return videoData.readSource(item.source,indexed=false){stored,signal->
            val entry=android.database.sqlite.SQLiteDatabase.openDatabase(store.file(item.source).path,null,android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use {db->
                db.rawQuery("SELECT payload FROM records WHERE id=? AND active=1",arrayOf(item.id),signal).use {c->
                    if(c.moveToFirst())store.decodeEntry(JSONObject(PlaylistPayload.read(c,0)),stored.descriptor) else null
                }
            } ?: return@readSource null
            if(!profiles.active.value.allows(item.source,entry.groups)) return@readSource null
            val query=it.lumetv.core.VodTitleMatcher.from(entry) ?: return@readSource null
            val attributes=entry.metadata.defaults+entry.metadata.attributes
            VideoLookup(item.source,VideoMetadataRepository.localKey(item),videoData.epoch(item.source) ?: return@readSource null,query,
                listOf("poster","poster-url","tvg-poster","cover","cover-url").any {!attributes[it].isNullOrBlank()},
                listOf("backdrop","backdrop-url","fanart","fanart-url","tvg-background").any {!attributes[it].isNullOrBlank()})
        }
    }
    internal fun clearOnlineArtwork() {
        File(app.filesDir,"video-artwork").listFiles().orEmpty().filter {it.name.contains("-tmdb-")}.forEach(File::delete)
        _videoSources.value.forEach {VideoArtworkRepository.invalidateSource(this,it)}
    }
    internal suspend fun videoArtworkReference(item:VideoItem,backdrop:Boolean):VideoArtworkReference? {
        val local=videoArtwork(item,backdrop)?.let {VideoArtworkReference(it.url,it.cacheKey,it)}
        if(!metadataDelegate.isInitialized() || !videoMetadata.enabled || !videoMetadata.configured)return local
        val input=videoLookup(item) ?: return local
        if(local!=null && (if(backdrop)input.explicitBackdrop else input.explicitPoster))return local.copy(fallback=input)
        return cachedVideoArtwork(input,backdrop) ?: local
    }

    /** Cache only. The stored association also records a manual match or explicit exclusion. */
    internal suspend fun cachedVideoArtwork(input:VideoLookup,backdrop:Boolean):VideoArtworkReference? {
        if(!metadataDelegate.isInitialized() || !videoMetadata.enabled || !videoMetadata.configured)return null
        val metadata=videoMetadata.cached(input) ?: return null
        val url=TmdbClient.imageUrl(if(backdrop)metadata.backdropPath else metadata.posterPath,backdrop) ?: return null
        val key=java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString(""){"%02x".format(it)}
        return VideoArtworkReference(url,"tmdb-$key")
    }

    private fun classificationProgress(name:String,processed:Int,total:Int){_classification.value=PlaylistClassificationProgress(name,processed,total)}
    @Volatile private var loaded = false
    @Volatile private var visibleChannels = emptyList<Channel>()
    @Volatile private var contexts = emptyMap<String,PersonalRequestContext>()
    @Volatile var storageError: String? = null
        private set

    @Volatile private var previewDeferred=false
    // A consumer of tokens alone must not trigger the deferred page loads.
    internal suspend fun ensureContexts() = load()
    internal suspend fun firstLivePage(source:String):List<Channel>? {
        load(source)
        if(!available(source))return null
        return visibleChannels.takeIf {it.any {c->c.sourceId==source && !c.isRadio && !c.isVod}}
    }
    suspend fun local(): List<Channel> {
        load()
        if(previewDeferred)withContext(Dispatchers.IO){mutex.withLock {
            if(previewDeferred){
                for((id,stored) in sources)if(stored.source.enabled && id !in catalogs) {
                    ensureActive()
                    try {
                        catalogs[id]=preview(stored)
                    } catch (cancelled:CancellationException) {
                        throw cancelled
                    } catch (_:Exception) {
                        // One unreadable preview must not prevent opening the selected catalogue.
                        catalogs[id]=emptyList()
                    }
                }
                visibleChannels=sources.keys.flatMap {catalogs[it].orEmpty()}
                previewDeferred=false
            }
        }}
        return visibleChannels
    }
    fun cached(): List<Channel> = visibleChannels
    fun available(sourceId: String) = state.value.any { it.id==sourceId && it.enabled && it.count>0 }
    fun allowsHttp(sourceId: String) = state.value.firstOrNull { it.id==sourceId }?.allowHttp == true
    fun requestContext(sourceId:String):PersonalRequestContext? = contexts[sourceId]?.takeIf { it.valid() }
    suspend fun settings(id:String):PlaylistSettings { load();return mutex.withLock { sources[id]?.settings ?: throw IOException("La lista non è più disponibile.") } }
    suspend fun descriptor(id:String):PlaylistDescriptor { load();return mutex.withLock { sources[id]?.descriptor ?: PlaylistDescriptor() } }
    suspend fun importReport(id:String):PlaylistPreview? { load();return mutex.withLock { sources[id]?.report } }
    suspend fun classificationNeedsRefresh(id:String):Boolean {load();return mutex.withLock {sources[id]?.classificationNeedsRefresh==true}}
    suspend fun classificationConflicts(id:String):Int {load();return mutex.withLock {sources[id]?.classificationConflicts ?: 0}}
    suspend fun library(source:String?,query:String,group:String?,offset:Int=0):PersonalLibraryPage {
        return catalog(PersonalCatalogQuery(source=source,content=PlaylistContentKind.VOD,text=query,group=group,offset=offset,limit=50))
    }
    suspend fun videos(query:VideoQuery=VideoQuery()):VideoPage {load();return videoData.page(query)}
    suspend fun videoPreview(query:VideoQuery):VideoPage {load();return videoData.page(query.copy(offset=0,limit=16),true)}
    /** One extra result lets the grid request a second page only if there are more matches. */
    internal suspend fun videoSearchPreview(query:VideoQuery):VideoPage {
        load()
        return videoData.page(query.copy(offset=0,limit=51,details=false),preview=true)
    }
    internal val initialVideoVersion=videoData.initialVersion.asStateFlow()
    internal fun readyVideoSources(query:VideoQuery)=videoData.availableDuringBuild(query)
    internal fun initialVideos(query:VideoQuery)=videoData.initial(query)
    suspend fun videoCategories(query:VideoQuery,genres:Boolean=false):List<VideoCategory> {
        load()
        return videoData.categories(query,genres)
    }
    internal suspend fun videoYears(query:VideoQuery)=videoData.years(query)
    internal suspend fun videoLanguages(query:VideoQuery)=videoData.languages(query)
    internal suspend fun videoQualities(query:VideoQuery)=videoData.qualities(query)
    suspend fun videoGroups(query:VideoQuery):List<String> {load();return videoData.groups(query)}
    suspend fun videoDetails(item:VideoItem):VideoItem? = videoData.provisionalDetail(item) ?: videos(if(item.isSeries)VideoQuery(source=item.source,series=item.series,limit=1) else VideoQuery(source=item.source,id=item.id,collapseSeries=false,limit=1)).rows.firstOrNull()
    internal suspend fun episodePosition(item:VideoItem,season:Int?):Int {
        load()
        return videoData.readSource(item.source) {stored,signal->
            store.episodePosition(stored,item,season,signal,allowedGroups(item.source))
        } ?: 0
    }
    suspend fun nextEpisode(source:String,id:String):VideoItem? {
        load()
        val next=videoData.readSource(source){stored,signal->store.nextEpisodeId(stored,id,signal,allowedGroups(source))} ?: return null
        return videos(VideoQuery(source=source,id=next,collapseSeries=false,limit=1,details=false)).rows.firstOrNull()
    }
    suspend fun seriesPlaybackTarget(item:VideoItem):VideoItem? {
        require(item.isSeries)
        load()
        val history=PersonalPlaybackStore.get(app)
        val next=videoData.readSource(item.source){stored,signal->store.seriesPlaybackId(stored,item.series,history.database(),signal,allowedGroups(item.source))} ?: return null
        return videos(VideoQuery(source=item.source,id=next,collapseSeries=false,limit=1,details=false)).rows.firstOrNull()
    }
    suspend fun setVideoCompleted(item:VideoItem,completed:Boolean)=editVideoHistory(item){duration->
        PersonalPlaybackStore.get(app).complete(item.source,it.lumetv.core.PlaybackTarget(item.id,it.lumetv.core.PlaybackMode.VOD),completed,duration)
    }
    suspend fun setContinueHidden(item:VideoItem,hidden:Boolean)=editVideoHistory(item){_->
        PersonalPlaybackStore.get(app).hide(item.source,it.lumetv.core.PlaybackTarget(item.id,it.lumetv.core.PlaybackMode.VOD),hidden);Unit
    }
    private suspend fun editVideoHistory(item:VideoItem,edit:(Long)->Unit) {
        require(!item.isSeries)
        val (selection,profile)=synchronized(profiles){profiles.selection to profiles.active.value}
        load()
        val changed=videoData.readSource(item.source){stored,signal->
            if(profile.kids){
                // Check the actual record, not the categories carried by a stale details card.
                val channel=store.displayChannel(stored,item.id)
                if(channel==null || !channel.isVod || !profile.allows(item.source,channel.groups))return@readSource false
            }
            val duration=android.database.sqlite.SQLiteDatabase.openDatabase(store.file(item.source).path,null,android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use {db->
                val content=if(stored.settings.contentOverride==null)" AND content='VOD'" else ""
                db.rawQuery("SELECT duration FROM video_items WHERE id=?$content",arrayOf(item.id),signal).use {c->
                    if(c.moveToFirst())c.getLong(0) else null
                }
            } ?: return@readSource false
            synchronized(profiles) {
                signal.throwIfCanceled()
                if(selection!=profiles.selection || profile!=profiles.active.value)false
                else {edit(duration);true}
            }
        } ?: false
        if(!changed)throw IOException("Il titolo non è più disponibile. Riapri i video.")
    }
    suspend fun videoSeasons(item:VideoItem,query:String="",offset:Int=0):Pair<List<Int>,Int> {
        load();return videoData.readSource(item.source){stored,signal->
            android.database.sqlite.SQLiteDatabase.openDatabase(store.file(item.source).path,null,android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use {db->
                val allowed=allowedGroups(item.source)
                if(allowed?.isEmpty()==true)return@readSource emptyList<Int>() to 0
                val filter="series_key=?" + (if(stored.settings.contentOverride==null)" AND content='VOD'" else "") +
                    (allowed?.let {" AND position IN (SELECT position FROM record_groups WHERE group_name IN (${it.joinToString { "?" }}))"} ?: "")
                val sql="SELECT DISTINCT COALESCE(season,0) AS season FROM video_items WHERE $filter"
                val all=db.rawQuery("SELECT season FROM ($sql) WHERE CAST(season AS TEXT) LIKE ? ORDER BY season",(listOf(item.series)+allowed.orEmpty()+"%${query.take(20)}%").toTypedArray(),signal).use {c->buildList {while(c.moveToNext())add(c.getInt(0))}}
                all.drop(offset.coerceAtLeast(0)).take(50) to all.size
            }
        } ?: (emptyList<Int>() to 0)
    }
    suspend fun toggleSavedSeries(item:VideoItem) {
        require(item.isSeries)
        val selection=profiles.selection
        val prefs=profiles.prefs
        load();withContext(Dispatchers.IO){mutex.withLock {
            if(profiles.active.value.kids){
                val channel=sources[item.source]?.takeIf {it.source.enabled}?.let {store.displayChannel(it,item.id)}
                if(channel==null || !channel.isVod || !allowedVideo(channel))throw IOException("Serie non disponibile.")
            }
            synchronized(it.lumetv.app.integration.IntegrationStore.cacheLock) {
                if(selection!=profiles.selection || prefs!==profiles.prefs)throw IOException("Il profilo è cambiato.")
                val values=prefs.getStringSet("video_saved_series",emptySet()).orEmpty().toMutableSet()
                if(!values.remove(item.key)){
                    if(values.size>=5000)throw IOException("La mia lista contiene già 5.000 serie. Rimuovine una prima di aggiungerne altre.")
                    values+=item.key
                }
                val editor=prefs.edit().putStringSet("video_saved_series",values)
                VideoSaves.change(prefs,editor,item.key,item.key in values)
                if(!editor.commit())throw IOException("Impossibile salvare la serie.")
            }
        }}
    }
    internal suspend fun videoArtwork(item:VideoItem,backdrop:Boolean):PersonalArtwork? {
        load();return videoData.readSource(item.source,indexed=false){stored,signal->
            val context=requestContext(item.source) ?: return@readSource null
            VideoPerformance.measure("art_lookup") {
                android.database.sqlite.SQLiteDatabase.openDatabase(store.file(item.source).path,null,android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use {db->
                    db.rawQuery("SELECT payload FROM records WHERE id=? AND active=1",arrayOf(item.id),signal).use cursor@ {c->
                        if(!c.moveToFirst())return@cursor null
                        val entry=store.decodeEntry(JSONObject(PlaylistPayload.read(c,0)),stored.descriptor)
                        if(!profiles.active.value.allows(item.source,entry.groups)) return@cursor null
                        val art=it.lumetv.core.VodMetadata.from(entry)
                        val url=PersonalLogoPolicy.url(if(backdrop)art.backdrop else art.poster,context.settings.artworkHttp) ?: return@cursor null
                        val headers=it.lumetv.core.PlaylistHeaders.merge(entry.headers.filterKeys {it.equals("User-Agent",true)},context.settings.rule(PlaylistResource.LOGO).headers)
                        val identity=item.source+"|"+context.root+"|"+context.allowHttp+"|"+context.settings.json().toString()+"|"+url+"|"+JSONObject(headers).toString()
                        val key=java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString(""){"%02x".format(it)}
                        PersonalArtwork(url.toString(),key,headers,context)
                    }
                }
            }
        }
    }
    private val personalization by lazy {ChannelPersonalization.get(app)}
    private val liveEdits=LiveEdits(app)
    private val liveQueries=LiveCatalogQueries(store,app.cacheDir,liveEdits)
    private val liveWorkers=CoroutineScope(Dispatchers.IO.limitedParallelism(1)+kotlinx.coroutines.SupervisorJob())
    private val livePreparing=java.util.concurrent.ConcurrentHashMap<String,Long>()
    private fun prepareLiveIndex(id:String,epoch:Long) {
        if(livePreparing.putIfAbsent(id,epoch)!=null)return
        liveWorkers.launch {
            try {
                liveRead(PersonalCatalogQuery(source=id,kind=MediaKind.TV)){selected,_,revision,signal->
                    if(revision==epoch)selected.singleOrNull()?.let {liveQueries.prepare(it,signal)}
                }
            }catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){/* Optional cache. A foreground search retries after eviction or low disk. */}
            finally {livePreparing.remove(id,epoch)}
        }
    }
    private fun personalized(query:PersonalCatalogQuery)=query.copy(
        excluded=if(query.includeHidden)emptySet() else personalization.hiddenIds,
        ranks=if(query.favoriteOrder)personalization.order else emptyList())
    /**
     * Capture enabled sources under the state mutex, then use concurrent source readers.
     * Never hold the playlist mutex for a name scan or the group chooser. The same per-file
     * lock gates replacement and removal, and a revision change invalidates obsolete results.
     */
    private suspend fun <T> liveRead(query:PersonalCatalogQuery,
        read:(List<PlaylistStored>,PersonalCatalogQuery,Long,android.os.CancellationSignal)->T):T {
        load()
        return withContext(Dispatchers.IO) {
            repeat(3) {
                val (selected,epoch)=mutex.withLock {
                    sources.values.filter {it.source.enabled && (query.source==null || query.source==it.source.id)} to _version.value
                }
                val revision=personalization.revision.value
                val request=personalized(query)
                val result=suspendCancellableCoroutine<Result<T>?> {continuation->
                    val signal=android.os.CancellationSignal()
                    continuation.invokeOnCancellation {signal.cancel()}
                    val ids=selected.map {it.source.id}.sorted()
                    fun valid()=epoch==_version.value && revision==personalization.revision.value
                    fun locked(i:Int):Result<T>? {
                        signal.throwIfCanceled()
                        if(!valid())return null
                        if(i<ids.size)return videoData.withPrevious(ids[i]){locked(i+1)}
                        val value=read(selected,request,epoch,signal)
                        return if(valid())Result.success(value) else null
                    }
                    try {
                        val value=locked(0)
                        if(continuation.isActive)continuation.resume(value)
                    }catch(error:Exception){if(continuation.isActive)continuation.resumeWithException(error)}
                }
                if(result!=null)return@withContext result.getOrThrow()
            }
            throw CancellationException("Il catalogo dei canali è cambiato.")
        }
    }

    internal suspend fun numberingPreview(source:String,reference:List<Channel>,region:String?,skip:Set<String>) =
        liveRead(PersonalCatalogQuery(source=source,kind=MediaKind.TV)){selected,q,_,signal->
            selected.singleOrNull()?.let {store.numberingPreview(it,reference,region,skip+q.excluded,signal)}.orEmpty()
        }

    suspend fun catalog(query:PersonalCatalogQuery,builtin:List<Channel> = emptyList()):PersonalLibraryPage {
        if(query.liveTv)return liveRead(query){selected,request,epoch,signal->
            if(request.ids?.isEmpty()==true)return@liveRead PersonalLibraryPage(emptyList(),0)
            if(request.favoriteOrder || request.includeBuiltin)return@liveRead store.orderedCatalog(selected,builtin,request,signal,liveEdits)
            val limit=request.limit.coerceIn(1,CATALOG_WINDOW)
            var skip=request.offset.coerceAtLeast(0)
            var total=0
            val rows=mutableListOf<Channel>()
            for(stored in selected) {
                signal.throwIfCanceled()
                val page=liveQueries.page(stored,request.copy(offset=skip,limit=(limit-rows.size).coerceAtLeast(1)),epoch,signal) {
                    prepareLiveIndex(stored.source.id,epoch)
                }
                total+=page.total
                if(rows.size<limit)rows.addAll(page.rows.take(limit-rows.size))
                skip=(skip-page.total).coerceAtLeast(0)
            }
            PersonalLibraryPage(rows,total)
        }
        load();return withContext(Dispatchers.IO){mutex.withLock {
            if(query.ids?.isEmpty()==true)return@withLock PersonalLibraryPage(emptyList(),0)
            val request=personalized(query)
            val selected=sources.values.filter {it.source.enabled && (query.source==null || it.source.id==query.source)}
            if(query.favoriteOrder || query.includeBuiltin)return@withLock store.orderedCatalog(selected,builtin,request)
            var skip=query.offset.coerceAtLeast(0);var total=0;val rows=mutableListOf<Channel>()
            val limit=query.limit.coerceIn(1,CATALOG_WINDOW)
            selected.forEach {s->
                kotlin.coroutines.coroutineContext.ensureActive()
                val page=store.catalog(s,request.copy(offset=skip,limit=(limit-rows.size).coerceAtLeast(1)))
                total+=page.total
                if(rows.size<limit)rows.addAll(page.rows.take(limit-rows.size))
                skip=(skip-page.total).coerceAtLeast(0)
            }
            PersonalLibraryPage(rows,total)
        }}
    }
    suspend fun favoriteIds(query:PersonalCatalogQuery,builtin:List<Channel> = emptyList()):List<String> {
        require(query.ids!=null)
        load();return withContext(Dispatchers.IO){mutex.withLock {
            store.orderedCatalogIds(sources.values.filter {it.source.enabled && (query.source==null || it.source.id==query.source)},builtin,personalized(query))
        }}
    }
    suspend fun favoriteOwners(query:PersonalCatalogQuery,builtin:List<Channel> = emptyList()):Map<String,String> {
        require(query.ids!=null)
        load();return withContext(Dispatchers.IO){mutex.withLock {
            store.orderedCatalogOwners(sources.values.filter {it.source.enabled && (query.source==null || it.source.id==query.source)},builtin,personalized(query))
        }}
    }
    internal suspend fun liveProgrammes(q:PersonalCatalogQuery,text:String,now:Long):Pair<List<Pair<Channel,String>>,Int> {
        if (text.isBlank()) return emptyList<Pair<Channel,String>>() to 0
        val page=liveSchedule(q.copy(limit=50),text,now,LiveTimeFilter.NOW,count=true)
        return page.rows.map { it.channel to it.title } to (page.total ?: page.rows.size)
    }
    internal suspend fun liveSchedule(q:PersonalCatalogQuery,text:String,now:Long,time:LiveTimeFilter,count:Boolean):LiveSearchSlice<LiveProgrammeHit> =
        liveRead(q) { selected, request, _, signal ->
            val stored = selected.singleOrNull() ?: return@liveRead LiveSearchSlice(emptyList(),false,0)
            val guide = PersonalGuideStore(File(app.filesDir,"personal-guides")).file(stored.source.id)
            store.searchGuide(stored,guide,request,text,now,time,count,liveEdits.layout(stored.source.id),signal,liveQueries)
        }

    suspend fun liveGroups(query:PersonalCatalogQuery,names:Set<String>?=null,hidden:Set<String> = emptySet(),
                           initial:String?=null):Pair<List<Pair<String,Int>>,Int> =
        liveRead(query){selected,request,_,signal->liveQueries.groups(selected,request,names,hidden,initial,signal)}

    suspend fun groups(query:PersonalCatalogQuery):Pair<List<String>,Int> {
        if(query.liveTv)return liveGroups(query).let {(rows,n)->rows.map {it.first} to n}
        load();return withContext(Dispatchers.IO){mutex.withLock {
            store.catalogGroups(sources.values.filter {it.source.enabled && (query.source==null || it.source.id==query.source)},personalized(query))
        }}
    }
    suspend fun channel(id:String,source:String?=null):Channel? {
        load();return withContext(Dispatchers.IO){mutex.withLock {
            sources.values.asSequence().filter {it.source.enabled && (source==null || it.source.id==source)}
                .mapNotNull {store.displayChannel(it,id)}.firstOrNull(::allowedVideo)
        }}
    }
    internal suspend fun watchReference(channel:Channel):WatchReference {
        load();return withContext(Dispatchers.IO){mutex.withLock {
            val task=kotlinx.coroutines.currentCoroutineContext();task.ensureActive()
            val stored=sources[channel.sourceId]?.takeIf {it.source.enabled} ?: throw WatchMatchException("watch_missing")
            if(!allowedVideo(channel) || personalization.isHidden(channel))throw WatchMatchException("watch_missing")
            watchCatalog.reference(stored,channel){task.ensureActive()}
        }}
    }
    internal suspend fun resolveWatch(reference:WatchReference):Channel {
        load();return withContext(Dispatchers.IO){mutex.withLock {
            val task=kotlinx.coroutines.currentCoroutineContext()
            watchCatalog.resolve(sources.values.filter {it.source.enabled},reference,{personalization.isHidden(it) || !allowedVideo(it)}){task.ensureActive()}
        }}
    }
    suspend fun next(current:Channel,direction:Int,ids:Set<String>?=null,query:PersonalCatalogQuery?=null):Channel? {
        if(!current.isRadio && !current.isVod && ids==null) {
            val q=(query ?: PersonalCatalogQuery()).copy(source=current.sourceId,kind=MediaKind.TV,text="",number=null)
            return liveRead(q){selected,request,_,signal->selected.singleOrNull()?.let {liveQueries.next(it,current,request,direction,signal)}}
        }
        load();return withContext(Dispatchers.IO){mutex.withLock {
            sources[current.sourceId]?.takeIf {it.source.enabled}?.let {stored->
                if(ids==null)store.nextChannel(stored,store.displayChannel(stored,current.id) ?: current,direction,null,personalization.hiddenIds)
                else {
                    val sequence=store.orderedCatalogIds(listOf(stored),emptyList(),personalized(PersonalCatalogQuery(source=current.sourceId,kind=current.kind,ids=ids,favoriteOrder=true)))
                    val index=sequence.indexOf(current.id)
                    val next=if(sequence.isEmpty())null else sequence[if(index<0)if(direction<0)sequence.lastIndex else 0 else Math.floorMod(index+direction,sequence.size)]
                    next?.let {store.displayChannel(stored,it)}?.let(liveEdits::apply)
                }
            }
        }}
    }
    /** One consistent read for the editor, even when moving a whole selection. */
    internal suspend fun liveMovePositions(rows:List<Channel>,query:PersonalCatalogQuery):Pair<Map<String,Int>,Map<String,Int>> =
        liveRead(query.copy(text="",number=null,order=LiveOrder.CUSTOM)){selected,request,_,signal->
            selected.singleOrNull()?.let {liveQueries.movePositions(it,rows,request,signal)}
                ?: (emptyMap<String,Int>() to emptyMap<String,Int>())
        }

    suspend fun catalogPosition(current:Channel,ids:Set<String>?=null,query:PersonalCatalogQuery?=null):Int {
        if(!current.isRadio && !current.isVod && ids==null) {
            val q=(query ?: PersonalCatalogQuery()).copy(source=current.sourceId,kind=MediaKind.TV,text="",number=null)
            return liveRead(q){selected,request,_,signal->selected.singleOrNull()?.let {liveQueries.position(it,current,request,signal)} ?: 0}
        }
        load();return withContext(Dispatchers.IO){mutex.withLock {
            sources[current.sourceId]?.takeIf {it.source.enabled}?.let {stored->
                store.displayChannel(stored,current.id)?.let {
                    if(ids==null)store.catalogPosition(stored,it,null,personalization.hiddenIds)
                    else store.orderedCatalogIds(listOf(stored),emptyList(),personalized(PersonalCatalogQuery(source=current.sourceId,kind=current.kind,ids=ids,favoriteOrder=true))).indexOf(current.id).coerceAtLeast(0)
                }
            } ?: 0
        }}
    }
    internal suspend fun guideInputs(only:String?=null):List<PersonalGuideInput> {
        load()
        return withContext(Dispatchers.IO) {
            val snapshots = mutex.withLock {
                sources.values.filter { it.source.enabled && it.settings.guide.enabled && (only==null || it.source.id==only) }
            }
            val job = kotlin.coroutines.coroutineContext
            snapshots.mapNotNull { stored ->
                val source=stored.source
                val id=source.id
                val context=requestContext(id) ?: return@mapNotNull null
                val token=context.guideToken
                fun checkSource() {
                    if (!context.valid() || context.guideToken!=token || state.value.none {
                            it.id==id && it.enabled && it.updated==source.updated && it.revision==source.revision
                        }) throw kotlinx.coroutines.CancellationException("Playlist changed")
                }
                fun active() { job.ensureActive(); checkSource() }
                try {
                    videoData.withPrevious(id) {
                        active()
                        if (source.count<=4096) {
                            val candidates=store.guideCandidates(stored,check=::active)
                            if (candidates.isEmpty()) null else PersonalGuideInput(source,stored.settings,context,stored.descriptor,candidates)
                        } else {
                            val index=LiveGuideIndex(store,stored)
                            index.prepare(::active)
                            val feeds=index.urls(::active)
                            if (feeds.isEmpty()) null else PersonalGuideInput(source,stored.settings,context,stored.descriptor,
                                emptyList(),urls=feeds,stream={url,check,consume->
                                    videoData.withPrevious(id) {
                                        index.visit({checkSource();check()}) { if (url in it.feeds) consume(it);true }
                                    }
                                })
                        }
                    }
                } catch (cancelled:kotlinx.coroutines.CancellationException) {throw cancelled}
                  catch (error:Exception) {
                    PersonalGuideInput(source,stored.settings,context,stored.descriptor,emptyList(),
                        if (error is SourceException) error.message else "Impossibile leggere i canali della guida personale.")
                }
            }
        }
    }
    internal suspend fun liveGuideEntries(source: String, ids: List<String>): Map<String, PlaylistEntry> {
        load()
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                val stored = sources[source]?.takeIf { it.source.enabled } ?: return@withLock emptyMap()
                store.liveGuideEntries(stored, ids)
            }
        }
    }

    internal suspend fun playbackEntry(id:String):PersonalEntrySnapshot {
        load();return withContext(Dispatchers.IO) {mutex.withLock {
            val pair=sources.values.asSequence().filter {it.source.enabled}.mapNotNull {s->store.entry(s.source.id,id)?.let {s to it}}.firstOrNull()
                ?: throw SourceException("Il contenuto personale non è più disponibile.")
            val (s,entry)=pair
            if((s.settings.contentOverride ?: entry.metadata.contentKind)==PlaylistContentKind.VOD && !profiles.active.value.allows(s.source.id,entry.groups))
                throw SourceException("Video non disponibile per questo profilo.")
            val context=requestContext(s.source.id) ?: throw SourceException("La lista è stata disattivata.")
            PersonalEntrySnapshot(s.source,s.settings,entry,context,s.settings.contentOverride ?: entry.metadata.contentKind)
        }}
    }
    internal suspend fun artwork(channel:Channel):PersonalArtwork? {
        load();return withContext(Dispatchers.IO) {mutex.withLock {
            val context=requestContext(channel.sourceId) ?: return@withLock null
            val entry=store.entry(channel.sourceId,channel.id) ?: return@withLock null
            val raw=entry.logo.ifBlank {PersonalGuideRepository.icon(app,channel.sourceId,channel.id).orEmpty()}
            val url=PersonalLogoPolicy.url(raw,context.settings.artworkHttp) ?: return@withLock null
            val headers=it.lumetv.core.PlaylistHeaders.merge(entry.headers.filterKeys {it.equals("User-Agent",true)},context.settings.rule(PlaylistResource.LOGO).headers)
            val identity=channel.sourceId+"|"+context.allowHttp+"|"+context.root+"|"+context.settings.json().toString()+"|"+JSONObject(headers).toString()+"|"+url
            val key=java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") {"%02x".format(it)}
            PersonalArtwork(url.toString(),key,headers,context)
        }}
    }
    internal suspend fun fallbackArtwork(channel:Channel):PersonalEntrySnapshot? {
        val snapshot=runCatching {playbackEntry(channel.id)}.getOrNull() ?: return null
        if(snapshot.content==PlaylistContentKind.VOD || snapshot.entry.logo.isNotBlank() ||
            !PersonalGuideRepository.icon(app,channel.sourceId,channel.id).isNullOrBlank())return null
        return snapshot.takeIf {it.context.valid()}
    }

    private suspend fun load(firstLiveSource:String?=null):Unit { if(loaded)return;withContext(Dispatchers.IO) { mutex.withLock {
        if (loaded) return@withLock
        directory.mkdirs()
        val operation=kotlin.coroutines.coroutineContext
        try {
            if (index.baseFile.exists() || File(index.baseFile.path+".bak").exists()) {
                val root=index.openRead().use { input ->
                    if (index.baseFile.length()>64*1024) throw IOException("Indice troppo grande.")
                    JSONObject(input.bufferedReader().use { it.readText() })
                }
                require(root.getInt("version")==1)
                val ids=root.getJSONArray("ids"); require(ids.length()<=MAX_SOURCES)
                for(i in 0 until ids.length()) {
                    val id=ids.getString(i);require(PersonalPlaylistStore.validId(id));registered+=id
                    val recovered:Pair<PlaylistStored,List<Channel>>?=try {
                        store.read(id,{operation.ensureActive()},::classificationProgress)?.let {it to if(it.source.enabled && (firstLiveSource==null || id==firstLiveSource))preview(it) else emptyList()}
                    }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){null}
                    recovered?.let { (stored,rows) ->
                        if (sources.values.sumOf { it.source.count }+stored.source.count<=MAX_TOTAL) {
                            sources[id]=stored
                            if(stored.source.enabled) {
                                if(firstLiveSource==null || id==firstLiveSource)catalogs[id]=rows
                                else previewDeferred=true
                            }
                        }
                    }
                }
            }
        } catch(cancelled:CancellationException) {registered.clear();sources.clear();catalogs.clear();throw cancelled}
        catch (_: Exception) { storageError="L’archivio delle liste non è leggibile. I dati sono stati conservati." }
        finally {_classification.value=null}
        if (storageError==null) store.cleanup(registered)
        File(app.cacheDir,"personal-imports").listFiles()?.filter { it.lastModified()<PersonalPlaylistStore.startedAt }?.forEach(File::delete)
        publish(emptySet())
        loaded=true
    } }}

    /** Convert previously installed VOD lists locally. Do not refresh the provider,
     * touch watch state or hold the repository mutex during the long copy. */
    internal suspend fun optimizeStorage(progress:(String)->Unit):Int {
        load()
        return withContext(Dispatchers.IO) {
            imports.withPermit {
                val job=kotlin.coroutines.coroutineContext
                val saver=VideoStorageProfile.effective(app)==VideoStorageProfile.SAVER
                val plan=mutex.withLock {
                    writable()
                    sources.values.filter { it.source.id !in busy }
                }.sortedBy {store.file(it.source.id).length()}
                var converted=0
                plan.forEachIndexed { index,source ->
                    job.ensureActive()
                    val id=source.source.id
                    val draft=File(directory,".draft-compact-${UUID.randomUUID()}.sqlite")
                    try {
                        val built=videoData.withPrevious(id) {
                            if(!store.file(id).exists() || !store.needsCompaction(source,saver))return@withPrevious false
                            store.buildCompact(source,draft,saver,{job.ensureActive()}) { stage ->
                                progress("Lista ${index+1} di ${plan.size} · $stage")
                            }
                            true
                        }
                        if(built) mutex.withLock {
                            if(sources[id]!=source || id in busy) throw IOException("La lista è cambiata. Riprova.")
                            // A small unindexed list may be cheaper left as-is. Do not
                            // replace it with a larger copy just to change its format.
                            if(draft.length()<=store.file(id).length()) videoData.write(id) {
                                job.ensureActive()
                                store.commit(draft,id)
                                converted++
                                publish(setOf(id))
                            }
                        }
                    } catch (e:android.database.sqlite.SQLiteFullException) {
                        throw IOException("Spazio insufficiente. La lista originale è stata conservata.",e)
                    } finally {
                        store.discard(draft)
                    }
                }
                converted
            }
        }
    }

    internal suspend fun exportPlaylist(id:String):ExportedPlaylist {
        load()
        var exported:File?=null
        try {return withContext(Dispatchers.IO){mutex.withLock {
            val stored=sources[id] ?: throw IOException("La lista non è più disponibile.")
            if(stored.source.count==0)throw IOException("La lista non contiene voci da inviare.")
            val work=File(app.cacheDir,"playlist-transfers-out").apply {mkdirs()}
            work.listFiles().orEmpty().filter {System.currentTimeMillis()-it.lastModified()>3_600_000}.forEach(File::delete)
            val target=File.createTempFile("playlist-",".gz",work);exported=target
            val task=kotlinx.coroutines.currentCoroutineContext()
            PersonalPlaylistTransfer.output(target).use {store.writeTransfer(stored,it){task.ensureActive()}}
            ExportedPlaylist(target,stored.source.name,stored.source.count)
        }}}catch(error:Exception){exported?.delete();throw error}
    }

    internal suspend fun prepareTransferredPlaylist(file:File):PlaylistDraft {
        load();var draft:PlaylistDraft?=null
        try {return imports.withPermit {withContext(Dispatchers.IO){
            val task=kotlinx.coroutines.currentCoroutineContext()
            PersonalPlaylistTransfer.input(file).use {store.stageTransfer(it){task.ensureActive()}}.also {draft=it}
        }}}catch(error:Exception){draft?.close();throw error}
    }

    suspend fun prepareUrl(address: String, defaultKind: MediaKind = MediaKind.TV, allowHttp: Boolean = false,
                           settings: PlaylistSettings = PlaylistSettings(),
                           progress: (PlaylistImportProgress) -> Unit = {}): PlaylistDraft {
        load()
        val url=address.trim();validateUrl(url,allowHttp)
        val config=settings.validated();val context=PersonalRequestContext(config,allowHttp,url)
        return try { imports.withPermit {
            val download=download(url,null,null,allowHttp,context=context)
            if (download.unchanged) { download.close(); throw IOException("Il servizio non ha restituito la lista. Riprova.") }
            stage(download,PlaylistLocation.URL,url,defaultKind,allowHttp,progress,config,context,true)
        } } catch(error:Exception) { context.invalidate();throw error }
    }
    suspend fun prepareFile(bytes: ByteArray, defaultKind: MediaKind = MediaKind.TV, allowHttp: Boolean = false,
                            settings: PlaylistSettings = PlaylistSettings(),
                            progress: (PlaylistImportProgress) -> Unit = {}): PlaylistDraft {
        load()
        val config=settings.validated();val context=PersonalRequestContext(config,allowHttp,"")
        return try { imports.withPermit { stage(PlaylistDownload.stream(bytes.inputStream()),PlaylistLocation.FILE,"",defaultKind,allowHttp,progress,config,context,true) } }
        catch(error:Exception) { context.invalidate();throw error }
    }
    suspend fun prepareFile(file: File, defaultKind: MediaKind = MediaKind.TV, allowHttp: Boolean = false,
                            settings: PlaylistSettings = PlaylistSettings(),
                            progress: (PlaylistImportProgress) -> Unit = {}): PlaylistDraft {
        load()
        val config=settings.validated();val context=PersonalRequestContext(config,allowHttp,"")
        return try { imports.withPermit { stage(PlaylistDownload.stream(file.inputStream()),PlaylistLocation.FILE,"",defaultKind,allowHttp,progress,config,context,true) } }
        catch(error:Exception) { context.invalidate();throw error }
    }

    private suspend fun stage(download: PlaylistDownload, location: PlaylistLocation, address: String, kind: MediaKind,
                              allowHttp: Boolean, progress: (PlaylistImportProgress) -> Unit,
                              settings:PlaylistSettings=PlaylistSettings(), context:PersonalRequestContext?=null,
                              ownsContext:Boolean=false): PlaylistDraft = suspendCancellableCoroutine { continuation ->
        val worker=CoroutineScope(continuation.context).launch(Dispatchers.IO) {
            var result: PlaylistDraft?=null
            try {
                if (download.finalUrl.isNotBlank()) validateUrl(download.finalUrl,allowHttp)
                var bytes=0L;var entries=0;var last=0L
                fun notify(force:Boolean=false) { val time=System.nanoTime(); if(force || time-last>200_000_000) { last=time;progress(PlaylistImportProgress(bytes,entries)) } }
                val budget=PlaylistByteBudget()
                val byteProgress:(Long)->Unit={bytes=it;notify()}
                download.reader(byteProgress,settings.reading.encoding,budget).use { reader ->
                    val staged=store.stage(reader,download.finalUrl.takeIf(String::isNotBlank),kind,allowHttp,
                        { continuation.context.ensureActive() },{ entries=it;notify() },settings,include={ url ->
                            // The parser runs on IO. A nested download is a cancellable child of this import.
                            val child=runBlocking(continuation.context + Dispatchers.IO) { this@PersonalPlaylistRepository.download(url,null,null,allowHttp,context=context) }
                            try {
                                if(child.unchanged)throw IOException("Una lista inclusa non ha restituito il documento.")
                                validateUrl(child.finalUrl,allowHttp)
                                PlaylistDocument(child.reader(byteProgress,settings.reading.encoding,budget),child.finalUrl) {child.close()}
                            } catch(error:Exception) {child.close();throw error}
                        })
                    result=PlaylistDraft(location,address,kind,staged.preview,staged.file,allowHttp,download.etag,download.modified,
                        settings,staged.descriptor,if(ownsContext)context else null)
                    staged.preview.let { report->android.util.Log.i("LumePlaylistImport",
                        "verification_complete entries=${report.count} recovered=${report.recovered} ignored=${report.ignoredLines} incomplete=${report.structuralIssues}") }
                }
                continuation.context.ensureActive();notify(true)
                val draft=result!!
                continuation.resume(draft) { _,value,_ -> value.close() }
                result=null
            } catch (error: Exception) {
                result?.close()
                android.util.Log.w("LumePlaylistImport","verification_failed type=${error.javaClass.simpleName} line=${(error as? it.lumetv.core.PlaylistFormatException)?.line ?: 0}")
                val safe=if(error is java.nio.charset.CharacterCodingException) IOException("La codifica della lista non è valida. Scegli UTF-8, Windows-1252 o Latin-1 nelle impostazioni avanzate.") else error
                if(continuation.isActive) continuation.resumeWithException(safe)
            } finally { download.close() }
        }
        continuation.invokeOnCancellation { download.close();worker.cancel() }
    }
    private suspend fun download(url:String,etag:String?,modified:String?,allowHttp:Boolean,sourceId:String?=null,
                                 context:PersonalRequestContext?=null):PlaylistDownload =
        (fetcher ?: PersonalPlaylistNetwork.fetcher(allowHttp=allowHttp,httpAllowed={ sourceId==null || available(sourceId) && allowsHttp(sourceId) },context=context)).fetch(url,etag,modified)
    private fun validateUrl(url:String,allowHttp:Boolean) {
        val uri=runCatching { URI(url) }.getOrNull()
        if(uri==null || uri.host.isNullOrBlank() || uri.rawUserInfo!=null || uri.rawFragment!=null || url.length>8192 || !PersonalPlaylistNetwork.allowed(uri,allowHttp))
            throw IOException(if(uri?.scheme.equals("http",true) && !allowHttp) "Per usare questo indirizzo abilita Consenti HTTP per questa lista."
                else "Inserisci un indirizzo HTTP o HTTPS valido, senza credenziali prima del nome del server.")
    }

    /** Prepare a replacement on a private draft. Keep reads and playback on the published
     * source until all derived tables are valid. Recheck the revision before switching. */
    private suspend fun prepareSnapshot(draft:PlaylistDraft,old:PlaylistStored?,next:PlaylistStored):Boolean {
        val operation=kotlin.coroutines.coroutineContext
        val id=next.source.id
        val previous=old?.let {store.file(id)}
        fun prepare():Boolean {
            operation.ensureActive()
            val compatible=old!=null && old.descriptor.documents==next.descriptor.documents &&
                old.descriptor.bases==next.descriptor.bases &&
                old.importVersion==next.importVersion && old.classificationVersion==next.classificationVersion
            if(compatible && old.source.count==next.source.count && old.settings.reading==next.settings.reading &&
                old.settings.contentOverride==next.settings.contentOverride && store.sameRecords(draft.file,previous!!) { operation.ensureActive() }) {
                operation.ensureActive()
                VideoPerformance.count("unchanged_snapshot")
                return false
            }
            store.prepareCommit(draft.file,next,previous,now(),old?.source?.checked ?: 0L) { operation.ensureActive() }
            if(old!=null && next.source.enabled && next.source.count>=2048 && store.videoContent(draft.file,next)) {
                VideoPerformance.measure("replacement_index") {
                    VideoCatalogIndex.build(store,next,draft.file,{operation.ensureActive()},{_,_,_->},
                        previous=previous.takeIf {compatible})
                }
            }
            operation.ensureActive()
            return true
        }
        return if(old==null)prepare() else videoData.withPrevious(id){prepare()}
    }

    suspend fun save(name:String,draft:PlaylistDraft,replacing:String?=null,progress:(PlaylistSavePhase)->Unit={}):String {
        load()
        return withContext(Dispatchers.IO) {
            val id=replacing ?: "user_"+UUID.randomUUID().toString().replace("-","")
            fun validate():String {
                writable()
                if(replacing==null && registered.size>=MAX_SOURCES)throw IOException("Puoi aggiungere fino a 10 liste personali.")
                total(draft.report.count,replacing)
                if(!draft.file.isFile || draft.file.parentFile!=directory) throw IOException("La verifica della lista non è più disponibile. Ripetila prima di importare.")
                return title(name,replacing)
            }
            val (old,stored)=mutex.withLock {
                val title=validate()
                val old=replacing?.let {sources[it] ?: throw IOException("La lista non è più disponibile.")}
                val source=PersonalPlaylistSource(id,title,draft.location,old?.source?.enabled ?: true,draft.report.count,now(),now(),
                    (old?.source?.revision ?: 0)+1,draft.defaultKind,allowHttp=draft.allowHttp)
                old to PlaylistStored(source,draft.address,draft.etag,draft.modified,settings=draft.settings,descriptor=draft.descriptor,report=draft.report,
                    classificationConflicts=draft.report.diagnosticCounts[PlaylistDiagnosticCode.CONTENT_CONFLICT] ?: 0)
            }
            progress(PlaylistSavePhase.PREPARING)
            val replace=prepareSnapshot(draft,old,stored)
            val operation=kotlin.coroutines.coroutineContext
            mutex.withLock {
                validate()
                if(sources[id]!=old)throw IOException("La lista è cambiata. Ripeti il salvataggio.")
                val next=if(replace)stored else stored.copy(source=stored.source.copy(updated=old!!.source.updated))
                videoData.write(id,interrupt=replace) {
                    progress(PlaylistSavePhase.SAVING)
                    operation.ensureActive()
                    if(replace)store.commit(draft.file,id) else store.change(next)
                    if(old==null) {
                        try {writeIndex(registered+id)}catch(error:Exception){store.delete(id);throw error}
                        registered+=id
                    }
                    sources[id]=next
                    draft.context?.let {prepared->contexts[id]?.let {it.invalidate();clearArtworkFiles(id)};contexts=contexts+(id to prepared);draft.context=null}
                    publish(if(replace)setOf(id) else emptySet())
                    id
                }
            }
        }
    }
    suspend fun rename(id:String,name:String)=change(id) { old -> old.copy(source=old.source.copy(name=title(name,id),revision=old.source.revision+1)) }
    suspend fun setEnabled(id:String,enabled:Boolean)=change(id) { old -> old.copy(source=old.source.copy(enabled=enabled,revision=old.source.revision+1)) }
    suspend fun setHttpAllowed(id:String,allowed:Boolean)=change(id) { old ->
        old.copy(source=old.source.copy(allowHttp=allowed,revision=old.source.revision+1,error=""),
            attempted=0,retryAt=old.serverRetryAt,failures=0)
    }
    suspend fun setSettings(id:String,settings:PlaylistSettings)=change(id) { old ->
        old.copy(source=old.source.copy(revision=old.source.revision+1,error=""),settings=settings.validated(),
            attempted=0,retryAt=old.serverRetryAt,failures=0,etag=null,modified=null)
    }
    private suspend fun change(id:String,action:(PlaylistStored)->PlaylistStored) {
        load();withContext(Dispatchers.IO) { mutex.withLock {
            writable();val old=sources[id] ?: throw IOException("La lista non è più disponibile.")
            val prepared=action(old)
            val reclassify=prepared.settings.reading.vodDetection!=old.settings.reading.vodDetection || prepared.settings.reading.groupContent!=old.settings.reading.groupContent ||
                prepared.settings!=old.settings && old.classificationVersion<PlaylistContentClassifier.VERSION
            val operation=kotlin.coroutines.coroutineContext
            videoData.write(id, interrupt=reclassify || old.settings!=prepared.settings || old.source.enabled!=prepared.source.enabled || old.source.allowHttp!=prepared.source.allowHttp) {
            val next=try {store.change(prepared,reclassify,{operation.ensureActive()},::classificationProgress)} finally {_classification.value=null}
            sources[id]=next
            publish(if(reclassify || next.source.enabled!=old.source.enabled || next.settings.contentOverride!=old.settings.contentOverride) setOf(id) else emptySet())
            }
        } }
    }
    suspend fun address(id:String):String { load();return mutex.withLock { sources[id]?.address.orEmpty() } }
    suspend fun delete(id:String) {
        load();withContext(Dispatchers.IO) { mutex.withLock {
            writable();if(id !in registered)return@withLock
            videoData.write(id) {
            writeIndex(registered-id)
            val prefs=app.getSharedPreferences("lume",Context.MODE_PRIVATE)
            val references=buildSet {addAll(prefs.getStringSet("favorites",emptySet()).orEmpty())
                addAll(prefs.getString("recent_channels","").orEmpty().split(','));prefs.getString("last_channel",null)?.let(::add)
                runCatching {val reminders=JSONArray(app.getSharedPreferences("discovery",Context.MODE_PRIVATE).getString("reminders","[]"))
                    for(i in 0 until reminders.length())reminders.optJSONObject(i)?.optString("channel")?.let(::add)}}
            val removed=store.matchingIds(id,references+personalization.order)+personalization.sourceIds(id)
            personalization.removeSource(id,removed)
            LivePreferences(app).remove(id)
            LiveLocks(app).remove(id)
            liveQueries.remove(id)
            contexts[id]?.invalidate();contexts=contexts-id
            sources.remove(id);registered-=id;store.delete(id);catalogs.remove(id)
            PersonalGuideRepository.removeFiles(app,id)
            PersonalPlaybackStore.get(app).removeSource(id)
            if(metadataDelegate.isInitialized())videoMetadata.removeSource(id) else VideoMetadataStore(app).use {it.removeSource(id)}
            clearArtworkFiles(id)
            prefs.edit().putStringSet("video_saved_series",prefs.getStringSet("video_saved_series",emptySet()).orEmpty().filterNot {it.startsWith("$id:")}.toSet()).commit()
            clearReferences(removed);publish(emptySet())
            }
        } }
    }
    suspend fun refreshAll(force:Boolean=false):Boolean {
        load();val ids=mutex.withLock { sources.values.filter { it.source.enabled && it.source.location==PlaylistLocation.URL }.map { it.source.id } }
        return coroutineScope { ids.map { id -> async { try { refresh(id,force) } catch(c:CancellationException) { throw c } catch(_:Exception) { false } } }.awaitAll().any { it } }
    }
    suspend fun refresh(id:String,force:Boolean=true):Boolean {
        load()
        val previous=withContext(Dispatchers.IO) { mutex.withLock {
            writable();val old=sources[id] ?: throw IOException("La lista non è più disponibile.")
            if(id in busy || old.source.location!=PlaylistLocation.URL || old.retryAt>now() && old.retryAt-now()<=86_400_000 ||
                recent(old.attempted,30_000) || !force && !refreshDue(old)) return@withLock null
            val next=old.copy(attempted=now());videoData.write(id,interrupt=false) {store.change(next);sources[id]=next;busy+=id;publish(emptySet(),false)};next
        } } ?: return false
        var draft:PlaylistDraft?=null
        var etag:String?=null;var modified:String?=null
        try {
            imports.withPermit {
                // A source can be disabled, deleted or changed while waiting for another large import.
                if(state.value.none { it.id==id && it.revision==previous.source.revision })return@withPermit
                val context=requestContext(id) ?: return@withPermit
                val complete=previous.source.metadataComplete && !previous.classificationNeedsRefresh && previous.classificationVersion>=PlaylistContentClassifier.VERSION
                var downloaded=download(previous.address,previous.etag.takeIf {complete},previous.modified.takeIf {complete},previous.source.allowHttp,id,context)
                if(downloaded.unchanged && (previous.source.count==0 || !complete)) {
                    downloaded.close();downloaded=download(previous.address,null,null,previous.source.allowHttp,id,context)
                    if(downloaded.unchanged) {downloaded.close();throw IOException("Il servizio non ha restituito i metadati della lista. La copia salvata resta disponibile.")}
                }
                etag=downloaded.etag;modified=downloaded.modified
                if(downloaded.unchanged) downloaded.close()
                else draft=stage(downloaded,PlaylistLocation.URL,previous.address,previous.source.defaultKind,previous.source.allowHttp,{},previous.settings,context)
            }
            return withContext(Dispatchers.IO) {
                val current=mutex.withLock {
                    sources[id]?.takeIf {it.source.revision==previous.source.revision}
                } ?: return@withContext false
                if(draft?.report?.requiresReview(current.source.count)==true)
                    throw it.lumetv.core.PlaylistFormatException("La nuova copia contiene voci incomplete o meno canali dopo il recupero. La lista salvata è stata conservata. Verifica una sostituzione dalla pagina Sorgente per controllare l’anteprima.")
                val count=draft?.report?.count ?: current.source.count
                mutex.withLock {total(count,id)}
                val next=current.copy(source=current.source.copy(count=count,checked=now(),updated=if(draft!=null)now() else current.source.updated,error="",metadataComplete=if(draft!=null)true else current.source.metadataComplete),
                    etag=etag ?: current.etag,modified=modified ?: current.modified,retryAt=0,failures=0,serverRetryAt=0,
                    descriptor=draft?.descriptor ?: current.descriptor,report=draft?.report ?: current.report,
                    importVersion=if(draft!=null)it.lumetv.core.PersonalM3uParser.VERSION else current.importVersion,
                    classificationVersion=if(draft!=null)PlaylistContentClassifier.VERSION else current.classificationVersion,
                    classificationNeedsRefresh=if(draft!=null)false else current.classificationNeedsRefresh,
                    classificationConflicts=draft?.report?.diagnosticCounts?.get(PlaylistDiagnosticCode.CONTENT_CONFLICT) ?: if(draft!=null)0 else current.classificationConflicts)
                val replace=draft!=null && prepareSnapshot(draft,current,next)
                val updated=if(replace)next else next.copy(source=next.source.copy(updated=current.source.updated))
                val operation=kotlin.coroutines.coroutineContext
                mutex.withLock {
                    if(sources[id]!=current)return@withLock false
                    total(count,id)
                    videoData.write(id,interrupt=replace) {
                        operation.ensureActive()
                        if(replace)store.commit(requireNotNull(draft).file,id) else store.change(updated)
                        sources[id]=updated
                        publish(if(replace)setOf(id) else emptySet())
                        true
                    }
                }
            }
        } catch(c:CancellationException) { throw c }
        catch(error:Exception) {
            withContext(Dispatchers.IO) { mutex.withLock { sources[id]?.takeIf { it.source.revision==previous.source.revision }?.let { current ->
                val message=when(error) { is PlaylistFetchException,is it.lumetv.core.PlaylistFormatException -> error.message.orEmpty()
                    else -> "Aggiornamento non riuscito. La copia salvata resta disponibile." }
                val server=(error as? PlaylistFetchException)?.retryAt ?: 0
                val delay=if((error as? PlaylistFetchException)?.status==429)3_600_000L else (900_000L shl current.failures.coerceAtMost(2))
                val retry=if(server>now())server else now()+delay
                val serverPause=if(server>now() || (error as? PlaylistFetchException)?.status==429)retry else 0
                val next=current.copy(source=current.source.copy(error=message),failures=(current.failures+1).coerceAtMost(10),retryAt=retry,serverRetryAt=serverPause)
                videoData.write(id,interrupt=false) {store.change(next);sources[id]=next;publish(emptySet(),false)}
            } } }
            throw error
        } finally {
            draft?.close()
            withContext(NonCancellable+Dispatchers.IO) { mutex.withLock { busy-=id;publish(emptySet(),false) } }
        }
    }
    suspend fun resolve(id:String,http:okhttp3.OkHttpClient):ResolvedStream {
        val snapshot=playbackEntry(id)
        val stream=PersonalPlaylistStreams.initial(snapshot,http)
        val mime=stream.mimeType ?: PersonalPlaylistNetwork.detectMime(stream.url,stream.manifestHeaders ?: stream.headers,http,stream.personalAllowHttp,snapshot.context)
        if(!snapshot.context.valid())throw SourceException("La configurazione della lista è cambiata. Riapri il canale.")
        return stream.copy(mimeType=mime,personalNetworkToken=snapshot.context.token)
    }
    private fun publish(changed:Set<String>,increment:Boolean=true) {
        contentKinds.keys.retainAll(sources.keys)
        sources.forEach {(id,stored)->if(id !in contentKinds || id in changed) {
            contentKinds[id]=runCatching {store.contentKinds(stored)}.getOrDefault(emptySet())
        }}
        _videoSources.value=sources.values.filter {it.source.enabled && PlaylistContentKind.VOD in contentKinds[it.source.id].orEmpty()}.map {it.source.id}.toSet()
        val nextContexts=linkedMapOf<String,PersonalRequestContext>()
        sources.forEach { (id,stored) ->
            val old=contexts[id]
            if(stored.source.enabled) {
                nextContexts[id]=old?.takeIf { it.valid() && it.allowHttp==stored.source.allowHttp && it.root==stored.address && it.updateGuideOnly(stored.settings) }
                    ?: PersonalRequestContext(stored.settings,stored.source.allowHttp,stored.address).also {if(old!=null){old.invalidate();clearArtworkFiles(id)}}
            } else if(old!=null) {old.invalidate();clearArtworkFiles(id)}
        }
        contexts.filterKeys { it !in sources }.forEach { (id,context) ->context.invalidate();clearArtworkFiles(id)}
        contexts=nextContexts
        changed.forEach { id -> sources[id]?.let { stored ->
            if(stored.source.enabled) catalogs[id]=preview(stored) else catalogs.remove(id)
        } }
        if(changed.isNotEmpty() || increment) {
            visibleChannels=buildList { sources.values.filter { it.source.enabled }.forEach { addAll(catalogs[it.source.id].orEmpty()) } }
        }
        _state.value=registered.map { id -> sources[id]?.let { it.source.copy(refreshing=id in busy,nextRetry=it.retryAt) }
            ?: PersonalPlaylistSource(id,"Lista non leggibile",PlaylistLocation.FILE,false,0,0,0,0,MediaKind.TV,"L’archivio salvato non è leggibile. Puoi eliminare questa voce e importare di nuovo la lista.") }
        videoData.update(sources.values,_videoSources.value,changed)
        if(increment)_version.value++
    }
    private fun total(count:Int,replacing:String?) {
        if(sources.values.filter { it.source.id!=replacing }.sumOf { it.source.count }+count>MAX_TOTAL)
            throw IOException("Le liste personali superano il limite complessivo di 1.000.000 voci importate.")
    }
    private fun preview(stored:PlaylistStored):List<Channel> {
        val rows=store.firstRows(stored,CATALOG_WINDOW)
        val prefs=app.getSharedPreferences("lume",Context.MODE_PRIVATE)
        val pinned=buildSet {prefs.getString("last_channel",null)?.let(::add)
            addAll(prefs.getString("recent_channels","").orEmpty().split(',').filter(String::isNotBlank).take(40))}
        val remaining=pinned-rows.map { it.id }.toSet()
        val extras=store.previewExtras(stored,remaining).associateBy {it.id}
        val extra=remaining.mapNotNull(extras::get)
        return (rows+extra).distinctBy {it.id}
    }
    private fun clearArtworkFiles(id:String) {
        VideoArtworkRepository.invalidateSource(this,id)
        listOf("channel-artwork","video-artwork").forEach {folder->File(app.filesDir,folder).listFiles().orEmpty().filter {it.name.startsWith("$id-")}.forEach(File::delete)}
    }
    private fun title(name:String,replacing:String?):String {
        val value=name.trim().take(100)
        if(value.isBlank())throw IOException("Assegna un nome alla lista")
        if(sources.values.any { it.source.id!=replacing && it.source.name.equals(value,true) })throw IOException("Esiste già una lista con questo nome. Scegli un nome diverso.")
        return value
    }
    private fun recent(time:Long,interval:Long)=time>0 && now()>=time && now()-time<interval
    private fun refreshDue(stored:PlaylistStored):Boolean {
        stored.settings.refreshMinutes?.let {return !recent(stored.source.checked,it*60_000L)}
        val at=stored.descriptor.refreshAt
        if(at!=null && stored.source.checked<at)return now()>=minOf(at,stored.source.checked+7*86_400_000L)
        val interval=stored.descriptor.refreshMillis ?: 86_400_000L
        return !recent(stored.source.checked,interval)
    }
    private fun writable() { storageError?.let { throw IOException(it) } }
    internal suspend fun <T> backupSnapshot(block:(List<PlaylistStored>,PersonalPlaylistStore)->T):T {
        load()
        return withContext(Dispatchers.IO){mutex.withLock {
            writable()
            if(registered.any {it !in sources})throw IOException("Una lista salvata non è leggibile. Correggila prima di creare un backup.")
            block(sources.values.toList(),store)
        }}
    }
    /** All candidates are validated first. Existing source identities are always kept. */
    internal suspend fun <T> restoreBackup(
        prepared:List<BackupPlaylist>,includeLists:Boolean,referenceIds:Set<String>,check:()->Unit,
        apply:(Map<String,BackupReference>,Set<String>,Int,Int,()->Unit)->T,
    ):T {
        load()
        return withContext(Dispatchers.IO){mutex.withLock {
            writable();check()
            val candidates=if(includeLists)prepared.filter {it.stored.source.id !in registered} else emptyList()
            if(registered.size+candidates.size>MAX_SOURCES)throw IOException("Il ripristino supera il limite di 10 liste. Deseleziona le liste o liberane una prima di riprovare.")
            if(sources.values.sumOf {it.source.count}+candidates.sumOf {it.stored.source.count}>MAX_TOTAL)
                throw IOException("Il ripristino supera il limite complessivo di 1.000.000 voci.")
            val bytes=candidates.sumOf {it.file.length()}
            if(directory.usableSpace<bytes+16L*1024*1024)throw IOException("Spazio insufficiente per ripristinare le liste. Libera spazio e riprova.")
            for(candidate in candidates) {
                require(candidate.file.isFile)
                for(existing in sources.keys) {
                    check()
                    if(store.backupOverlaps(candidate.file,existing))throw IOException("Il backup contiene identificativi già usati da un’altra lista. Le liste esistenti sono state conservate.")
                }
            }
            val original=registered.toList();val copied=mutableListOf<String>();val added=mutableListOf<PlaylistStored>()
            var committed=false
            try {
                val names=sources.values.map {it.source.name.lowercase(java.util.Locale.ROOT)}.toMutableSet()
                for(candidate in candidates) {
                    check()
                    val raw=candidate.stored.source.name;var name=raw;var suffix=1
                    while(!names.add(name.lowercase(java.util.Locale.ROOT))) {
                        val tail=if(suffix==1)" (backup)" else " (backup $suffix)"
                        name=raw.take(100-tail.length)+tail;suffix++
                    }
                    val value=candidate.stored.copy(source=candidate.stored.source.copy(name=name))
                    val draft=File(directory,".draft-restore-"+UUID.randomUUID()+".sqlite")
                    try {
                        candidate.file.inputStream().use {input->draft.outputStream().use {output->
                            val buffer=ByteArray(64*1024)
                            while(true){check();val count=input.read(buffer);if(count<0)break;output.write(buffer,0,count)}
                            output.fd.sync()
                        }}
                        store.changeBackupMetadata(draft,value)
                        store.commit(draft,value.source.id);copied+=value.source.id;added+=value
                    }finally {draft.delete();File(draft.path+"-journal").delete()}
                }
                val references=linkedMapOf<String,BackupReference>()
                (sources.values+added).forEach {value->check();references.putAll(store.backupReferences(value,referenceIds))}
                val result=apply(references,(sources.keys+added.map {it.source.id}).toSet(),added.size,
                    if(includeLists)prepared.size-added.size else 0) {
                    kotlin.check(!committed);writeIndex(original+copied);committed=true
                }
                kotlin.check(committed)
                registered+=copied;added.forEach {sources[it.source.id]=it}
                publish(copied.toSet())
                result
            }catch(error:Exception) {
                var remove=true
                if(committed)try {writeIndex(original)}catch(_:Exception){remove=false}
                if(remove)copied.forEach(store::delete)
                registered.clear();registered.addAll(original);copied.forEach {sources.remove(it);catalogs.remove(it)}
                throw error
            }
        }}
    }
    private fun writeIndex(ids:Collection<String>) {
        val bytes=JSONObject().put("version",1).put("ids",JSONArray(ids)).toString().toByteArray()
        val output=index.startWrite()
        try { output.write(bytes);index.finishWrite(output) } catch(error:Exception) { index.failWrite(output);throw error }
    }
    private fun clearReferences(ids:Set<String>) = synchronized(IntegrationStore.cacheLock) {
        val prefs=app.getSharedPreferences("lume",Context.MODE_PRIVATE)
        val editor=prefs.edit().putStringSet("favorites",prefs.getStringSet("favorites",emptySet()).orEmpty()-ids)
            .putString("recent_channels",prefs.getString("recent_channels","").orEmpty().split(',').filterNot { it in ids }.joinToString(","))
        if(prefs.getString("last_channel",null) in ids)editor.remove("last_channel")
        editor.apply()
        val discovery=app.getSharedPreferences("discovery",Context.MODE_PRIVATE)
        runCatching {
            val rows=JSONArray(discovery.getString("reminders","[]"));val kept=JSONArray()
            for(i in 0 until rows.length())rows.optJSONObject(i)?.takeIf { it.optString("channel") !in ids }?.let(kept::put)
            discovery.edit().putString("reminders",kept.toString()).apply()
        }
    }
}

data class PersonalLibraryPage(val rows:List<Channel>,val total:Int)
