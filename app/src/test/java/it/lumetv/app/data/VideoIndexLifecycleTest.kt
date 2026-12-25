package it.lumetv.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import it.lumetv.core.MediaKind
import it.lumetv.core.VodKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
class VideoIndexLifecycleTest {
    private val context:Context get()=RuntimeEnvironment.getApplication()
    private val store get()=PersonalPlaylistStore(File(context.filesDir,"personal-playlists"))

    @Before fun clear(){
        store.directory.deleteRecursively()
        context.getSharedPreferences("lume",0).edit().clear().commit()
    }

    private fun fixture(first:String="Cinema 0",count:Int=2080)=buildString {
        appendLine("#EXTM3U")
        repeat(count) {i->
            val name=if(i==0)first else "Cinema $i"
            appendLine("#EXTINF:-1 type=\"movie\" genre=\"Commedia\" group-title=\"Sala ${i%4}\",$name")
            appendLine("https://invalid.example.org/movie/$i.mp4")
        }
    }

    private fun marker(file:File,key:String)=SQLiteDatabase.openDatabase(file.path,null,SQLiteDatabase.OPEN_READONLY).use {db->
        db.rawQuery("SELECT value FROM metadata WHERE key=?",arrayOf(key)).use {if(it.moveToFirst())it.getString(0) else null}
    }

    @Test fun interruptedBatchIsDurableButNotVisibleAsCompleted() {
        val staged=store.stage(fixture().reader(),null,MediaKind.TV,false,{},{})
        val id="user_"+"a".repeat(32)
        val source=PersonalPlaylistSource(id,"Cinema",PlaylistLocation.FILE,true,2080,1,1,1,MediaKind.TV)
        val saved=PlaylistStored(source,"",descriptor=staged.descriptor)
        store.prepareCommit(staged.file,saved,null,42)
        store.commit(staged.file,id)
        val db=store.file(id)
        try {
            VideoCatalogIndex.build(store,saved,db,{},{_,_,_->},betweenChunks={throw CancellationException("task stopped")})
            fail("checkpoint missing")
        } catch (_:CancellationException) {}
        assertNull(marker(db,"video-index"))
        assertTrue(marker(db,"video-progress")!!.contains("|2048|"))
        store.change(saved.copy(source=source.copy(name="Altro nome")))
        val progress=mutableListOf<Int>()
        VideoCatalogIndex.ensure(store,saved,{}){_,done,_->progress+=done}
        assertEquals(2048,progress.first())
        assertEquals(2080,progress.last())
        assertEquals(VideoCatalogIndex.VERSION,marker(db,"video-index"))
        assertNull(marker(db,"video-progress"))
    }

    @Test fun pendingRenamePreservesIndexAndEarlyCards()=runBlocking {
        val staged=store.stage(fixture().reader(),null,MediaKind.TV,false,{},{})
        val id="user_"+"b".repeat(32)
        val source=PersonalPlaylistSource(id,"Cinema",PlaylistLocation.FILE,true,2080,1,1,1,MediaKind.TV)
        val saved=PlaylistStored(source,"",descriptor=staged.descriptor)
        store.prepareCommit(staged.file,saved,null,42)
        store.commit(staged.file,id)
        val started=CountDownLatch(1)
        val release=CountDownLatch(1)
        val data=VideoLibraryData(store,PersonalPlaybackStore.get(context),context.getSharedPreferences("lume",0)){_,done,total->
            if(total>0 && done==0) {
                started.countDown()
                check(release.await(10,TimeUnit.SECONDS))
            }
        }
        val count=VideoPerformance.snapshot()["index_start"] ?: 0L
        data.update(listOf(saved),setOf(id),emptySet())
        try {
            assertTrue(started.await(10,TimeUnit.SECONDS))
            val page=checkNotNull(data.initial(VideoQuery(source=id)))
            assertEquals(16,page.rows.size)
            assertEquals("Cinema 0",data.provisionalDetail(page.rows.first())?.title)
            assertNull(data.initial(VideoQuery(text="Cinema")))
            val renamed=saved.copy(source=source.copy(name="Nuova lista",revision=2))
            val write=async(Dispatchers.IO) {
                data.write(id,interrupt=false) {
                    store.change(renamed)
                    data.update(listOf(renamed),setOf(id),emptySet())
                }
            }
            release.countDown()
            withTimeout(20_000) {
                write.await()
                val after=data.page(VideoQuery(source=id,kind=VodKind.MOVIE,limit=16))
                assertEquals(page.rows.map {it.id},after.rows.map {it.id})
            }
            assertEquals(count+1,VideoPerformance.snapshot()["index_start"])
            assertNull(data.initial(VideoQuery()))
        }finally {release.countDown()}
    }

