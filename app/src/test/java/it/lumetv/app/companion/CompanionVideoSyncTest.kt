package it.lumetv.app.companion

import android.content.Context
import android.util.Base64
import it.lumetv.app.data.VideoProfiles
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class CompanionVideoSyncTest {
    private val app:Context get()=RuntimeEnvironment.getApplication()
    private val profiles get()=VideoProfiles.get(app)
    private val peer=CompanionPeer("phone","Telefono","a".repeat(64),0)
    private val client=UUID.randomUUID().toString()
    private fun request(action:String,id:String="")=JSONObject()
        .put("action",action).put("session",client).put("id",id)
    private fun send(req:JSONObject,owner:String=peer.tokenHash)=CompanionVideoSync.receive(owner,req){}
    private fun denied(block:()->Unit) {
        val error=assertThrows(CompanionFailure::class.java){block()}
        assertEquals("video_sync_not_approved",error.code)
    }

    @Test fun `approval binds the peer client and current selection only`()=runBlocking {
        val begin=request("begin")
        denied {send(begin)}
        val grant=CompanionVideoSync.allow(app,this,peer,profiles.active.value)
        try {
            denied {send(begin,"b".repeat(64))}
            assertThrows(CompanionFailure::class.java){
                CompanionVideoSync.receive(peer.tokenHash,begin){CompanionProtocol.authorizeControl(true,false)}
            }
            send(begin)
            denied {send(request("begin").put("session",UUID.randomUUID().toString()))}
            val other=profiles.save("Altro",false)
            assertTrue(profiles.select(other.id))
            denied {send(begin)}
            assertTrue(profiles.select(VideoProfiles.DEFAULT))
            denied {send(begin)}
        } finally {CompanionVideoSync.close(grant)}
        CompanionVideoSync.allow(app,this,peer,profiles.active.value)
        CompanionVideoSync.revoke(peer.tokenHash)
        denied {send(begin)}
        profiles.setPin("4391")
        assertTrue(profiles.select(profiles.save("Bambini",true).id))
        assertThrows(IllegalArgumentException::class.java){
            CompanionVideoSync.allow(app,this,peer,profiles.active.value)
        }
        Unit
    }

    @Test fun `approved single exchange consumes approval without a second export`()=runBlocking {
        val grant=CompanionVideoSync.allow(app,this,peer,profiles.active.value)
        try {
            withTimeout(10_000L){
                var header=send(request("begin"))
                while(header.getString("status")=="preparing"){delay(20);header=send(request("begin"))}
                val id=header.getString("id")
                val size=header.getInt("size")
                val block=send(request("read",id).put("offset",0)).getString("bytes")
                val bytes=Base64.decode(block,Base64.NO_WRAP)
                assertEquals(size,bytes.size)
                assertEquals(0,JSONObject(bytes.toString(Charsets.UTF_8)).getJSONArray("entries").length())
                assertEquals(size,send(request("write",id).put("offset",0).put("bytes",block)).getInt("offset"))
                while(send(request("apply",id).put("size",size)).getString("status")!="done")delay(20)
                assertTrue(grant.delivered)
                denied {send(request("begin"))}
                denied {send(request("read",id).put("offset",0))}
            }
        } finally {CompanionVideoSync.close(grant)}
    }
}
