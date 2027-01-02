package it.lumetv.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import it.lumetv.core.MediaKind
import it.lumetv.core.VodMetadata
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
class VideoInitialProfileTest {
    private val context:Context get()=RuntimeEnvironment.getApplication()
    private val store get()=PersonalPlaylistStore(File(context.filesDir,"personal-playlists"))
    private val profiles get()=VideoProfiles.get(context)
    private val id="user_"+"f".repeat(32)
    private val hidden="vod14.hiddenTitles"

    private fun fixture():PlaylistStored {
        store.directory.deleteRecursively()
        val playlist=buildString {
            appendLine("#EXTM3U")
            repeat(2048) {i->
                when {
                    i<2000 -> appendLine("""#EXTINF:-1 type="movie" group-title="famiglia",Riservato $i""")
                    i<2002 -> appendLine("""#EXTINF:-1 type="series" group-title="Famiglia",Onda S01E0${i-1999}""")
                    else -> appendLine("""#EXTINF:-1 type="series" group-title="Famiglia",Bosco S01E${i-2001}""")
                }
                appendLine("https://example.org/$i.mp4")
            }
        }
        val staged=store.stage(playlist.reader(),null,MediaKind.TV,false,{},{})
        val source=PersonalPlaylistSource(id,"Cinema",PlaylistLocation.FILE,true,2048,1,1,1,MediaKind.TV)
        val saved=PlaylistStored(source,"",descriptor=staged.descriptor)
        store.prepareCommit(staged.file,saved,null,42)
        store.commit(staged.file,id)
        return saved
    }

    private fun key(title:String,series:Boolean=false):String =
        SQLiteDatabase.openDatabase(store.file(id).path,null,SQLiteDatabase.OPEN_READONLY).use {db->
            db.rawQuery("SELECT id,payload FROM records WHERE name=?",arrayOf(title)).use {cursor->
                assertTrue(cursor.moveToFirst())
                val value=if(series)VodMetadata.from(store.decodeEntry(JSONObject(PlaylistPayload.read(cursor,1)))).seriesKey
                    else cursor.getString(0)
                "$id:$value"
            }
        }

    private suspend fun duringBuild(saved:PlaylistStored,inspect:suspend (VideoLibraryData)->Unit) {
        val started=CountDownLatch(1)
        val release=CountDownLatch(1)
        val data=VideoLibraryData(store,PersonalPlaybackStore.get(context),profiles.prefs,profiles=profiles){_,done,total->
            if(total>0 && done==0) {
                started.countDown()
                check(release.await(15,TimeUnit.SECONDS))
            }
        }
        data.update(listOf(saved),setOf(id),emptySet())
        try {
            assertTrue(started.await(10,TimeUnit.SECONDS))
            inspect(data)
        } finally {
            release.countDown()
            withTimeout(20_000){data.page(VideoQuery(source=id))}
        }
    }

    @Test fun oneHiddenTitleDoesNotDisableThePreviewAndChangesTakeEffectImmediately()=runBlocking {
        val saved=fixture()
        val blocked=key("Riservato 0")
        profiles.prefs.edit().putStringSet(hidden,setOf(blocked)).commit()
        duringBuild(saved) {data->
            val page=checkNotNull(data.initial(VideoQuery()))
            assertEquals(16,page.rows.size)
            assertEquals("Riservato 1",page.rows.first().title)
            val first=page.rows.first()
            profiles.prefs.edit().putStringSet(hidden,setOf(blocked,first.key)).commit()
            assertNull(data.provisionalDetail(first))
            assertTrue(checkNotNull(data.initial(VideoQuery())).rows.none {it.key==blocked || it.key==first.key})
        }
    }

    @Test fun childPreviewSeeksLateAllowedGroupsAndHonorsBothSeriesAndEpisodeExclusions()=runBlocking {
        val saved=fixture()
        profiles.setPin("4981")
        val child=profiles.save("Bambini",true,mapOf(id to setOf("Famiglia")))
        val locked=profiles.save("Nessuna categoria",true)
        assertTrue(profiles.select(child.id))
        profiles.prefs.edit().putStringSet(hidden,setOf(key("Onda S01E01",true),key("Bosco S01E1"))).commit()
        duringBuild(saved) {data->
            val page=checkNotNull(data.initial(VideoQuery(source=id,details=false)))
            assertEquals(page,data.initial(VideoQuery(sources=setOf(id),details=false,unified=true)))
            assertNull(data.initial(VideoQuery(sources=emptySet(),details=false)))
            assertNull(data.initial(VideoQuery(sources=setOf(id),details=false,genre="Thriller")))
            assertTrue(page.rows.all {it.groups==listOf("Famiglia") && it.title.startsWith("Bosco")})
            val first=page.rows.first()
            assertEquals("Bosco S01E2",first.title)
            assertEquals(first.id,data.provisionalDetail(first)?.id)
            assertTrue(profiles.select(locked.id,"4981"))
            assertNull(data.initial(VideoQuery()))
            assertNull(data.provisionalDetail(first))
            assertTrue(profiles.select(VideoProfiles.DEFAULT,"4981"))
        }
    }
}
