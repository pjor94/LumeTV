package it.lumetv.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import java.net.InetAddress
import java.net.URI
import java.util.UUID

internal data class VideoArtworkReference(val url:String,val cacheKey:String,val personal:PersonalArtwork?=null,
                                         val fallback:VideoLookup?=null) {
    fun valid()=personal?.context?.valid() ?: true
    override fun toString()="VideoArtworkReference()"
}

/** Each view owns a subscription; the bounded cache and shared requests belong to the application repository. */
internal class VideoArtworkRepository(context:Context,private val repository:PersonalPlaylistRepository,
    http:HttpClient,scope:CoroutineScope,addressAllowed:(InetAddress)->Boolean=LogoPolicy::publicAddress) {
    private val jobs=SupervisorJob(scope.coroutineContext[Job])
    private val subscriptions=CoroutineScope(scope.coroutineContext+jobs)
    private val engine=synchronized(shared) {
        shared[repository] ?: Engine(context.applicationContext,repository,http,addressAllowed).also {
            shared[repository]=it
            while(shared.size>2){val first=shared.keys.first();shared.remove(first)?.close()}
        }
    }
    fun request(item:VideoItem,backdrop:Boolean=false,targetPx:Int=if(backdrop)1280 else 768,display:(Bitmap?)->Unit):Job=subscriptions.launch {
        val epoch=currentEpoch(item) ?: run {display(null);return@launch}
        val key="${item.source}|$epoch|${item.id}|$backdrop|${targetPx.coerceIn(64,1280)}"
        fun valid()=currentEpoch(item)==epoch
        val hit=engine.memory.get(key)
        if(hit!=null && valid()) {
            VideoPerformance.count("art_memory_hit");display(hit.bitmap)
            if(hit.until>System.currentTimeMillis())return@launch
        }
        val flight=engine.acquire(key,item,epoch,backdrop,targetPx.coerceIn(64,1280))
        var last=hit?.bitmap
        val observer=launch {flight.bitmap.filterNotNull().collect {bitmap->if(valid() && bitmap!==last){last=bitmap;display(bitmap)}}}
        try {
            flight.done.await()
            val bitmap=flight.bitmap.value
            if(valid() && bitmap!==last){last=bitmap;display(bitmap)}
            else if(valid() && bitmap==null && last==null)display(null)
        }finally {observer.cancel();engine.release(flight)}
    }
    fun close(){jobs.cancel()}
    private fun currentEpoch(item:VideoItem)=repository.videoArtworkEpoch(item.source)?.let {it+":"+repository.videoArtworkRevision(item)}
    fun bindingKey(item:VideoItem,backdrop:Boolean,targetPx:Int)="${item.key}|${item.id}|${currentEpoch(item)}|$backdrop|$targetPx"
    private data class Cached(val bitmap:Bitmap,val until:Long)
    private class Transfer(val task:Deferred<ByteArray>,var readers:Int=0)
    private class Lookup(val task:Deferred<VideoArtworkReference?>,var readers:Int=0)
    private class Flight(val key:String) {
        val bitmap=MutableStateFlow<Bitmap?>(null)
        val done=CompletableDeferred<Unit>()
        var readers=0
        lateinit var job:Job
    }
    private class Engine(private val context:Context,private val repository:PersonalPlaylistRepository,private val http:HttpClient,
        private val addressAllowed:(InetAddress)->Boolean) {
        val memory=object:LruCache<String,Cached>(24*1024*1024){override fun sizeOf(key:String,value:Cached)=value.bitmap.allocationByteCount}
        private val directory=File(context.filesDir,"video-artwork")
        private val work=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        private val downloads=Semaphore(3)
        private val decodes=Semaphore(2)
        private val gate=Any()
        private val active=mutableMapOf<String,Flight>()
        private val transfers=mutableMapOf<String,Transfer>()
        private val lookups=mutableMapOf<String,Lookup>()
        private val references=object:LinkedHashMap<String,VideoArtworkReference?>(128,.75f,true){override fun removeEldestEntry(entry:MutableMap.MutableEntry<String,VideoArtworkReference?>?)=size>1024}
        private val retry=object:LinkedHashMap<String,Long>(128,.75f,true){override fun removeEldestEntry(entry:MutableMap.MutableEntry<String,Long>?)=size>1024}
        init {
            // Existing caches may have been written with a larger allowance in a previous session.
            work.launch { if(directory.isDirectory) Disk.trim(directory,VideoStorageProfile.effective(context).bytes) }
        }
        fun acquire(key:String,item:VideoItem,epoch:String,backdrop:Boolean,target:Int):Flight = synchronized(gate) {
            active[key]?.let {it.readers++;VideoPerformance.count("art_shared_request");return@synchronized it}
            Flight(key).also {flight->
                active[key]=flight;flight.readers=1
                flight.job=work.launch {
                    try {load(flight,item,epoch,backdrop,target)}catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){}
                    finally {flight.done.complete(Unit)}
                }
            }
        }
        fun release(flight:Flight)=synchronized(gate) {
            flight.readers--
            if(flight.readers==0 && active[flight.key]===flight){active.remove(flight.key);flight.job.cancel()}
        }
        private suspend fun load(flight:Flight,item:VideoItem,epoch:String,backdrop:Boolean,target:Int) {
            fun valid()=repository.videoArtworkEpoch(item.source)?.let {it+":"+repository.videoArtworkRevision(item)}==epoch
            val reference="${item.source}|$epoch|${item.id}|$backdrop"
            val art=resolve(reference,::valid){repository.videoArtworkReference(item,backdrop)} ?: return
            loadImage(flight,item.source,backdrop,target,art,flight.key,::valid)
            val input=art.fallback ?: return
            currentCoroutineContext().ensureActive()
            if(flight.bitmap.value!=null || !valid() || !art.valid())return
            val fallback=resolve("$reference|tmdb",::valid){repository.cachedVideoArtwork(input,backdrop)} ?: return
            // A working explicit poster always wins, even after its short retry delay has expired.
            if(fallback.url!=art.url)loadImage(flight,item.source,backdrop,target,fallback,flight.key+"|tmdb",::valid)
        }
        private suspend fun resolve(reference:String,valid:()->Boolean,read:suspend ()->VideoArtworkReference?):VideoArtworkReference? {
            val lookup=synchronized(gate){
                if(references.containsKey(reference))return references[reference]
                (lookups[reference] ?: Lookup(work.async(start=CoroutineStart.LAZY){read()}).also {
                    lookups[reference]=it;it.task.start()
                }).also {it.readers++}
            }
            try {return lookup.task.await().also {if(valid())synchronized(gate){references[reference]=it}}}
            finally {synchronized(gate){
                lookup.readers--
                if(lookup.readers==0 && lookups[reference]===lookup){lookups.remove(reference);lookup.task.cancel()}
            }}
        }
        private suspend fun loadImage(flight:Flight,source:String,backdrop:Boolean,target:Int,
                                      art:VideoArtworkReference,memoryKey:String,valid:()->Boolean) {
            if(!valid() || !art.valid())return
            val diskKey=source+"-"+art.cacheKey+if(backdrop)"-b" else "-p"
            val file=File(directory,"$diskKey.image")
            val cached=memory.get(memoryKey)
            if(cached!=null){flight.bitmap.value=cached.bitmap;if(cached.until>System.currentTimeMillis())return}
            else {
                val fromDisk=runCatching {if(file.exists() && file.length()<=LogoPolicy.MAX_BYTES)decodes.withPermit {VideoPerformance.measure("art_disk_decode"){decode(file.readBytes(),target)}} else null}.getOrNull()
                if(fromDisk!=null && valid()) {
                    VideoPerformance.count("art_disk_hit")
                    val until=file.lastModified()+FRESH
                    memory.put(memoryKey,Cached(fromDisk,until));flight.bitmap.value=fromDisk
                    if(until>System.currentTimeMillis())return
                }
            }
            if(synchronized(gate){(retry[diskKey] ?: 0)>System.currentTimeMillis()})return
            // Network permits never block a disk hit or decoding a different cached image.
            currentCoroutineContext().ensureActive();if(!valid() || !art.valid())return
            try {
                val bytes=transfer(diskKey,art,valid)
                val bitmap=decodes.withPermit {VideoPerformance.measure("art_decode"){decode(bytes,target)}}
                currentCoroutineContext().ensureActive();if(!valid() || !art.valid())return
                Disk.write(file,bytes,VideoStorageProfile.effective(context).bytes) {valid() && art.valid()}
                memory.put(memoryKey,Cached(bitmap,System.currentTimeMillis()+FRESH));flight.bitmap.value=bitmap
            }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){synchronized(gate){retry[diskKey]=System.currentTimeMillis()+60_000}}
        }
        private suspend fun transfer(key:String,art:VideoArtworkReference,valid:()->Boolean):ByteArray {
            val transfer=synchronized(gate) {
                (transfers[key] ?: Transfer(work.async(start=CoroutineStart.LAZY){downloads.withPermit {
                    check(valid() && art.valid());VideoPerformance.count("art_network")
                    val personal=art.personal
                    val fetcher=if(personal!=null) {
                        val context=personal.context
                        LogoFetcher(context.client(http.client,art.url,PlaylistResource.LOGO,personal.headers.keys),
                            allowed={context.allowed(URI(it.toString()),PlaylistResource.LOGO)},
                            redirectAllowed={_,to->context.allowed(URI(to.toString()),PlaylistResource.LOGO)},addressAllowed=addressAllowed)
                    }else LogoFetcher(http.client,allowed={it.isHttps && it.host=="image.tmdb.org"},
                        redirectAllowed={_,to->to.isHttps && to.host=="image.tmdb.org"},addressAllowed=addressAllowed)
                    fetcher.fetch(art.url.toHttpUrl(),headers=personal?.headers.orEmpty()).bytes ?: throw java.io.IOException("Artwork unavailable")
                }}).also {transfers[key]=it;it.task.start()}).also {it.readers++}
            }
            try {return transfer.task.await()}finally {synchronized(gate){
                transfer.readers--;if(transfer.readers==0 && transfers[key]===transfer){transfers.remove(key);transfer.task.cancel()}
            }}
        }
        private fun decode(bytes:ByteArray,target:Int):Bitmap {
            val bounds=BitmapFactory.Options().apply {inJustDecodeBounds=true}
            BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
            require(bounds.outWidth in 1..8192 && bounds.outHeight in 1..8192 && bounds.outWidth.toLong()*bounds.outHeight<=24_000_000)
            val options=BitmapFactory.Options().apply {inPreferredConfig=Bitmap.Config.ARGB_8888;inSampleSize=1
                while(maxOf(bounds.outWidth,bounds.outHeight)/(inSampleSize*2)>=target)inSampleSize*=2}
            val bitmap=requireNotNull(BitmapFactory.decodeByteArray(bytes,0,bytes.size,options))
            val longest=maxOf(bitmap.width,bitmap.height)
            if(longest<=target)return bitmap
            val resized=Bitmap.createScaledBitmap(bitmap,(bitmap.width.toLong()*target/longest).toInt().coerceAtLeast(1),(bitmap.height.toLong()*target/longest).toInt().coerceAtLeast(1),true)
            if(resized!==bitmap)bitmap.recycle();return resized
        }
        fun clearMemory()=synchronized(gate) {
            active.values.toList().forEach {it.job.cancel()}
            lookups.values.toList().forEach {it.task.cancel()}
            transfers.values.toList().forEach {it.task.cancel()}
            references.clear()
            memory.evictAll()
        }
        fun invalidate(source:String)=synchronized(gate) {
            active.filterKeys {it.startsWith("$source|")}.values.forEach {it.job.cancel()}
            lookups.filterKeys {it.startsWith("$source|")}.values.toList().forEach {it.task.cancel()}
            references.keys.removeAll {it.startsWith("$source|")}
            memory.snapshot().keys.filter {it.startsWith("$source|")}.forEach(memory::remove)
        }
        fun close(){work.cancel();memory.evictAll()}
    }
    /** One disk index and writer lock across activity changes and cache maintenance. */
    private object Disk {
        private var directory:File?=null
        private val entries=LinkedHashMap<String,Long>()

        private fun scan(folder:File) {
            entries.clear()
            directory=folder
            val files=folder.listFiles().orEmpty()
            files.filter {it.name.endsWith(".image")}.map {it to it.lastModified()}
                .sortedBy {it.second}.forEach {(file,_)->entries[file.name]=file.length()}
            files.filter {it.name.endsWith(".tmp") && System.currentTimeMillis()-it.lastModified()>3_600_000}
                .forEach(File::delete)
        }
        @Synchronized fun write(file:File,bytes:ByteArray,limit:Long,valid:()->Boolean) {
            val folder=checkNotNull(file.parentFile)
            folder.mkdirs()
            if(directory!=folder)scan(folder)
            val temporary=File(folder,".${file.name}-${UUID.randomUUID()}.tmp")
            try {
                temporary.writeBytes(bytes)
                if(valid() && temporary.renameTo(file)){entries.remove(file.name);entries[file.name]=bytes.size.toLong()}
            }finally {temporary.delete()}
            evict(folder,limit)
        }
        @Synchronized fun trim(folder:File,limit:Long) {
            scan(folder)
            evict(folder,limit)
        }
        private fun evict(folder:File,limit:Long) {
            var total=entries.values.sum()
            val iterator=entries.iterator()
            while((total>limit || entries.size>2048 || limit==0L) && iterator.hasNext()) {
                val entry=iterator.next()
                val candidate=File(folder,entry.key)
                if(candidate.delete() || !candidate.exists()){total-=entry.value;iterator.remove()}
            }
        }
        @Synchronized fun reset(){directory=null;entries.clear()}
    }
    companion object {
        private const val FRESH=6*60*60_000L
        private val shared=LinkedHashMap<PersonalPlaylistRepository,Engine>(4,.75f,true)
        internal fun invalidateSource(repository:PersonalPlaylistRepository,source:String)=synchronized(shared){shared[repository]?.invalidate(source)}
        internal fun resetDiskIndex()=Disk.reset()
        internal fun maintain(context:Context,clear:Boolean=false) {
            if(clear)synchronized(shared){shared.values.toList()}.forEach(Engine::clearMemory)
            Disk.trim(File(context.filesDir,"video-artwork"),if(clear)0L else VideoStorageProfile.effective(context).bytes)
        }
        internal fun clearForTests()=synchronized(shared){shared.values.forEach(Engine::close);shared.clear();Disk.reset()}
    }
}
