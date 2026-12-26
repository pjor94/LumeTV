package it.lumetv.app.companion

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import it.lumetv.app.data.VideoProfile
import it.lumetv.app.data.VideoProfiles
import it.lumetv.app.data.VideoSyncData
import it.lumetv.app.data.VideoSyncResult
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/** One bounded, explicitly approved exchange between active profiles. Uses the existing pinned,
 * authenticated Companion connection. No listening socket or automatic background sync is added. */
internal object CompanionVideoSync {
    const val PATH="/v1/video/sync"
    private const val CHUNK=16*1024
    private const val WINDOW=5*60_000L
    @Volatile private var session:Grant?=null
    @Synchronized fun allow(context:Context,scope:CoroutineScope,peer:CompanionPeer,profile:VideoProfile):Grant {
        require(!profile.kids && VideoProfiles.get(context).active.value==profile)
        session?.cancel()
        return Grant(context.applicationContext,scope,peer.tokenHash,profile).also {session=it;it.start()}
    }
    @Synchronized fun revoke(owner:String?=null) {
        val grant=session ?: return
        if(owner==null || owner==grant.owner){session=null;grant.cancel()}
    }
    @Synchronized fun close(grant:Grant){if(session===grant)revoke()}
    fun receive(owner:String,request:JSONObject,authorize:()->Unit):JSONObject {
        val current=session ?: throw CompanionFailure(403,"video_sync_not_approved")
        if(!CompanionProtocol.same(owner,current.owner))throw CompanionFailure(403,"video_sync_not_approved")
        return current.exchange(request,authorize)
    }

    class Grant(private val context:Context,private val scope:CoroutineScope,val owner:String,private val profile:VideoProfile) {
        private val id=UUID.randomUUID().toString()
        private val deadline=SystemClock.elapsedRealtime()+WINDOW
        private val data=VideoSyncData(context,profile)
        private var clientSession:String?=null
        private val incoming=ByteArrayOutputStream()
        @Volatile private var outgoing:ByteArray?=null
        @Volatile private var job:Job?=null
        @Volatile private var merging=false
        @Volatile var result:VideoSyncResult?=null;private set
        @Volatile var delivered=false;private set
        @Volatile var closed=false;private set
        val expired get()=SystemClock.elapsedRealtime()>=deadline
        val approved get()=session===this && !closed && !expired && data.active
        internal fun start(){
            job=scope.launch(Dispatchers.IO){
                try {outgoing=data.export()}
                catch(e:CancellationException){throw e}
                catch(_:Exception){closed=true}
            }
        }
        internal fun cancel(){closed=true;job?.cancel()}
        private fun checkOpen(){if(!approved)throw CompanionFailure(403,"video_sync_not_approved")}
        @Synchronized internal fun exchange(req:JSONObject,authorize:()->Unit):JSONObject {
            authorize();checkOpen()
            val op=req.getString("action")
            val client=req.getString("session")
            require(CompanionProtocol.uuid(client))
            if(clientSession==null && op=="begin")clientSession=client
            if(clientSession!=client || delivered)throw CompanionFailure(403,"video_sync_not_approved")
            if(op!="begin")require(req.getString("id")==id)
            val bytes=outgoing ?: return JSONObject().put("status","preparing")
            return when(op){
                "begin"->JSONObject().put("status","ready").put("id",id).put("size",bytes.size)
                "read"->{
                    val offset=req.getInt("offset");require(offset in bytes.indices && offset%CHUNK==0)
                    JSONObject().put("bytes",Base64.encodeToString(bytes,offset,minOf(CHUNK,bytes.size-offset),Base64.NO_WRAP))
                }
                "write"->{
                    require(!merging)
                    val block=Base64.decode(req.getString("bytes"),Base64.NO_WRAP)
                    val offset=req.getInt("offset")
                    require(block.size in 1..CHUNK && offset in 0..incoming.size() && offset%CHUNK==0)
                    if(offset==incoming.size()){
                        require(incoming.size()+block.size<=VideoSyncData.MAX_BYTES)
                        incoming.write(block)
                    }else require(offset+block.size==incoming.size()) // Replayed acknowledgement.
                    JSONObject().put("offset",incoming.size())
                }
                "apply"->{
                    require(req.getInt("size")==incoming.size() && incoming.size()>0)
                    if(!merging){
                        merging=true
                        job=scope.launch(Dispatchers.IO) {
                            try {result=data.merge(incoming.toByteArray()){checkOpen();authorize()}}
                            catch(e:CancellationException){throw e}
                            catch(_:Exception){closed=true}
                        }
                    }
                    delivered=result!=null
                    JSONObject().put("status",if(delivered)"done" else "merging")
                }
                else->throw CompanionFailure(400,"bad_request")
            }
        }
    }

    suspend fun synchronize(context:Context,tv:SavedTelevision,profile:VideoProfile):VideoSyncResult=withContext(Dispatchers.IO) {
        withTimeout(WINDOW){
            val data=VideoSyncData(context,profile)
            CompanionClient(tv.endpoint,tv.pin,tv.token).use {client->
                var id=""
                val clientSession=UUID.randomUUID().toString()
                suspend fun send(action:String,request:JSONObject=JSONObject()):JSONObject {
                    check(data.active)
                    return client.exchange(PATH,request.put("id",id).put("session",clientSession).put("action",action),true)
                }
                var header=send("begin")
                val local=data.export()
                while(header.getString("status")=="preparing"){delay(350);header=send("begin")}
                id=header.getString("id");require(CompanionProtocol.uuid(id))
                val size=header.getInt("size")
                require(size in 1..VideoSyncData.MAX_BYTES)
                val remote=ByteArray(size)
                for(offset in remote.indices step CHUNK){
                    val part=send("read",JSONObject().put("offset",offset))
                    val bytes=Base64.decode(part.getString("bytes"),Base64.NO_WRAP)
                    require(bytes.size==minOf(CHUNK,size-offset))
                    bytes.copyInto(remote,offset)
                }
                for(offset in local.indices step CHUNK){
                    val count=minOf(CHUNK,local.size-offset)
                    val block=Base64.encodeToString(local,offset,count,Base64.NO_WRAP)
                    val response=send("write",JSONObject().put("offset",offset).put("bytes",block))
                    require(response.getInt("offset")==offset+count)
                }
                while(send("apply",JSONObject().put("size",local.size)).getString("status")!="done")delay(300)
                data.merge(remote)
            }
        }
    }
}
