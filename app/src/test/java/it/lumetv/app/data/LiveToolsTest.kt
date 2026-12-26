package it.lumetv.app.data

import android.content.Context
import it.lumetv.core.Channel
import it.lumetv.core.MediaKind
import it.lumetv.core.PlaylistContentKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class LiveToolsTest {
    private val app:Context get()=RuntimeEnvironment.getApplication()
    private val source="user_"+"1".repeat(32)
    private fun channel(n:Int)=Channel("id$n","Canale $n",n,"","Sport","","","personal","",
        sourceId=source,groups=listOf("Sport"))
    @Before fun reset(){
        for(p in listOf("live_channels","lume","live_controls"))app.getSharedPreferences(p,0).edit().clear().commit()
        File(app.filesDir,"personal-playlists").deleteRecursively()
    }
    @Test fun newcomerCanPassATopHundredOfEstablishedChannels(){
        val live=LivePreferences(app)
        live.setOrder(source,LiveOrder.POPULAR)
        for(i in 1..100)repeat(2){live.watched(channel(i),15,1_000_000)}
        val q=PersonalCatalogQuery(source=source,kind=MediaKind.TV)
        live.watched(channel(101),15,1_000_000)
        assertFalse("First short visit",channel(101).id in live.query(q).popular)
        live.watched(channel(101),120,1_000_000)
        assertEquals("id101",live.query(q).popular.first())
        assertEquals(100,live.query(q).popular.size)
        live.watched(channel(102),60,1_000_000L+90L*86_400_000)
        assertEquals("id102",live.query(q).popular.first())
    }
    @Test fun pinIsDeviceLocalSingleUseAndNeverAppliedToRadioOrVideo(){
        val locks=LiveLocks(app)
        assertTrue(locks.set("3427"))
        assertTrue(locks.toggle(source,"Sport",true))
        val item=channel(1)
        assertTrue(locks.locked(item))
        assertFalse(locks.permit(item))
        assertFalse(locks.verify("0000"))
        assertTrue(locks.verify("3427"))
        locks.grant(item)
        assertTrue(LiveLocks(app).permit(item))
        assertFalse(locks.permit(item))
        assertTrue(locks.permit(item.copy(kind=MediaKind.RADIO)))
        assertTrue(locks.permit(item.copy(contentKind=PlaylistContentKind.VOD)))
        assertFalse(locks.toggle(source,"Sport",true))
        assertTrue(locks.toggle(source,item.id,false))
        assertTrue(locks.permit(channel(2)))
        LiveEdits(app).set(source,channel(2).id,LiveEdit(variant=item.id,hiddenVariant=true))
        assertFalse(locks.permit(channel(2)))
        assertFalse(LiveLayoutTransfer(app).backup().toString().contains("3427"))
        repeat(5){assertFalse(locks.verify("0000"))}
        assertTrue(locks.waitSeconds>0)
        assertFalse(locks.verify("3427"))
        locks.remove(source)
        assertFalse(locks.hasLocks(source))
        assertTrue(locks.configured)
    }
    @Test fun shareOnlyEditedRowsBetweenIndependentImports()=runBlocking {
        val repo=PersonalPlaylistRepository(app)
        val fixture=("#EXTM3U\n"+(1..10).joinToString("\n"){
            "#EXTINF:-1 type=\"live\" tvg-id=\"ch$it\" tvg-chno=\"$it\" group-title=\"Sport\",Canale $it\nhttps://example.org/private/token/$it"
        }).toByteArray()
        val src=repo.save("Prima",repo.prepareFile(fixture))
        val dst=repo.save("Seconda",repo.prepareFile(fixture))
        val q=PersonalCatalogQuery(source=src,kind=MediaKind.TV)
        val id=repo.catalog(q).rows.last().id
        val live=LivePreferences(app)
        live.edits.move(src,id,2)
        live.edits.set(src,id,LiveEdit(name="Locale",number=99))
        live.savePins(src,listOf("Sport"))
        val transfer=LiveLayoutTransfer(app)
        val data=transfer.export(src)
        assertFalse(data.toString().contains("private"))
        assertEquals(1,data.getJSONObject("keys").length())
        val result=transfer.preview(dst,data)
        assertEquals(1,result.count)
        assertEquals(0,result.skipped)
        transfer.save(dst,data,result.layout)
        val rows=repo.catalog(live.query(q.copy(source=dst))).rows
        assertEquals("Locale",rows[1].name)
        assertEquals(99,rows[1].number)
        assertNotEquals(id,rows[1].id)
        assertEquals(listOf("Sport"),live.pinned(dst))
        val saved=transfer.backup()
        app.getSharedPreferences("live_channels",0).edit().clear().commit()
        live.setGroup(src,"Sport")
        val undo=transfer.restoreMissing(saved,setOf(src))
        assertEquals("Sport",live.group(src))
        undo()
        assertEquals("",live.edits.export(src))
        assertEquals("Sport",live.group(src))
        transfer.restoreMissing(saved,setOf(src))
        assertEquals("Locale",live.edits.entry(src,id).name)
        assertEquals("",live.edits.export(dst))
        assertEquals(LiveOrder.CUSTOM,live.order(src))
        Unit
    }
}