    @Test fun previousCatalogRemainsReadableWhileTheDraftIsBeingPrepared()=runBlocking {
        val staged=store.stage(fixture(count=4).reader(),null,MediaKind.TV,false,{},{})
        val id="user_"+"c".repeat(32)
        val source=PersonalPlaylistSource(id,"Cinema",PlaylistLocation.FILE,true,4,1,1,1,MediaKind.TV)
        val saved=PlaylistStored(source,"",descriptor=staged.descriptor)
        store.prepareCommit(staged.file,saved,null,42)
        store.commit(staged.file,id)
        val data=VideoLibraryData(store,PersonalPlaybackStore.get(context),context.getSharedPreferences("lume",0)){_,_,_->}
        data.update(listOf(saved),setOf(id),emptySet())
        val first=data.page(VideoQuery(source=id))
        data.write(id,interrupt=false) {store.change(saved.copy(attempted=99))}
        val locked=CountDownLatch(1)
        val release=CountDownLatch(1)
        val draft=launch(Dispatchers.IO) {
            data.withPrevious(id) {locked.countDown();check(release.await(15,TimeUnit.SECONDS))}
        }
        try {
            assertTrue(locked.await(5,TimeUnit.SECONDS))
            val fresh=withTimeout(5000) {data.page(VideoQuery(source=id,text="Cinema"))}
            assertEquals(first.rows,fresh.rows)
        }finally {release.countDown();draft.join()}
    }

    @Test fun unchangedRefreshConfirmsIdsEvenAfterThirtyDays()=runBlocking {
        var time=1_000_000L
        val repo=PersonalPlaylistRepository(context,now={time})
        suspend fun save(count:Int,id:String?=null)=repo.prepareFile(fixture(count=count).toByteArray()).use {repo.save("Film",it,id)}
        val id=save(3)
        val query=VideoQuery(source=id)
        val original=repo.videos(query).rows.map {it.id}
        time+=31L*86_400_000
        save(3,id)
        time+=86_400_000
        save(2,id)
        time+=86_400_000
        save(3,id)
        assertEquals(original,repo.videos(query).rows.map {it.id})
    }

    @Test fun cancelledReplacementNeverPublishesTheDraft()=runBlocking {
        val repo=PersonalPlaylistRepository(context)
        val id=repo.prepareFile(fixture(count=4).toByteArray()).use {repo.save("Film",it)}
        val job=launch {
            val request=this
            repo.prepareFile(fixture("Altra edizione",4).toByteArray()).use {draft->
                repo.save("Film",draft,id){phase->if(phase==PlaylistSavePhase.SAVING)request.cancel()}
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals("Cinema 0",PersonalPlaylistRepository(context).videos(VideoQuery(source=id)).rows.first().title)
    }

    @Test fun identicalReplacementKeepsIndexAndChangedReplacementIsReadyBeforePublication()=runBlocking {
        val repo=PersonalPlaylistRepository(context)
        fun count(name:String)=VideoPerformance.snapshot()[name] ?: 0L
        suspend fun save(first:String,id:String?=null)=repo.prepareFile(fixture(first).toByteArray()).use {repo.save("Film",it,id)}
        val id=save("Titolo iniziale")
        val query=VideoQuery(source=id,kind=VodKind.MOVIE)
        val original=repo.videoPreview(query)
        val starts=count("index_start")
        val unchanged=count("unchanged_snapshot")
        save("Titolo iniziale",id)
        assertEquals(unchanged+1,count("unchanged_snapshot"))
        assertEquals(original.rows,repo.videoPreview(query).rows)
        assertEquals(starts,count("index_start"))
        save("Titolo cambiato",id)
        assertEquals(VideoCatalogIndex.VERSION,marker(store.file(id),"video-index"))
        val after=repo.videoPreview(query)
        assertEquals("Titolo cambiato",after.rows.first().title)
        assertEquals(original.rows.drop(1),after.rows.drop(1))
        assertEquals(2080,repo.videoCategories(query).sumOf {it.count})
        assertEquals(2080,repo.videoCategories(query,true).single().count)
        assertEquals(1,repo.videos(query.copy(text="cambiato titolo")).total)
        assertEquals(0,repo.videos(query.copy(text="iniziale")).total)
    }
}
